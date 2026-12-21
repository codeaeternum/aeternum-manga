package eu.kanade.tachiyomi.extension.es.rncalation

import kotlinx.serialization.Serializable

@Serializable
class CutyStartRequest(
    private val chapterId: Int,
)

@Serializable
class CutyStartResponse(
    val hash: String?,
)

@Serializable
class LoginRequest(
    private val login: String,
    private val password: String,
    private val redirect: String = "/",
)

@Serializable
class LoginResponse(
    val ok: Boolean = false,
    val error: String?,
    val code: String?,
)

@Serializable
class StoredSession(
    val autoUser: String = "",
    val autoCookie: String = "",
    val manualSource: String = "",
    val manualCookie: String = "",
)
