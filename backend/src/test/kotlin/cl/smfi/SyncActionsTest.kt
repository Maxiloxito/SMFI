package cl.smfi

import cl.smfi.auth.AuthContext
import cl.smfi.catalog.SpeciesInput
import cl.smfi.entity.Role
import cl.smfi.inspection.InspectionInput
import cl.smfi.routes.InspectionRequest
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import cl.smfi.sync.SyncAction
import cl.smfi.sync.SyncBatchRequest
import cl.smfi.sync.SyncBatchResponse
import cl.smfi.sync.SyncContract
import cl.smfi.sync.SyncOperation
import cl.smfi.sync.SyncOperationResult
import cl.smfi.sync.SyncStatus
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID

class SyncActionsTest {


    @Test
    fun `el recibo del alta trae folio y documentId y el reintento lo repite`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, _) = fiscal(env)
        val speciesId = species(env)
        val documentId = UUID.randomUUID().toString()

        val create = operation(SyncAction.CREATE, documentId, requestJson(speciesId))
        val applied = send(token, create).single()
        assertEquals(SyncStatus.APPLIED, applied.status)
        assertEquals(1, applied.serverVersion)
        assertEquals(documentId, applied.documentId)
        assertEquals("INS-000001", applied.folio)
        assertEquals("DEFINITIVO", applied.folioStatus)

        val retry = send(token, create).single()
        assertEquals(SyncStatus.ALREADY_APPLIED, retry.status)
        assertEquals(1, retry.serverVersion, "la versión no cambia en el reintento")
        assertEquals(applied.documentId, retry.documentId)
        assertEquals(applied.folio, retry.folio, "el folio del recibo es idéntico al original")
        assertEquals(applied.folioStatus, retry.folioStatus)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE document_id = '$documentId'"))
    }

    @Test
    fun `un folio reservado utilizado se remapea una sola vez al sincronizar otra alta`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, _) = fiscal(env)
        val speciesId = species(env)
        val reserved = client.postJson("/api/v1/folios/reserve", """{"documentType":"INSPECCION","size":1}""", token)
        val folio = reserved.jsonField("from")!!
        val first = operation(SyncAction.CREATE, UUID.randomUUID().toString(), requestJson(speciesId, folio = folio))
        assertEquals(folio, send(token, first).single().folio)

        val secondId = UUID.randomUUID().toString()
        val second = operation(SyncAction.CREATE, secondId, requestJson(speciesId, folio = folio))
        val applied = send(token, second).single()
        assertEquals(SyncStatus.APPLIED, applied.status)
        assertEquals("INS-000002", applied.folio)
        assertEquals(applied.copy(status = SyncStatus.ALREADY_APPLIED), send(token, second).single())
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE document_id = '$secondId'"))
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folio_remaps WHERE document_id = '$secondId' AND local_folio = '$folio' AND reason = 'COLISION'"))
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "FOLIO_REMAPPED" && it.objectRef?.contains(secondId) == true })
    }

    @Test
    fun `la reserva pertenece a la cuenta aun cuando se comparte el dispositivo`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, _) = fiscal(env)
        val speciesId = species(env)
        val reserved = client.postJson("/api/v1/folios/reserve", """{"documentType":"INSPECCION","size":1}""", token)
        val folio = reserved.jsonField("from")!!
        env.app.users.create("fiscal2", "Fiscalizador dos", env.app.hasher.hash(PASSWORD), Role.FISCALIZADOR, Time.format(env.now))
        val otherToken = client.postJson("/api/v1/auth/login", loginBody("fiscal2", PASSWORD)).jsonField("token")!!

        val release = client.postJson("/api/v1/folios/release", """{"documentType":"INSPECCION","folios":["$folio"]}""", otherToken)
        assertEquals(HttpStatusCode.OK, release.status)
        val other = operation(SyncAction.CREATE, UUID.randomUUID().toString(), requestJson(speciesId, folio = folio))
        assertEquals("INS-000002", send(otherToken, other).single().folio)
        val own = operation(SyncAction.CREATE, UUID.randomUUID().toString(), requestJson(speciesId, folio = folio))
        assertEquals(folio, send(token, own).single().folio)
    }

    @Test
    fun `el remapeo recupera el folio sin cambiar los recibos y acepta una edicion encolada con el folio anterior`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, _) = fiscal(env)
        val speciesId = species(env)
        val documentId = UUID.randomUUID().toString()
        val provisional = "PROV-$documentId"
        val create = operation(SyncAction.CREATE, documentId, requestJson(speciesId, folio = provisional))
        val applied = send(token, create).single()
        assertEquals("PROVISIONAL", applied.folioStatus)
        val remap = """{"documentType":"INSPECCION","documentId":"$documentId","localFolio":"$provisional"}"""

        env.app.users.create("fiscal2", "Fiscalizador dos", env.app.hasher.hash(PASSWORD), Role.FISCALIZADOR, Time.format(env.now))
        val otherToken = client.postJson("/api/v1/auth/login", loginBody("fiscal2", PASSWORD)).jsonField("token")!!
        val denied = client.postJson("/api/v1/folios/reconcile", remap, otherToken)
        assertEquals(HttpStatusCode.Forbidden, denied.status)

        val reconciled = client.postJson("/api/v1/folios/reconcile", remap, token)
        assertEquals("2", reconciled.jsonField("serverVersion"))
        assertEquals(applied.copy(status = SyncStatus.ALREADY_APPLIED), send(token, create).single())

        val update = operation(SyncAction.UPDATE, documentId, requestJson(speciesId, unit = "Unidad editada", folio = provisional), baseVersion = 2)
        val edited = send(token, update).single()
        assertEquals(SyncStatus.APPLIED, edited.status)
        assertEquals(3, edited.serverVersion)
        assertEquals(edited.copy(status = SyncStatus.ALREADY_APPLIED), send(token, update).single())
        val replay = client.postJson("/api/v1/folios/reconcile", remap, token)
        assertEquals("2", replay.jsonField("serverVersion"))
        assertEquals(reconciled.jsonField("definitiveFolio"), replay.jsonField("definitiveFolio"))
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folio_remaps WHERE document_id = '$documentId'"))
    }


    @Test
    fun `el update aplicado sube la version y devuelve el recibo`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection

        val update = operation(
            SyncAction.UPDATE, draft.documentId, requestJson(speciesId, documentId = draft.documentId, unit = "Otra unidad"), baseVersion = 1,
        )
        val result = send(token, update).single()
        assertEquals(SyncStatus.APPLIED, result.status)
        assertEquals(2, result.serverVersion)
        assertEquals(draft.documentId, result.documentId)
        assertEquals(draft.folio, result.folio)
        assertEquals("DEFINITIVO", result.folioStatus)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE id = ${draft.id} AND version = 2 AND unit = 'Otra unidad'"))
    }

    @Test
    fun `el update con baseVersion vieja devuelve conflicto sin aplicar cambios`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection

        val applied = send(token, operation(SyncAction.UPDATE, draft.documentId, requestJson(speciesId, documentId = draft.documentId, unit = "Primera"), baseVersion = 1)).single()
        assertEquals(SyncStatus.APPLIED, applied.status)

        val stale = send(token, operation(SyncAction.UPDATE, draft.documentId, requestJson(speciesId, documentId = draft.documentId, unit = "Segunda"), baseVersion = 1)).single()
        assertEquals(SyncStatus.CONFLICT, stale.status)
        assertEquals(2, stale.serverVersion, "el conflicto informa la versión vigente")
        assertNull(stale.folio, "un conflicto no lleva recibo")
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE id = ${draft.id} AND version = 2 AND unit = 'Primera'"))
    }

    @Test
    fun `el update de un anulado y un cambio critico sin motivo se rechazan`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)

        val critical = env.app.inspections.create(context, input(speciesId)).inspection
        val noReason = send(token, operation(
            SyncAction.UPDATE, critical.documentId,
            requestJson(speciesId, documentId = critical.documentId, eventDate = "2026-03-15"), baseVersion = 1,
        )).single()
        assertEquals(SyncStatus.REJECTED, noReason.status)
        assertEquals("REASON_REQUIRED", noReason.code)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE id = ${critical.id} AND version = 1 AND event_date = '2026-02-10'"))

        val archived = env.app.inspections.create(context, input(speciesId)).inspection
        env.app.inspections.archive(adminContext(env), archived.id, "duplicado", true)
        val onArchived = send(token, operation(
            SyncAction.UPDATE, archived.documentId,
            requestJson(speciesId, documentId = archived.documentId, unit = "otra"), baseVersion = 2,
        )).single()
        assertEquals(SyncStatus.REJECTED, onArchived.status)
        assertEquals("INSPECTION_ARCHIVED", onArchived.code)
    }

    @Test
    fun `el update es idempotente y reutilizar la clave con otra carga se rechaza`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection

        val update = operation(
            SyncAction.UPDATE, draft.documentId, requestJson(speciesId, documentId = draft.documentId, unit = "Nueva unidad"), baseVersion = 1,
        )
        val first = send(token, update).single()
        assertEquals(SyncStatus.APPLIED, first.status)

        val retry = send(token, update).single()
        assertEquals(SyncStatus.ALREADY_APPLIED, retry.status)
        assertEquals(first.serverVersion, retry.serverVersion)
        assertEquals(first.folio, retry.folio)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspection_history WHERE inspection_id = ${draft.id} AND version = 2"), "no dejó una segunda versión")

        val reused = send(token, update.copy(payload = requestJson(speciesId, documentId = draft.documentId, unit = "Distinta"), checksum = Tokens.sha256(requestJson(speciesId, documentId = draft.documentId, unit = "Distinta")))).single()
        assertEquals(SyncStatus.REJECTED, reused.status)
        assertEquals("IDEMPOTENCY_KEY_REUSED", reused.code)

        val otherBase = send(token, update.copy(baseVersion = 2)).single()
        assertEquals(SyncStatus.REJECTED, otherBase.status)
        assertEquals("IDEMPOTENCY_KEY_REUSED", otherBase.code)
    }


    @Test
    fun `el cierre exige evidencia y firma y respeta la version esperada`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)

        val bare = env.app.inspections.create(context, input(speciesId, signature = null)).inspection
        val noEvidence = send(token, operation(SyncAction.CLOSE, bare.documentId, "", baseVersion = 1)).single()
        assertEquals(SyncStatus.REJECTED, noEvidence.status)
        assertEquals("VALIDATION_ERROR", noEvidence.code)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE id = ${bare.id} AND status = 'BORRADOR'"))

        val withEvidence = env.app.inspections.create(context, input(speciesId)).inspection
        client.postJson("/api/v1/inspections/${withEvidence.id}/evidence", photoBody(), token)
        val stale = send(token, operation(SyncAction.CLOSE, withEvidence.documentId, "", baseVersion = 1)).single()
        assertEquals(SyncStatus.CONFLICT, stale.status)
        assertEquals(2, stale.serverVersion)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE id = ${withEvidence.id} AND status = 'BORRADOR'"))
    }

    @Test
    fun `el cierre aplicado deja SINCRONIZADO y el reintento repite el recibo`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection
        client.postJson("/api/v1/inspections/${draft.id}/evidence", photoBody(), token)

        val close = operation(SyncAction.CLOSE, draft.documentId, "", baseVersion = 2)
        val applied = send(token, close).single()
        assertEquals(SyncStatus.APPLIED, applied.status)
        assertEquals(3, applied.serverVersion, "alta v1, evidencia v2, cierre v3")
        assertEquals(draft.folio, applied.folio)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE id = ${draft.id} AND status = 'SINCRONIZADO' AND version = 3"))

        val retry = send(token, close).single()
        assertEquals(SyncStatus.ALREADY_APPLIED, retry.status)
        assertEquals(3, retry.serverVersion)
        assertEquals(applied.folio, retry.folio)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE id = ${draft.id} AND version = 3"))

        val again = send(token, operation(SyncAction.CLOSE, draft.documentId, "", baseVersion = 3)).single()
        assertEquals(SyncStatus.REJECTED, again.status)
        assertEquals("INSPECTION_NOT_EDITABLE", again.code)
    }


    @Test
    fun `baseVersion ausente o cero en update y close se rechaza`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, _) = fiscal(env)
        val speciesId = species(env)
        val documentId = UUID.randomUUID().toString()

        val cases = listOf(
            operation(SyncAction.UPDATE, documentId, requestJson(speciesId), baseVersion = null),
            operation(SyncAction.UPDATE, documentId, requestJson(speciesId), baseVersion = 0),
            operation(SyncAction.CLOSE, documentId, "", baseVersion = null),
            operation(SyncAction.CLOSE, documentId, "", baseVersion = 0),
        )
        cases.forEach { op ->
            val result = send(token, op).single()
            assertEquals(SyncStatus.REJECTED, result.status, "${op.action} baseVersion=${op.baseVersion}")
            assertEquals("VALIDATION_ERROR", result.code)
        }
    }

    @Test
    fun `delete y entityType distinto se rechazan`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, _) = fiscal(env)
        val speciesId = species(env)

        val delete = send(token, operation(SyncAction.DELETE, UUID.randomUUID().toString(), "")).single()
        assertEquals(SyncStatus.REJECTED, delete.status)
        assertEquals("SYNC_OPERATION_UNSUPPORTED", delete.code)

        val other = send(token, operation(SyncAction.CREATE, UUID.randomUUID().toString(), requestJson(speciesId)).copy(entityType = "COMPROBANTE")).single()
        assertEquals(SyncStatus.REJECTED, other.status)
        assertEquals("SYNC_OPERATION_UNSUPPORTED", other.code)
    }

    @Test
    fun `un lote mixto responde en orden y la auditoria sigue integra`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)

        val existing = env.app.inspections.create(context, input(speciesId)).inspection
        client.postJson("/api/v1/inspections/${existing.id}/evidence", photoBody(), token)

        val create = operation(SyncAction.CREATE, UUID.randomUUID().toString(), requestJson(speciesId), localId = "local-create")
        val update = operation(
            SyncAction.UPDATE, existing.documentId, requestJson(speciesId, documentId = existing.documentId, unit = "Unidad editada"),
            baseVersion = 2, localId = "local-update",
        )
        val close = operation(SyncAction.CLOSE, existing.documentId, "", baseVersion = 3, localId = "local-close")

        val results = send(token, create, update, close)
        assertEquals(listOf(create.operationId, update.operationId, close.operationId), results.map { it.operationId })
        assertEquals(listOf(SyncStatus.APPLIED, SyncStatus.APPLIED, SyncStatus.APPLIED), results.map { it.status })
        assertEquals(listOf(1, 3, 4), results.map { it.serverVersion }, "alta v1; edición v3; cierre v4")
        assertEquals(existing.folio, results[1].folio)
        assertEquals(existing.folio, results[2].folio)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE id = ${existing.id} AND status = 'SINCRONIZADO' AND version = 4"))

        assertTrue(env.app.audit.verifyChain(), "la cadena de auditoría sigue íntegra")
    }

    @Test
    fun loteConDocumentoDeOtroDispositivoConservaLosDemasResultados() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (originToken, _) = fiscal(env)
        val speciesId = species(env)
        val original = operation(SyncAction.CREATE, UUID.randomUUID().toString(), requestJson(speciesId))
        assertEquals(SyncStatus.APPLIED, send(originToken, original).single().status)
        val otherToken = client.postJson("/api/v1/auth/login", loginBody("fiscal1", PASSWORD, deviceId = "dev-2")).jsonField("token")!!
        val path = "/api/v1/inspections/by-document/${original.documentId}"
        assertEquals("true", client.get(path) { header(HttpHeaders.Authorization, "Bearer $originToken") }.jsonField("canSyncEdit"))
        assertEquals("false", client.get(path) { header(HttpHeaders.Authorization, "Bearer $otherToken") }.jsonField("canSyncEdit"))

        val first = operation(SyncAction.CREATE, UUID.randomUUID().toString(), requestJson(speciesId))
        val update = operation(SyncAction.UPDATE, original.documentId, requestJson(speciesId, unit = "Otra unidad"), baseVersion = 1)
        val close = operation(SyncAction.CLOSE, original.documentId, "", baseVersion = 1)
        val last = operation(SyncAction.CREATE, UUID.randomUUID().toString(), requestJson(speciesId))

        val results = send(otherToken, first, update, close, last, deviceId = "dev-2")
        assertEquals(listOf(first, update, close, last).map { it.operationId }, results.map { it.operationId })
        assertEquals(listOf(SyncStatus.APPLIED, SyncStatus.REJECTED, SyncStatus.REJECTED, SyncStatus.APPLIED), results.map { it.status })
        assertEquals(listOf(null, "SYNC_DEVICE_MISMATCH", "SYNC_DEVICE_MISMATCH", null), results.map { it.code })
        assertEquals(3L, count(env, "SELECT COUNT(*) FROM inspections WHERE version = 1 AND status = 'BORRADOR'"))
    }

    @Test
    fun anotherAccountOnTheSameDeviceCannotModifyAnOfflineInspection() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (owner, _) = fiscal(env)
        val speciesId = species(env)
        val original = operation(SyncAction.CREATE, UUID.randomUUID().toString(), requestJson(speciesId))
        assertEquals(SyncStatus.APPLIED, send(owner, original).single().status)
        env.app.users.create("otro", "Segundo fiscalizador", env.app.hasher.hash(PASSWORD), Role.FISCALIZADOR, Time.format(env.now))
        val other = client.postJson("/api/v1/auth/login", loginBody("otro", PASSWORD, deviceId = "dev-1")).jsonField("token")!!
        val path = "/api/v1/inspections/by-document/${original.documentId}"
        val detail = client.get(path) { header(HttpHeaders.Authorization, "Bearer $other") }
        assertEquals("false", detail.jsonField("canSyncEdit"))
        val update = operation(SyncAction.UPDATE, original.documentId, requestJson(speciesId, unit = "Cambio de otra cuenta"), baseVersion = 1)
        val close = operation(SyncAction.CLOSE, original.documentId, "", baseVersion = 1)
        val results = send(other, update, close)
        assertTrue(results.all { it.status == SyncStatus.REJECTED && it.code == "SYNC_ACCOUNT_MISMATCH" })
        val id = checkNotNull(detail.jsonField("id"))
        val direct = client.putJson("/api/v1/inspections/$id",
            requestJson(speciesId, unit = "Cambio directo").dropLast(1) + ""","expectedVersion":1}""", other)
        assertEquals(HttpStatusCode.Forbidden, direct.status)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE id = $id AND version = 1 AND status = 'BORRADOR'"))
    }


    private suspend fun ApplicationTestBuilder.send(token: String, vararg operations: SyncOperation, deviceId: String = "dev-1"): List<SyncOperationResult> {
        val body = Json.encodeToString(SyncBatchRequest(deviceId, "2.0.0", operations.toList()))
        val response = client.postJson(SyncContract.SYNC_PATH, body, token)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return Json.decodeFromString<SyncBatchResponse>(response.bodyAsText()).results
    }

    private fun operation(
        action: SyncAction,
        documentId: String,
        payload: String,
        baseVersion: Int? = null,
        localId: String = "local-1",
    ): SyncOperation = SyncOperation(
        operationId = UUID.randomUUID().toString(),
        documentId = documentId,
        entityType = "INSPECCION",
        action = action,
        localId = localId,
        baseVersion = baseVersion,
        payload = payload,
        checksum = Tokens.sha256(payload),
        createdAt = "2026-01-01T12:00:00Z",
    )

    private fun requestJson(
        speciesId: Long,
        documentId: String? = null,
        unit: String = "Embarcación Don Pedro",
        eventDate: String = "2026-02-10",
        reason: String? = null,
        signature: String? = "firma",
        folio: String = "",
    ): String = Json.encodeToString(
        InspectionRequest(
            documentId = documentId, folio = folio, comuna = "Iquique", rut = "12.345.678-5", lugar = "Chanavayita",
            placeType = "CALETA", cr = true, pr = false, adminMeasure = "VEDA", unit = unit, tool = "Inspección visual",
            eventDate = eventDate, eventTime = "08:30", signature = signature, speciesIds = listOf(speciesId),
            inspectors = listOf("fiscal1"), reason = reason,
        ),
    )

    private fun input(speciesId: Long, signature: String? = "firma"): InspectionInput = InspectionInput(
        documentType = "INSPECCION", comuna = "Iquique", rut = "12.345.678-5", lugar = "Chanavayita",
        placeType = "CALETA", cr = true, pr = false, adminMeasure = "VEDA", unit = "Embarcación Don Pedro",
        tool = "Inspección visual", eventDate = "2026-02-10", eventTime = "08:30", signature = signature,
        speciesIds = listOf(speciesId), inspectors = listOf("fiscal1"),
    )

    private suspend fun ApplicationTestBuilder.fiscal(env: TestEnvironment): Pair<String, AuthContext> {
        env.app.users.create("fiscal1", "Cuenta fiscal1", env.app.hasher.hash(PASSWORD), Role.FISCALIZADOR, Time.format(env.now))
        val token = client.postJson("/api/v1/auth/login", loginBody("fiscal1", PASSWORD)).jsonField("token")!!
        return token to env.app.auth.authenticate(token)
    }

    private suspend fun ApplicationTestBuilder.adminContext(env: TestEnvironment): AuthContext {
        val token = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!
        return env.app.auth.authenticate(token)
    }

    private fun species(env: TestEnvironment): Long {
        val issued = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", rememberMe = false)
        val context: AuthContext = env.app.auth.authenticate(issued.token)
        return env.app.species.create(context, SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable")).species.id
    }

    private fun count(env: TestEnvironment, sql: String): Long =
        env.dataSource.connection.use { connection ->
            connection.createStatement().executeQuery(sql).use { rs ->
                check(rs.next())
                rs.getLong(1)
            }
        }

    private fun photoBody(): String {
        val content = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + "foto-de-prueba".toByteArray()
        return "{\"fileName\":\"foto.jpg\",\"contentType\":\"image/jpeg\",\"contentBase64\":\"${Base64.getEncoder().encodeToString(content)}\"}"
    }

    private companion object {
        const val PASSWORD = "ClaveFiscalSegura2026"
    }
}
