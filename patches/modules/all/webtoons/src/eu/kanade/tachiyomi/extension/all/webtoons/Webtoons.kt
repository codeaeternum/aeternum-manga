package eu.kanade.tachiyomi.extension.all.webtoons

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.source.model.getUrlWithoutDomain
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.SocketException
import java.util.Calendar
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@Source
abstract class Webtoons : KeiSource() {
    // URL paths use the lowercase language code
    private val langCode: String get() = if (lang == "zh-Hant") "zh-hant" else lang
    private val localeForCookie: String get() = if (lang == "zh-Hant") "zh_TW" else lang

    private val mobileUrl = "https://m.webtoons.com"

    private val mobileHeaders: Headers
        get() = headersBuilder()
            .set("Referer", "$mobileUrl/")
            .removeAll("Origin")
            .build()

    override val supportRelatedMangasBySearch = true

    // android.webkit.CookieManager is not available on every runtime, so the
    // age-gate and locale cookies are sent as a plain header instead, scoped to
    // webtoons.com hosts only (the image CDN on pstatic.net must not see them).
    override fun OkHttpClient.Builder.configureClient() = apply {
        addInterceptor { chain ->
            val request = chain.request()
            val newRequest = if (request.url.host.isWebtoonsHost()) {
                request.newBuilder()
                    .header("Cookie", "ageGatePass=true; locale=$localeForCookie; needGDPR=false")
                    .build()
            } else {
                request
            }
            try {
                chain.proceed(newRequest)
            } catch (e: SocketException) {
                // m.webtoons.com throws an SSL error that can be solved by a simple retry
                chain.proceed(newRequest)
            }
        }
        rateLimit(1) { it.host == mobileUrl.toHttpUrl().host }
    }

    private fun String.isWebtoonsHost() = this == "webtoons.com" || endsWith(".webtoons.com")

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val ranking = when (page) {
            1 -> "trending"
            2 -> "popular"
            3 -> "originals"
            4 -> "canvas"
            else -> throw Exception("page > 4 not available")
        }

        val entries = client.get("$baseUrl/$langCode/ranking/$ranking", Fetch.DOCUMENT).asJsoup()
            .select(".webtoon_list li a")
            .map(::mangaFromElement)

        return MangasPage(entries, hasNextPage = ranking != "canvas")
    }

    private fun mangaFromElement(element: Element): SManga = SManga(
        url = getUrlWithoutDomain(element.absUrl("href")),
        title = element.selectFirst(".title, .subj")!!.text(),
        thumbnailUrl = element.selectFirst("img")?.absUrl("src")?.fullSizeThumb(),
    )

    // pstatic serves a compressed or cropped derivative when ?type= is present;
    // the bare URL returns the original image
    private fun String.fullSizeThumb(): String = toHttpUrlOrNull()
        ?.takeIf { it.host.endsWith(".pstatic.net") }
        ?.newBuilder()
        ?.removeAllQueryParameters("type")
        ?.build()
        ?.toString()
        ?: this

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val day = when (Calendar.getInstance().get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "monday"
            Calendar.TUESDAY -> "tuesday"
            Calendar.WEDNESDAY -> "wednesday"
            Calendar.THURSDAY -> "thursday"
            Calendar.FRIDAY -> "friday"
            Calendar.SATURDAY -> "saturday"
            Calendar.SUNDAY -> "sunday"
            else -> throw Exception("Unknown day of week")
        }

        // day names stay in English for every language
        val entries = client.get("$baseUrl/$langCode/originals/$day?sortOrder=UPDATE", Fetch.DOCUMENT).asJsoup()
            .select(".webtoon_list li a")
            .map(::mangaFromElement)

        return MangasPage(entries, hasNextPage = false)
    }

    override val supportsFilterFetching: Boolean get() = true

    override suspend fun fetchFilterData(): JsonElement {
        val originals = client.get("$baseUrl/$langCode/genres", Fetch.DOCUMENT).asJsoup()
            .select("a[data-genre][href*=/genres/]")
        val canvas = client.get("$baseUrl/$langCode/canvas/list?genreTab=ALL", Fetch.DOCUMENT).asJsoup()
            .select("a[href*=genreTab]:not(.pg_page):not(.pg_next):not(.pg_prev)")

        return buildJsonObject {
            putJsonObject("originals") {
                originals.forEach { put("genres/" + it.absUrl("href").toHttpUrl().pathSegments.last(), it.text()) }
            }
            putJsonObject("canvas") {
                canvas.forEach {
                    val genre = it.absUrl("href").toHttpUrl().queryParameter("genreTab")
                    if (!genre.isNullOrEmpty()) put("canvas/list?genreTab=$genre", it.text())
                }
            }
        }
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        // Originals and Canvas name the same genre "slice_of_life" and "SLICE_OF_LIFE"
        fun group(key: String, slug: (String) -> String?) = data?.jsonObject?.get(key)?.jsonObject.orEmpty()
            .mapNotNull { (path, name) -> slug(path)?.let { it.lowercase() to (path to name.jsonPrimitive.content) } }
            .toMap()
        val originals = group("originals") { it.removePrefix("genres/") }
        val canvas = group("canvas") { path -> path.substringAfter("genreTab=").takeIf { it != "ALL" } }
        val genres = (originals.keys + canvas.keys).map { slug ->
            Genre(
                name = (originals[slug] ?: canvas[slug])!!.second,
                originals = originals[slug]?.first,
                canvas = canvas[slug]?.first,
            )
        }.sortedBy { it.name }

        return FilterList(
            Filter.Header("Text search uses Type only"),
            SearchType(),
            Filter.Separator(),
            UpdateDayFilter(),
            GenreFilter(genres),
            Filter.Header("Update day is used instead of Genre when both are set"),
            SortFilter(),
        )
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) {
            val type = filters.firstInstanceOrNull<SearchType>()?.selected
            val day = filters.firstInstanceOrNull<UpdateDayFilter>()?.selected
            val genre = filters.firstInstanceOrNull<GenreFilter>()?.selected
            val path = when {
                day != null -> "originals/$day"
                genre != null -> if ((type == "canvas" && genre.canvas != null) || genre.originals == null) genre.canvas else genre.originals
                type == "canvas" -> "canvas/list?genreTab=ALL"
                type == "originals" -> "ranking/originals"
                else -> return getPopularMangaList(page)
            }!!
            return browseManga(path, filters.firstInstanceOrNull<SortFilter>()?.selected, page)
        }

        val searchType = filters.firstInstanceOrNull<SearchType>()?.selected

        // /search/result is the combined ORIGINALS + CANVAS overview (no
        // pagination); the typed endpoints paginate at 30 entries per page
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegment(langCode)
            addPathSegment("search")
            addPathSegment(searchType ?: "result")
            addQueryParameter("keyword", query)
            if (searchType != null) {
                addQueryParameter("page", page.toString())
            }
        }.build()

        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val entries = document.select(".webtoon_list li a").map(::mangaFromElement)
        val hasNextPage = document.selectFirst("a.pagination[aria-current=true] + a") != null

        return MangasPage(entries, hasNextPage)
    }

    // Only Canvas lists are paginated; Originals genre and day pages hold every title at once.
    private suspend fun browseManga(path: String, sortOrder: String?, page: Int): MangasPage {
        val url = "$baseUrl/$langCode/$path".toHttpUrl().newBuilder().apply {
            sortOrder?.let { setQueryParameter("sortOrder", it) }
            if (page > 1) setQueryParameter("page", page.toString())
        }.build()

        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val entries = document.select(".webtoon_list li a, .challenge_lst li a").map(::mangaFromElement)
        val hasNextPage = document.selectFirst(".paginate a[aria-current=true] + a") != null

        return MangasPage(entries, hasNextPage)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (!url.host.isWebtoonsHost()) return null
        val titleNo = url.queryParameter("title_no")?.toIntOrNull()
            ?: url.queryParameter("titleNo")?.toIntOrNull()
            ?: return null
        val path = url.pathSegments

        // Every language ships as its own source; only the matching one resolves the link.
        if (path.size < 3 || path[0] != langCode) return null

        val manga = SManga(
            url = buildString {
                if (path[1] == "canvas") {
                    append("/challenge")
                }
                append("/episodeList?titleNo=")
                append(titleNo)
            },
            title = "",
        )

        return getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga()
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = SMangaUpdate(
        // details and the episode list are on different hosts; the core fetches both concurrently
        manga = { if (fetchDetails) fetchMangaDetails(manga) else manga },
        chapters = { if (fetchChapters) fetchChapterList(manga) else chapters },
    )

    private suspend fun fetchMangaDetails(manga: SManga): SManga {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        val detailElement = document.selectFirst(".detail_header .info")
        val infoElement = document.selectFirst("#_asideDetail")

        return SManga(
            url = getUrlWithoutDomain(document.location()),
            title = document.selectFirst("h1.subj, h3.subj")!!.text(),
        ).apply {
            author = detailElement?.selectFirst(".author:nth-of-type(1)")?.ownText()
                ?: detailElement?.selectFirst(".author_area")?.ownText()
            artist = detailElement?.selectFirst(".author:nth-of-type(2)")?.ownText()
                ?: detailElement?.selectFirst(".author_area")?.ownText() ?: author
            genres = detailElement?.select(".genre").orEmpty().map { it.text() }
            description = infoElement?.selectFirst("p.summary")?.text()
            // day_info text is localized ("COMPLETED", "FINALIZADAS",
            // "ABGESCHLOSSEN", ...); the icon class is locale-independent
            status = when {
                infoElement?.selectFirst("p.day_info .txt_ico_completed") != null -> SManga.Status.COMPLETED
                infoElement?.selectFirst("p.day_info .txt_ico_up") != null -> SManga.Status.ONGOING
                else -> SManga.Status.UNKNOWN
            }
            thumbnailUrl = run {
                val bannerFile = document.selectFirst(".detail_header .thmb img")
                    ?.absUrl("src")
                    ?.toHttpUrl()
                    ?.pathSegments
                    ?.lastOrNull()
                val oldThumbFile = manga.thumbnailUrl
                    ?.toHttpUrl()
                    ?.pathSegments
                    ?.lastOrNull()
                val thumbnail = document.selectFirst("head meta[property=\"og:image\"]")
                    ?.attr("content")
                    ?.fullSizeThumb()

                // replace banner image for toons in library
                if (oldThumbFile != null && oldThumbFile != bannerFile) {
                    manga.thumbnailUrl
                } else {
                    thumbnail
                }
            }
        }
    }

    private suspend fun fetchChapterList(manga: SManga): List<SChapter> {
        val webtoonUrl = getMangaUrl(manga).toHttpUrl()
        val titleId = webtoonUrl.queryParameter("title_no")
            ?: webtoonUrl.queryParameter("titleNo")
            ?: throw Exception("Migrate from $name to $name")

        val type = run {
            val path = webtoonUrl.pathSegments.filter(String::isNotEmpty)

            // older url pattern, people have in their library
            if (webtoonUrl.encodedPath.contains("episodeList")) {
                when (path[0]) {
                    // "/episodeList?titleNo=1049"
                    "episodeList" -> "webtoon"

                    // "/challenge/episodeList?titleNo=304446"
                    "challenge" -> "canvas"

                    else -> throw Exception("Migrate from $name to $name")
                }
            } else {
                // "/en/canvas/meme-girls/list?title_no=304446"
                if (path[1] == "canvas") {
                    "canvas"
                } else {
                    "webtoon"
                }
            }
        }

        val url = mobileUrl.toHttpUrl().newBuilder().apply {
            addPathSegments("api/v1")
            addPathSegment(type)
            addPathSegment(titleId)
            addPathSegment("episodes")
            addQueryParameter("pageSize", "99999")
            if (type == "canvas") {
                addQueryParameter("readingLanguageCode", langCode)
            }
        }.build()

        val episodes = client.get(url, mobileHeaders, Fetch.XHR)
            .parseAs<EpisodeListResponse>()
            .result
            .episodeList
            .onEach(::assignEpisodeNumber)

        if (episodes.count { it.chapterNumber == -1f } > episodes.size / 2) {
            // most titles follow the "Ep. N" naming convention; when the
            // majority of titles do not match, fall back to sequential numbers
            episodes.forEachIndexed { index, episode ->
                episode.chapterNumber = (index + 1).toFloat()
            }
        } else {
            var maxChapterNumber = 0f
            var currentSeason = 1
            var seasonOffset = 0f

            episodes.forEachIndexed { index, episode ->
                if (episode.chapterNumber != -1f) {
                    val originalNumber = episode.chapterNumber

                    if (episode.seasonNumber > currentSeason) {
                        currentSeason = episode.seasonNumber
                        if (originalNumber <= maxChapterNumber) {
                            seasonOffset = maxChapterNumber
                        }
                    }

                    episode.chapterNumber = seasonOffset + originalNumber
                    maxChapterNumber = maxOf(maxChapterNumber, episode.chapterNumber)
                } else {
                    val previous = episodes.getOrNull(index - 1)
                    episode.chapterNumber = previous?.let { it.chapterNumber + 0.01f } ?: 0f
                }
            }
        }

        return episodes.map { it.toSChapter() }.asReversed()
    }

    private fun assignEpisodeNumber(episode: Episode) {
        val match = EPISODE_NUMBER_REGEX.find(episode.episodeTitle)
            ?.groupValues
            ?.takeIf { it[6].isEmpty() } // skip mini/bonus/special episodes

        episode.chapterNumber = match?.get(11)?.toFloat() ?: -1f
        episode.seasonNumber = match?.get(4)?.takeIf(String::isNotBlank)?.toInt() ?: 1
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()

        val imageUrls = document.select("div#_imageList > img").map { it.attr("data-url") }
        val pages = imageUrls.mapIndexed { i, url -> Page(i, imageUrl = url) }
            .ifEmpty { fetchMotionToonPages(document) }

        // The viewer embeds the episode's bgm tracks anchored to the images they start/stop on
        document.selectFirst("script:containsData(__audioProperties__)")?.data()
            ?.let { BGM_LIST_REGEX.find(it)?.groupValues?.get(1)?.parseAs<List<EpisodeBgm>>() }
            ?.trackPerPage(imageUrls, pages.size)
            ?.forEachIndexed { i, audioId -> pages[i].musicKey = audioId }

        return pages
    }

    // Signed media urls per audio id; eviction FIFO, a esta escala da igual
    private val audioUrls = mutableMapOf<String, AudioInfo>()

    override suspend fun getMusicRequest(page: Page): Request {
        val audioId = page.musicKey!!
        // Refetched before it expires mid-track
        val audio = audioUrls[audioId]?.takeIf { Instant.fromEpochSeconds(it.expireTime) - Clock.System.now() > 5.minutes }
            ?: run {
                val tokenUrl = "https://apis.naver.com/audiocweb/audiocplayogwweb/play/audio".toHttpUrl().newBuilder()
                    .addPathSegment(audioId)
                    .addPathSegments("audio/token")
                    .addQueryParameter("quality", "MIDDLE")
                    .addQueryParameter("acceptCodecs", "AAC,MP3")
                    .build()
                val playToken = client.get(tokenUrl, Fetch.XHR.from("$mobileUrl/")).parseAs<ResultDto<AudioToken>>().result.playToken

                @OptIn(ExperimentalEncodingApi::class)
                val info = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(playToken).decodeToString().parseAs<PlayToken>().audioInfo
                if (audioUrls.size >= 10) audioUrls.remove(audioUrls.keys.first())
                info.also { audioUrls[audioId] = it }
            }
        return Request.Builder().url(audio.url).headers(headers).fetch(Fetch.MEDIA.from("$mobileUrl/")).build()
    }

    private suspend fun fetchMotionToonPages(document: Document): List<Page> {
        val docString = document.toString()
        val docUrl = DOC_URL_REGEX.find(docString)!!.groupValues[1]
        val motionToonPath = MOTION_TOON_PATH_REGEX.find(docString)!!.groupValues[1]

        return client.get(docUrl, Fetch.XHR).parseAs<MotionToonResponse>()
            .imageUrls()
            .mapIndexed { i, url -> Page(i, imageUrl = motionToonPath + url) }
    }

    companion object {
        // group 4: season number, group 6: mini/bonus/special marker, group 11: episode number
        private val EPISODE_NUMBER_REGEX = Regex(
            """(?:(s(eason)?|saison|part|vol(ume)?)\s*\.?\s*(\d+).*?)?(.*?(mini|bonus|special).*?)?(e(p(isode)?)?|ch(apter)?)\s*\.?\s*(\d+(\.\d+)?)""",
            RegexOption.IGNORE_CASE,
        )

        private val DOC_URL_REGEX = Regex("documentURL:.*?'(.*?)'")
        private val MOTION_TOON_PATH_REGEX = Regex("jpg:.*?'(.*?)\\{")
    }
}

private val BGM_LIST_REGEX = Regex("""episodeBgmList:\s*(\[(?:\{.*?\})?\])""")
