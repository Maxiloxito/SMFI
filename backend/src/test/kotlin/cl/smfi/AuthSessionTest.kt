package cl.smfi

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

class AuthSessionTest {

    @Test
    fun `login valido crea sesion y registra auditoria`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }

        val response = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD))
        assertEquals(HttpStatusCode.OK, response.status)
        val token = response.jsonField("token")
        assertNotNull(token)
        assertNotNull(response.jsonField("expiresAt"))
        assertNotNull(response.jsonField("absoluteExpiresAt"))

        val me = client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, me.status)
        assertTrue(me.bodyAsText().contains("\"role\":\"ADMINISTRADOR\""))

        assertTrue(env.app.audit.verifyChain(), "la cadena de auditoría debe quedar íntegra")
        assertEquals("LOGIN", env.app.audit.forUser("admin").first().action)
    }

    @Test
    fun `cinco intentos fallidos bloquean la cuenta quince minutos`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }

        repeat(5) {
            val failed = client.postJson("/api/v1/auth/login", loginBody("admin", "clave-incorrecta"))
            assertEquals(HttpStatusCode.Unauthorized, failed.status)
            assertTrue(failed.bodyAsText().contains("INVALID_CREDENTIALS"))
        }

        val locked = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD))
        assertEquals(HttpStatusCode.Locked, locked.status)
        assertTrue(locked.bodyAsText().contains("ACCOUNT_LOCKED"))
        assertTrue(locked.bodyAsText().contains("minutesRemaining"))

        env.advance(Duration.ofMinutes(16))
        val recovered = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD))
        assertEquals(HttpStatusCode.OK, recovered.status)
        assertEquals(0, env.app.users.findByUsername("admin")!!.failedAttempts)
    }

    @Test
    fun `la sesion expira a las 24 horas`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }

        val token = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!
        env.advance(Duration.ofHours(25))

        val expired = client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.Unauthorized, expired.status)
        assertTrue(expired.bodyAsText().contains("SESSION_EXPIRED"))
    }

    @Test
    fun `la sesion extendida se renueva una vez al dia y no supera siete dias`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }

        val login = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD, rememberMe = true))
        val token = login.jsonField("token")!!
        val absolute = login.jsonField("absoluteExpiresAt")

        env.advance(Duration.ofDays(2))
        val first = client.postJson("/api/v1/auth/renew", "{}", token)
        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals("true", first.jsonField("renewed"))
        assertEquals(absolute, first.jsonField("expiresAt"))

        val second = client.postJson("/api/v1/auth/renew", "{}", token)
        assertEquals("false", second.jsonField("renewed"))

        env.advance(Duration.ofDays(6))
        val expired = client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.Unauthorized, expired.status)
    }

    @Test
    fun `logout revoca la sesion en el servidor`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }

        val token = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!
        val logout = client.postJson("/api/v1/auth/logout", """{"reason":"LOGOUT"}""", token)
        assertEquals(HttpStatusCode.OK, logout.status)

        val after = client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.Unauthorized, after.status)
        assertTrue(after.bodyAsText().contains("SESSION_REVOKED"))
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `sin token la api responde no autenticado`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }

        val response = client.get("/api/v1/auth/me")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertTrue(response.bodyAsText().contains("UNAUTHENTICATED"))
    }
}
