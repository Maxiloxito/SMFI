package cl.smfi

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

class SernaPassTest {

    private suspend fun HttpClient.loginAdmin(): String =
        postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

    @Test
    fun `rechaza codigos debiles, desalineados y acepta uno valido`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = client.loginAdmin()

        val sequential = client.postJson("/api/v1/security/serna-pass", sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "12345"), token)
        assertEquals(HttpStatusCode.BadRequest, sequential.status)
        assertTrue(sequential.bodyAsText().contains("SERNA_PASS_WEAK"))

        val repeated = client.postJson("/api/v1/security/serna-pass", sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "11111"), token)
        assertEquals(HttpStatusCode.BadRequest, repeated.status)

        val mismatch = client.postJson("/api/v1/security/serna-pass", sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "48291", "48292"), token)
        assertEquals(HttpStatusCode.BadRequest, mismatch.status)
        assertTrue(mismatch.bodyAsText().contains("SERNA_PASS_MISMATCH"))

        val weakPassword = client.postJson("/api/v1/security/serna-pass", sernaPassBody("otra-clave", "48291"), token)
        assertEquals(HttpStatusCode.Unauthorized, weakPassword.status)
        assertTrue(weakPassword.bodyAsText().contains("REAUTH_FAILED"))

        val created = client.postJson("/api/v1/security/serna-pass", sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "48291"), token)
        assertEquals(HttpStatusCode.Created, created.status)
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `serna pass solo desbloquea una sesion vigente de la misma cuenta y dispositivo`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val login = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD, rememberMe = true))
        val token = login.jsonField("token")!!
        client.postJson("/api/v1/security/serna-pass", sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "48291"), token)

        val pass = sernaPassLoginBody("admin", "48291")
        assertEquals(HttpStatusCode.Unauthorized, client.postJson("/api/v1/auth/serna-pass", pass).status)
        val otherDevice = sernaPassLoginBody("admin", "48291", deviceId = "dev-2")
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/api/v1/auth/serna-pass", otherDevice, token).status)
        val otherAccount = sernaPassLoginBody("fiscal", "48291")
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/api/v1/auth/serna-pass", otherAccount, token).status)

        env.advance(Duration.ofMinutes(1))
        val ok = client.postJson("/api/v1/auth/serna-pass", pass, token)
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals(token, ok.jsonField("token"))
        assertEquals(login.jsonField("absoluteExpiresAt"), ok.jsonField("absoluteExpiresAt"))
        assertEquals("true", ok.jsonField("rememberMe"))
    }

    @Test
    fun `serna pass bloquea tras cinco intentos de desbloqueo`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = client.loginAdmin()
        client.postJson("/api/v1/security/serna-pass", sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "48291"), token)

        repeat(5) {
            val failed = client.postJson("/api/v1/auth/serna-pass", sernaPassLoginBody("admin", "00000"), token)
            assertEquals(HttpStatusCode.Unauthorized, failed.status)
        }
        val locked = client.postJson("/api/v1/auth/serna-pass", sernaPassLoginBody("admin", "48291"), token)
        assertEquals(HttpStatusCode.Locked, locked.status)
        assertTrue(locked.bodyAsText().contains("SERNA_PASS_LOCKED"))

        env.advance(Duration.ofMinutes(16))
        val recovered = client.postJson("/api/v1/auth/serna-pass", sernaPassLoginBody("admin", "48291"), token)
        assertEquals(HttpStatusCode.OK, recovered.status)
    }

    @Test
    fun `deshabilitar bloquea el uso y el reuso del mismo codigo por 24 horas`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = client.loginAdmin()
        client.postJson("/api/v1/security/serna-pass", sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "73915"), token)

        val disabled = client.delete("/api/v1/security/serna-pass") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"password":"${TestEnvironment.ADMIN_PASSWORD}"}""")
        }
        assertEquals(HttpStatusCode.OK, disabled.status)

        val blockedLogin = client.postJson("/api/v1/auth/serna-pass", sernaPassLoginBody("admin", "73915"), token)
        assertEquals(HttpStatusCode.Forbidden, blockedLogin.status)
        assertTrue(blockedLogin.bodyAsText().contains("SERNA_PASS_DISABLED"))

        val reuse = client.postJson("/api/v1/security/serna-pass", sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "73915"), token)
        assertEquals(HttpStatusCode.Conflict, reuse.status)
        assertTrue(reuse.bodyAsText().contains("SERNA_PASS_REUSE_BLOCKED"))

        val reactivated = client.postJson("/api/v1/security/serna-pass", sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "62840"), token)
        assertEquals(HttpStatusCode.Created, reactivated.status)
        val loginWithNew = client.postJson("/api/v1/auth/serna-pass", sernaPassLoginBody("admin", "62840"), token)
        assertEquals(HttpStatusCode.OK, loginWithNew.status)
    }

    @Test
    fun `actualizar el codigo rota la sesion activa`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = client.loginAdmin()
        client.postJson("/api/v1/security/serna-pass", sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "73915"), token)

        val updated = client.put("/api/v1/security/serna-pass") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "82647"))
        }
        assertEquals(HttpStatusCode.OK, updated.status)
        val rotated = updated.jsonField("token")
        assertNotNull(rotated)
        assertNotEquals(token, rotated)

        val withOldToken = client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.Unauthorized, withOldToken.status)
        val withNewToken = client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $rotated") }
        assertEquals(HttpStatusCode.OK, withNewToken.status)

        val sameCode = client.put("/api/v1/security/serna-pass") {
            header(HttpHeaders.Authorization, "Bearer $rotated")
            contentType(ContentType.Application.Json)
            setBody(sernaPassBody(TestEnvironment.ADMIN_PASSWORD, "82647"))
        }
        assertEquals(HttpStatusCode.Conflict, sameCode.status)
        assertTrue(sameCode.bodyAsText().contains("SERNA_PASS_REUSE"))
    }
}
