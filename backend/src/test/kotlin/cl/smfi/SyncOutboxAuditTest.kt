package cl.smfi

import cl.smfi.catalog.SpeciesInput
import cl.smfi.entity.Role
import cl.smfi.routes.InspectionRequest
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import cl.smfi.repository.update
import cl.smfi.sync.SyncAction
import cl.smfi.sync.SyncBatchRequest
import cl.smfi.sync.SyncContract
import cl.smfi.sync.SyncOperation
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class SyncOutboxAuditTest {

    @Test
    fun failedOutboxDeleteDoesNotDuplicateTheAuditEventOnRetry() {
        val env = TestEnvironment()
        val at = Time.format(env.now)
        env.dataSource.connection.use { connection ->
            env.app.audit.enqueue(connection, "fiscal1", "FISCALIZADOR", "SYNC_OPERATION_APPLIED", "SINCRONIZACION", timestamp = at)
        }
        env.dataSource.update("CREATE TABLE pinned_outbox (id BIGINT PRIMARY KEY, FOREIGN KEY (id) REFERENCES audit_outbox(id))")
        env.dataSource.update("INSERT INTO pinned_outbox (id) SELECT id FROM audit_outbox")
        assertThrows(java.sql.SQLException::class.java) { env.app.audit.flushOutbox() }
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM audit_outbox"))
        assertTrue(env.app.audit.forUser("fiscal1").isEmpty())
        env.dataSource.update("DELETE FROM pinned_outbox")
        assertEquals(1, env.app.audit.flushOutbox())
        assertEquals(0, env.app.audit.flushOutbox())
        assertEquals(1, env.app.audit.forUser("fiscal1").size)
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `un lote mixto deja la auditoria de la corrida y de cada item con el outbox vacio`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)
        val speciesId = species(env)

        val valid = operation(speciesId)
        val rejected = valid.copy(operationId = UUID.randomUUID().toString(), documentId = UUID.randomUUID().toString(), checksum = "invalido")
        val response = client.postJson(
            SyncContract.SYNC_PATH,
            Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", listOf(valid, rejected))),
            fiscal,
        )
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())

        val events = env.app.audit.forUser("fiscal1", limit = 50)
        assertTrue(events.any { it.action == "SYNC_BATCH_APPLIED" && it.module == "SINCRONIZACION" }, "falta el evento de la corrida")
        assertTrue(events.any { it.action == "SYNC_OPERATION_APPLIED" }, "falta el evento del ítem aplicado")
        assertTrue(events.any { it.action == "SYNC_OPERATION_REJECTED" }, "falta el evento del ítem rechazado")
        assertTrue(
            events.filter { it.action.startsWith("SYNC_") }.all { it.origin == "OFFLINE" },
            "los eventos de sincronización del dispositivo se marcan OFFLINE",
        )
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM audit_outbox"), "el outbox queda drenado")
        assertTrue(env.app.audit.verifyChain(), "la cadena sigue íntegra con los eventos de sincronización")
    }

    @Test
    fun `una intencion que quedo encolada se recupera en el siguiente lote`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)
        val speciesId = species(env)

        env.dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO audit_outbox (user_id, role, action, module, object_ref, result, origin, device_id, " +
                    "app_version, created_at, queued_at) VALUES ('fiscal1', 'FISCALIZADOR', 'SYNC_OPERATION_APPLIED', " +
                    "'SINCRONIZACION', 'alta INS-000001 v1', 'SUCCESS', 'OFFLINE', 'dev-1', '2.0.0', ?, ?)",
            ).use { statement ->
                statement.setString(1, Time.format(env.now))
                statement.setString(2, Time.format(env.now))
                statement.executeUpdate()
            }
        }
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM audit_outbox"))

        val response = client.postJson(
            SyncContract.SYNC_PATH,
            Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", listOf(operation(speciesId)))),
            fiscal,
        )
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertTrue(
            env.app.audit.forUser("fiscal1", limit = 50).any { it.objectRef == "alta INS-000001 v1" },
            "la intención encolada se agrega a la cadena en el siguiente lote",
        )
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM audit_outbox"))
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `un lote enteramente rechazado deja su corrida y su item`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)
        val speciesId = species(env)

        val rejected = operation(speciesId).copy(checksum = "invalido")
        val response = client.postJson(
            SyncContract.SYNC_PATH,
            Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", listOf(rejected))),
            fiscal,
        )
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val events = env.app.audit.forUser("fiscal1", limit = 50)
        assertTrue(events.any { it.action == "SYNC_BATCH_APPLIED" && it.objectRef?.contains("rejected=1") == true })
        assertTrue(events.any { it.action == "SYNC_OPERATION_REJECTED" })
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM audit_outbox"))
    }


    private suspend fun ApplicationTestBuilder.fiscalToken(env: TestEnvironment): String {
        env.app.users.create("fiscal1", "Fiscal de prueba", env.app.hasher.hash(SECRET), Role.FISCALIZADOR, Time.format(env.now))
        return client.postJson("/api/v1/auth/login", loginBody("fiscal1", SECRET, deviceId = "dev-1")).jsonField("token")!!
    }

    private fun species(env: TestEnvironment): Long {
        val issued = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", rememberMe = false)
        val context = env.app.auth.authenticate(issued.token)
        return env.app.species.create(context, SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable")).species.id
    }

    private fun operation(speciesId: Long): SyncOperation {
        val payload = Json.encodeToString(
            InspectionRequest(
                comuna = "Iquique", rut = "12.345.678-5", lugar = "Chanavayita", placeType = "CALETA",
                adminMeasure = "VEDA", unit = "Embarcación de prueba", tool = "Inspección visual",
                eventDate = "2026-01-01", eventTime = "08:30", speciesIds = listOf(speciesId), inspectors = listOf("fiscal1"),
            ),
        )
        return SyncOperation(
            UUID.randomUUID().toString(), UUID.randomUUID().toString(), "INSPECCION", SyncAction.CREATE,
            "local-1", baseVersion = 0, payload = payload, checksum = Tokens.sha256(payload), createdAt = Time.now(),
        )
    }

    private fun count(env: TestEnvironment, sql: String): Long =
        env.dataSource.connection.use { connection ->
            connection.createStatement().executeQuery(sql).use { rows -> check(rows.next()); rows.getLong(1) }
        }

    private companion object {
        const val SECRET = "PruebaFiscal2026"
    }
}
