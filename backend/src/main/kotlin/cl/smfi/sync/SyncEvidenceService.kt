package cl.smfi.sync

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.capture.CaptureService
import cl.smfi.citation.CitationService
import cl.smfi.cometido.CometidoRules
import cl.smfi.cometido.CometidoService
import cl.smfi.entity.Inspection
import cl.smfi.entity.Role
import cl.smfi.error.ApiException
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.conflict
import cl.smfi.error.forbidden
import cl.smfi.error.notFound
import cl.smfi.inspection.EvidenceInput
import cl.smfi.inspection.InspectionRules
import cl.smfi.inspection.InspectionService
import cl.smfi.landing.LandingService
import cl.smfi.ocr.OcrService
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.isDuplicateKey
import cl.smfi.repository.query
import cl.smfi.repository.update
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.SQLException
import java.sql.Connection
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource

class SyncEvidenceService(
    private val dataSource: DataSource,
    private val inspections: InspectionService,
    private val audit: AuditRepository,
    private val clock: () -> Instant,
    private val cometidos: CometidoService,
    private val landings: LandingService,
    private val captures: CaptureService,
    private val citations: CitationService,
    private val ocr: OcrService,
) {
    private data class AppliedEvidence(val id: Long, val serverVersion: Int?, val fileSha256: String)

    private fun now(): String = Time.format(clock())


    fun receiveChunk(context: AuthContext, request: EvidenceChunkRequest): EvidenceChunkResponse {
        val entityType = entityType(request.entityType)
        authorizeRole(context, entityType)
        if (!request.deviceId.isNullOrBlank() && request.deviceId != context.session.deviceId) {
            field("deviceId", "El dispositivo del fragmento debe coincidir con el de la sesión.")
        }
        val documentId = canonicalUuid(request.documentId) ?: field("documentId", "El documento no es un UUID válido.")
        val evidenceId = canonicalUuid(request.evidenceId) ?: field("evidenceId", "La evidencia no es un UUID válido.")
        if (request.totalChunks !in 1..MAX_CHUNKS) {
            field("totalChunks", "El total de fragmentos debe estar entre 1 y $MAX_CHUNKS.")
        }
        if (request.chunkIndex !in 0 until request.totalChunks) {
            field("chunkIndex", "El índice del fragmento debe estar entre 0 y ${request.totalChunks - 1}.")
        }
        val contentType = request.contentType.trim().lowercase()
        if (contentType !in ALLOWED_TYPES && !(entityType == CitationService.TYPE && contentType == "application/pdf")) {
            field("contentType", "El tipo de archivo no es compatible.")
        }
        if (request.fileName.trim().length > MAX_FILE_NAME) {
            field("fileName", "El nombre del archivo no puede superar $MAX_FILE_NAME caracteres.")
        }
        val capturedAt = request.capturedAt?.trim()?.takeIf { it.isNotEmpty() }?.let {
            InspectionRules.normalizarMarcaTiempo(it) ?: field("capturedAt", "La fecha de captura no es una marca de tiempo ISO-8601 válida.")
        }
        if (request.contentBase64.length > MAX_CHUNK_BASE64_CHARS) {
            throw badRequest(
                ErrorCode.EVIDENCE_TOO_LARGE,
                "El fragmento supera el máximo de 256 KB.",
                mapOf("field" to "contentBase64", "base64Chars" to request.contentBase64.length),
            )
        }
        val bytes = decode(request.contentBase64)
        if (bytes.size > MAX_CHUNK_BYTES) {
            throw badRequest(
                ErrorCode.EVIDENCE_TOO_LARGE,
                "El fragmento supera el máximo de 256 KB.",
                mapOf("field" to "contentBase64", "sizeBytes" to bytes.size),
            )
        }
        if (!Tokens.sha256(bytes).equals(request.chunkSha256.trim(), ignoreCase = true)) {
            field("chunkSha256", "El hash del fragmento no coincide con su contenido.")
        }

        val deviceKey = Tokens.sha256(context.session.deviceId)
        val inspection = if (entityType == OcrService.TYPE) {
            ocr.checkArtifact(context, documentId, evidenceId, request.fileName.trim(), contentType, request.fileSha256.trim())
            null
        } else {
            val visible = assertVisible(context, entityType, documentId)
            if (entityType == INSPECTION || context.user.role != Role.ADMINISTRADOR) requireDocumentOwner(dataSource, context, documentId)
            visible
        }
        val storageDocumentId = evidenceStorageKey(entityType, documentId)
        appliedEvidence(context.user.id, deviceKey, storageDocumentId, evidenceId)?.let { receipt ->
            return replay(request, documentId, evidenceId, receipt)
        }

        val storedHash = dataSource.query(
            "SELECT chunk_sha256, total_chunks FROM sync_evidence_chunks WHERE user_id = ? AND device_key = ? AND document_id = ? " +
                "AND evidence_id = ? AND chunk_index = ?",
            listOf(context.user.id, deviceKey, storageDocumentId, evidenceId, request.chunkIndex),
        ) { it.getString("chunk_sha256") to it.getInt("total_chunks") }.firstOrNull()
        if (storedHash != null) {
            val (existingHash, existingTotalChunks) = storedHash
            if (!existingHash.equals(request.chunkSha256.trim(), ignoreCase = true)) {
                throw conflict("CHUNK_CONFLICT", "El fragmento ${request.chunkIndex} ya se recibió con otro contenido.")
            }
            if (request.totalChunks != existingTotalChunks) {
                throw conflict("TOTAL_CHUNKS_MISMATCH", "El total de fragmentos declarado ($existingTotalChunks) no coincide con el actual (${request.totalChunks}).")
            }
            val received = receivedChunks(context.user.id, deviceKey, storageDocumentId, evidenceId)
            return if (received.size < request.totalChunks) {
                ack(request, documentId, evidenceId, replay = true, receivedChunks = received.size)
            } else {
                apply(context, deviceKey, entityType, inspection, request, documentId, evidenceId, capturedAt, contentType)
            }
        }

        dataSource.update(
            "INSERT INTO sync_evidence_chunks (user_id, device_key, document_id, evidence_id, chunk_index, " +
                "chunk_sha256, total_chunks, bytes, received_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(
                context.user.id, deviceKey, storageDocumentId, evidenceId, request.chunkIndex,
                request.chunkSha256.trim().lowercase(), request.totalChunks,
                when (entityType) {
                    CitationService.TYPE -> citations.protectEvidenceChunk(documentId, evidenceId, request.chunkIndex, bytes)
                    OcrService.TYPE -> ocr.protectChunk(documentId, evidenceId, request.chunkIndex, bytes)
                    else -> bytes
                },
                now(),
            ),
        )
        val received = receivedChunks(context.user.id, deviceKey, storageDocumentId, evidenceId)
        return if (received.size < request.totalChunks) {
            ack(request, documentId, evidenceId, replay = false, receivedChunks = received.size)
        } else {
            apply(context, deviceKey, entityType, inspection, request, documentId, evidenceId, capturedAt, contentType)
        }
    }

    fun status(context: AuthContext, documentId: String, evidenceId: String, rawEntityType: String? = null): EvidenceStatusResponse {
        val entityType = entityType(rawEntityType)
        authorizeRole(context, entityType)
        val document = canonicalUuid(documentId) ?: field("documentId", "El documento no es un UUID válido.")
        val evidence = canonicalUuid(evidenceId) ?: field("evidenceId", "La evidencia no es un UUID válido.")
        assertVisible(context, entityType, document)
        val deviceKey = Tokens.sha256(context.session.deviceId)
        val storageDocumentId = evidenceStorageKey(entityType, document)
        val received = receivedChunks(context.user.id, deviceKey, storageDocumentId, evidence)
        val applied = appliedEvidence(context.user.id, deviceKey, storageDocumentId, evidence)
        val totalChunks = dataSource.query(
            "SELECT MAX(total_chunks) FROM sync_evidence_chunks WHERE user_id = ? AND device_key = ? AND document_id = ? " +
                "AND evidence_id = ?",
            listOf(context.user.id, deviceKey, storageDocumentId, evidence),
        ) { it.getInt(1) }.firstOrNull() ?: 0
        val missing = if (applied != null) emptyList() else (0 until totalChunks).filter { it !in received }
        return EvidenceStatusResponse(
            documentId = document,
            evidenceId = evidence,
            totalChunks = totalChunks,
            received = received,
            missing = missing,
            complete = applied != null || (totalChunks > 0 && missing.isEmpty()),
            serverEvidenceId = applied?.id,
            serverVersion = applied?.serverVersion,
        )
    }


    private fun apply(
        context: AuthContext,
        deviceKey: String,
        entityType: String,
        inspection: Inspection?,
        request: EvidenceChunkRequest,
        documentId: String,
        evidenceId: String,
        capturedAt: String?,
        contentType: String,
    ): EvidenceChunkResponse {
        val storageDocumentId = evidenceStorageKey(entityType, documentId)
        appliedEvidence(context.user.id, deviceKey, storageDocumentId, evidenceId)?.let { receipt ->
            return replay(request, documentId, evidenceId, receipt)
        }
        val assembled = assemble(context.user.id, deviceKey, documentId, evidenceId, entityType)
        if (!Tokens.sha256(assembled).equals(request.fileSha256.trim(), ignoreCase = true)) {
            appliedEvidence(context.user.id, deviceKey, storageDocumentId, evidenceId)?.let { receipt ->
                return replay(request, documentId, evidenceId, receipt)
            }
            discardChunks(context.user.id, deviceKey, storageDocumentId, evidenceId)
            throw conflict("EVIDENCE_HASH_MISMATCH", "El hash del archivo ensamblado no coincide con fileSha256; se descartaron los fragmentos.")
        }
        val fileName = request.fileName.trim()
        val fileHash = Tokens.sha256(assembled)
        if (entityType != INSPECTION) {
            if (assembled.size > CometidoRules.MAX_EVIDENCE_BYTES) {
                throw badRequest(ErrorCode.EVIDENCE_TOO_LARGE, "La imagen supera el máximo de 500 KB.")
            }
            val valid = if (contentType == "application/pdf") assembled.size >= 5 &&
                assembled.copyOf(5).contentEquals("%PDF-".toByteArray()) else inspections.matchesImageMagic(assembled, contentType)
            if (!valid) {
                throw badRequest(ErrorCode.EVIDENCE_INVALID_TYPE, "Los bytes recibidos no corresponden al tipo declarado.")
            }
        }
        var applied: AppliedEvidence? = null
        try {
            val recordApplied: (Connection, Long, Int) -> Unit = { connection, id, version ->
                connection.update(
                    "INSERT INTO sync_applied_evidence (user_id, device_key, document_id, evidence_id, " +
                        "server_evidence_id, file_sha256, size_bytes, applied_at, server_version) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    listOf(
                        context.user.id, deviceKey, storageDocumentId, evidenceId, id,
                        fileHash, assembled.size, now(), version,
                    ),
                )
                connection.update(
                    "DELETE FROM sync_evidence_chunks WHERE user_id = ? AND device_key = ? AND document_id = ? AND evidence_id = ?",
                    listOf(context.user.id, deviceKey, storageDocumentId, evidenceId),
                )
                audit.enqueue(
                    connection,
                    userId = context.user.username,
                    role = context.user.role.name,
                    action = "SYNC_EVIDENCE_APPLIED",
                    module = MODULE,
                    objectRef = "documento $documentId evidencia $id".take(100),
                    origin = "OFFLINE",
                    deviceId = context.session.deviceId,
                    appVersion = context.session.appVersion,
                    timestamp = now(),
                    detailsJson = buildJsonObject {
                        put("documentId", documentId)
                        put("documentType", entityType)
                        put("evidenceId", id)
                    }.toString(),
                )
                applied = AppliedEvidence(id, version, fileHash)
            }
            when (entityType) {
                INSPECTION -> {
                    val input = EvidenceInput(fileName, contentType, Base64.getEncoder().encodeToString(assembled), capturedAt)
                    inspections.addEvidence(context, checkNotNull(inspection).id, input, recordApplied = { connection, evidence, version ->
                        recordApplied(connection, evidence.id, version)
                    })
                }
                CometidoRules.DOCUMENT_TYPE -> cometidos.addSyncedEvidence(
                    context, documentId, fileName, contentType, capturedAt, assembled, fileHash, recordApplied,
                )
                CaptureService.TYPE -> captures.addEvidence(
                    context, documentId, fileName, contentType, capturedAt, assembled, fileHash, request.reason, recordApplied,
                )
                CitationService.TYPE -> citations.addEvidence(
                    context, documentId, fileName, contentType, capturedAt, assembled, fileHash, recordApplied,
                )
                OcrService.TYPE -> ocr.addEvidence(
                    context, documentId, evidenceId, fileName, contentType, capturedAt, assembled, fileHash, recordApplied,
                )
                else -> landings.addEvidence(
                    context, documentId, fileName, contentType, capturedAt, assembled, fileHash, request.reason, recordApplied,
                )
            }
        } catch (error: ApiException) {
            appliedEvidence(context.user.id, deviceKey, storageDocumentId, evidenceId)?.let { receipt ->
                return replay(request, documentId, evidenceId, receipt)
            }
            throw error
        } catch (error: SQLException) {
            if (error.isDuplicateKey()) {
                appliedEvidence(context.user.id, deviceKey, storageDocumentId, evidenceId)?.let { receipt ->
                    return replay(request, documentId, evidenceId, receipt)
                }
            }
            throw error
        } catch (error: IllegalStateException) {
            appliedEvidence(context.user.id, deviceKey, storageDocumentId, evidenceId)?.let { receipt ->
                return replay(request, documentId, evidenceId, receipt)
            }
            throw conflict(ErrorCode.EVIDENCE_LIMIT, error.message.orEmpty())
        }
        audit.flushOutbox()
        return ack(request, documentId, evidenceId, replay = false, receivedChunks = request.totalChunks, receipt = checkNotNull(applied))
    }

    private fun replay(request: EvidenceChunkRequest, documentId: String, evidenceId: String, receipt: AppliedEvidence): EvidenceChunkResponse {
        if (!receipt.fileSha256.equals(request.fileSha256.trim(), ignoreCase = true)) {
            throw conflict("EVIDENCE_HASH_MISMATCH", "La evidencia ya se aplicó con otro hash de archivo.")
        }
        return ack(request, documentId, evidenceId, replay = true, receivedChunks = request.totalChunks, receipt = receipt)
    }

    private fun assemble(userId: Long, deviceKey: String, documentId: String, evidenceId: String, entityType: String): ByteArray {
        val chunks = dataSource.query(
            "SELECT bytes, chunk_index FROM sync_evidence_chunks WHERE user_id = ? AND device_key = ? AND document_id = ? " +
                "AND evidence_id = ? ORDER BY chunk_index",
            listOf(userId, deviceKey, evidenceStorageKey(entityType, documentId), evidenceId),
        ) {
            val bytes = it.getBytes("bytes")
            when (entityType) {
                CitationService.TYPE -> citations.openEvidenceChunk(documentId, evidenceId, it.getInt("chunk_index"), bytes)
                OcrService.TYPE -> ocr.openChunk(documentId, evidenceId, it.getInt("chunk_index"), bytes)
                else -> bytes
            }
        }
        val total = chunks.sumOf { it.size }
        val assembled = ByteArray(total)
        var offset = 0
        chunks.forEach { assembled.let { out -> System.arraycopy(it, 0, out, offset, it.size) }; offset += it.size }
        return assembled
    }

    private fun ack(
        request: EvidenceChunkRequest,
        documentId: String,
        evidenceId: String,
        replay: Boolean,
        receivedChunks: Int,
        receipt: AppliedEvidence? = null,
    ) = EvidenceChunkResponse(
        documentId = documentId,
        evidenceId = evidenceId,
        chunkIndex = request.chunkIndex,
        received = true,
        replay = replay,
        receivedChunks = receivedChunks,
        totalChunks = request.totalChunks,
        complete = receipt != null,
        serverEvidenceId = receipt?.id,
        serverVersion = receipt?.serverVersion,
    )


    private fun assertVisible(context: AuthContext, entityType: String, documentId: String): Inspection? =
        when (entityType) {
            INSPECTION -> inspections.findByDocumentId(context, documentId)
                ?: throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe en el servidor.")
            CometidoRules.DOCUMENT_TYPE -> { cometidos.assertVisible(context, documentId); null }
            CaptureService.TYPE -> { captures.assertVisible(context, documentId); null }
            CitationService.TYPE -> { citations.assertVisible(context, documentId); null }
            OcrService.TYPE -> { ocr.assertVisible(context, documentId); null }
            else -> { landings.assertVisible(context, documentId); null }
        }

    private fun authorizeRole(context: AuthContext, entityType: String) {
        if (entityType == INSPECTION || entityType == CaptureService.TYPE) context.requireRole(Role.FISCALIZADOR)
        else context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
    }

    private fun entityType(raw: String?): String = when (raw) {
        null, INSPECTION -> INSPECTION
        CometidoRules.DOCUMENT_TYPE -> CometidoRules.DOCUMENT_TYPE
        LandingService.TYPE, "DESEMBARQUE" -> LandingService.TYPE
        CaptureService.TYPE, CitationService.TYPE, OcrService.TYPE -> raw
        else -> field("entityType", "Tipo de documento no compatible.")
    }

    private fun evidenceStorageKey(entityType: String, documentId: String): String =
        if (entityType == OcrService.TYPE) documentId.replaceFirst('-', '_') else documentId

    private fun receivedChunks(userId: Long, deviceKey: String, documentId: String, evidenceId: String): List<Int> =
        dataSource.query(
            "SELECT chunk_index FROM sync_evidence_chunks WHERE user_id = ? AND device_key = ? AND document_id = ? " +
                "AND evidence_id = ? ORDER BY chunk_index",
            listOf(userId, deviceKey, documentId, evidenceId),
        ) { it.getInt("chunk_index") }

    private fun appliedEvidence(userId: Long, deviceKey: String, documentId: String, evidenceId: String): AppliedEvidence? =
        dataSource.query(
            "SELECT server_evidence_id, server_version, file_sha256 FROM sync_applied_evidence WHERE user_id = ? AND device_key = ? AND document_id = ? " +
                "AND evidence_id = ?",
            listOf(userId, deviceKey, documentId, evidenceId),
        ) {
            AppliedEvidence(it.getLong("server_evidence_id"), (it.getObject("server_version") as? Number)?.toInt(), it.getString("file_sha256"))
        }.firstOrNull()

    private fun discardChunks(userId: Long, deviceKey: String, documentId: String, evidenceId: String) {
        dataSource.update(
            "DELETE FROM sync_evidence_chunks WHERE user_id = ? AND device_key = ? AND document_id = ? AND evidence_id = ?",
            listOf(userId, deviceKey, documentId, evidenceId),
        )
    }

    fun cleanupOrphanChunks(maxAgeHours: Int = 24): Int {
        val cutoff = Time.format(clock().minusSeconds(maxAgeHours.toLong() * 3600))
        data class OrphanGroup(
            val userId: Long,
            val deviceKey: String,
            val documentId: String,
            val evidenceId: String,
        )
        val orphanGroups = dataSource.query(
            "SELECT user_id, device_key, document_id, evidence_id FROM sync_evidence_chunks sec " +
                "WHERE received_at < ? " +
                "AND NOT EXISTS (SELECT 1 FROM sync_applied_evidence sae " +
                    "WHERE sae.user_id = sec.user_id AND sae.device_key = sec.device_key " +
                    "AND sae.document_id = sec.document_id AND sae.evidence_id = sec.evidence_id) " +
                "GROUP BY user_id, device_key, document_id, evidence_id",
            listOf(cutoff),
        ) { OrphanGroup(it.getLong("user_id"), it.getString("device_key"), it.getString("document_id"), it.getString("evidence_id")) }

        orphanGroups.forEach { group ->
            discardChunks(group.userId, group.deviceKey, group.documentId, group.evidenceId)
        }
        return orphanGroups.size
    }

    private fun decode(value: String): ByteArray {
        val payload = value.substringAfter("base64,", value).trim()
        return try {
            Base64.getDecoder().decode(payload)
        } catch (_: IllegalArgumentException) {
            field("contentBase64", "El fragmento no es base64 válido.")
        }
    }

    private fun field(name: String, message: String): Nothing =
        throw badRequest(ErrorCode.VALIDATION_ERROR, message, mapOf("field" to name))

    private fun canonicalUuid(value: String): String? {
        if (value.length != 36) return null
        return try {
            UUID.fromString(value).toString().takeIf { it.equals(value, ignoreCase = true) }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val MODULE = "SINCRONIZACION"
        const val INSPECTION = "INSPECCION"
        const val MAX_CHUNKS = 8
        const val MAX_CHUNK_BYTES = 262_144
        const val MAX_FILE_NAME = 120

        const val MAX_CHUNK_BASE64_CHARS = 349_528
        val ALLOWED_TYPES = setOf("image/jpeg", "image/png")
    }
}
