package cl.smfi

import cl.smfi.entity.Role
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import cl.smfi.sync.SyncAction
import cl.smfi.sync.SyncBatchRequest
import cl.smfi.sync.SyncOperation
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class CatalogMutationTest {
    @Test
    fun `alta offline conserva recibo y rechaza reutilizar identificador con otra carga`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = token("admin", TestEnvironment.ADMIN_PASSWORD)
        val operationId = UUID.randomUUID().toString()
        val payload = """{"commonName":"Anchoveta","scientificName":"Engraulis ringens","conservationCategory":"Vulnerable"}"""
        val request = mutation("ESPECIES", "CREATE", payload, operationId = operationId)
        val first = client.postJson(PATH, request, admin)
        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals("false", first.jsonField("replay"))
        val repeated = client.postJson(PATH, request, admin)
        assertEquals(HttpStatusCode.OK, repeated.status)
        assertEquals("true", repeated.jsonField("replay"))
        assertEquals(first.jsonField("entityId"), repeated.jsonField("entityId"))
        assertEquals(first.jsonField("catalogVersion"), repeated.jsonField("catalogVersion"))
        val changed = mutation("ESPECIES", "CREATE", payload.replace("Anchoveta", "Otra"), operationId = operationId)
        val reused = client.postJson(PATH, changed, admin)
        assertEquals(HttpStatusCode.Conflict, reused.status)
        assertEquals("IDEMPOTENCY_KEY_REUSED", reused.jsonField("code"))
        assertEquals(HttpStatusCode.BadRequest, client.postJson(PATH,
            mutation("ESPECIES", "CREATE", payload, operationId = operationId, deviceId = "otro-dispositivo"), admin).status)
        assertEquals(1, env.app.audit.forUser("admin").count { it.action == "SPECIES_CREATED" })
        val fiscal = env.app.users.create("fiscal", "Fiscal", env.app.hasher.hash("ClavePrueba2026"), Role.FISCALIZADOR, Time.format(env.now))
        assertEquals(HttpStatusCode.Forbidden, client.postJson(PATH, request, token(fiscal.username, "ClavePrueba2026")).status)
    }

    @Test
    fun `programacion responde su version y archivo obsoleto queda bloqueado`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = token("admin", TestEnvironment.ADMIN_PASSWORD)
        val species = client.postJson("/api/v1/species",
            """{"commonName":"Anchoveta","scientificName":"Engraulis ringens","conservationCategory":"Vulnerable"}""", admin)
        val speciesId = species.jsonField("id")!!.toLong()
        val create = mutation("VEDAS", "CREATE", ban(speciesId, "2025-12-01"))
        val first = client.postJson(PATH, create, admin)
        assertEquals(HttpStatusCode.OK, first.status)
        val id = first.jsonField("entityId")!!.toLong()
        val edit = mutation("VEDAS", "UPDATE", ban(speciesId, "2026-02-01"), id, 1)
        val updated = client.postJson(PATH, edit, admin)
        assertEquals(HttpStatusCode.OK, updated.status)
        assertEquals("2", updated.jsonField("version"))
        val archive = mutation("VEDAS", "ARCHIVE", """{"reason":"Cierre","confirm":true}""", id, 1)
        val blocked = client.postJson(PATH, archive, admin)
        assertEquals(HttpStatusCode.Conflict, blocked.status)
        assertEquals("STALE_VERSION", blocked.jsonField("code"))
        val repeated = client.postJson(PATH, edit, admin)
        assertEquals(updated.jsonField("catalogVersion"), repeated.jsonField("catalogVersion"))
        assertEquals("true", repeated.jsonField("replay"))
        val accepted = client.postJson(PATH,
            mutation("VEDAS", "ARCHIVE", """{"reason":"Cierre","confirm":true}""", id, 2), admin)
        assertEquals(HttpStatusCode.OK, accepted.status)
        assertEquals("3", accepted.jsonField("version"))
    }

    @Test
    fun `archivo detecta inspeccion y desembarque en borrador`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = token("admin", TestEnvironment.ADMIN_PASSWORD)
        env.app.users.create("fiscal", "Fiscal", env.app.hasher.hash("ClavePrueba2026"), Role.FISCALIZADOR, Time.format(env.now))
        val fiscal = token("fiscal", "ClavePrueba2026")
        val species = client.postJson("/api/v1/species",
            """{"commonName":"Anchoveta","scientificName":"Engraulis ringens","conservationCategory":"Vulnerable"}""", admin)
        val speciesId = species.jsonField("id")!!.toLong()
        val inspection = client.postJson("/api/v1/inspections", """
            {"comuna":"Iquique","rut":"12.345.678-5","lugar":"Chanavayita","placeType":"CALETA","cr":true,"pr":false,
            "adminMeasure":"VEDA","unit":"Embarcación Don Pedro","tool":"Inspección visual","eventDate":"2026-01-01",
            "eventTime":"08:30","speciesIds":[$speciesId],"inspectors":["fiscal"]}
        """.trimIndent(), fiscal)
        assertEquals(HttpStatusCode.Created, inspection.status)
        val landing = """
            {"vesselType":"ARTESANAL","eventDate":"2026-01-01","entryTime":"09:00","exitTime":"11:00","vesselName":"Nave",
            "representativeName":"Armador","landingPlace":"Caleta","operationType":"NORMAL","unloadingStartDate":"2026-01-01",
            "unloadingStartTime":"09:10","unloadingEndDate":"2026-01-01","unloadingEndTime":"10:30","curNumber":"CUR-23",
            "plant":"Planta","totalUnloaded":2,"summary":[{"speciesId":$speciesId,"samples":1,"boxes":2,"average":1,"subtotal":2,"factor":1}]}
        """.trimIndent()
        val id = UUID.randomUUID().toString()
        val op = SyncOperation(UUID.randomUUID().toString(), id, "CONTROL_DESEMBARQUE", SyncAction.CREATE, id,
            0, landing, Tokens.sha256(landing), "2026-01-01T12:00:00Z")
        val applied = client.postJson("/api/v1/sync/batch",
            Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", listOf(op))), fiscal)
        assertEquals(HttpStatusCode.OK, applied.status)
        val archived = client.postJson(PATH,
            mutation("ESPECIES", "ARCHIVE", """{"reason":"Depuración","confirm":true}""", speciesId, 1), admin)
        assertEquals(HttpStatusCode.Conflict, archived.status)
        assertEquals("ARCHIVE_BLOCKED", archived.jsonField("code"))
        val references = archived.jsonField("details.dependencies").orEmpty()
        assertTrue("inspección INS-" in references)
        assertTrue("desembarque CDE-" in references)
    }

    private suspend fun ApplicationTestBuilder.token(user: String, password: String): String =
        client.postJson("/api/v1/auth/login", loginBody(user, password)).jsonField("token")!!

    private fun ban(species: Long, from: String) =
        """{"speciesId":$species,"startsAt":"$from","endsAt":"2026-04-01","areaCodes":["CL-TA"],"confirm":true}"""

    private fun mutation(
        entityType: String, action: String, payload: String, entityId: Long? = null, baseVersion: Int? = null,
        operationId: String = UUID.randomUUID().toString(), deviceId: String = "dev-1",
    ): String = buildJsonObject {
        put("operationId", operationId)
        put("deviceId", deviceId)
        put("entityType", entityType)
        put("action", action)
        entityId?.let { put("entityId", it) }
        baseVersion?.let { put("baseVersion", it) }
        put("payload", payload)
        put("checksum", Tokens.sha256(payload))
    }.toString()

    private companion object {
        const val PATH = "/api/v1/catalogs/mutations"
    }
}
