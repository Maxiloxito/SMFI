package cl.smfi.data.api

import cl.smfi.BuildConfig
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException

object ApiConfig {
    const val BASE_URL = BuildConfig.SMFI_API_URL
    const val APP_VERSION = "2.0.0"
}

@Serializable
data class UserDto(
    val id: Long = 0,
    val username: String = "",
    val fullName: String = "",
    val role: String = "FISCALIZADOR",
    val enabled: Boolean = true,
)

@Serializable
data class SessionDto(
    val token: String = "",
    val expiresAt: String = "",
    val absoluteExpiresAt: String = "",
    val rememberMe: Boolean = false,
    val user: UserDto = UserDto(),
    val citationArchiveKey: String? = null,
)

@Serializable
data class RenewDto(val expiresAt: String = "", val absoluteExpiresAt: String = "", val renewed: Boolean = false)

@Serializable
data class ErrorDto(val code: String = "ERROR", val message: String = "", val details: Map<String, String> = emptyMap())

@Serializable
private data class LoginBody(
    val username: String,
    val password: String,
    val rememberMe: Boolean,
    val deviceId: String,
    val appVersion: String,
)

@Serializable
private data class SernaPassLoginBody(
    val username: String,
    val code: String,
    val rememberMe: Boolean,
    val deviceId: String,
    val appVersion: String,
)

@Serializable
private data class SernaPassBody(val password: String, val code: String, val confirmation: String)

@Serializable
private data class SernaPassDisableBody(val password: String)

class ApiFailure(
    val code: String,
    override val message: String,
    val details: Map<String, String> = emptyMap(),
) : Exception(message) {
    val isConnectionProblem: Boolean get() = code == NO_CONNECTION
    val requiresFullLogin: Boolean
        get() = code == "UNAUTHENTICATED" || code == "SESSION_EXPIRED" || code == "SESSION_REVOKED" || code == "ACCOUNT_DISABLED"

    companion object {
        const val NO_CONNECTION = "NO_CONNECTION"
    }
}

class AuthApi(private val baseUrl: String = ApiConfig.BASE_URL) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) { json(json) }
        expectSuccess = false
    }

    suspend fun login(username: String, password: String, rememberMe: Boolean, deviceId: String): SessionDto = safe {
        client.post("$baseUrl/api/v1/auth/login") {
            jsonBody()
            setBody(LoginBody(username, password, rememberMe, deviceId, ApiConfig.APP_VERSION))
        }.decode()
    }

    suspend fun loginWithSernaPass(token: String, username: String, code: String, deviceId: String): SessionDto = safe {
        client.post("$baseUrl/api/v1/auth/serna-pass") {
            jsonBody()
            bearer(token)
            setBody(SernaPassLoginBody(username, code, false, deviceId, ApiConfig.APP_VERSION))
        }.decode()
    }

    suspend fun renew(token: String): RenewDto = safe {
        client.post("$baseUrl/api/v1/auth/renew") {
            jsonBody()
            bearer(token)
            setBody("{}")
        }.decode()
    }

    suspend fun logout(token: String): Unit = safe {
        client.post("$baseUrl/api/v1/auth/logout") {
            jsonBody()
            bearer(token)
            setBody("""{"reason":"LOGOUT"}""")
        }.ensureSuccess()
    }

    suspend fun me(token: String): UserDto = safe {
        client.get("$baseUrl/api/v1/auth/me") { bearer(token) }.decode()
    }

    suspend fun createSernaPass(token: String, password: String, code: String, confirmation: String): Unit = safe {
        client.post("$baseUrl/api/v1/security/serna-pass") {
            jsonBody()
            bearer(token)
            setBody(SernaPassBody(password, code, confirmation))
        }.ensureSuccess()
    }

    suspend fun changeSernaPass(token: String, password: String, code: String, confirmation: String): SessionDto = safe {
        client.put("$baseUrl/api/v1/security/serna-pass") {
            jsonBody()
            bearer(token)
            setBody(SernaPassBody(password, code, confirmation))
        }.decode()
    }

    suspend fun disableSernaPass(token: String, password: String): Unit = safe {
        client.delete("$baseUrl/api/v1/security/serna-pass") {
            jsonBody()
            bearer(token)
            setBody(SernaPassDisableBody(password))
        }.ensureSuccess()
    }

    private fun HttpRequestBuilder.jsonBody() {
        contentType(ContentType.Application.Json)
    }

    private fun HttpRequestBuilder.bearer(token: String) {
        header(HttpHeaders.Authorization, "Bearer $token")
    }

    private suspend inline fun <reified T> HttpResponse.decode(): T {
        ensureSuccess()
        return json.decodeFromString(bodyAsText())
    }

    private suspend fun HttpResponse.ensureSuccess() {
        if (status.isSuccess()) return
        val text = bodyAsText()
        val error = runCatching { json.decodeFromString<ErrorDto>(text) }.getOrNull()
        throw ApiFailure(
            code = error?.code ?: "HTTP_${status.value}",
            message = error?.message?.takeIf { it.isNotBlank() } ?: "El servicio respondió con un error (${status.value}).",
            details = error?.details ?: emptyMap(),
        )
    }

    private suspend fun <T> safe(block: suspend () -> T): T = try {
        block()
    } catch (failure: ApiFailure) {
        throw failure
    } catch (_: IOException) {
        throw ApiFailure(
            ApiFailure.NO_CONNECTION,
            "No fue posible contactar el servicio de identidad. Intente nuevamente",
        )
    } catch (error: Exception) {
        throw ApiFailure("NETWORK_ERROR", error.message ?: "Error de comunicación con el servicio.")
    }
}
