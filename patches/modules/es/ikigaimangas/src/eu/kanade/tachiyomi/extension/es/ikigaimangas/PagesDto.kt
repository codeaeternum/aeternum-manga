package eu.kanade.tachiyomi.extension.es.ikigaimangas

import kotlinx.serialization.Serializable

@Serializable
class PagesDto(
    private val pages: List<String>? = null,
) {
    fun pageUrls(): List<String>? = pages
}
