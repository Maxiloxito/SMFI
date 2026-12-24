package cl.smfi.routes

import cl.smfi.auth.AuthContext
import cl.smfi.auth.IssuedSession
import cl.smfi.entity.AuditEvent
import cl.smfi.entity.User
import cl.smfi.error.ApiException
import cl.smfi.error.ErrorCode
import cl.smfi.error.unauthorized
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.Serializable

@Serializable
data class LoginRequest(
    val username: String = "",
    val password: String = "",
    val rememberMe: Boolean = false,
    val deviceId: String = "",
    val appVersion: String = "",
)

@Serializable
data class SernaPassLoginRequest(
    val username: String = "",
    val code: String = "",
    val rememberMe: Boolean = false,
    val deviceId: String = "",
    val appVersion: String = "",
)

@Serializable
data class UserResponse(val id: Long, val username: String, val fullName: String, val role: String, val enabled: Boolean)

@Serializable
data class SessionResponse(
    val token: String,
    val expiresAt: String,
    val absoluteExpiresAt: String,
    val rememberMe: Boolean,
    val user: UserResponse,
    val citationArchiveKey: String? = null,
)

@Serializable
data class RenewResponse(val expiresAt: String, val absoluteExpiresAt: String, val renewed: Boolean)

@Serializable
data class SernaPassRequest(val password: String = "", val code: String = "", val confirmation: String = "")

@Serializable
data class SernaPassDisableRequest(val password: String = "")

@Serializable
data class PasswordChangeRequest(val currentPassword: String? = null, val newPassword: String = "")

@Serializable
data class CreateUserRequest(
    val username: String = "",
    val fullName: String = "",
    val password: String = "",
    val role: String = "",
)

@Serializable
data class SetEnabledRequest(val enabled: Boolean = true)

@Serializable
data class AuditEventResponse(
    val id: Long,
    val userId: String,
    val role: String,
    val action: String,
    val module: String,
    val objectRef: String?,
    val result: String,
    val origin: String,
    val deviceId: String,
    val appVersion: String,
    val timestamp: String,
)

@Serializable
data class ErrorResponse(val code: String, val message: String, val details: Map<String, String> = emptyMap())

@Serializable
data class OkResponse(val message: String)

fun User.toResponse(): UserResponse = UserResponse(id, username, fullName, role.name, enabled)

fun IssuedSession.toResponse(rememberMe: Boolean = session.rememberMe): SessionResponse =
    SessionResponse(token, session.expiresAt, session.absoluteExpiresAt, rememberMe, user.toResponse(), citationArchiveKey)

fun AuditEvent.toResponse(): AuditEventResponse =
    AuditEventResponse(id, userId, role, action, module, objectRef, result, origin, deviceId, appVersion, timestamp)

fun ApiException.toResponse(): ErrorResponse =
    ErrorResponse(code, message, details.mapValues { it.value?.toString() ?: "" })

suspend fun ApplicationCall.bearerToken(): String {
    val header = request.headers[HttpHeaders.Authorization] ?: throw unauthorized(ErrorCode.UNAUTHENTICATED, "Falta el token de sesión.")
    if (!header.startsWith("Bearer ", ignoreCase = true)) {
        throw unauthorized(ErrorCode.UNAUTHENTICATED, "El encabezado Authorization debe usar el esquema Bearer.")
    }
    val token = header.substring(7).trim()
    if (token.isEmpty()) throw unauthorized(ErrorCode.UNAUTHENTICATED, "Falta el token de sesión.")
    return token
}

suspend fun ApplicationCall.authContext(service: cl.smfi.auth.AuthService): AuthContext =
    service.authenticate(bearerToken())
