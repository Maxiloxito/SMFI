package cl.smfi

import cl.smfi.catalog.SpeciesInput
import cl.smfi.entity.Role
import cl.smfi.routes.InspectionRequest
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class SyncBatchTest {
    @Test
    fun `reintenta el alta de un borrador sin duplicarlo y responde en orden`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val secret = "PruebaFiscal2026"
        env.app.users.create("fiscal1", "Fiscal de prueba", env.app.hasher.hash(secret), Role.FISCALIZADOR, Time.format(env.now))
        val fiscal = env.app.auth.login("fiscal1", secret, "dev-1", "2.0.0", false)
        val admin = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", false)
        val species = env.app.species.create(
            env.app.auth.authenticate(admin.token), SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable"),
        ).species
        val payload = Json.encodeToString(InspectionRequest(
            comuna = "Iquique", rut = "12.345.678-5", lugar = "Chanavayita", placeType = "CALETA",
            adminMeasure = "VEDA", unit = "Embarcación de prueba", tool = "Inspección visual",
            eventDate = "2026-01-01", eventTime = "08:30", speciesIds = listOf(species.id), inspectors = listOf("fiscal1"),
        ))
        val operation = SyncOperation(
            UUID.randomUUID().toString(), UUID.randomUUID().toString(), "INSPECCION", SyncAction.CREATE,
            "local-1", payload = payload, checksum = Tokens.sha256(payload), createdAt = Time.format(env.now),
        )
        val invalid = operation.copy(operationId = UUID.randomUUID().toString(), checksum = "invalid")

        suspend fun send(vararg operations: SyncOperation, device: String = "dev-1") = client.postJson(
            SyncContract.SYNC_PATH, Json.encodeToString(SyncBatchRequest(device, "2.0.0", operations.toList())), fiscal.token,
        )

        val response = send(invalid, operation, operation)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val results = Json.decodeFromString<SyncBatchResponse>(response.bodyAsText()).results
        assertEquals(listOf(invalid.operationId, operation.operationId, operation.operationId), results.map { it.operationId })
        assertEquals(listOf(SyncStatus.REJECTED, SyncStatus.APPLIED, SyncStatus.ALREADY_APPLIED), results.map { it.status })
        assertEquals(listOf(null, 1, 1), results.map { it.serverVersion })

        val mismatched = payload.replace("Embarcación de prueba", "Otra embarcación")
        val changed = send(operation.copy(payload = mismatched, checksum = Tokens.sha256(mismatched)))
        assertEquals(SyncStatus.REJECTED, Json.decodeFromString<SyncBatchResponse>(changed.bodyAsText()).results.single().status)
        assertEquals(HttpStatusCode.Forbidden, send(operation, device = "dev-2").status)
        val concurrent = operation.copy(operationId = UUID.randomUUID().toString(), documentId = UUID.randomUUID().toString())
        val concurrentResponses = coroutineScope { List(2) { async { send(concurrent) } }.awaitAll() }
        val concurrentStatuses = concurrentResponses.map {
            assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText())
            Json.decodeFromString<SyncBatchResponse>(it.bodyAsText()).results.single().status
        }
        assertEquals(setOf(SyncStatus.APPLIED, SyncStatus.ALREADY_APPLIED), concurrentStatuses.toSet())
    }

    @Test
    fun `fallo en lote - rollback y 500`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val secret = "PruebaFiscal2026"
        env.app.users.create("fiscal1", "Fiscal de prueba", env.app.hasher.hash(secret), Role.FISCALIZADOR, Time.format(env.now))
        val fiscal = env.app.auth.login("fiscal1", secret, "dev-1", "2.0.0", false)
        val admin = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", false)
        val species = env.app.species.create(
            env.app.auth.authenticate(admin.token), SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable"),
        ).species
        val payload = Json.encodeToString(InspectionRequest(
            comuna = "Iquique", rut = "12.345.678-5", lugar = "Chanavayita", placeType = "CALETA",
            adminMeasure = "VEDA", unit = "Embarcación de prueba", tool = "Inspección visual",
            eventDate = "2026-01-01", eventTime = "08:30", speciesIds = listOf(species.id), inspectors = listOf("fiscal1"),
        ))
        val operation = SyncOperation(
            UUID.randomUUID().toString(), UUID.randomUUID().toString(), "INSPECCION", SyncAction.CREATE,
            "local-1", payload = payload, checksum = Tokens.sha256(payload), createdAt = Time.format(env.now),
        )

        suspend fun send(vararg operations: SyncOperation, device: String = "dev-1") = client.postJson(
            SyncContract.SYNC_PATH, Json.encodeToString(SyncBatchRequest(device, "2.0.0", operations.toList())), fiscal.token,
        )

        val constraintName = "force_rollback_${UUID.randomUUID().toString().replace("-", "")}"
        env.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("ALTER TABLE inspections ADD CONSTRAINT $constraintName CHECK (1=0)")
            }
        }
        try {
            val response = send(operation)
            assertEquals(HttpStatusCode.InternalServerError, response.status, "El lote debe fallar con 500 por constraint violation")
        } finally {
            env.dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeUpdate("ALTER TABLE inspections DROP CONSTRAINT IF EXISTS $constraintName")
                }
            }
        }
        val count = env.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM inspections").use { rows -> rows.next(); rows.getInt(1) }
            }
        }
        assertEquals(0, count, "No debe haber inspecciones tras el rollback")
    }
}
