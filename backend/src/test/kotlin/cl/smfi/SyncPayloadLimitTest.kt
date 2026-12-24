package cl.smfi

import cl.smfi.catalog.SpeciesInput
import cl.smfi.entity.Role
import cl.smfi.error.ApiException
import cl.smfi.routes.InspectionRequest
import cl.smfi.routes.readBodyWithLimit
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import cl.smfi.sync.SyncAction
import cl.smfi.sync.SyncBatchRequest
import cl.smfi.sync.SyncBatchResponse
import cl.smfi.sync.SyncContract
import cl.smfi.sync.SyncOperation
import cl.smfi.sync.SyncStatus
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class SyncPayloadLimitTest {

    @Test
    fun `un lote que supera el tope responde 413 y no aplica ninguna operacion`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)
        val speciesId = species(env)

        val huge = validOperation(speciesId, payload = inspectionPayload(speciesId).padEnd(SyncContract.MAX_BATCH_BYTES + 1024, ' '))
        val response = send(env, fiscal, huge)
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("PAYLOAD_TOO_LARGE"), response.bodyAsText())
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM inspections"), "el lote rechazado no puede aplicar nada")
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM sync_applied_operations"))
    }

    @Test
    fun `un lote bajo el tope se procesa y la carga de mas de 64 KiB se rechaza por operacion`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)
        val speciesId = species(env)

        val valid = validOperation(speciesId, payload = inspectionPayload(speciesId))
        val oversized = valid.copy(
            operationId = UUID.randomUUID().toString(),
            documentId = UUID.randomUUID().toString(),
            payload = inspectionPayload(speciesId).padEnd(70000, ' '),
        )
        val response = send(env, fiscal, valid, oversized)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val results = Json.decodeFromString<SyncBatchResponse>(response.bodyAsText()).results
        assertEquals(listOf(SyncStatus.APPLIED, SyncStatus.REJECTED), results.map { it.status })
        assertEquals("SYNC_INVALID_PAYLOAD", results[1].code)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections"))
    }

    @Test
    fun `un cuerpo de fragmento que supera su tope responde 413`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)

        val body = """{"documentId":"${UUID.randomUUID()}","evidenceId":"${UUID.randomUUID()}",""" +
            """"chunkIndex":0,"totalChunks":1,"chunkSha256":"0","contentType":"image/jpeg","fileName":"f.jpg",""" +
            """"fileSha256":"0","contentBase64":"${"A".repeat(SyncContract.MAX_CHUNK_REQUEST_BYTES)}"}"""
        val response = client.postJson(SyncContract.EVIDENCE_CHUNK_PATH, body, fiscal)
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("PAYLOAD_TOO_LARGE"))
    }

    @Test
    fun `el lector de cuerpo corta al superar el tope`() = runBlocking {
        val accepted = readBodyWithLimit(ByteReadChannel("hola".toByteArray()), 10, "grande")
        assertEquals("hola", accepted.toString(Charsets.UTF_8))

        val error = try {
            readBodyWithLimit(ByteReadChannel(ByteArray(20)), 10, "grande")
            null
        } catch (failure: ApiException) {
            failure
        }
        assertNotNull(error, "un cuerpo mayor que el tope debe rechazarse")
        assertEquals(HttpStatusCode.PayloadTooLarge, error!!.status)
        assertEquals("PAYLOAD_TOO_LARGE", error.code)
    }


    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.fiscalToken(env: TestEnvironment): String {
        env.app.users.create("fiscal1", "Fiscal de prueba", env.app.hasher.hash(SECRET), Role.FISCALIZADOR, Time.format(env.now))
        return client.postJson("/api/v1/auth/login", loginBody("fiscal1", SECRET, deviceId = "dev-1")).jsonField("token")!!
    }

    private fun species(env: TestEnvironment): Long {
        val issued = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", rememberMe = false)
        val context = env.app.auth.authenticate(issued.token)
        return env.app.species.create(context, SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable")).species.id
    }

    private fun validOperation(speciesId: Long, payload: String): SyncOperation = SyncOperation(
        UUID.randomUUID().toString(), UUID.randomUUID().toString(), "INSPECCION", SyncAction.CREATE,
        "local-1", baseVersion = 0, payload = payload, checksum = Tokens.sha256(payload), createdAt = "2026-01-01T12:00:00.000Z",
    )

    private fun inspectionPayload(speciesId: Long): String = Json.encodeToString(
        InspectionRequest(
            comuna = "Iquique", rut = "12.345.678-5", lugar = "Chanavayita", placeType = "CALETA",
            adminMeasure = "VEDA", unit = "Embarcación de prueba", tool = "Inspección visual",
            eventDate = "2026-01-01", eventTime = "08:30", speciesIds = listOf(speciesId), inspectors = listOf("fiscal1"),
        ),
    )

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.send(env: TestEnvironment, token: String, vararg operations: SyncOperation) =
        client.postJson(SyncContract.SYNC_PATH, Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", operations.toList())), token)

    private fun count(env: TestEnvironment, sql: String): Long =
        env.dataSource.connection.use { connection ->
            connection.createStatement().executeQuery(sql).use { rows -> check(rows.next()); rows.getLong(1) }
        }

    private companion object {
        const val SECRET = "PruebaFiscal2026"
    }
}
