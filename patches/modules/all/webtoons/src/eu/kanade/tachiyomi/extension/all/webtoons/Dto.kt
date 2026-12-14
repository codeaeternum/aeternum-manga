package eu.kanade.tachiyomi.extension.all.webtoons

import keiyoushi.source.model.SChapter
import kotlinx.serialization.Serializable
import org.jsoup.parser.Parser
import java.text.DecimalFormat

typealias EpisodeListResponse = ResultDto<EpisodeList>

@Serializable
class ResultDto<T>(
    val result: T,
)

@Serializable
class EpisodeList(
    val episodeList: List<Episode>,
)

@Serializable
class Episode(
    val episodeTitle: String,
    private val viewerLink: String,
    private val exposureDateMillis: Long,
    private val thumbnail: String? = null,
    private val hasBgm: Boolean = false,
) {
    var chapterNumber = -1f
    var seasonNumber = 1

    fun toSChapter(): SChapter = SChapter.create().apply {
        url = viewerLink
        name = buildString {
            append(Parser.unescapeEntities(episodeTitle, false))
            append(" (ch. ", chapterNumberFormat.format(this@Episode.chapterNumber), ")")
            if (hasBgm) {
                append(" ♫")
            }
        }
        dateUpload = exposureDateMillis
        chapterNumber = this@Episode.chapterNumber
        thumbnail = this@Episode.thumbnail?.let { SChapter.Thumbnail("$THUMBNAIL_HOST$it?type=f160_151", 160.0 / 151) }
    }
}

// rounds the 0.01 offsets used for bonus episodes as well as trailing zeros
private val chapterNumberFormat = DecimalFormat("#.##")

@Serializable
class MotionToonResponse(
    private val assets: MotionToonAssets,
) {
    fun imageUrls(): List<String> = assets.images.entries
        .filter { it.key.contains("layer") }
        .map { it.value }
}

@Serializable
class MotionToonAssets(
    val images: Map<String, String>,
)

// Episode thumbnails as the site's own episode list loads them: 160x151, cropped to fill
private const val THUMBNAIL_HOST = "https://webtoon-phinf.pstatic.net"
