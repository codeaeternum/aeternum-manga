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

    fun toSChapter(): SChapter = SChapter(
        url = viewerLink,
        name = "${Parser.unescapeEntities(episodeTitle, false)} (ch. ${chapterNumberFormat.format(chapterNumber)})",
    ).apply {
        dateUpload = exposureDateMillis
        chapterNumber = this@Episode.chapterNumber
        thumbnail = this@Episode.thumbnail?.let { SChapter.Thumbnail("$THUMBNAIL_HOST$it?type=f160_151", 160.0 / 151) }
        hasMusic = hasBgm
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

// An entry of the viewer page's window.__audioProperties__.episodeBgmList: a track and the images it starts and stops on
@Serializable
class EpisodeBgm(
    val audioId: String,
    val playImageUrl: String,
    val stopImageUrl: String,
)

@Serializable
class AudioToken(
    val playToken: String,
)

// playToken, base64-decoded
@Serializable
class PlayToken(
    val audioInfo: AudioInfo,
)

@Serializable
class AudioInfo(
    val url: String,
    val expireTime: Long,
)

// Episode thumbnails as the site's own episode list loads them: 160x151, cropped to fill
private const val THUMBNAIL_HOST = "https://webtoon-phinf.pstatic.net"
