package cl.smfi.data.repository

import androidx.room.withTransaction
import cl.smfi.data.api.isFieldReport
import cl.smfi.data.api.ApiClient
import cl.smfi.data.api.InspectionApi
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.api.InspectionResponse
import cl.smfi.data.api.InspectionListResponse
import cl.smfi.data.api.InspectionMetadataResponse
import cl.smfi.data.api.InspectionEvidenceRequest
import cl.smfi.data.api.InspectionEvidenceResponse
import cl.smfi.data.api.ArchiveInspectionRequest
import cl.smfi.data.crypto.KeystoreCipher
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.db.InspectionCacheEntity
import cl.smfi.data.db.InspectionEditEntity
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.db.InspectionDraftEntity
import cl.smfi.data.db.InspectionEvidenceLocalEntity
import cl.smfi.data.db.SyncQueueEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

class InspectionRepository(
    private val database: SmfiDatabase,
    private val api: InspectionApi,
    private val apiClient: ApiClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val clock: () -> Instant = Instant::now,
    private val cipher: KeystoreCipher? = null,
) {

    private fun now(): String = clock().toString()
    private fun sha256(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }
    private fun sha256(input: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(input)
            .joinToString("") { "%02x".format(it) }


    suspend fun createDraft(
        userId: Long,
        deviceId: String,
        request: InspectionRequest,
        operationId: String = UUID.randomUUID().toString(),
        folio: String = "",
        folioStatus: String = "PROVISIONAL",
        status: String = "BORRADOR",
    ): InspectionDraftEntity {
        val documentId = request.documentId?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        val payloadJson = json.encodeToString(request.copy(documentId = documentId))
        val checksum = sha256(payloadJson)
        val timestamp = now()

        val draft = InspectionDraftEntity(
            documentId = documentId,
            operationId = operationId,
            userId = userId,
            deviceId = deviceId,
            folio = folio,
            folioStatus = folioStatus,
            documentType = request.documentType,
            status = status,
            version = 1,
            payloadJson = payloadJson,
            payloadChecksum = checksum,
            createdAt = timestamp,
            updatedAt = timestamp,
        )

        val id = database.inspectionDraftDao().insert(draft)
        return draft.copy(id = id)
    }

    suspend fun updateDraftPayload(
        draftId: Long,
        request: InspectionRequest,
        status: String = "BORRADOR",
    ): Boolean {
        val documentId = request.documentId?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("documentId requerido")
        val payloadJson = json.encodeToString(request.copy(documentId = documentId))
        val checksum = sha256(payloadJson)
        val timestamp = now()
        val rows = database.inspectionDraftDao().updatePayload(draftId, payloadJson, checksum, timestamp, status)
        return rows > 0
    }

    suspend fun saveDraft(
        draftId: Long,
        request: InspectionRequest,
    ): Boolean {
        val documentId = request.documentId?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("documentId requerido")
        val draft = database.inspectionDraftDao().findById(draftId)
            ?: return false
        val sending = database.syncQueueDao().findSendingByDocument(draft.userId, documentId)
        if (sending != null) return false
        val payloadJson = json.encodeToString(request.copy(documentId = documentId))
        val checksum = sha256(payloadJson)
        val timestamp = now()
        val rows = database.inspectionDraftDao().updatePayload(
            draftId, payloadJson, checksum, timestamp, "BORRADOR"
        )
        return rows > 0
    }

    suspend fun autosaveDraft(draftId: Long, request: InspectionRequest): Boolean = database.withTransaction {
        val draft = database.inspectionDraftDao().findById(draftId) ?: return@withTransaction false
        if (draft.status != "BORRADOR" || draft.serverVersion != null ||
            database.syncQueueDao().findByDocument(draft.userId, draft.deviceId, draft.documentId).isNotEmpty()) return@withTransaction false
        val payloadJson = json.encodeToString(request.copy(documentId = draft.documentId))
        database.inspectionDraftDao().updatePayload(draftId, payloadJson, sha256(payloadJson), now(), "BORRADOR") > 0
    }

    suspend fun markReadyAndEnqueueCreate(
        draftId: Long,
        request: InspectionRequest,
    ): Boolean {
        val documentId = request.documentId?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("documentId requerido")
        val payloadJson = json.encodeToString(request.copy(documentId = documentId))
        val checksum = sha256(payloadJson)
        val timestamp = now()

        val draft = database.inspectionDraftDao().findById(draftId)
            ?: throw IllegalArgumentException("Borrador no encontrado: $draftId")

        return database.withTransaction {
            if (database.syncQueueDao().findSendingByDocument(draft.userId, documentId) != null) {
                return@withTransaction false
            }
            val existingCreate = database.syncQueueDao()
                .findByDocumentAndAction(draft.userId, documentId, "CREATE")

            val draftUpdated = database.inspectionDraftDao().updatePayload(
                draftId, payloadJson, checksum, timestamp, "LISTO_PARA_SINCRONIZAR"
            ) > 0
            if (!draftUpdated) return@withTransaction false

            if (existingCreate != null) {
                when (existingCreate.status) {
                    "PENDIENTE" -> {
                        database.syncQueueDao().updatePayload(
                            existingCreate.id, payloadJson, checksum, timestamp
                        )
                    }
                    else -> {
                        val pendingUpdate = database.syncQueueDao()
                            .findPendingUpdateByDocument(draft.userId, documentId)
                        val updateOperationId = when {
                            pendingUpdate?.status == "PENDIENTE" -> {
                                database.syncQueueDao().updatePayload(
                                    pendingUpdate.id, payloadJson, checksum, timestamp
                                )
                                pendingUpdate.operationId
                            }
                            pendingUpdate != null && pendingUpdate.payloadJson == payloadJson &&
                                pendingUpdate.payloadChecksum == checksum -> pendingUpdate.operationId
                            else -> {
                                val newOperationId = UUID.randomUUID().toString()
                                database.syncQueueDao().insert(
                                    SyncQueueEntity(
                                        operationId = newOperationId,
                                        documentId = documentId,
                                        userId = draft.userId,
                                        deviceId = draft.deviceId,
                                        entityType = "INSPECCION",
                                        action = "UPDATE",
                                        baseVersion = null,
                                        payloadJson = payloadJson,
                                        payloadChecksum = checksum,
                                        status = "PENDIENTE",
                                        createdAt = timestamp,
                                        updatedAt = timestamp,
                                        retries = 0,
                                    )
                                )
                                newOperationId
                            }
                        }
                        database.inspectionDraftDao().updateOperationId(draftId, updateOperationId)
                    }
                }
                return@withTransaction true
            }

            val operationId = UUID.randomUUID().toString()
            val syncOp = SyncQueueEntity(
                operationId = operationId,
                documentId = documentId,
                userId = draft.userId,
                deviceId = draft.deviceId,
                entityType = "INSPECCION",
                action = "CREATE",
                baseVersion = 0,
                payloadJson = payloadJson,
                payloadChecksum = checksum,
                status = "PENDIENTE",
                createdAt = timestamp,
                updatedAt = timestamp,
                retries = 0,
            )
            database.syncQueueDao().insert(syncOp)
            database.inspectionDraftDao().updateOperationId(draftId, operationId)
            true
        }
    }

    suspend fun findDraftById(draftId: Long): InspectionDraftEntity? =
        database.inspectionDraftDao().findById(draftId)

    suspend fun findDraftByDocumentId(documentId: String, userId: Long): InspectionDraftEntity? =
        database.inspectionDraftDao().findByDocumentId(documentId, userId)

    suspend fun findDraftByOperationId(operationId: String, userId: Long): InspectionDraftEntity? =
        database.inspectionDraftDao().findByOperationId(operationId, userId)

    suspend fun getAllDrafts(userId: Long): List<InspectionDraftEntity> =
        database.inspectionDraftDao().findAllByUser(userId)

    suspend fun getDraftsByStatuses(userId: Long, statuses: List<String>): List<InspectionDraftEntity> =
        database.inspectionDraftDao().findByStatuses(userId, statuses)

    suspend fun getErrorDrafts(userId: Long): List<InspectionDraftEntity> =
        database.inspectionDraftDao().findErrors(userId)

    suspend fun discardEmptyDrafts(userId: Long, deviceId: String, createdBefore: Instant): Int = database.withTransaction {
        val empty = getAllDrafts(userId).filter { draft ->
            draft.deviceId == deviceId && draft.status == "BORRADOR" && draft.serverVersion == null &&
                Instant.parse(draft.createdAt).isBefore(createdBefore) &&
                (if (isFieldReport(draft.documentType)) draft.payloadJson == "{}"
                    else json.decodeFromString<InspectionRequest>(draft.payloadJson).copy(documentId = null, folio = "") == InspectionRequest()) &&
                database.inspectionEvidenceLocalDao().findByDraftId(draft.id).isEmpty() &&
                database.syncQueueDao().findByDocument(userId, deviceId, draft.documentId).isEmpty()
        }
        val time = now()
        for (draft in empty) {
            database.releaseUnusedInspectionFolio(draft, time)
            database.inspectionDraftDao().delete(draft.id)
        }
        empty.size
    }

    suspend fun deleteDraft(draftId: Long) {
        database.withTransaction {
            val draft = database.inspectionDraftDao().findById(draftId) ?: return@withTransaction
            require(draft.serverVersion == null && database.syncQueueDao().findByDocument(draft.userId, draft.deviceId, draft.documentId)
                .none { it.lastAttemptAt != null }) { "La inspección ya se envió o está pendiente de confirmación." }
            database.releaseUnusedInspectionFolio(draft, now())
            database.syncQueueDao().deleteByDocument(draft.userId, draft.documentId)
            database.inspectionEvidenceLocalDao().deleteByDraftId(draftId)
            database.inspectionDraftDao().delete(draftId)
        }
    }


    suspend fun addLocalEvidence(
        draftId: Long,
        evidenceId: String,
        fileName: String,
        contentType: String,
        sizeBytes: Int,
        sha256: String,
        capturedAt: String,
        contentUri: String,
        replaces: Long? = null,
        reason: String? = null,
    ): InspectionEvidenceLocalEntity = database.withTransaction {
        val timestamp = now()
        val evidence = InspectionEvidenceLocalEntity(
            draftId = draftId,
            evidenceId = evidenceId,
            fileName = fileName,
            contentType = contentType,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            capturedAt = capturedAt,
            contentUri = contentUri,
            status = "PENDIENTE",
            createdAt = timestamp,
            updatedAt = timestamp,
            reason = reason,
        )
        val dao = database.inspectionEvidenceLocalDao()
        if (replaces != null) {
            require(dao.findById(replaces)?.let { it.draftId == draftId && it.status == "ERROR" && it.serverEvidenceId == null } == true) {
                "La foto ya no está pendiente de reemplazo."
            }
            dao.delete(replaces)
        }
        evidence.copy(id = dao.insert(evidence))
    }

    suspend fun getLocalEvidences(draftId: Long): List<InspectionEvidenceLocalEntity> =
        database.inspectionEvidenceLocalDao().findByDraftId(draftId)

    suspend fun getGalleryEvidence(userId: Long): List<InspectionEvidenceLocalEntity> =
        database.inspectionEvidenceLocalDao().findGalleryByUser(userId)

    suspend fun updateEvidenceStatus(
        evidenceId: Long,
        status: String,
        serverEvidenceId: Long? = null,
        uploadedChunks: String = "",
    ): Boolean {
        val timestamp = now()
        val rows = database.inspectionEvidenceLocalDao().updateStatus(evidenceId, status, serverEvidenceId, uploadedChunks, timestamp)
        return rows > 0
    }

    suspend fun updateEvidenceChunks(
        evidenceId: Long,
        chunkIndex: Int,
        totalChunks: Int,
        uploadedChunks: String,
    ): Boolean {
        val timestamp = now()
        val rows = database.inspectionEvidenceLocalDao().updateChunks(evidenceId, chunkIndex, totalChunks, uploadedChunks, timestamp)
        return rows > 0
    }

    suspend fun deleteLocalEvidence(evidenceId: Long): Boolean =
        database.inspectionEvidenceLocalDao().delete(evidenceId) > 0


    suspend fun enqueueSyncOperation(
        userId: Long,
        deviceId: String,
        documentId: String,
        operationId: String,
        action: String,
        baseVersion: Int?,
        payloadJson: String,
    ): SyncQueueEntity {
        val checksum = sha256(payloadJson)
        val timestamp = now()
        val item = SyncQueueEntity(
            operationId = operationId,
            documentId = documentId,
            userId = userId,
            deviceId = deviceId,
            entityType = "INSPECCION",
            action = action,
            baseVersion = baseVersion,
            payloadJson = payloadJson,
            payloadChecksum = checksum,
            status = "PENDIENTE",
            createdAt = timestamp,
            updatedAt = timestamp,
        )
        val id = database.syncQueueDao().insert(item)
        return item.copy(id = id)
    }

    suspend fun getPendingSyncOps(userId: Long): List<SyncQueueEntity> =
        database.syncQueueDao().findPending(userId)

    suspend fun getRetryableSyncOps(userId: Long): List<SyncQueueEntity> =
        database.syncQueueDao().findRetryable(userId)

    suspend fun getAllSyncOps(userId: Long): List<SyncQueueEntity> =
        database.syncQueueDao().findAllByUser(userId)

    suspend fun markSyncing(syncId: Long): Boolean {
        val timestamp = now()
        val rows = database.syncQueueDao().markSyncing(syncId, "EN_SINCRONIZACION", timestamp, timestamp)
        return rows > 0
    }

    suspend fun markSynced(syncId: Long, serverVersion: Int, folio: String?, folioStatus: String?): Boolean {
        val timestamp = now()
        val rows = database.syncQueueDao().markSynced(syncId, timestamp, serverVersion, folio, folioStatus)
        return rows > 0
    }

    suspend fun markError(syncId: Long, code: String, message: String): Boolean {
        val timestamp = now()
        val rows = database.syncQueueDao().markError(syncId, timestamp, code, message, timestamp)
        return rows > 0
    }

    suspend fun markConflict(syncId: Long, serverVersion: Int?, code: String?, message: String?): Boolean {
        val timestamp = now()
        val rows = database.syncQueueDao().markConflict(syncId, timestamp, serverVersion, code, message)
        return rows > 0
    }

    suspend fun markRejected(syncId: Long, code: String?, message: String?): Boolean {
        val timestamp = now()
        val rows = database.syncQueueDao().markRejected(syncId, timestamp, code, message)
        return rows > 0
    }

    suspend fun deleteSyncOp(syncId: Long): Boolean =
        database.syncQueueDao().delete(syncId) > 0

    suspend fun findSyncByOperationId(operationId: String, userId: Long): SyncQueueEntity? =
        database.syncQueueDao().findByOperationId(operationId, userId)

    suspend fun queueClose(userId: Long, draftId: Long, request: InspectionRequest, author: String? = null): InspectionDraftEntity =
        database.withTransaction {
            val draft = findDraftById(draftId)?.takeIf { it.userId == userId }
                ?: throw IllegalArgumentException("Borrador no encontrado")
            require(getLocalEvidences(draftId).isNotEmpty() || cachedInspection(userId, draft.documentId)?.evidence.orEmpty().isNotEmpty()) {
                "Se requiere al menos una evidencia para cerrar la inspección"
            }
            require(!request.signature.isNullOrBlank()) { "Se requiere la firma de la persona fiscalizada" }
            check(draft.status != "CERRADA") { "La inspección ya está cerrada o en cola para cerrar" }
            require(cachedInspection(userId, draft.documentId)?.status !in setOf("SINCRONIZADO", "ANULADO")) {
                "La inspección ya no admite el cierre."
            }

            val closingRequest = request.copy(documentId = draft.documentId)
            if (author != null && draft.serverVersion != null) {
                val before = json.decodeFromString<InspectionRequest>(draft.payloadJson)
                val closingDraft = if (inspectionChanges(before, closingRequest).isEmpty()) draft
                    else saveInspectionEdit(userId, draft.deviceId, draftId, closingRequest, author)
                return@withTransaction saveDraftAndEnqueue(
                    userId, draft.deviceId, draft.documentId, json.decodeFromString(closingDraft.payloadJson), "CLOSE",
                )
            }
            val payload = json.encodeToString(closingRequest)
            val latestSave = getAllSyncOps(userId)
                .filter {
                    it.documentId == draft.documentId && it.action in setOf("CREATE", "UPDATE") &&
                        it.status != "RECHAZADO"
                }
                .maxByOrNull { it.id }
            if (latestSave?.payloadJson != payload) {
                if (draft.serverVersion == null) {
                    check(markReadyAndEnqueueCreate(draftId, closingRequest)) { "Documento en sincronización, edición bloqueada" }
                } else {
                    saveDraftAndEnqueue(userId, draft.deviceId, draft.documentId, closingRequest, "UPDATE")
                }
            }
            saveDraftAndEnqueue(userId, draft.deviceId, draft.documentId, closingRequest, "CLOSE")
        }

    suspend fun saveDraftAndEnqueue(
        userId: Long,
        deviceId: String,
        documentId: String,
        request: InspectionRequest,
        action: String,
        baseVersion: Int? = null,
    ): InspectionDraftEntity {
        val timestamp = now()
        val payloadJson = json.encodeToString(request.copy(documentId = documentId))
        val checksum = sha256(payloadJson)

        return database.withTransaction {
        val existingDraft = findDraftByDocumentId(documentId, userId)

        if (existingDraft == null) {
            val folio = "PROV-$documentId"
            val operationId = UUID.randomUUID().toString()
            val draft = InspectionDraftEntity(
                documentId = documentId,
                operationId = operationId,
                userId = userId,
                deviceId = deviceId,
                folio = folio,
                folioStatus = "PROVISIONAL",
                documentType = request.documentType,
                status = "BORRADOR",
                version = 1,
                payloadJson = payloadJson,
                payloadChecksum = checksum,
                createdAt = timestamp,
                updatedAt = timestamp,
            )
            val draftId = database.inspectionDraftDao().insert(draft)
            val savedDraft = draft.copy(id = draftId)

            val syncOp = SyncQueueEntity(
                operationId = operationId,
                documentId = documentId,
                userId = userId,
                deviceId = deviceId,
                entityType = "INSPECCION",
                action = action,
                baseVersion = 0,
                payloadJson = payloadJson,
                payloadChecksum = checksum,
                status = "PENDIENTE",
                createdAt = timestamp,
                updatedAt = timestamp,
                retries = 0,
            )
            database.syncQueueDao().insert(syncOp)
            return@withTransaction savedDraft
        } else {
            val sendingOp = database.syncQueueDao().findSendingByDocument(userId, documentId)
            if (sendingOp != null) {
                throw IllegalStateException("Documento en sincronización, edición bloqueada")
            }

            val newStatus = if (action == "CLOSE") "CERRADA" else "LISTO_PARA_SINCRONIZAR"
            database.inspectionDraftDao().updatePayload(
                existingDraft.id, payloadJson, checksum, timestamp, newStatus
            )

            val existingOp = database.syncQueueDao().findByDocumentAndAction(userId, documentId, action)
            val operationId: String
            if (existingOp != null && existingOp.status == "PENDIENTE") {
                operationId = existingOp.operationId
                database.syncQueueDao().updatePayload(existingOp.id, payloadJson, checksum, timestamp)
            } else if (existingOp != null && existingOp.payloadJson == payloadJson &&
                existingOp.payloadChecksum == checksum) {
                operationId = existingOp.operationId
            } else {
                operationId = UUID.randomUUID().toString()
                val effectiveAction = if (action == "CREATE") "UPDATE" else action
                val pendingCreate = database.syncQueueDao().findByDocumentAndAction(userId, documentId, "CREATE")
                val pendingUpdate = database.syncQueueDao().findPendingUpdateByDocument(userId, documentId)
                val waitsForReceipt = (existingDraft.serverVersion == null && pendingCreate != null) ||
                    (effectiveAction != "CREATE" && pendingUpdate != null)
                val effectiveBaseVersion = if (action == "CREATE" || waitsForReceipt) null
                    else baseVersion ?: existingDraft.serverVersion ?: existingDraft.version
                val syncOp = SyncQueueEntity(
                    operationId = operationId,
                    documentId = documentId,
                    userId = userId,
                    deviceId = deviceId,
                    entityType = "INSPECCION",
                    action = effectiveAction,
                    baseVersion = effectiveBaseVersion,
                    payloadJson = payloadJson,
                    payloadChecksum = checksum,
                    status = "PENDIENTE",
                    createdAt = timestamp,
                    updatedAt = timestamp,
                    retries = 0,
                )
                database.syncQueueDao().insert(syncOp)
            }

            database.inspectionDraftDao().updateOperationId(existingDraft.id, operationId)
            return@withTransaction existingDraft.copy(
                payloadJson = payloadJson,
                payloadChecksum = checksum,
                updatedAt = timestamp,
                status = newStatus,
                operationId = operationId,
            )
        }
        }
    }

    suspend fun getDraftsWithPendingEvidence(userId: Long): List<InspectionDraftEntity> {
        return database.inspectionDraftDao().getDraftsWithPendingEvidence(userId)
    }

    suspend fun markEvidenceUploaded(evidenceId: Long) {
        database.inspectionEvidenceLocalDao().updateStatus(evidenceId, "SUBIDO", now())
    }


    suspend fun getMetadataOnline(token: String): InspectionMetadataResponse =
        api.getMetadata(token)

    suspend fun createInspectionOnline(token: String, request: InspectionRequest): InspectionResponse =
        api.createInspection(token, request)

    suspend fun addEvidenceOnline(token: String, inspectionId: Long, request: InspectionEvidenceRequest): InspectionEvidenceResponse =
        api.addEvidence(token, inspectionId, request)

    suspend fun getEvidenceBytesOnline(token: String, inspectionId: Long, evidenceId: Long) =
        api.getEvidenceBytes(token, inspectionId, evidenceId)

    suspend fun finalizeInspectionOnline(token: String, inspectionId: Long): InspectionResponse =
        api.finalizeInspection(token, inspectionId)

    suspend fun searchInspectionsOnline(
        token: String,
        documentType: String? = null,
        status: String? = null,
        from: String? = null,
        to: String? = null,
        lugar: String? = null,
        unit: String? = null,
        speciesId: Long? = null,
        q: String? = null,
        sort: String = "lastModified",
        direction: String = "desc",
        page: Int = 1,
        pageSize: Int = 20,
    ): InspectionListResponse = api.searchInspections(
        token, documentType, status, from, to, lugar, unit, speciesId, q, sort, direction, page, pageSize
    )

    suspend fun getInspectionOnline(token: String, inspectionId: Long): InspectionResponse =
        api.getInspection(token, inspectionId)

    suspend fun updateInspectionOnline(token: String, inspectionId: Long, request: InspectionRequest): InspectionResponse =
        api.updateInspection(token, inspectionId, request)

    suspend fun reviewInspectionOnline(token: String, inspectionId: Long): InspectionResponse =
        api.reviewInspection(token, inspectionId)

    suspend fun archiveInspectionOnline(token: String, inspectionId: Long, request: ArchiveInspectionRequest): InspectionResponse =
        api.archiveInspection(token, inspectionId, request)

    suspend fun inboxPage(userId: Long, token: String, filters: InspectionFilters, page: Int): InspectionListResponse {
        val response = searchInspectionsOnline(
            token, filters.documentType, filters.status, filters.from, filters.to, filters.lugar, filters.unit,
            filters.speciesId, filters.q, filters.sort, filters.direction, page, pageSize = 20,
        )
        database.withTransaction { response.items.mapNotNull { it.snapshot }.forEach { cache(userId, it, detail = false) } }
        return response
    }

    suspend fun inbox(
        userId: Long, deviceId: String, filters: InspectionFilters, onlineItems: List<InspectionInboxItem>?,
    ): List<InspectionInboxItem> {
        val cached = database.inspectionCacheDao().list(userId).map { decode(it) }.associateBy { it.documentId }
        val remote = onlineItems?.map { item -> cached[item.documentId]?.toInboxItem() ?: item }
            ?: cached.values.map { it.toInboxItem() }
        val outstanding = database.syncQueueDao().outstandingDocuments(userId, deviceId).toSet()
        val local = getAllDrafts(userId).mapNotNull { draft ->
            if (draft.deviceId != deviceId || isFieldReport(draft.documentType)) return@mapNotNull null
            val server = cached[draft.documentId]
            val pending = draft.documentId in outstanding || draft.serverVersion == null || draft.lastSyncError != null ||
                draft.status !in setOf("SINCRONIZADO", "CERRADA")
            if (!pending && server != null && server.version >= checkNotNull(draft.serverVersion)) return@mapNotNull null
            draft.toInboxItem(json.decodeFromString(draft.payloadJson), server?.toInboxItem(), pending)
        }.distinctBy { it.documentId }
        return inspectionInbox(remote, local, filters, serverFiltered = onlineItems != null)
    }

    suspend fun pendingInbox(userId: Long, deviceId: String, includeDrafts: Boolean = false): List<InspectionInboxItem> {
        val pending = database.syncQueueDao().outstandingDocuments(userId, deviceId).toSet() +
            getDraftsWithPendingEvidence(userId).filter { it.deviceId == deviceId }.map { it.documentId } +
            database.inspectionDraftDao().findConfirmedProvisionalDocuments(userId, deviceId)
        val local = getAllDrafts(userId).filter {
            it.deviceId == deviceId && !isFieldReport(it.documentType) &&
                (it.documentId in pending || includeDrafts && it.status in setOf("BORRADOR", "EN_CURSO", "EN_PROGRESO"))
        }.map { draft ->
            draft.toInboxItem(json.decodeFromString(draft.payloadJson), server = null, pending = true)
        }.distinctBy { it.documentId }
        return inspectionInbox(emptyList(), local, InspectionFilters())
    }

    suspend fun cachedInspection(userId: Long, documentId: String): InspectionResponse? =
        database.inspectionCacheDao().find(userId, documentId)?.let(::decode)

    suspend fun refreshInspection(userId: Long, token: String, item: InspectionInboxItem): InspectionResponse {
        val response = if (item.serverId != null) api.getInspection(token, item.serverId)
            else api.getInspectionByDocument(token, item.documentId)
        check(response.documentId == item.documentId) { "El servidor devolvió otro documento" }
        database.withTransaction { cache(userId, response, detail = true) }
        return response
    }

    suspend fun cache(userId: Long, response: InspectionResponse, detail: Boolean = true) = database.withTransaction {
        val dao = database.inspectionCacheDao()
        val current = dao.find(userId, response.documentId)
        if (current != null && (current.version > response.version ||
                current.version == response.version && current.detail && !detail)) return@withTransaction
        val previous = current?.takeUnless { detail }?.let(::decode)
        val snapshot = json.encodeToString(if (previous == null) response else response.copy(
            history = previous.history, evidence = previous.evidence,
        ))
        dao.put(InspectionCacheEntity(userId, response.documentId, response.version, detail,
            cipher?.encrypt(snapshot, "cache/$userId/${response.documentId}") ?: snapshot))
    }

    suspend fun outstandingOperations(userId: Long, deviceId: String, documentId: String): List<SyncQueueEntity> =
        database.syncQueueDao().findByDocument(userId, deviceId, documentId).filter { it.status !in setOf("SINCRONIZADO", "SUPERADO") }

    internal fun decode(entry: InspectionCacheEntity): InspectionResponse =
        json.decodeFromString(cipher?.decrypt(entry.snapshot, "cache/${entry.userId}/${entry.documentId}") ?: entry.snapshot)

    suspend fun auditInspection(userId: Long, deviceId: String, action: String, documentId: String?, details: String) {
        database.auditLogDao().insert(AuditLogEntity(
            eventId = UUID.randomUUID().toString(), userId = userId, deviceId = deviceId, eventType = action,
            entityType = "INSPECCION", entityId = documentId, detailsJson = details, timestamp = now(),
        ))
    }

    suspend fun prepareEdit(userId: Long, deviceId: String, detail: InspectionResponse): InspectionDraftEntity =
        database.withTransaction {
            require(detail.canSyncEdit && detail.status != "ANULADO") { "Esta inspección es de solo lectura." }
            val existing = findDraftByDocumentId(detail.documentId, userId)
            check(existing == null || existing.deviceId == deviceId)
            val draft = existing ?: createDraft(userId, deviceId, detail.toRequest(), folio = detail.folio, folioStatus = detail.folioStatus)
            val pending = outstandingOperations(userId, deviceId, detail.documentId)
            require(pending.none { it.action == "CLOSE" || it.status == "EN_SINCRONIZACION" }) { "Espera a que termine el envío." }
            if (existing == null || (draft.status in setOf("SINCRONIZADO", "CERRADA") &&
                    draft.lastSyncError == null && pending.isEmpty() && detail.version >= (draft.serverVersion ?: 0))) {
                val payload = json.encodeToString(detail.toRequest())
                val timestamp = detail.updatedAt ?: detail.createdAt
                val status = if (detail.status == "SINCRONIZADO") "CERRADA" else "SINCRONIZADO"
                database.inspectionDraftDao().updatePayload(draft.id, payload, sha256(payload), timestamp, status)
                database.inspectionDraftDao().markSynced(draft.id, status, timestamp, detail.version, detail.version, detail.folio, detail.folioStatus)
            }
            checkNotNull(findDraftById(draft.id))
        }

    suspend fun saveInspectionEdit(
        userId: Long, deviceId: String, draftId: Long, request: InspectionRequest, author: String,
    ): InspectionDraftEntity = database.withTransaction {
        val draft = checkNotNull(findDraftById(draftId)?.takeIf { it.userId == userId && it.deviceId == deviceId })
        require(draft.status != "ANULADO") { "Esta inspección es de solo lectura." }
        require(outstandingOperations(userId, deviceId, draft.documentId).none { it.status in setOf("CONFLICTO", "RECHAZADO") }) {
            "Corrige el envío pendiente antes de guardar más cambios."
        }
        val version = checkNotNull(draft.serverVersion) { "Esta inspección aún no tiene versión en el servidor." }
        val before = json.decodeFromString<InspectionRequest>(draft.payloadJson)
        val edit = request.normalizedForEdit().copy(
            folio = draft.folio, documentId = draft.documentId, documentType = draft.documentType,
            signature = if (draft.status == "CERRADA") before.signature else request.signature?.trim()?.ifBlank { null },
        )
        val changes = inspectionChanges(before, edit)
        require(changes.isNotEmpty()) { "No hay cambios para guardar." }
        val cached = cachedInspection(userId, draft.documentId)
        require(cached?.status != "ANULADO" && cached?.canSyncEdit != false) { "Esta inspección es de solo lectura." }
        val base = cached?.takeIf { it.version == version }?.toRequest() ?: before
        val critical = inspectionChanges(base, edit).any { it.critical } || changes.any { it.critical }
        require(!critical || edit.reason != null) { "Ingresa un motivo para los cambios críticos." }
        require((edit.reason?.length ?: 0) <= 500) { "El motivo admite hasta 500 caracteres." }
        val updated = saveDraftAndEnqueue(userId, deviceId, draft.documentId, edit, "UPDATE", version)
        recordLocalEdit(userId, draft.documentId, updated.operationId, version, author, updated.updatedAt, edit, base, changes)
        val audit = buildJsonObject {
            put("baseVersion", version)
            put("critical", critical)
            put("fields", JsonArray(changes.map { JsonPrimitive(it.field) }))
        }
        auditInspection(userId, deviceId, "INSPECTION_UPDATED", draft.documentId, audit.toString())
        updated
    }

    internal suspend fun recordLocalEdit(
        userId: Long, documentId: String, operationId: String, version: Int, author: String,
        timestamp: String, request: InspectionRequest, base: InspectionRequest,
        changes: List<InspectionChange> = inspectionChanges(base, request),
    ) {
        val data = json.encodeToString(InspectionLocalEdit(version + 1, author, timestamp, request.reason, changes, base))
        database.inspectionCacheDao().addEdit(InspectionEditEntity(
            userId = userId, documentId = documentId, operationId = operationId,
            data = cipher?.encrypt(data, "edit/$userId/$documentId/$operationId") ?: data,
        ))
    }

    suspend fun localHistory(userId: Long, documentId: String, server: InspectionResponse?): List<InspectionLocalEdit> =
        database.inspectionCacheDao().edits(userId, documentId).mapNotNull { entry ->
            val op = findSyncByOperationId(entry.operationId, userId)
            val serverHasHistory = op?.status == "SINCRONIZADO" && server?.history.orEmpty().any { it.version == op.serverVersion }
            if (serverHasHistory) null else decodeEdit(entry).copy(pending = op?.status !in setOf("SINCRONIZADO", "SUPERADO"))
        }

    suspend fun editBase(userId: Long, documentId: String, operationId: String): InspectionRequest? =
        database.inspectionCacheDao().edits(userId, documentId).lastOrNull { it.operationId == operationId }?.let(::decodeEdit)?.base

    private fun decodeEdit(entry: InspectionEditEntity): InspectionLocalEdit =
        json.decodeFromString(cipher?.decrypt(entry.data, "edit/${entry.userId}/${entry.documentId}/${entry.operationId}") ?: entry.data)
}
