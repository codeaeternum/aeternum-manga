package eu.kanade.tachiyomi.extension.all.novelcool

import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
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
import keiyoushi.utils.asJsoup
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import org.jsoup.nodes.Document
import java.io.IOException

@Source
abstract class NovelCool : KeiSource() {

    private val apiLang: String get() = if (lang == "pt-BR") "br" else lang

    // El sitio y el API publican HTTPS, pero Tachimanga permite HTTP
    // (NSAllowsArbitraryLoads). Si el origen deja de escuchar 443, el
    // catálogo sigue vivo por el puerto 80.
    private val siteUrl: String get() = baseUrl.replaceFirst("https://", "http://")

    override fun OkHttpClient.Builder.configureClient() = rateLimit(1)

    override suspend fun getPopularMangaList(page: Int): MangasPage = fetchBookList("/elite/hot/", page)

    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchBookList("/elite/latest/", page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = fetchBookList("/book/search/", page, query.trim())

    private suspend fun fetchBookList(path: String, page: Int, keyword: String? = null): MangasPage {
        val payload = BrowsePayload(
            appId = APP_ID,
            secret = APP_SECRET,
            lang = apiLang,
            lcType = "manga",
            page = page.toString(),
            pageSize = PAGE_SIZE.toString(),
            keyword = keyword?.takeUnless { it.isEmpty() },
        )

        val list = apiPost(path, payload.toJsonRequestBody()).parseAs<MangaListResponse>().list
        val entries = list.filterNot(MangaDto::isTextNovel).map { it.toSManga().withReachableCover() }
        return MangasPage(entries, hasNextPage = list.size == PAGE_SIZE)
    }

    // Manga details and the chapter list are separate API endpoints, so honor the
    // flags and fetch them concurrently when both are needed.
    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = coroutineScope {
        val bookId = manga.url.substringBefore('/')
        val infoAsync = async { if (fetchDetails) fetchBookInfo(bookId) else null }
        val chaptersAsync = async { if (fetchChapters) fetchChapterList(bookId) else chapters }

        val info = infoAsync.await()
        SMangaUpdate(
            manga = info?.toSManga()?.withReachableCover() ?: manga,
            // a text-first book is a novel mislabeled as manga; its image
            // chapters (if any) are stray extras, not a real chapter list
            chapters = if (info?.isTextNovel == true) emptyList() else chaptersAsync.await(),
        )
    }

    private suspend fun fetchBookInfo(bookId: String): BookInfoDto = apiPost(
        "/book/info/",
        BookPayload(APP_ID, APP_SECRET, apiLang, bookId).toJsonRequestBody(),
    ).parseAs<BookInfoResponse>().info

    private suspend fun fetchChapterList(bookId: String): List<SChapter> = apiPost(
        "/chapter/book_list/",
        BookPayload(APP_ID, APP_SECRET, apiLang, bookId).toJsonRequestBody(),
    ).parseAs<ChapterListResponse>().list
        .filter { it.isReadable }
        .map { it.toSChapter() }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val apiPages = runCatching {
            apiPost(
                "/chapter/info/",
                ChapterPayload(APP_ID, APP_SECRET, apiLang, chapter.url).toJsonRequestBody(),
                fallbackHttp = false,
            ).parseAs<ChapterInfoResponse>().info.toPageList()
        }.getOrNull()

        if (!apiPages.isNullOrEmpty() && apiPages.all { pageImageReachable(it.imageUrl) }) {
            return apiPages
        }

        return fetchPageListFromSite(chapter.url)
    }

    // SManga.url is "<book_id>/<visit_path>"; the site's manga pages require the real slug.
    override fun getMangaUrl(manga: SManga): String = "$siteUrl/novel/${manga.url.substringAfter('/')}.html"

    // Chapter reader pages resolve on the trailing numeric id; the slug segment can be anything.
    override fun getChapterUrl(chapter: SChapter): String = "$siteUrl/chapter/x/${chapter.url}/"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (!url.host.endsWith("novelcool.com")) return null
        val path = url.pathSegments
        val bookId = when {
            // /chapter/<slug>/<chapter_id>.html - the site also accepts a trailing slash form
            path.size == 3 && path[0] == "chapter" -> runCatching {
                chapterBookId(path[2].substringBeforeLast('.'))
            }.getOrNull()

            // /novel/<slug>.html - the book id only exists in the page markup
            path.size == 2 && path[0] == "novel" -> fetchBookId(url)

            else -> null
        } ?: return null

        val info = runCatching { fetchBookInfo(bookId) }.getOrNull()
        return info?.takeUnless { it.isTextNovel }?.toSManga()?.withReachableCover()
    }

    private suspend fun chapterBookId(chapterId: String): String? {
        val apiId = runCatching {
            apiPost(
                "/chapter/info/",
                ChapterPayload(APP_ID, APP_SECRET, apiLang, chapterId).toJsonRequestBody(),
                fallbackHttp = false,
            ).parseAs<ChapterInfoResponse>().info.bookId
        }.getOrNull()
        if (!apiId.isNullOrEmpty()) return apiId

        return siteDocument("$siteUrl/chapter/x/$chapterId/")
            .selectFirst("[book_id]")
            ?.attr("book_id")
            ?.takeUnless { it.isEmpty() }
    }

    private suspend fun fetchBookId(url: HttpUrl): String? = siteDocument(url.toString().replaceFirst("https://", "http://"))
        .selectFirst(".book-follow-trigger")
        ?.attr("book_id")
        ?.takeUnless { it.isEmpty() }

    private suspend fun fetchPageListFromSite(chapterId: String): List<Page> {
        val first = siteDocument("$siteUrl/chapter/x/$chapterId/")
        val pageUrl = Regex("""/${Regex.escape(chapterId)}-\d+\.html""")
        val pageUrls = first.select("select.sl-page option[value]")
            .map { it.attr("value").replaceFirst("https://", "http://") }
            .filter { pageUrl.containsMatchIn(it) }
            .distinct()

        if (pageUrls.isEmpty()) {
            val image = first.pageImageUrl()
                ?: throw IOException("NovelCool: el capítulo $chapterId no trajo imagen")
            return listOf(Page(0, imageUrl = image))
        }

        return pageUrls.mapIndexed { index, pageUrl ->
            val document = siteDocument(pageUrl)
            val image = document.pageImageUrl()
                ?: throw IOException("NovelCool: la página ${index + 1} del capítulo $chapterId no trajo imagen")
            Page(index, imageUrl = image)
        }
    }

    private suspend fun apiPost(path: String, body: RequestBody, fallbackHttp: Boolean = true) = try {
        client.post("$API_HTTPS$path", Fetch.XHR, body)
    } catch (error: IOException) {
        if (!fallbackHttp) throw error
        retryHttp { client.post("$API_HTTP$path", Fetch.XHR, body) }
    }

    private suspend fun siteDocument(url: String): Document = retryHttp {
        client.get(url, Fetch.DOCUMENT).asJsoup()
    }

    // El origen HTTP de NovelCool corta algunas peticiones; un reintento corto
    // evita que un timeout aislado tumbe el listado o la lectura.
    private suspend fun <T> retryHttp(block: suspend () -> T): T {
        var last: IOException? = null
        repeat(3) { attempt ->
            try {
                return block()
            } catch (error: IOException) {
                last = error
                if (attempt < 2) delay(1_000)
            }
        }
        throw last ?: IOException("NovelCool: falló la petición HTTP")
    }

    private fun SManga.withReachableCover() = apply {
        thumbnailUrl = reachableCover(thumbnailUrl)
    }

    // Las portadas siguen publicándose en img.novelcool.com, cuyo HTTPS ahora
    // rechaza conexiones. El mismo archivo responde por HTTP.
    private fun reachableCover(url: String?): String? = url?.replaceFirst(
        "https://img.novelcool.com",
        "http://img.novelcool.com",
    )

    private fun pageImageReachable(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return !url.startsWith("https://img.novelcool.com")
    }

    private fun Document.pageImageUrl(): String? = selectFirst("img.mangaread-manga-pic")
        ?.attr("abs:src")
        ?.takeUnless { it.isEmpty() }
        ?: selectFirst("img.mangaread-manga-pic")
            ?.attr("src")
            ?.takeUnless { it.isEmpty() }

    companion object {
        private const val API_HTTPS = "https://api.novelcool.com"
        private const val API_HTTP = "http://api.novelcool.com"
        private const val APP_ID = "202201290625004"
        private const val APP_SECRET = "c73a8590641781f203660afca1d37ada"
        private const val PAGE_SIZE = 20
    }
}
