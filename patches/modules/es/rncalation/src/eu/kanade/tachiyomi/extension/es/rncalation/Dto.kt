package eu.kanade.tachiyomi.extension.es.rncalation

import kotlinx.serialization.Serializable

@Serializable
class CutyStartRequest(
    private val chapterId: Int,
)

@Serializable
class CutyStartResponse(
    val hash: String? = null,
)
