package cl.smfi

import cl.smfi.catalog.SpeciesInput
import cl.smfi.citation.citationArchiveProof
import cl.smfi.entity.Role
import cl.smfi.repository.query
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import cl.smfi.sync.SyncAction
import cl.smfi.sync.SyncBatchRequest
import cl.smfi.sync.SyncBatchResponse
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

class CitationSyncTest {
    @Test
    fun `emite edita y anula con folio permisos versiones y datos cifrados`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val owner = account(env, "emitente", Role.FISCALIZADOR)
        val other = account(env, "otro", Role.FISCALIZADOR)
        val admin = admin()
        val inspectionId = inspection(env, owner, "emitente")
        val documentId = UUID.randomUUID().toString()
        val payload = form(inspectionId, documentId)
        val create = operation(documentId, SyncAction.CREATE, 0, payload)
        val draft = submit(owner, create)
        assertEquals(SyncStatus.APPLIED, draft.status, draft.message)
        assertEquals("PROVISIONAL", draft.folioStatus)
        assertEquals(draft.copy(status = SyncStatus.ALREADY_APPLIED), submit(owner, create))
        assertEquals(0L, notificationCount(env))
        assertEquals(HttpStatusCode.Forbidden, read(other, "/$documentId").status)

        val reconcile = client.postJson("/api/v1/folios/reconcile",
            """{"documentType":"CITACION","documentId":"$documentId","localFolio":"PROV-$documentId"}""", owner)
        assertEquals(HttpStatusCode.OK, reconcile.status, reconcile.bodyAsText())
        val draftVersion = reconcile.jsonField("serverVersion")!!.toInt()
        val unsigned = payload.replace(",\"officerSignature\":\"1,1;5,5\"", "")
        assertEquals(SyncStatus.REJECTED, submit(owner, operation(documentId, SyncAction.CLOSE, draftVersion, unsigned)).status)
        val close = operation(documentId, SyncAction.CLOSE, draftVersion, payload)
        val issued = submit(owner, close)
        assertEquals(SyncStatus.APPLIED, issued.status, issued.message)
        assertEquals(1L, notificationCount(env))
        assertEquals(issued.copy(status = SyncStatus.ALREADY_APPLIED), submit(owner, close))
        assertEquals(1L, notificationCount(env))
        assertEquals("PENDIENTE", read(owner, "/$documentId").jsonField("status"))
        assertEquals(HttpStatusCode.BadRequest, read(owner, "").status)
        val search = read(admin, "?offender=12345678-5&sort=offender")
        assertEquals("1", search.jsonField("total"))
        assertEquals("50", search.jsonField("pageSize"))
        assertFalse(search.bodyAsText().contains("Domicilio de prueba"))

        val version = checkNotNull(issued.serverVersion)
        val edited = payload.replace("LGPA", "LEY_PESCA_RECREATIVA").dropLast(1) + ""","status":"CUMPLIDA","reason":"Corrección normativa"}"""
        assertEquals(SyncStatus.REJECTED, submit(owner, operation(documentId, SyncAction.UPDATE, version, edited)).status)
        assertEquals(SyncStatus.REJECTED, submit(admin, operation(documentId, SyncAction.UPDATE, version, edited.replace("Corrección normativa", ""))).status)
        val update = submit(admin, operation(documentId, SyncAction.UPDATE, version, edited))
        assertEquals(SyncStatus.APPLIED, update.status, update.message)
        assertEquals(SyncStatus.CONFLICT, submit(admin, operation(documentId, SyncAction.UPDATE, version, edited)).status)
        val current = read(admin, "/$documentId")
        assertEquals("CUMPLIDA", current.jsonField("status"))
        assertTrue(current.bodyAsText().contains("Domicilio de prueba"))

        val archive = """{"reason":"Citación duplicada","archive":false,"confirm":true}"""
        val archiveVersion = checkNotNull(update.serverVersion)
        val unauthorized = submit(admin, operation(documentId, SyncAction.DELETE, archiveVersion, archive))
        assertEquals(SyncStatus.REJECTED, unauthorized.status)
        assertEquals("CITATION_IDENTITY_REQUIRED", unauthorized.code)
        val keyResponse = client.postJson("/api/v1/citations/confirm-identity",
            """{"password":"${TestEnvironment.ADMIN_PASSWORD}"}""", admin)
        val key = checkNotNull(keyResponse.jsonField("citationArchiveKey"))
        val finalOp = operation(documentId, SyncAction.DELETE, archiveVersion, archive)
        val proof = citationArchiveProof(key, finalOp.operationId, documentId, archiveVersion, false, "Citación duplicada")
        val signed = archive.dropLast(1) + ""","identityProof":"$proof"}"""
        val tampered = signed.replace("duplicada", "alterada")
        assertEquals(SyncStatus.REJECTED, submit(admin, finalOp.copy(payload = tampered, checksum = Tokens.sha256(tampered))).status)
        val signedOp = finalOp.copy(payload = signed, checksum = Tokens.sha256(signed))
        val annulled = submit(admin, signedOp)
        assertEquals(SyncStatus.APPLIED, annulled.status, annulled.message)
        assertEquals(annulled.copy(status = SyncStatus.ALREADY_APPLIED), submit(admin, signedOp))
        assertEquals("ANULADA", read(admin, "/$documentId").jsonField("status"))
        assertEquals("0", read(admin, "?folio=${issued.folio}").jsonField("total"))
        assertEquals("1", read(admin, "?status=ANULADA").jsonField("total"))
        assertEquals(3L, notificationCount(env))
        val atRest = env.dataSource.query("SELECT payload, archive_reason FROM citations") {
            it.getString(1) + it.getString(2)
        }.single() + env.dataSource.query("SELECT changes, previous_snapshot, reason FROM citation_history") {
            it.getString(1) + it.getString(2) + it.getString(3)
        }.joinToString()
        listOf("Domicilio de prueba", "12345678-5", "Testigo Sintético", "Citación duplicada").forEach {
            assertFalse(atRest.contains(it))
            assertFalse(env.app.audit.forUser("emitente").toString().contains(it))
        }
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `cola de correo conserva mensaje y destinatario al reintentar con doble`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val owner = account(env, "fiscal", Role.FISCALIZADOR)
        val inspectionId = inspection(env, owner, "fiscal")
        val id = UUID.randomUUID().toString()
        val payload = form(inspectionId, id, sendOffender = true)
        val draft = submit(owner, operation(id, SyncAction.CREATE, 0, payload))
        val issued = submit(owner, operation(id, SyncAction.CLOSE, checkNotNull(draft.serverVersion), payload))
        assertEquals(SyncStatus.APPLIED, issued.status, issued.message)
        assertEquals(2L, notificationCount(env))
        val failures = mutableListOf<String>()
        val successful = mutableListOf<Pair<String, String?>>()
        env.app.citations.dispatchNotifications { message ->
            if (message.audience == "INFRACTOR") {
                failures.add(message.deliveryId)
                error("fallo del doble de transporte")
            }
            successful.add(message.deliveryId to message.recipient)
        }
        assertEquals(1, failures.size)
        assertEquals(1, successful.size)
        env.advance(Duration.ofMinutes(10))
        env.app.citations.dispatchNotifications { message ->
            successful.add(message.deliveryId to message.recipient)
        }
        assertEquals(failures.single(), successful.last().first)
        assertEquals("persona@example.test", successful.last().second)
        env.app.citations.dispatchNotifications { error("Un envío confirmado no vuelve a entregarse") }
        assertEquals("ENVIADA", read(owner, "/$id").jsonField("notificationStatus"))
    }

    private suspend fun ApplicationTestBuilder.account(env: TestEnvironment, username: String, role: Role): String {
        env.app.users.create(username, "Usuario $username", env.app.hasher.hash(PASSWORD), role, Time.format(env.now))
        return client.postJson("/api/v1/auth/login", loginBody(username, PASSWORD)).jsonField("token")!!
    }

    private suspend fun ApplicationTestBuilder.admin() =
        client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

    private suspend fun ApplicationTestBuilder.inspection(env: TestEnvironment, token: String, username: String): String {
        val species = env.app.species.create(env.app.auth.authenticate(admin()), SpeciesInput("Merluza", "Merluccius gayi", "Vulnerable"))
        val response = client.postJson("/api/v1/inspections",
            """{"comuna":"Iquique","rut":"12345678-5","lugar":"Chanavayita","placeType":"CALETA","adminMeasure":"AOL","unit":"Nave de prueba","tool":"Control","eventDate":"2026-01-01","eventTime":"08:00","speciesIds":[${species.species.id}],"inspectors":["$username"]}""",
            token)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return checkNotNull(response.jsonField("documentId"))
    }

    private suspend fun ApplicationTestBuilder.read(token: String, suffix: String) =
        client.get("/api/v1/citations$suffix") { header(HttpHeaders.Authorization, "Bearer $token") }

    private suspend fun ApplicationTestBuilder.submit(token: String, operation: SyncOperation): SyncOperationResult {
        val response = client.postJson("/api/v1/sync/batch", Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", listOf(operation))), token)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return Json.decodeFromString<SyncBatchResponse>(response.bodyAsText()).results.single()
    }

    private fun notificationCount(env: TestEnvironment) =
        env.dataSource.query("SELECT COUNT(*) FROM citation_mail_outbox") { it.getLong(1) }.single()

    private fun operation(id: String, action: SyncAction, base: Int, payload: String) = SyncOperation(
        UUID.randomUUID().toString(), id, "CITACION", action, id, base, payload, Tokens.sha256(payload), "2026-01-01T12:00:00Z",
    )

    private fun form(inspectionId: String, id: String, sendOffender: Boolean = false) =
        """{"inspectionId":"$inspectionId","folio":"PROV-$id","offender":{"name":"Persona Sintética","rut":"12.345.678-5","address":"Domicilio de prueba","phone":"+56912345678","email":"persona@example.test"},"court":"Juzgado de prueba","hearingDate":"2026-02-02","hearingTime":"09:00","eventDate":"2026-01-01","eventTime":"08:00","issuedDate":"2026-01-01","place":"Chanavayita","description":"Inspección de prueba","law":"LGPA","notificationMethod":"PERSONAL","witnesses":[{"name":"Testigo Sintético","rut":"11111111-1","institution":"Institución de prueba","refused":true}],"officerName":"Funcionario de prueba","officerSignature":"1,1;5,5","sendOffender":$sendOffender,"confirm":true}"""

    private companion object {
        const val PASSWORD = "ClaveDePrueba2026"
    }
}
