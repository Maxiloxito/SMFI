package cl.smfi

import cl.smfi.entity.Role
import cl.smfi.catalog.SpeciesInput
import cl.smfi.repository.update
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import cl.smfi.sync.SyncAction
import cl.smfi.sync.SyncBatchRequest
import cl.smfi.sync.SyncBatchResponse
import cl.smfi.sync.SyncOperation
import cl.smfi.sync.SyncStatus
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

class CaptureWorkflowTest {
    @Test
    fun `captura conserva recibo y el historial exige una embarcacion conocida`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val password = "ClavePrueba2026"
        val hash = env.app.hasher.hash(password)
        val time = Time.format(env.now)
        env.app.users.create("capturador", "Capturador", hash, Role.FISCALIZADOR, time)
        env.app.users.create("certifica", "Certificadora", hash, Role.CERTIFICADOR, time)
        val owner = client.postJson("/api/v1/auth/login", loginBody("capturador", password)).jsonField("token")!!
        val certifier = client.postJson("/api/v1/auth/login", loginBody("certifica", password)).jsonField("token")!!
        val id = UUID.randomUUID().toString()
        val body = """{"vesselName":"Bote de prueba","registrationNumber":"AA101","landingPlace":"Caleta Cavancha","eventDate":"2026-01-01","eventTime":"10:00","speciesName":"Especie local","quantity":12,"weightKg":25.5}"""
        val create = SyncOperation(UUID.randomUUID().toString(), id, "CAPTURA", SyncAction.CREATE, id, 0, body, Tokens.sha256(body), time)
        suspend fun send(token: String, op: SyncOperation) =
            Json.decodeFromString<SyncBatchResponse>(client.postJson("/api/v1/sync/batch",
                Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", listOf(op))), token).bodyAsText()).results.single()
        assertEquals(HttpStatusCode.Forbidden, client.postJson("/api/v1/sync/batch",
            Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", listOf(create))), certifier).status)
        val first = send(owner, create)
        assertEquals(SyncStatus.APPLIED, first.status)
        assertEquals(first.copy(status = SyncStatus.ALREADY_APPLIED), send(owner, create))
        val closed = create.copy(operationId = UUID.randomUUID().toString(), action = SyncAction.CLOSE, baseVersion = first.serverVersion)
        assertEquals(SyncStatus.APPLIED, send(owner, closed).status)
        val capture = client.get("/api/v1/captures/$id") { bearerAuth(owner) }
        assertEquals("true", capture.jsonField("payload.reviewPending"))
        val history = client.get("/api/v1/captures/history?vessel=AA101") { bearerAuth(certifier) }
        assertEquals(HttpStatusCode.OK, history.status)
        assertEquals("0", history.jsonField("total"))
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/captures/history?vessel=noexiste") { bearerAuth(certifier) }.status)
    }

    @Test
    fun `cuota exige observacion e historial vincula la inspeccion sin duplicarla`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val password = "ClavePrueba2026"
        val hash = env.app.hasher.hash(password)
        val timestamp = Time.format(env.now)
        env.app.users.create("capturador", "Capturador", hash, Role.FISCALIZADOR, timestamp)
        env.app.users.create("certifica", "Certificadora", hash, Role.CERTIFICADOR, timestamp)
        val fiscal = client.postJson("/api/v1/auth/login", loginBody("capturador", password)).jsonField("token")!!
        val certifier = client.postJson("/api/v1/auth/login", loginBody("certifica", password)).jsonField("token")!!
        val admin = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!
        val species = env.app.species.create(env.app.auth.authenticate(admin), SpeciesInput("Merluza", "Merluccius gayi", "Vulnerable")).species.id
        val inspection = client.postJson("/api/v1/inspections",
            """{"comuna":"Iquique","rut":"12345678-5","lugar":"Chanavayita","placeType":"CALETA","adminMeasure":"AOL","unit":"Nave de prueba","tool":"Control","eventDate":"2026-01-01","eventTime":"08:00","speciesIds":[$species],"inspectors":["capturador"]}""",
            fiscal)
        assertEquals(HttpStatusCode.Created, inspection.status)
        val source = checkNotNull(inspection.jsonField("documentId"))
        env.dataSource.update("INSERT INTO capture_quotas (species_id, starts_on, ends_on, limit_kg) VALUES (?,?,?,?)",
            listOf(species, "2026-01-01", "2026-12-31", 20))
        val id = UUID.randomUUID().toString()
        val form = """{"vesselName":"Nave de prueba","registrationNumber":"AA101","landingPlace":"Chanavayita","eventDate":"2026-01-01","eventTime":"10:00","speciesId":$species,"quantity":12,"weightKg":25.5,"sourceDocumentId":"$source","sourceType":"INSPECCION"}"""
        suspend fun send(action: SyncAction, base: Int, payload: String) = Json.decodeFromString<SyncBatchResponse>(client.postJson(
            "/api/v1/sync/batch", Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", listOf(SyncOperation(
                UUID.randomUUID().toString(), id, "CAPTURA", action, id, base, payload, Tokens.sha256(payload), timestamp)))), fiscal
        ).bodyAsText()).results.single()
        assertEquals(SyncStatus.REJECTED, send(SyncAction.CREATE, 0, form).status)
        val noted = form.dropLast(1) + ""","observations":"Excedente registrado en terreno"}"""
        val draft = send(SyncAction.CREATE, 0, noted)
        assertEquals(SyncStatus.APPLIED, draft.status, draft.message)
        val closed = send(SyncAction.CLOSE, checkNotNull(draft.serverVersion), noted)
        assertEquals(SyncStatus.APPLIED, closed.status, closed.message)
        val history = client.get("/api/v1/captures/history?vessel=AA101&species=Merluccius") { bearerAuth(certifier) }
        val page = Json { ignoreUnknownKeys = true }.decodeFromString<cl.smfi.capture.CaptureHistoryPage>(history.bodyAsText())
        assertEquals(source, page.items.single().documentId)
        assertEquals(25.5, page.totals.single().weightKg)
        assertEquals(20.0, page.items.single().quotas.single().limitKg)
        assertEquals(source, client.get("/api/v1/captures/source/INSPECCION/$source") { bearerAuth(certifier) }.jsonField("documentId"))
        assertEquals(true, env.app.audit.verifyChain())
    }
}
