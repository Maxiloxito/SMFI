package cl.smfi

import cl.smfi.entity.Role
import cl.smfi.repository.query
import cl.smfi.repository.update
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import cl.smfi.sync.EvidenceChunkRequest
import cl.smfi.sync.EvidenceChunkResponse
import cl.smfi.sync.SyncAction
import cl.smfi.sync.SyncBatchRequest
import cl.smfi.sync.SyncBatchResponse
import cl.smfi.sync.SyncContract
import cl.smfi.sync.SyncOperation
import cl.smfi.sync.SyncStatus
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID

class OcrSyncTest {
    @Test
    fun `el paquete revisado se cierra una sola vez cuando existen ambas imagenes cifradas`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val documentId = uuid()
        val pageId = uuid()
        val original = jpeg(17)
        val processed = jpeg(23)
        val create = operation(documentId, SyncAction.CREATE, payload(pageId, original, processed, reviewed = true), 0)
        val staged = batch(token, create)
        assertEquals(SyncStatus.APPLIED, staged.status, staged.message)
        assertEquals(1, staged.serverVersion)
        assertEquals("OCR-$documentId", staged.folio)
        assertEquals(SyncStatus.ALREADY_APPLIED, batch(token, create).status)

        val close = operation(documentId, SyncAction.CLOSE, "{}", 1)
        assertEquals("OCR_EVIDENCE_REQUIRED", batch(token, close).code)

        val artifactId = uuid()
        val first = original.copyOfRange(0, 3)
        val firstRequest = chunk(documentId, artifactId, "$pageId-original.jpg", original, first, 0, 2)
        assertEquals(false, upload(token, firstRequest).complete)
        assertEquals("false", get(token, "/api/v1/sync/evidence/$documentId/$artifactId?entityType=TRANSCRIPCION").jsonField("complete"))
        val storedChunk = env.dataSource.query("SELECT bytes FROM sync_evidence_chunks WHERE evidence_id = ?", listOf(artifactId)) {
            it.getBytes(1)
        }.single()
        assertFalse(first.contentEquals(storedChunk))
        assertTrue(upload(token, firstRequest).replay)

        val second = original.copyOfRange(3, original.size)
        val originalReceipt = upload(token, chunk(documentId, artifactId, "$pageId-original.jpg", original, second, 1, 2))
        assertTrue(originalReceipt.complete)
        assertEquals(1, originalReceipt.serverVersion)
        assertEquals("OCR_EVIDENCE_REQUIRED", batch(token, close).code)

        upload(token, chunk(documentId, uuid(), "$pageId-processed.jpg", processed, processed, 0, 1))
        assertEquals(2, batch(token, close).serverVersion)
        assertEquals(SyncStatus.ALREADY_APPLIED, batch(token, close).status)
        assertTrue(upload(token, firstRequest).replay)
        assertEquals("SINCRONIZADO", get(token, "/api/v1/ocr/$documentId").jsonField("status"))
        assertEquals("Lugar corregido", get(token, "/api/v1/ocr/$documentId").jsonField("payload.freeText"))
        assertArrayEquals(original, get(token, "/api/v1/ocr/$documentId/evidence/${originalReceipt.serverEvidenceId}").readRawBytes())

        val ciphertext = env.dataSource.query("SELECT payload, corrections FROM ocr_documents WHERE document_id = ?", listOf(documentId)) {
            it.getString(1) to it.getString(2)
        }.single()
        assertFalse(ciphertext.first.contains("Lugar corregido"))
        assertFalse(ciphertext.second.contains("Lugar corregido"))
        val encryptedImage = env.dataSource.query("SELECT bytes FROM ocr_evidence WHERE id = ?", listOf(originalReceipt.serverEvidenceId)) {
            it.getBytes(1)
        }.single()
        assertFalse(original.contentEquals(encryptedImage))
        val review = env.app.audit.forUser("admin").single { it.action == "OCR_REVIEWED" }
        assertEquals(documentId, review.objectRef)
        assertFalse(review.detailsJson.orEmpty().contains("Lugar corregido"))
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `la revision es obligatoria y una cuenta distinta no puede abrir la transcripcion`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val documentId = uuid()
        val pageId = uuid()
        val image = jpeg(41)
        val unreviewed = operation(documentId, SyncAction.CREATE, payload(pageId, image, image, reviewed = false), 0)
        assertEquals("OCR_REVIEW_REQUIRED", batch(token, unreviewed).code)
        assertEquals(HttpStatusCode.NotFound, get(token, "/api/v1/ocr/$documentId").status)

        val reviewed = operation(documentId, SyncAction.CREATE, payload(pageId, image, image, reviewed = true), 0)
        assertEquals(SyncStatus.APPLIED, batch(token, reviewed).status)
        val otherUser = "fiscalocr"
        val password = "PruebasOcrSeguras2026"
        env.app.users.create(otherUser, "Fiscal OCR", env.app.hasher.hash(password), Role.FISCALIZADOR, Time.format(env.now))
        val otherToken = checkNotNull(client.postJson("/api/v1/auth/login", loginBody(otherUser, password)).jsonField("token"))
        assertEquals(HttpStatusCode.NotFound, get(otherToken, "/api/v1/ocr/$documentId").status)
        assertEquals("false", get(token, "/api/v1/ocr/capabilities").jsonField("remoteAvailable"))
        assertEquals(HttpStatusCode.ServiceUnavailable, client.postJson("/api/v1/ocr/recognize",
            """{"consent":true,"contentType":"image/jpeg","contentBase64":"${base64(image)}"}""", token).status)
    }

    @Test
    fun `el vinculo resuelve folio o UUID y deja de estar disponible al anular la inspeccion`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val linked = uuid()
        env.dataSource.update(
            "INSERT INTO inspections (document_id, folio, folio_status, status, comuna, rut, lugar, place_type, " +
                "admin_measure, unit, tool, event_date, event_time, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(linked, "INS-000042", "DEFINITIVO", "BORRADOR", "Iquique", "12.345.678-5", "Iquique", "CALETA",
                "VEDA", "Unidad", "Visual", "2026-01-01", "12:00", "admin", Time.format(env.now)),
        )
        assertEquals(linked, get(token, "/api/v1/ocr/link?reference=ins-000042").jsonField("documentId"))
        assertEquals("INS-000042", get(token, "/api/v1/ocr/link?reference=${linked.uppercase()}").jsonField("folio"))
        env.dataSource.update("UPDATE inspections SET status = 'ANULADO' WHERE document_id = ?", listOf(linked))
        assertEquals(HttpStatusCode.NotFound, get(token, "/api/v1/ocr/link?reference=$linked").status)
    }

    @Test
    fun `una cabecera reenviada no habilita OCR remoto a un cliente directo`() = testApplication {
        val env = TestEnvironment()
        val configured = env.config.copy(ocrServiceUrl = "https://ocr.institucion.invalid/recognize",
            ocrTrustedProxyAddress = "192.0.2.100")
        application { module(AppModule(configured, env.dataSource) { env.now }) }
        val token = adminToken()
        assertEquals("true", get(token, "/api/v1/ocr/capabilities").jsonField("remoteAvailable"))
        val body = """{"consent":true,"contentType":"image/jpeg","contentBase64":"${base64(jpeg(11))}"}"""
        val denied = client.post("/api/v1/ocr/recognize") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            header("X-Forwarded-Proto", "https")
            setBody(body)
        }
        assertEquals(HttpStatusCode.Forbidden, denied.status)
        assertEquals("OCR_HTTPS_REQUIRED", denied.jsonField("code"))
    }

    private suspend fun ApplicationTestBuilder.adminToken(): String = checkNotNull(
        client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token"),
    )

    private suspend fun ApplicationTestBuilder.get(token: String, path: String) = client.get(path) {
        header(HttpHeaders.Authorization, "Bearer $token")
    }

    private suspend fun ApplicationTestBuilder.batch(token: String, operation: SyncOperation) = Json.decodeFromString<SyncBatchResponse>(
        client.postJson(SyncContract.SYNC_PATH, Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", listOf(operation))), token).bodyAsText(),
    ).results.single()

    private suspend fun ApplicationTestBuilder.upload(token: String, request: EvidenceChunkRequest): EvidenceChunkResponse {
        val response = client.postJson(SyncContract.EVIDENCE_CHUNK_PATH, Json.encodeToString(request), token)
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, body)
        return Json.decodeFromString(body)
    }

    private fun operation(documentId: String, action: SyncAction, payload: String, baseVersion: Int) = SyncOperation(
        uuid(), documentId, "TRANSCRIPCION", action, documentId, baseVersion, payload, Tokens.sha256(payload), "2026-01-01T12:00:00Z",
    )

    private fun chunk(documentId: String, evidenceId: String, name: String, full: ByteArray, part: ByteArray, index: Int, total: Int) =
        EvidenceChunkRequest(documentId, evidenceId, index, total, Tokens.sha256(part), base64(part), "image/jpeg", name,
            Tokens.sha256(full), entityType = "TRANSCRIPCION")

    private fun payload(pageId: String, original: ByteArray, processed: ByteArray, reviewed: Boolean) = """
        {"reviewed":$reviewed,"fields":{"lugar":"Iquique"},"freeText":"Lugar corregido","pages":[{
        "id":"$pageId","rawText":"Lugr","correctedText":"Lugar corregido","status":"INCOMPLETE","method":"MANUAL",
        "lowConfidence":[],"originalSha256":"${Tokens.sha256(original)}","processedSha256":"${Tokens.sha256(processed)}"}]}
    """.trimIndent()

    private fun jpeg(tag: Int) = byteArrayOf(-1, -40, -1, tag.toByte(), 7)
    private fun uuid() = UUID.randomUUID().toString()
    private fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
}
