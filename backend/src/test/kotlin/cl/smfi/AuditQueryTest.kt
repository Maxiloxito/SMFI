package cl.smfi

import cl.smfi.entity.Role
import cl.smfi.security.Time
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AuditQueryTest {
    @Test
    fun `la consulta global exige el rol administrador y la personal sigue limitada al usuario`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        env.app.users.create(
            "fiscal", "Fiscal", env.app.hasher.hash("ClaveFiscalSegura"), Role.FISCALIZADOR, Time.format(env.now),
        )
        val token = client.postJson("/api/v1/auth/login", loginBody("fiscal", "ClaveFiscalSegura"))
            .jsonField("token")!!

        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/audit?action=LOGIN").status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/audit?action=LOGIN") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/audit/1") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/auth/audit") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }.status)
    }

    @Test
    fun `la consulta filtra pagina y audita el acceso al detalle sin romper la cadena`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD))
            .jsonField("token")!!
        val time = Time.format(env.now)
        repeat(101) {
            env.app.audit.append("fiscal", "FISCALIZADOR", "INSPECTION_CREATED", module = "INSPECCIONES",
                objectRef = "INS-123 / $it", timestamp = time)
        }
        env.app.audit.append("fiscal", "FISCALIZADOR", "INSPECTION_CREATED", module = "INSPECCIONES",
            objectRef = "INS-999", timestamp = time)
        val filter = "user=fiscal&action=INSPECTION_CREATED&module=INSPECCIONES&result=SUCCESS&objectRef=INS-123"

        val first = client.get("/api/v1/audit?$filter") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, first.status)
        val firstPage = Json.parseToJsonElement(first.bodyAsText()).jsonObject
        val firstRows = firstPage.getValue("items").jsonArray
        assertEquals(100, firstRows.size)
        assertEquals("101", firstPage.getValue("total").jsonPrimitive.content)
        assertEquals("INS-123 / 100", firstRows.first().jsonObject.getValue("objectRef").jsonPrimitive.content)
        val snapshot = firstPage.getValue("snapshot").jsonPrimitive.content
        val second = client.get("/api/v1/audit?$filter&page=2&snapshot=$snapshot") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, second.status)
        val row = Json.parseToJsonElement(second.bodyAsText()).jsonObject.getValue("items").jsonArray.single().jsonObject
        assertEquals("INS-123 / 0", row.getValue("objectRef").jsonPrimitive.content)
        val id = row.getValue("id").jsonPrimitive.content
        val detail = client.get("/api/v1/audit/$id") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, detail.status)
        assertEquals(id, detail.jsonField("id"))
        assertEquals(row.getValue("hash").jsonPrimitive.content, detail.jsonField("hash"))
        assertTrue(env.app.audit.forUser("admin").any { it.action == "AUDIT_EVENT_VIEWED" })
        assertTrue(env.app.audit.forUser("admin").any { it.action == "AUDIT_SEARCHED" })
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `la consulta valida filtros y límites antes de consultar`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD))
            .jsonField("token")!!
        for (path in listOf("/api/v1/audit", "/api/v1/audit?from=ayer", "/api/v1/audit?user=admin&page=0")) {
            assertEquals(HttpStatusCode.BadRequest, client.get(path) {
                header(HttpHeaders.Authorization, "Bearer $token")
            }.status)
        }
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/audit/9999") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }.status)
    }
}
