package cl.smfi

import cl.smfi.entity.Role
import cl.smfi.security.Time
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AccountsRolesAuditTest {

    @Test
    fun `un fiscalizador no puede administrar cuentas`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        env.app.users.create("fiscal1", "Fiscal Uno", env.app.hasher.hash("ClaveFiscal2026"), Role.FISCALIZADOR, Time.format(env.now))

        val token = client.postJson("/api/v1/auth/login", loginBody("fiscal1", "ClaveFiscal2026")).jsonField("token")!!
        val response = client.postJson(
            "/api/v1/admin/users",
            """{"username":"otro","fullName":"Otro","password":"ClaveOtraCuenta2026","role":"FISCALIZADOR"}""",
            token,
        )
        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertTrue(response.bodyAsText().contains("FORBIDDEN_ROLE"))
    }

    @Test
    fun `el administrador crea cuentas y se validan duplicados, clave y rol`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

        val created = client.postJson(
            "/api/v1/admin/users",
            """{"username":"cert1","fullName":"Certificador Uno","password":"ClaveCertificador2026","role":"CERTIFICADOR"}""",
            token,
        )
        assertEquals(HttpStatusCode.Created, created.status)
        assertTrue(created.bodyAsText().contains("CERTIFICADOR"))

        val duplicated = client.postJson(
            "/api/v1/admin/users",
            """{"username":"cert1","fullName":"Duplicado","password":"ClaveDuplicada2026","role":"FISCALIZADOR"}""",
            token,
        )
        assertEquals(HttpStatusCode.Conflict, duplicated.status)
        assertTrue(duplicated.bodyAsText().contains("USERNAME_TAKEN"))

        val shortPassword = client.postJson(
            "/api/v1/admin/users",
            """{"username":"cert2","fullName":"Clave Corta","password":"corta","role":"FISCALIZADOR"}""",
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, shortPassword.status)

        val badRole = client.postJson(
            "/api/v1/admin/users",
            """{"username":"cert3","fullName":"Rol Malo","password":"ClaveCertificador2026","role":"SUPERVISOR"}""",
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, badRole.status)
        assertTrue(badRole.bodyAsText().contains("VALIDATION_ERROR"))
    }

    @Test
    fun `deshabilitar una cuenta revoca sus sesiones e impide el ingreso`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val adminToken = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

        val created = client.postJson(
            "/api/v1/admin/users",
            """{"username":"fiscal2","fullName":"Fiscal Dos","password":"ClaveFiscalDos2026","role":"FISCALIZADOR"}""",
            adminToken,
        )
        assertEquals(HttpStatusCode.Created, created.status)
        val userId = created.jsonField("id")!!
        val fiscalToken = client.postJson("/api/v1/auth/login", loginBody("fiscal2", "ClaveFiscalDos2026")).jsonField("token")!!
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $fiscalToken") }.status)

        val disabled = client.patch("/api/v1/admin/users/$userId/enabled") {
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"enabled":false}""")
        }
        assertEquals(HttpStatusCode.OK, disabled.status)

        val revoked = client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $fiscalToken") }
        assertEquals(HttpStatusCode.Unauthorized, revoked.status)

        val loginAgain = client.postJson("/api/v1/auth/login", loginBody("fiscal2", "ClaveFiscalDos2026"))
        assertEquals(HttpStatusCode.Forbidden, loginAgain.status)
        assertTrue(loginAgain.bodyAsText().contains("ACCOUNT_DISABLED"))
    }

    @Test
    fun `la auditoria queda encadenada y consultable por el usuario`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!
        client.postJson("/api/v1/auth/login", loginBody("admin", "clave-mala"))

        val trail = client.get("/api/v1/auth/audit?limit=50") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, trail.status)
        assertTrue(trail.bodyAsText().contains("LOGIN"))
        assertTrue(trail.bodyAsText().contains("LOGIN_FAILED"))
        assertTrue(env.app.audit.verifyChain(), "la cadena de auditoría debe verificar sin alteraciones")
        assertNotNull(env.app.audit.forUser("admin").first().hash)
    }
}
