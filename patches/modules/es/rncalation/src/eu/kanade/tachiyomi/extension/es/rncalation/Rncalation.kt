package eu.kanade.tachiyomi.extension.es.rncalation

import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.DEFAULT_CACHE_CONTROL
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.source.model.getUrlWithoutDomain
import keiyoushi.utils.applicationContext
import keiyoushi.utils.asJsoup
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// Rncalation (Astro SSR) sits behind two gates: Cloudflare, resolved by the
// app's WebView, and the site's own "mv_ck" check — a stub page ("Verificando
// tu navegador…", mv-verifying) that sets the cookie and reloads. The
// interceptor below detects that stub and retries once with the cookie.
//
// Paid/early-access/ad-locked chapters require an authenticated session. Users
// can either configure username/email + password (the source logs in via
// /api/auth/login and transparently re-authenticates whenever the session
// expires) or paste a session cookie / "Copy as cURL" snippet (persisted via a
// delegating CookieJar so BridgeInterceptor never clobbers it with mv_ck, and
// updated on sliding Set-Cookie renewals).
@Source
abstract class Rncalation :
    KeiSource(),
    ConfigurableSource {

    private val preferences by getPreferencesLazy()
    private val loginMutex = Mutex()
    private val sessionFile: File
        get() = applicationContext.cacheDir.resolve("source_$id").apply { mkdirs() }.resolve("session.json")
    private val sessionCookieJar by lazy { SessionCookieJar(network.client.cookieJar) }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_USERNAME
            title = "Usuario o correo"
            summary = "Inicio de sesión automático (no se vence): usuario o correo de rncalation.online."
            setDefaultValue("")
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_PASSWORD
            title = "Contraseña"
            summary = "Contraseña de rncalation.online (si entraste con Google, puedes crear una en /auth/forgot-password)."
            setDefaultValue("")
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_SESSION_COOKIE
            title = "Cookie de sesión (alternativa sin contraseña)"
            summary = "Para cuentas con Google OAuth o 2FA: pega rncalation_sid, el header Cookie o un 'Copy as cURL'."
            setDefaultValue("")
        }.also(screen::addPreference)
    }

    private fun configuredUsername(): String? = preferences.getString(PREF_USERNAME, "").orEmpty()
        .trim()
        .ifEmpty { null }

    private fun configuredCredentials(): Pair<String, String>? {
        val user = configuredUsername() ?: return null
        val pass = preferences.getString(PREF_PASSWORD, "").orEmpty().ifEmpty { return null }
        return user to pass
    }

    private suspend fun ensureSessionReady() {
        if (configuredCredentials() == null || sessionCookieJar.hasAutoSession()) return
        loginMutex.withLock {
            if (configuredCredentials() != null && !sessionCookieJar.hasAutoSession()) {
                performLogin()
            }
        }
    }

    private suspend fun relogin(previousSnapshot: String): Boolean {
        if (configuredCredentials() == null) return false
        loginMutex.withLock {
            if (configuredCredentials() == null) return false
            if (sessionCookieJar.autoSnapshot() == previousSnapshot) {
                sessionCookieJar.clearAutoSession()
                performLogin()
            }
        }
        return true
    }

    private suspend fun performLogin() {
        val (rawUser, pass) = configuredCredentials() ?: return
        val cleanLogin = if ('@' in rawUser) rawUser.replace(" ", "") else rawUser
        val response = client.post(
            "$baseUrl/api/auth/login",
            Fetch.XHR.from("$baseUrl/auth/login"),
            LoginRequest(login = cleanLogin, password = pass).toJsonRequestBody(),
            ensureSuccess = false,
        )
        val statusCode = response.code
        val ok = response.isSuccessful
        val isJson = response.header("Content-Type")?.contains("json", ignoreCase = true) == true
        val body = if (isJson) response.parseAs<LoginResponse>() else response.use { null }
        if (!ok || body?.ok != true) {
            val reason = when (body?.code) {
                "2fa_required" -> "tu cuenta tiene 2FA activo; usa el campo 'Cookie de sesión'"
                "email_unverified" -> "debes verificar tu correo en rncalation.online"
                else -> body?.error ?: "HTTP $statusCode"
            }
            throw Exception("Login de RNCALATION falló: $reason")
        }
    }

    override fun OkHttpClient.Builder.configureClient() = cookieJar(sessionCookieJar)
        .rateLimit(2, 2.seconds) { it.host == baseUrl.toHttpUrl().host }
        .addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (
                response.headers("Set-Cookie").any { it.startsWith("mv_ck=") } &&
                response.peekBody(4096).string().contains("mv-verifying")
            ) {
                response.close()
                chain.proceed(chain.request())
            } else {
                response
            }
        }

    override suspend fun getPopularMangaList(page: Int): MangasPage = libraryPage(sort = "views", page = page)

    override suspend fun getLatestMangaList(page: Int): MangasPage = libraryPage(sort = "updated", page = page)

    // /library?q= is the site's own search form backend; it combines with the
    // sidebar filters (type/status/genre) and pagination.
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/library".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("q", query)
            filters.filterIsInstance<UriPartFilter>().forEach { filter ->
                filter.toUriPart().takeIf { it.isNotEmpty() }?.let { addQueryParameter(filter.param, it) }
            }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        return parseMangaList(client.get(url, Fetch.DOCUMENT).asJsoup())
    }

    private suspend fun libraryPage(sort: String, page: Int): MangasPage {
        val url = "$baseUrl/library".toHttpUrl().newBuilder()
            .addQueryParameter("sort", sort)
            .addQueryParameter("page", page.toString())
            .build()
        return parseMangaList(client.get(url, Fetch.DOCUMENT).asJsoup())
    }

    private fun parseMangaList(document: Document): MangasPage {
        val mangas = document.select(".lib-grid a.comic-card").mapNotNull { element ->
            // "Novel" entries are text-only and would render as empty readers.
            if (element.selectFirst("span.absolute.top-2.left-2")?.text()?.contains("Novel", ignoreCase = true) == true) {
                return@mapNotNull null
            }
            SManga(
                url = getUrlWithoutDomain(element.absUrl("href")),
                title = element.selectFirst("p.leading-snug")?.text()
                    ?: element.selectFirst("img")!!.attr("alt").trim(),
                thumbnailUrl = element.selectFirst("img")?.attr("abs:src"),
            )
        }
        // The "next" arrow is the last .page-btn--nav and is an <a> only while
        // a following page exists (a disabled <span> on the last page).
        val hasNextPage = document.select("nav.lib-pagination .page-btn--nav").lastOrNull()?.tagName() == "a"
        return MangasPage(mangas, hasNextPage)
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Los filtros se pueden combinar con la búsqueda por texto."),
        SortFilter(),
        TypeFilter(),
        StatusFilter(),
        GenreFilter(),
    )

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments
        val mangaPath = when {
            segments.getOrNull(0) == "comics" -> segments.getOrNull(1)?.let { "/comics/$it" }
            // Reader pages carry a "Volver" backlink to the series ficha.
            // Live markup uses both relative /comics/ and absolute site URLs.
            segments.getOrNull(0) == "leer" -> client.get(baseUrl + url.encodedPath, Fetch.DOCUMENT).asJsoup()
                .select("a.bar-back-link")
                .firstOrNull { it.isSitePath("/comics/") }
                ?.sitePath()
            else -> null
        } ?: return null

        return fetchMangaDetails(SManga(url = mangaPath, title = ""))
    }

    // Details live on the ficha; the full chapter list comes from the
    // /chapters fragment endpoint (the ficha only embeds the first ~30).
    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = SMangaUpdate(
        manga = { if (fetchDetails) fetchMangaDetails(manga) else manga },
        chapters = { if (fetchChapters) fetchChapterList(manga) else chapters },
    )

    private suspend fun fetchMangaDetails(manga: SManga): SManga = client.get(baseUrl + manga.url, Fetch.DOCUMENT).asJsoup().let { document ->
        manga.apply {
            title = document.selectFirst("h1")!!.text()
            thumbnailUrl = document.selectFirst("meta[property=og:image]")?.attr("abs:content")
            description = document.selectFirst("#comic-description")?.text()
                ?: document.selectFirst("meta[property=og:description]")?.attr("content")
            status = document.fact("Estado").toStatus()
            genres = document.fact("Géneros")?.split(", ")?.filter(String::isNotEmpty).orEmpty()
            author = document.fact("Autor") ?: document.selectFirst("a[href^='/groups/']")?.text()
            artist = document.fact("Arte")
            initialized = true
        }
    }

    // Sidebar rows are "<label> <value>" pairs without stable classes beyond the
    // flex container, so the row is matched by its label text.
    private fun Document.fact(label: String): String? = select("div.flex.items-baseline.justify-between")
        .firstOrNull { it.children().firstOrNull()?.text() == label }
        ?.children()?.lastOrNull()?.text()

    private suspend fun fetchChapterList(manga: SManga): List<SChapter> {
        ensureSessionReady()
        val slug = manga.url.removeSuffix("/").substringAfterLast("/")
        val snap = sessionCookieJar.autoSnapshot()
        var result = loadChapters(slug, manga.url)
        // A configured session should unlock entitled chapters; if locked rows
        // still appear, probe /user/profile once — when expired, credentials
        // re-authenticate transparently and retry; manual cookies report expiry.
        if (sessionCookieJar.hasSession() && result.any { it.url == manga.url } && isSessionExpired()) {
            if (relogin(snap)) {
                result = loadChapters(slug, manga.url)
            } else {
                throw Exception("Sesión de RNCALATION expirada — actualiza la cookie o configura usuario y contraseña en los ajustes de la fuente")
            }
        }
        return result
    }

    private suspend fun loadChapters(slug: String, mangaUrl: String): List<SChapter> {
        val result = mutableListOf<SChapter>()
        // Authenticated responses lack Vary: Cookie; bypass KeiSource's 10m disk
        // cache when a session is active so unlocked chapters aren't masked by a
        // prior anonymous cache entry.
        val cache = if (sessionCookieJar.hasSession()) CacheControl.FORCE_NETWORK else DEFAULT_CACHE_CONTROL
        var page = 1
        while (true) {
            val response = client.get("$baseUrl/comics/$slug/chapters?page=$page", Fetch.XHR.from(mangaUrl), cacheControl = cache)
            val totalPages = response.header("x-pages")?.toIntOrNull() ?: 1
            val batch = response.asJsoup().select("[data-chapter-num]").map { it.toSChapter(mangaUrl) }
            result += batch
            if (batch.isEmpty() || page >= totalPages) break
            page++
        }
        return result
    }

    private suspend fun isSessionExpired(): Boolean = client.get(
        "$baseUrl/api/user/settings",
        Fetch.XHR.from("$baseUrl/"),
        cacheControl = CacheControl.FORCE_NETWORK,
        ensureSuccess = false,
    ).use { it.code == 401 }

    // Row variants carrying data-chapter-*: readable = <a href="/leer/hash">
    // or the same path as an absolute site URL, paywalled =
    // <a href="/auth/login?redirect=…"> (lock icon), early-access =
    // <div> with a subscription link (clock icon). Only /leer/ links are
    // readable; gated rows keep the manga URL so opening them lands on the
    // ficha where the chapter can be unlocked in WebView.
    private fun Element.toSChapter(mangaUrl: String): SChapter {
        val label = attr("data-chapter-label").trim()
        val link = takeIf { tagName() == "a" && isSitePath("/leer/") }
            ?: select("a").firstOrNull { it.isSitePath("/leer/") }

        val (chapterUrl, name) = when {
            link != null -> getUrlWithoutDomain(link.absUrl("href")) to label
            // Ad-locked rows are <button> without href; the reader hash is
            // resolved at read time through the cuty API using the chapter id.
            attr("data-cuty-unlock") == "1" -> "$mangaUrl?chapter=${attr("data-chapter-id")}" to "🔒 $label"
            else -> {
                val icon = if (selectFirst(".lucide-clock") != null) "⏳ " else "🔒 "
                mangaUrl to icon + label
            }
        }

        return SChapter(url = chapterUrl, name = name).apply {
            chapterNumber = attr("data-chapter-num").toFloatOrNull() ?: -1f
            val ts = attr("data-ts").ifEmpty { selectFirst("[data-ts]")?.attr("data-ts").orEmpty() }
            dateUpload = Instant.tryParse(ts)
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        ensureSessionReady()
        val snap = sessionCookieJar.autoSnapshot()
        val chapterUrl = baseUrl + chapter.url
        // Ad-locked chapters carry the ficha url with ?chapter=<id>; the site
        // resolves them to a reader hash. When it refuses (purchases closed,
        // ad not watched), opening the ficha in WebView is the manual path.
        val readerUrl = chapterUrl.toHttpUrl().queryParameter("chapter")?.let { chapterId ->
            var hash = resolveCutyHash(chapterUrl, chapterId.toInt(), snap)
            hash?.let { "$baseUrl/leer/$it" }
                ?: throw Exception("Capítulo con 🔒 de anuncio: desbloquéalo una vez en el navegador con tu cuenta y reintenta")
        } ?: chapterUrl
        val cache = if (sessionCookieJar.hasSession()) CacheControl.FORCE_NETWORK else DEFAULT_CACHE_CONTROL
        var response = client.get(readerUrl, Fetch.DOCUMENT, cacheControl = cache)
        if (response.request.url.encodedPath.startsWith("/auth/login") && relogin(snap)) {
            response.close()
            response = client.get(readerUrl, Fetch.DOCUMENT, cacheControl = CacheControl.FORCE_NETWORK)
        }
        var document = response.asJsoup()
        // The reader can sit on another domain behind a countdown form; submitting it right away is accepted
        document.selectFirst("form#rk_redirect")?.let { form ->
            val body = FormBody.Builder().apply {
                form.select("input[name]").forEach { add(it.attr("name"), it.attr("value")) }
            }.build()
            document = client.post(form.absUrl("action"), Fetch.DOCUMENT.from(readerUrl), body).asJsoup()
        }
        return document.select("img.page-img").mapIndexed { i, img ->
            // First ~2 pages are eager (src), the rest lazy (data-src).
            Page(i, imageUrl = img.attr("abs:data-src").ifEmpty { img.attr("abs:src") })
        }
    }

    private suspend fun resolveCutyHash(chapterUrl: String, chapterId: Int, snap: String): String? {
        val first = client.post(
            "$baseUrl/api/chapters/cuty/start",
            Fetch.XHR.from(chapterUrl),
            CutyStartRequest(chapterId).toJsonRequestBody(),
            ensureSuccess = false,
        )
        if (first.code == 401 && relogin(snap)) {
            first.close()
            val retry = client.post(
                "$baseUrl/api/chapters/cuty/start",
                Fetch.XHR.from(chapterUrl),
                CutyStartRequest(chapterId).toJsonRequestBody(),
                ensureSuccess = false,
            )
            return if (retry.isSuccessful) retry.parseAs<CutyStartResponse>().hash else retry.use { null }
        }
        return if (first.isSuccessful) first.parseAs<CutyStartResponse>().hash else first.use { null }
    }

    // Accept relative (/leer/, /comics/) and absolute site hrefs. Off-host
    // URLs stay ignored so a third-party link cannot be treated as readable.
    private fun Element.sitePath(): String? {
        val href = attr("href").trim()
        if (href.isEmpty()) return null
        val abs = absUrl("href").ifBlank { href }
        val resolved = when {
            abs.startsWith("https://") || abs.startsWith("http://") -> abs
            abs.startsWith("//") -> "https:$abs"
            abs.startsWith("/") -> baseUrl + abs
            href.startsWith("/") -> baseUrl + href
            else -> return null
        }
        val parsed = runCatching { resolved.toHttpUrl() }.getOrNull() ?: return null
        if (parsed.host != baseUrl.toHttpUrl().host) return null
        return parsed.encodedPath
    }

    private fun Element.isSitePath(prefix: String): Boolean = sitePath()?.startsWith(prefix) == true

    private fun String?.toStatus() = when (this?.lowercase()) {
        "en emisión", "en emision", "ongoing" -> SManga.Status.ONGOING
        "completado", "completed" -> SManga.Status.COMPLETED
        "en pausa", "hiatus" -> SManga.Status.ON_HIATUS
        "cancelado", "cancelled" -> SManga.Status.CANCELLED
        else -> SManga.Status.UNKNOWN
    }

    private inner class SessionCookieJar(
        private val delegate: CookieJar,
    ) : CookieJar {
        private var diskLoaded = false
        private var stored = StoredSession()
        private var lastManualRaw: String? = null
        private var lastAutoUser: String? = null
        private val manualCookies = linkedMapOf<String, String>()
        private val autoCookies = linkedMapOf<String, String>()

        private fun isSiteHost(host: String): Boolean {
            val siteHost = baseUrl.toHttpUrl().host
            return host == siteHost || host.endsWith(".$siteHost")
        }

        private fun loadDiskOnce() {
            if (diskLoaded) return
            diskLoaded = true
            val file = sessionFile
            if (file.isFile) {
                try {
                    stored = file.readText().parseAs<StoredSession>()
                } catch (_: Exception) {
                    file.delete()
                }
            }
        }

        private fun saveDisk() {
            sessionFile.writeText(stored.toJsonString())
        }

        @Synchronized
        private fun syncFromPrefs() {
            loadDiskOnce()
            val manualRaw = preferences.getString(PREF_SESSION_COOKIE, "").orEmpty().trim()
            if (manualRaw != lastManualRaw) {
                manualCookies.clear()
                if (manualRaw.isNotEmpty() && stored.manualSource == manualRaw && stored.manualCookie.isNotEmpty()) {
                    manualCookies.putAll(parseCookieInput(stored.manualCookie))
                } else {
                    manualCookies.putAll(parseCookieInput(manualRaw))
                    val serialized = serializeCookies(manualCookies)
                    if (stored.manualSource != manualRaw || stored.manualCookie != serialized) {
                        stored = StoredSession(
                            autoUser = stored.autoUser,
                            autoCookie = stored.autoCookie,
                            manualSource = manualRaw,
                            manualCookie = serialized,
                        )
                        saveDisk()
                    }
                }
                lastManualRaw = manualRaw
            }
            val currentUser = configuredUsername()
            if (currentUser == null) {
                autoCookies.clear()
                lastAutoUser = null
            } else if (currentUser != lastAutoUser) {
                autoCookies.clear()
                if (stored.autoUser == currentUser && stored.autoCookie.isNotEmpty()) {
                    autoCookies.putAll(parseCookieInput(stored.autoCookie))
                }
                lastAutoUser = currentUser
            }
        }

        @Synchronized
        private fun activeCookies(): Map<String, String> {
            syncFromPrefs()
            return when {
                configuredCredentials() != null && autoCookies.isNotEmpty() -> autoCookies
                manualCookies.isNotEmpty() -> manualCookies
                else -> emptyMap()
            }
        }

        @Synchronized
        fun hasSession(): Boolean = activeCookies().isNotEmpty()

        @Synchronized
        fun hasAutoSession(): Boolean {
            syncFromPrefs()
            return autoCookies.isNotEmpty()
        }

        @Synchronized
        fun autoSnapshot(): String {
            syncFromPrefs()
            return serializeCookies(autoCookies)
        }

        @Synchronized
        fun clearAutoSession() {
            loadDiskOnce()
            autoCookies.clear()
            stored = StoredSession(
                autoUser = stored.autoUser,
                autoCookie = "",
                manualSource = stored.manualSource,
                manualCookie = stored.manualCookie,
            )
            saveDisk()
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val jarCookies = delegate.loadForRequest(url)
            if (!isSiteHost(url.host)) return jarCookies
            val session = synchronized(this) { activeCookies().toMap() }
            if (session.isEmpty()) return jarCookies
            val siteHost = baseUrl.toHttpUrl().host
            val built = session.map { (name, value) ->
                Cookie.Builder()
                    .name(name)
                    .value(value)
                    .domain(siteHost)
                    .path("/")
                    .build()
            }
            return jarCookies.filter { it.name !in session } + built
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            delegate.saveFromResponse(url, cookies)
            if (!isSiteHost(url.host)) return
            val now = Clock.System.now().toEpochMilliseconds()
            val fresh = cookies.filter {
                isAuthCookie(it.name) &&
                    it.value.isNotEmpty() &&
                    it.value != "deleted" &&
                    it.expiresAt > now
            }
            if (fresh.isEmpty()) return

            synchronized(this) {
                syncFromPrefs()
                if (url.encodedPath == "/api/auth/login" || configuredCredentials() != null) {
                    fresh.forEach { autoCookies[it.name] = it.value }
                    val user = configuredUsername().orEmpty()
                    stored = StoredSession(
                        autoUser = user,
                        autoCookie = serializeCookies(autoCookies),
                        manualSource = stored.manualSource,
                        manualCookie = stored.manualCookie,
                    )
                    lastAutoUser = user
                    saveDisk()
                } else if (manualCookies.isNotEmpty()) {
                    var changed = false
                    fresh.forEach {
                        if (manualCookies.put(it.name, it.value) != it.value) changed = true
                    }
                    if (changed) {
                        stored = StoredSession(
                            autoUser = stored.autoUser,
                            autoCookie = stored.autoCookie,
                            manualSource = lastManualRaw.orEmpty(),
                            manualCookie = serializeCookies(manualCookies),
                        )
                        saveDisk()
                    }
                }
            }
        }
    }

    companion object {
        private const val PREF_USERNAME = "username"
        private const val PREF_PASSWORD = "password"
        private const val PREF_SESSION_COOKIE = "session_cookie"

        private val AUTH_COOKIE_NAMES = setOf("rncalation_sid", "rk_h", "connect.sid")
        private val COOKIE_PREFIX_REGEX = Regex("""^(?i)cookie:\s*""")
        private val CURL_COOKIE_REGEX = Regex(
            """(?:-b|--cookie)\s+(['"])(.*?)\1|-H\s+(['"])[Cc]ookie:\s*(.*?)\3""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )

        private fun isAuthCookie(name: String): Boolean = name in AUTH_COOKIE_NAMES

        private fun isIgnoredCookie(name: String): Boolean = name == "mv_ck" ||
            name == "_oauth_state" ||
            name == "theme" ||
            name == "lang" ||
            name == "ruleta_modal_dismissed" ||
            name == "__cf_bm" ||
            name == "_cfuvid" ||
            name.startsWith("cf_") ||
            name.startsWith("_ga")

        private fun isValidCookieToken(token: String, allowCookieChars: Boolean): Boolean = token.isNotEmpty() && token.all { ch ->
            ch.code in 0x21..0x7E && ch != ';' && (allowCookieChars || ch !in "(),/:<=>?@[\\]{}\"")
        }

        private fun serializeCookies(cookies: Map<String, String>): String = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

        private fun parseCookieInput(raw: String): Map<String, String> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return emptyMap()

            val extracted = CURL_COOKIE_REGEX.findAll(trimmed)
                .mapNotNull { it.groups[2]?.value ?: it.groups[4]?.value }
                .joinToString("; ")
                .ifEmpty {
                    trimmed
                        .replaceFirst(COOKIE_PREFIX_REGEX, "")
                        .removeSurrounding("\"")
                        .removeSurrounding("'")
                        .trim()
                }

            val result = linkedMapOf<String, String>()
            for (segment in extracted.split(';')) {
                val part = segment.trim()
                if (part.isEmpty()) continue
                val (name, value) = if ('=' in part) {
                    part.substringBefore('=').trim() to part.substringAfter('=').resolveCookieValue()
                } else if (!part.any(Char::isWhitespace)) {
                    "rncalation_sid" to part.resolveCookieValue()
                } else {
                    continue
                }
                if (
                    isValidCookieToken(name, allowCookieChars = false) &&
                    isValidCookieToken(value, allowCookieChars = true) &&
                    !isIgnoredCookie(name)
                ) {
                    result[name] = value
                }
            }
            return result
        }

        private fun String.resolveCookieValue(): String = trim().removeSurrounding("\"")
    }
}
