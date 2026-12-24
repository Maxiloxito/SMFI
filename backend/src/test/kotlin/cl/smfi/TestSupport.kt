package cl.smfi

import cl.smfi.config.AppConfig
import cl.smfi.db.Database
import cl.smfi.entity.Role
import cl.smfi.entity.User
import cl.smfi.security.Time
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.time.Instant
import java.util.UUID

class TestEnvironment {
    var now: Instant = Instant.parse("2026-01-01T12:00:00Z")
        private set

    val config = AppConfig(
        port = 0,
        dbUrl = "jdbc:h2:mem:smfi_${UUID.randomUUID()};MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        dbUser = "sa",
        dbPassword = "",
        dbMigrationUser = "sa",
        dbMigrationPassword = "",
        dbMaxPoolSize = 2,
        sessionHours = 24,
        sessionExtendedDays = 7,
        maxFailedAttempts = 5,
        lockMinutes = 15,
        sernaPassReuseCooldownHours = 24,
    )

    val dataSource = Database.dataSource(config).also { Database.migrate(config) }
    val app = AppModule(config, dataSource) { now }

    val admin: User = app.users.create(
        "admin", "Administrador SMFI", app.hasher.hash(ADMIN_PASSWORD), Role.ADMINISTRADOR, Time.format(now),
    )

    fun advance(duration: Duration) {
        now = now.plus(duration)
    }

    companion object {
        const val ADMIN_PASSWORD = "ClaveAdminSegura2026"
    }
}

suspend fun HttpClient.postJson(path: String, body: String, token: String? = null): HttpResponse =
    post(path) {
        contentType(ContentType.Application.Json)
        if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
        setBody(body)
    }

suspend fun HttpClient.putJson(path: String, body: String, token: String? = null): HttpResponse =
    put(path) {
        contentType(ContentType.Application.Json)
        if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
        setBody(body)
    }

suspend fun HttpResponse.jsonField(name: String): String? =
    Json.parseToJsonElement(this.bodyAsText()).jsonObject.getString(name)

fun String.jsonField(name: String): String? =
    Json.parseToJsonElement(this).jsonObject.getString(name)

private fun JsonObject.getString(path: String): String? {
    var current: JsonElement = this
    for (part in path.split(".")) {
        current = current.jsonObject[part] ?: return null
    }
    return current.jsonPrimitive?.content
}

fun loginBody(username: String, password: String, rememberMe: Boolean = false, deviceId: String = "dev-1") =
    """{"username":"$username","password":"$password","rememberMe":$rememberMe,"deviceId":"$deviceId","appVersion":"2.0.0"}"""

fun sernaPassLoginBody(username: String, code: String, deviceId: String = "dev-1") =
    """{"username":"$username","code":"$code","rememberMe":false,"deviceId":"$deviceId","appVersion":"2.0.0"}"""

fun sernaPassBody(password: String, code: String, confirmation: String = code) =
    """{"password":"$password","code":"$code","confirmation":"$confirmation"}"""
