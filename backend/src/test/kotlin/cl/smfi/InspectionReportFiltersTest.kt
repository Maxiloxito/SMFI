package cl.smfi

import cl.smfi.entity.Role
import cl.smfi.security.Time
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InspectionReportFiltersTest {
    @Test
    fun `los filtros muestran solo fiscalizadores vigentes y excluyen al certificador`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val password = "ClavePrueba2026"
        val hash = env.app.hasher.hash(password)
        val time = Time.format(env.now)
        env.app.users.create("ana", "Ana", hash, Role.FISCALIZADOR, time)
        val inactive = env.app.users.create("ben", "Ben", hash, Role.FISCALIZADOR, time)
        env.app.users.setEnabled(inactive.id, false, time)
        env.app.users.create("catalina", "Catalina", hash, Role.CERTIFICADOR, time)
        val inspector = client.postJson("/api/v1/auth/login", loginBody("ana", password)).jsonField("token")!!
        val certifier = client.postJson("/api/v1/auth/login", loginBody("catalina", password)).jsonField("token")!!
        val path = "/api/v1/inspections/report-filters"
        assertEquals(HttpStatusCode.Forbidden, client.get(path) { bearerAuth(certifier) }.status)
        val response = client.get(path) { bearerAuth(inspector) }
        assertEquals(HttpStatusCode.OK, response.status)
        val fields = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        val usernames = fields.getValue("inspectors").jsonArray.map { it.jsonObject.getValue("username").jsonPrimitive.content }
        assertEquals(listOf("ana"), usernames)
        assertTrue(fields.getValue("places").jsonArray.isNotEmpty())

        val admin = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!
        val records = "/api/v1/inspections/report-records"
        val period = "from=2026-10-01&to=2026-10-31"
        assertEquals(HttpStatusCode.Forbidden, client.get("$records?kind=SPECIES&$period") { bearerAuth(inspector) }.status)
        assertEquals(HttpStatusCode.OK, client.get("$records?kind=INSPECTORS&$period") { bearerAuth(inspector) }.status)
        assertEquals(HttpStatusCode.OK, client.get("$records?kind=SPECIES&$period") { bearerAuth(admin) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("$records?kind=SPECIES&from=2026-11-01&to=2026-10-31") { bearerAuth(admin) }.status)
    }
}
