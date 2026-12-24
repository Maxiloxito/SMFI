package cl.smfi.ocr

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.citation.CitationCipher
import cl.smfi.entity.Role
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.conflict
import cl.smfi.error.forbidden
import cl.smfi.error.notFound
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.inTransaction
import cl.smfi.repository.insertReturningId
import cl.smfi.repository.query
import cl.smfi.repository.update
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import cl.smfi.sync.FieldDocumentReceipt
import cl.smfi.sync.SyncAction
import cl.smfi.sync.SyncOperation
import cl.smfi.sync.fieldDocumentJson
import cl.smfi.sync.requireAvailableDocumentId
import cl.smfi.sync.requireVersion
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

@Serializable
data class OcrSegment(val text: String, val confidence: Double? = null)

@Serializable
data class OcrPage(
    val id: String,
    val rawText: String,
    val correctedText: String,
    val status: String,
    val method: String? = null,
    val lowConfidence: List<OcrSegment> = emptyList(),
    val originalSha256: String,
    val processedSha256: String,
    val qualityLow: Boolean = false,
)

@Serializable
data class OcrPayload(
    val title: String? = null,
    val fields: Map<String, String> = emptyMap(),
    val freeText: String = "",
    val pages: List<OcrPage>,
    val linkDocumentId: String? = null,
    val linkFolio: String? = null,
    val reviewed: Boolean = false,
)

@Serializable
data class OcrLink(val documentId: String, val folio: String)

@Serializable
data class OcrEvidence(val id: Long, val fileName: String, val contentType: String, val sha256: String, val sizeBytes: Int)

@Serializable
data class OcrDocument(
    val documentId: String,
    val folio: String,
    val status: String,
    val version: Int,
    val payload: OcrPayload,
    val evidence: List<OcrEvidence>,
    val createdAt: String,
    val reviewedAt: String?,
)

class OcrService(
    private val dataSource: DataSource,
    private val audit: AuditRepository,
    private val clock: () -> Instant,
    private val cipher: CitationCipher,
) {
    internal fun applyOperation(connection: Connection, caller: AuthContext, op: SyncOperation, documentId: String): FieldDocumentReceipt =
        when (op.action) {
            SyncAction.CREATE -> create(connection, caller, op, documentId)
            SyncAction.CLOSE -> close(connection, caller, op, documentId)
            else -> throw badRequest("SYNC_OPERATION_UNSUPPORTED", "La transcripción admite alta y cierre.")
        }

    private fun create(connection: Connection, caller: AuthContext, op: SyncOperation, documentId: String): FieldDocumentReceipt {
        val payload = fieldDocumentJson.decodeFromString<OcrPayload>(op.payload).validated()
        val link = connection.resolveLink(payload.linkDocumentId, payload.linkFolio, lock = true)
        val normalized = payload.copy(linkDocumentId = link?.documentId, linkFolio = link?.folio)
        requireAvailableDocumentId(connection, documentId)
        val folio = "OCR-$documentId"
        connection.update(
            "INSERT INTO ocr_documents (document_id, folio, owner_id, device_key, status, version, payload, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(documentId, folio, caller.user.id, deviceKey(caller), DRAFT, 1,
                cipher.seal(scope(documentId, "payload"), fieldDocumentJson.encodeToString(normalized)), now()),
        )
        return FieldDocumentReceipt(documentId, folio, "DEFINITIVO", 1)
    }

    private fun close(connection: Connection, caller: AuthContext, op: SyncOperation, documentId: String): FieldDocumentReceipt {
        val document = connection.owned(caller, documentId, write = true, lock = true)
        requireVersion(op, document.version, document.status)
        if (document.status != DRAFT) throw conflict("OCR_ALREADY_CLOSED", "La transcripción ya fue cerrada.")
        val payload = document.payload
        val artifacts = connection.artifacts(documentId).associate { it.fileName to it.sha256 }
        if (payload.manifest() != artifacts) {
            throw conflict("OCR_EVIDENCE_REQUIRED", "Cada página debe tener su imagen original y su imagen procesada verificadas.")
        }
        val link = connection.resolveLink(payload.linkDocumentId, null, lock = true)
        val normalized = payload.copy(linkFolio = link?.folio)
        val corrections = JsonArray(payload.pages.filter { it.rawText != it.correctedText }.map { page ->
            buildJsonObject {
                put("pageId", page.id)
                put("before", page.rawText)
                put("after", page.correctedText)
            }
        })
        val encryptedCorrections = cipher.seal(scope(documentId, "corrections/2"), corrections.toString())
        val timestamp = now()
        connection.update(
            "UPDATE ocr_documents SET status = ?, version = ?, payload = ?, corrections = ?, reviewed_at = ? WHERE document_id = ?",
            listOf(CLOSED, 2, cipher.seal(scope(documentId, "payload"), fieldDocumentJson.encodeToString(normalized)),
                encryptedCorrections, timestamp, documentId),
        )
        audit.enqueue(connection, userId = caller.user.username, role = caller.user.role.name, action = "OCR_REVIEWED",
            module = TYPE, objectRef = documentId, origin = "OFFLINE", deviceId = caller.session.deviceId,
            appVersion = caller.session.appVersion, timestamp = timestamp, detailsJson = buildJsonObject {
                link?.let { put("linkDocumentId", it.documentId); put("linkFolio", it.folio) }
                put("folio", document.folio)
                put("pages", payload.pages.size)
                put("methods", JsonArray(payload.pages.mapNotNull(OcrPage::method).distinct().map(::JsonPrimitive)))
                put("incompletePages", payload.pages.count { it.status == "INCOMPLETE" })
                put("lowQualityPages", payload.pages.count { it.qualityLow || it.status == "LOW_QUALITY" })
                put("correctedPages", corrections.size)
                put("correctionsSha256", Tokens.sha256(encryptedCorrections))
            }.toString())
        return FieldDocumentReceipt(documentId, document.folio, "DEFINITIVO", 2)
    }

    fun lookupLink(caller: AuthContext, reference: String): OcrLink {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val key = reference.trim().takeIf { it.length in 1..48 }
            ?: throw badRequest(ErrorCode.VALIDATION_ERROR, "Indique un folio o ID de inspección válido.")
        val documentId = canonicalUuid(key)
        return dataSource.connection.use { connection ->
            checkNotNull(connection.resolveLink(documentId, if (documentId == null) key else null))
        }
    }

    fun detail(caller: AuthContext, documentId: String): OcrDocument = dataSource.connection.use { connection ->
        val id = canonicalUuid(documentId) ?: missingDocument()
        val row = connection.owned(caller, id)
        row.copy(evidence = connection.artifacts(id))
    }

    fun evidenceBytes(caller: AuthContext, documentId: String, id: Long): Pair<String, ByteArray> = dataSource.connection.use { connection ->
        val document = canonicalUuid(documentId) ?: missingDocument()
        connection.owned(caller, document)
        connection.query("SELECT content_type, evidence_id, bytes FROM ocr_evidence WHERE document_id = ? AND id = ?",
            listOf(document, id)) {
            it.getString("content_type") to cipher.open(scope(document, "evidence/${it.getString("evidence_id")}"), it.getBytes("bytes"))
        }.singleOrNull() ?: throw notFound(ErrorCode.EVIDENCE_NOT_FOUND, "La imagen de la transcripción no existe.")
    }

    internal fun assertVisible(caller: AuthContext, documentId: String) {
        dataSource.connection.use { it.owned(caller, documentId, write = true) }
    }

    internal fun checkArtifact(caller: AuthContext, documentId: String, evidenceId: String, name: String, type: String, sha256: String) {
        dataSource.connection.use { connection ->
            val document = connection.owned(caller, documentId, write = true)
            validateArtifact(document, name, type, sha256)
            val existing = connection.query(
                "SELECT evidence_id, file_name FROM ocr_evidence WHERE document_id = ? AND (evidence_id = ? OR file_name = ?)",
                listOf(documentId, evidenceId, name),
            ) { it.getString(1) to it.getString(2) }
            if (existing.any { it != (evidenceId to name) }) {
                throw conflict("OCR_EVIDENCE_DUPLICATE", "La página ya tiene esta imagen o el identificador está en uso.")
            }
            if (existing.isEmpty() && document.status != DRAFT) {
                throw conflict("OCR_ALREADY_CLOSED", "La transcripción ya fue cerrada.")
            }
        }
    }

    internal fun addEvidence(
        caller: AuthContext, documentId: String, evidenceId: String, name: String, contentType: String,
        capturedAt: String?, bytes: ByteArray, sha256: String, recordApplied: (Connection, Long, Int) -> Unit,
    ) = dataSource.inTransaction { connection ->
        val document = connection.owned(caller, documentId, write = true, lock = true)
        validateArtifact(document, name, contentType, sha256)
        if (document.status != DRAFT) throw conflict("OCR_ALREADY_CLOSED", "La transcripción ya fue cerrada.")
        if (connection.query("SELECT 1 FROM ocr_evidence WHERE document_id = ? AND (evidence_id = ? OR file_name = ?)",
                listOf(documentId, evidenceId, name)) { true }.isNotEmpty()) {
            throw conflict("OCR_EVIDENCE_DUPLICATE", "La página ya tiene esta imagen.")
        }
        val id = connection.insertReturningId(
            "INSERT INTO ocr_evidence (document_id, evidence_id, file_name, content_type, size_bytes, sha256, captured_at, bytes) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(documentId, evidenceId, name, contentType, bytes.size, sha256, capturedAt ?: now(),
                cipher.seal(scope(documentId, "evidence/$evidenceId"), bytes)),
        )
        recordApplied(connection, id, document.version)
    }

    internal fun protectChunk(documentId: String, evidenceId: String, index: Int, bytes: ByteArray): ByteArray =
        cipher.seal(scope(documentId, "chunk/$evidenceId/$index"), bytes)

    internal fun openChunk(documentId: String, evidenceId: String, index: Int, bytes: ByteArray): ByteArray =
        cipher.open(scope(documentId, "chunk/$evidenceId/$index"), bytes)

    private fun Connection.owned(caller: AuthContext, documentId: String, write: Boolean = false, lock: Boolean = false): OcrDocument {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        return query("SELECT * FROM ocr_documents WHERE document_id = ? AND owner_id = ?" + if (lock) " FOR UPDATE" else "",
            listOf(documentId, caller.user.id)) {
            if (write && it.getString("device_key") != deviceKey(caller)) {
                throw forbidden("SYNC_DEVICE_MISMATCH", "La transcripción pertenece a otro dispositivo.")
            }
            OcrDocument(documentId, it.getString("folio"), it.getString("status"), it.getInt("version"),
                fieldDocumentJson.decodeFromString(cipher.open(scope(documentId, "payload"), it.getString("payload"))),
                emptyList(), it.getString("created_at"), it.getString("reviewed_at"))
        }.singleOrNull() ?: missingDocument()
    }

    private fun Connection.resolveLink(documentId: String?, folio: String?, lock: Boolean = false): OcrLink? {
        if (documentId == null && folio == null) return null
        val suffix = if (lock) " FOR UPDATE" else ""
        val candidates = query(
            "SELECT document_id, folio FROM inspections WHERE document_type = 'INSPECCION' AND status IN ('BORRADOR', 'SINCRONIZADO') AND " +
                (if (documentId != null) "document_id = ?" else "folio = ?") + suffix,
            listOf(documentId ?: folio?.uppercase()),
        ) { OcrLink(it.getString("document_id"), it.getString("folio")) }
        val link = candidates.singleOrNull() ?: throw notFound("OCR_LINK_NOT_FOUND", "No existe una inspección vigente con esa referencia.")
        if (documentId != null && folio != null && !link.folio.equals(folio, ignoreCase = true)) {
            val remapped = query("SELECT 1 FROM folio_remaps WHERE document_type = 'INSPECCION' AND document_id = ? AND local_folio = ?",
                listOf(documentId, folio.uppercase())) { true }.isNotEmpty()
            if (!remapped) throw badRequest("OCR_LINK_MISMATCH", "El folio y el ID corresponden a inspecciones distintas.")
        }
        return link
    }

    private fun Connection.artifacts(documentId: String): List<OcrEvidence> = query(
        "SELECT id, file_name, content_type, sha256, size_bytes FROM ocr_evidence WHERE document_id = ? ORDER BY id", listOf(documentId),
    ) { OcrEvidence(it.getLong(1), it.getString(2), it.getString(3), it.getString(4), it.getInt(5)) }

    private fun OcrPayload.validated(): OcrPayload {
        if (!reviewed) throw badRequest("OCR_REVIEW_REQUIRED", "Confirme la revisión de la transcripción antes de guardarla.")
        if ((title?.length ?: 0) > 200 || fields.size > 40 || fields.any { (key, value) -> key.isBlank() || key.length > 80 || value.length > 2000 }) {
            invalid("El título o los campos de la transcripción superan el tamaño permitido.")
        }
        if (pages.size !in 1..12) invalid("Agregue entre 1 y 12 páginas.")
        val validatedPages = pages.map { page ->
            val id = canonicalUuid(page.id) ?: invalid("Una página tiene un ID inválido.")
            if (!SHA256.matches(page.originalSha256) || !SHA256.matches(page.processedSha256)) invalid("Una página tiene un hash de imagen inválido.")
            if (page.status !in STATUSES || (page.method != null && page.method !in METHODS)) invalid("El estado o método de una página no es válido.")
            if (page.lowConfidence.any { it.text.isBlank() || (it.confidence != null && it.confidence !in 0.0..1.0) }) invalid("Un segmento de baja confianza no es válido.")
            page.copy(id = id, originalSha256 = page.originalSha256.lowercase(), processedSha256 = page.processedSha256.lowercase())
        }
        if (validatedPages.distinctBy(OcrPage::id).size != validatedPages.size) invalid("Una página se repite en la transcripción.")
        val linkId = linkDocumentId?.let { canonicalUuid(it.trim()) ?: invalid("El ID de la inspección vinculada no es válido.") }
        val folio = linkFolio?.trim()?.takeIf(String::isNotEmpty)
        if ((folio?.length ?: 0) > 48) invalid("El folio de la inspección vinculada no es válido.")
        return copy(pages = validatedPages, linkDocumentId = linkId, linkFolio = folio)
    }

    private fun OcrPayload.manifest(): Map<String, String> = buildMap {
        pages.forEach { page ->
            put("${page.id}-original.jpg", page.originalSha256)
            put("${page.id}-processed.jpg", page.processedSha256)
        }
    }

    private fun validateArtifact(document: OcrDocument, name: String, type: String, sha256: String) {
        if (type != "image/jpeg" || document.payload.manifest()[name] != sha256.lowercase()) {
            throw badRequest("OCR_EVIDENCE_MISMATCH", "La imagen no coincide con una página y su hash declarado.")
        }
    }

    private fun now() = Time.format(clock())
    private fun deviceKey(caller: AuthContext) = Tokens.sha256(caller.session.deviceId)
    private fun scope(documentId: String, artifact: String) = "smfi-ocr/v1/$documentId/$artifact"
    private fun invalid(message: String): Nothing = throw badRequest(ErrorCode.VALIDATION_ERROR, message)
    private fun missingDocument(): Nothing = throw notFound("OCR_NOT_FOUND", "La transcripción no existe.")

    companion object {
        const val TYPE = "TRANSCRIPCION"
        private const val DRAFT = "BORRADOR"
        private const val CLOSED = "SINCRONIZADO"
        private val SHA256 = Regex("[a-fA-F0-9]{64}")
        private val STATUSES = setOf("COMPLETE", "INCOMPLETE", "LOW_QUALITY")
        private val METHODS = setOf("ON_DEVICE", "REMOTE", "MANUAL")

        private fun canonicalUuid(value: String): String? = runCatching { UUID.fromString(value).toString() }
            .getOrNull()?.takeIf { it.equals(value, ignoreCase = true) }
    }
}
