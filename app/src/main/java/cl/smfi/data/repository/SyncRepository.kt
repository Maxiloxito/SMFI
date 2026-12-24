package cl.smfi.data.repository

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import cl.smfi.data.api.field
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.FIELD_OCR
import cl.smfi.data.ocr.OcrImages
import cl.smfi.data.api.fieldFolioPrefix
import cl.smfi.data.api.fieldTerminalStates
import cl.smfi.data.api.isFieldReport
import cl.smfi.data.api.ApiFailure
import cl.smfi.data.api.AuditApi
import cl.smfi.data.api.OfflineAuditEventStatus
import cl.smfi.data.api.SyncApi
import cl.smfi.data.api.SyncBatchRequest
import cl.smfi.data.api.SyncOperation
import cl.smfi.data.api.SyncAction
import cl.smfi.data.api.SyncOperationResult
import cl.smfi.data.api.SyncStatus
import cl.smfi.data.api.EvidenceChunkRequest
import cl.smfi.data.api.EvidenceChunkResponse
import cl.smfi.data.api.EvidenceStatusResponse
import cl.smfi.data.api.FolioReconcileRequest
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.db.PendingQueueRow
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.db.SyncQueueEntity
import cl.smfi.data.db.InspectionDraftEntity
import cl.smfi.data.db.InspectionEvidenceLocalEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

class SyncRepository(
    private val database: SmfiDatabase,
    private val api: SyncApi,
    private val inspectionRepository: InspectionRepository,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val clock: () -> Instant = Instant::now,
    private val context: Context,
    private val auditApi: AuditApi? = null,
    private val syncCatalogs: suspend (Long, String) -> Unit = { _, _ -> },
    private val syncExports: suspend (Long, String) -> Unit = { _, _ -> },
) {

    private fun now(): String = clock().toString()
    private fun sha256(input: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(input)
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val CHUNK_SIZE = 256 * 1024
        const val MAX_CHUNKS = 8
        const val MAX_EVIDENCE_BYTES = 500 * 1024
        const val MAX_REQUEST_BYTES = 512 * 1024
    }

    private val syncMutex = Mutex()
    private val _syncState = MutableStateFlow<SyncState>(SyncState.Idle)
    val syncState: StateFlow<SyncState> = _syncState

    sealed interface SyncState {
        data class Syncing(
            val total: Int,
            val completed: Int,
            val currentItem: String? = null,
            val userId: Long? = null,
        ) : SyncState
        data class Completed(
            val synced: Int,
            val conflicts: Int,
            val errors: Int,
            val alreadyApplied: Int,
            val rejected: Int = 0,
            val hadWork: Boolean = true,
            val updatedFolio: String? = null,
            val pendingFolio: Boolean = false,
            val pendingEvidence: Int = 0,
            val userId: Long? = null,
            val sent: Int = 0,
        ) : SyncState
        data class Error(val message: String, val userId: Long? = null) : SyncState
        object Idle : SyncState
    }

    private val repairable = setOf("CONFLICTO", "RECHAZADO")

    suspend fun <T> afterCurrentRun(action: suspend () -> T): T = syncMutex.withLock { action() }

    suspend fun failedOperation(userId: Long, deviceId: String, documentId: String): SyncQueueEntity? =
        database.syncQueueDao().findByDocument(userId, deviceId, documentId).firstOrNull { it.status in repairable }

    suspend fun pendingSummary(userId: Long, deviceId: String): PendingSummary = PendingSummary(
        database.syncQueueDao().outstandingByType(userId, deviceId),
        database.inspectionEvidenceLocalDao().countPending(userId, deviceId),
    )

    suspend fun hasPending(userId: Long, deviceId: String): Boolean =
        inspectionRepository.getRetryableSyncOps(userId).any { it.deviceId == deviceId } ||
            database.syncQueueDao().pendingCatalogChanges(userId, deviceId).isNotEmpty() ||
            database.syncQueueDao().findFailedDocuments(userId, deviceId).isNotEmpty() ||
            database.inspectionDraftDao().findConfirmedProvisionalDocuments(userId, deviceId).isNotEmpty() ||
            database.inspectionEvidenceLocalDao().countPending(userId, deviceId) > 0

    suspend fun correctOperation(
        userId: Long,
        deviceId: String,
        failedOperationId: String,
        corrected: InspectionRequest,
        server: InspectionRequest? = null,
        serverVersion: Int? = null,
        base: InspectionRequest? = null,
        serverStatus: String? = null,
        author: String = "Fiscalizador",
    ): InspectionDraftEntity = database.withTransaction {
        val queue = database.syncQueueDao()
        val failed = queue.findByOperationId(failedOperationId, userId)
            ?.takeIf { it.deviceId == deviceId && it.status in repairable }
            ?: error("El envío ya no está pendiente de corrección.")
        val draft = inspectionRepository.findDraftByDocumentId(failed.documentId, userId)
            ?.takeIf { it.deviceId == deviceId } ?: error("No se encontró la edición local.")
        val operations = queue.findByDocument(userId, deviceId, failed.documentId)
        check(operations.first { it.status in repairable }.id == failed.id) { "Corrige primero el envío anterior." }
        check(operations.none { it.status == "EN_SINCRONIZACION" }) { "Espera a que termine el envío." }
        check(serverStatus != "ANULADO") { "La inspección fue anulada en el servidor. Se conserva la edición local." }
        require(failed.status != "CONFLICTO" || (server != null && serverVersion != null)) {
            "Consulta la versión vigente antes de resolver el conflicto."
        }
        val remaining = operations.filter { it.id >= failed.id && it.status !in setOf("SINCRONIZADO", "SUPERADO") }
        check(remaining.none { it.status == "ERROR" && it.lastAttemptAt != null }) { "Reintenta el envío anterior antes de corregir." }
        val version = if (failed.action == "CREATE") 0 else {
            (serverVersion ?: failed.serverVersion ?: failed.baseVersion ?: draft.serverVersion)
                ?.takeIf { it >= (failed.serverVersion ?: 1) }
                ?: error("Consulta la versión del servidor antes de corregir el envío.")
        }
        val source = if (server != null && base != null) {
            mergeInspection(base.normalizedForEdit(), corrected.normalizedForEdit(), server.normalizedForEdit())
        } else corrected
        val request = source.copy(
            documentId = draft.documentId,
            documentType = draft.documentType,
            folio = server?.folio?.takeIf { it.isNotBlank() } ?: draft.folio,
        )
        val previous = json.decodeFromString<InspectionRequest>(failed.payloadJson)
        val wantsClose = serverStatus != "SINCRONIZADO" && remaining.any { it.action == "CLOSE" }
        val sendsUpdate = failed.action != "CLOSE" || !sameFields(request, server ?: previous)
        val changes = server?.let { inspectionChanges(it, request) }.orEmpty()
        require(changes.none { it.critical } || !request.reason.isNullOrBlank()) { "Ingresa un motivo para los cambios críticos." }
        val payload = if (request.copy(expectedVersion = previous.expectedVersion) == previous) failed.payloadJson else json.encodeToString(request)
        val checksum = sha256(payload.toByteArray(Charsets.UTF_8))
        val status = if (wantsClose || serverStatus == "SINCRONIZADO") "CERRADA" else "LISTO_PARA_SINCRONIZAR"
        val exactRetry = failed.status == "RECHAZADO" && failed.baseVersion == version && failed.payloadJson == payload &&
            (failed.action != "CLOSE" || !sendsUpdate && wantsClose)
        val timestamp = now()
        for (op in remaining) {
            if (op.id == failed.id && exactRetry) queue.retryRejected(op.id, timestamp)
            else queue.markSuperseded(op.id, timestamp)
        }

        suspend fun enqueue(action: String, baseVersion: Int?): SyncQueueEntity = inspectionRepository.enqueueSyncOperation(
            userId, deviceId, draft.documentId, UUID.randomUUID().toString(), action, baseVersion, payload,
        )
        var next = if (exactRetry) failed else if (sendsUpdate) {
            enqueue(if (failed.action == "CREATE") "CREATE" else "UPDATE", version)
        } else null
        if (!exactRetry && next?.action == "UPDATE" && server != null) {
            inspectionRepository.recordLocalEdit(userId, draft.documentId, next.operationId, version, author, timestamp, request, server, changes)
        }
        if (wantsClose && next?.action != "CLOSE") {
            next = enqueue("CLOSE", if (next == null) version else null)
        }
        val operationId = next?.operationId ?: draft.operationId
        val draftDao = database.inspectionDraftDao()
        val knownVersion = version.takeIf { it > 0 } ?: draft.serverVersion
        val folioStatus = if (request.folio.startsWith("PROV-")) "PROVISIONAL"
            else if (request.folio == draft.folio) draft.folioStatus else "DEFINITIVO"
        draftDao.updatePayload(draft.id, payload, checksum, timestamp, status)
        draftDao.markSynced(draft.id, status, timestamp, knownVersion ?: draft.version, knownVersion, request.folio, folioStatus)
        draftDao.updateOperationId(draft.id, operationId)
        recordAudit(
            userId, deviceId,
            if (failed.status == "CONFLICTO") "INSPECTION_CONFLICT_RESOLVED" else "INSPECTION_SYNC_CORRECTED",
            draft.documentId,
            mapOf(
                "operationId" to failed.operationId,
                "replacementId" to operationId,
                "oldVersion" to failed.baseVersion.toString(),
                "baseVersion" to version.toString(),
                "policy" to if (server != null && base != null) "LOCAL_Y_FUSION_POR_CAMPO" else "LOCAL",
            ),
        )
        checkNotNull(draftDao.findById(draft.id))
    }

    private fun sameFields(a: InspectionRequest, b: InspectionRequest): Boolean =
        a.copy(reason = null, expectedVersion = null, folio = "") == b.copy(reason = null, expectedVersion = null, folio = "")

    private fun mergeInspection(base: InspectionRequest, local: InspectionRequest, server: InspectionRequest): InspectionRequest {
        fun <T> prefer(original: T, edited: T, latest: T) = if (original == edited) latest else edited
        val point = prefer(base.latitude to base.longitude, local.latitude to local.longitude, server.latitude to server.longitude)
        return local.copy(
            comuna = prefer(base.comuna, local.comuna, server.comuna),
            rut = prefer(base.rut, local.rut, server.rut),
            lugar = prefer(base.lugar, local.lugar, server.lugar),
            placeType = prefer(base.placeType, local.placeType, server.placeType),
            cr = prefer(base.cr, local.cr, server.cr),
            pr = prefer(base.pr, local.pr, server.pr),
            adminMeasure = prefer(base.adminMeasure, local.adminMeasure, server.adminMeasure),
            unit = prefer(base.unit, local.unit, server.unit),
            tool = prefer(base.tool, local.tool, server.tool),
            eventDate = prefer(base.eventDate, local.eventDate, server.eventDate),
            eventTime = prefer(base.eventTime, local.eventTime, server.eventTime),
            observations = prefer(base.observations, local.observations, server.observations),
            signature = prefer(base.signature, local.signature, server.signature),
            cometidoNumber = prefer(base.cometidoNumber, local.cometidoNumber, server.cometidoNumber),
            speciesIds = prefer(base.speciesIds, local.speciesIds, server.speciesIds),
            inspectors = prefer(base.inspectors, local.inspectors, server.inspectors),
            latitude = point.first,
            longitude = point.second,
        )
    }


    suspend fun syncAll(
        userId: Long,
        deviceId: String,
        token: String,
        appVersion: String,
        scope: CoroutineScope,
        trigger: String = "MANUAL",
    ) = syncMutex.withLock {
        try {
            syncCatalogs(userId, deviceId)
            syncPending(userId, deviceId, token, appVersion, trigger)
        } catch (e: CancellationException) {
            _syncState.value = SyncState.Idle
            throw e
        } catch (_: Exception) {
            _syncState.value = SyncState.Error("No se pudo completar la sincronización. Revisa la conexión y vuelve a intentar.", userId)
        }
    }

    private suspend fun syncPending(userId: Long, deviceId: String, token: String, appVersion: String, trigger: String) {
        database.inspectionEvidenceLocalDao().recoverUnreadableReceipts(userId, deviceId, now())
        val failedDocuments = database.syncQueueDao().findFailedDocuments(userId, deviceId).toSet()
        val pendingOps = inspectionRepository.getRetryableSyncOps(userId).filter { it.deviceId == deviceId && !isCatalogChange(it.entityType) }
        val opsByDocument = pendingOps.filter { it.documentId !in failedDocuments }.groupBy { it.documentId }
        val pendingReceipts = pendingOps.filter { it.documentId in failedDocuments && it.lastAttemptAt != null }
        val operationCount = opsByDocument.values.sumOf { it.size } + pendingReceipts.size
        val documents = (opsByDocument.keys +
            inspectionRepository.getDraftsWithPendingEvidence(userId).filter { it.deviceId == deviceId }.map { it.documentId } +
            database.inspectionDraftDao().findConfirmedProvisionalDocuments(userId, deviceId)) - failedDocuments
        val hasRunWork = documents.isNotEmpty() || pendingReceipts.isNotEmpty()
        if (hasRunWork) {
            recordAudit(userId, deviceId, "INSPECTION_SYNC_STARTED", null, mapOf("trigger" to trigger, "operations" to operationCount.toString()))
        }
        var synced = 0
        val failures = failedDocuments.mapNotNull { failedOperation(userId, deviceId, it) }
        var conflicts = failures.count { it.status == "CONFLICTO" }
        var errors = 0
        var alreadyApplied = 0
        var rejected = failures.count { it.status == "RECHAZADO" }
        var attempted = 0
        var updatedFolio: String? = null
        var pendingFolio = false
        _syncState.value = SyncState.Syncing(operationCount, 0, userId = userId)

        suspend fun send(op: SyncQueueEntity): Boolean {
            _syncState.value = SyncState.Syncing(
                total = operationCount,
                completed = attempted,
                currentItem = inspectionRepository.findDraftByDocumentId(op.documentId, userId)?.folio ?: op.documentId.take(8),
                userId = userId,
            )
            val outcome = syncOperation(op.id, token, appVersion, deviceId)
            if (outcome != null) attempted++
            return when (outcome) {
                is SyncResult.Success -> {
                    if (outcome.alreadyApplied) alreadyApplied++ else synced++
                    outcome.updatedFolio?.let { updatedFolio = it }
                    true
                }
                SyncResult.Conflict -> { conflicts++; false }
                SyncResult.Rejected -> { rejected++; false }
                SyncResult.Error -> { errors++; false }
                null -> false
            }
        }

        suspend fun reconcile(documentId: String): Boolean {
            val draft = inspectionRepository.findDraftByDocumentId(documentId, userId) ?: return true
            if (draft.deviceId != deviceId || draft.serverVersion == null || draft.folioStatus != "PROVISIONAL") return true
            return try {
                updatedFolio = reconcileFolio(draft, token)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                pendingFolio = true
                errors++
                false
            }
        }

        for (operations in pendingReceipts.groupBy { it.documentId }.values) {
            for (op in operations.sortedBy { it.id }) if (!send(op)) break
        }

        for (documentId in documents) {
            val ops = opsByDocument[documentId].orEmpty()
            val saves = ops.filter { it.action != "CLOSE" }.sortedBy { it.id }
            var saved = true
            for (op in saves) {
                if ((op.action != "CREATE" && op.lastAttemptAt == null && !reconcile(documentId)) || !send(op)) {
                    saved = false
                    break
                }
            }
            if (!saved) continue
            if (!reconcile(documentId)) continue

            val draft = inspectionRepository.findDraftByDocumentId(documentId, userId)
            if (draft != null && draft.serverVersion != null && draft.status !in fieldTerminalStates) {
                syncEvidence(draft, deviceId, token)
            }
            val hasPendingEvidence = draft != null &&
                inspectionRepository.getLocalEvidences(draft.id).any { it.status !in setOf("SUBIDO", "SUPERADO") }
            if (!hasPendingEvidence) {
                for (close in ops.filter { it.action == "CLOSE" }) {
                    if (!send(close)) break
                }
            }
        }

        val pendingEvidence = database.inspectionEvidenceLocalDao().countPending(userId, deviceId)
        if (hasRunWork) {
            recordAudit(userId, deviceId, "INSPECTION_SYNC_FINISHED", null, mapOf(
                "trigger" to trigger, "sent" to attempted.toString(), "synced" to synced.toString(),
                "conflicts" to conflicts.toString(), "errors" to (errors + rejected).toString(),
                "pendingEvidence" to pendingEvidence.toString(),
            ))
        }
        try {
            syncExports(userId, deviceId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        syncAudit(userId, deviceId, token, appVersion)
        _syncState.value = SyncState.Completed(
            synced, conflicts, errors, alreadyApplied, rejected,
            hasRunWork || failures.isNotEmpty() || pendingEvidence > 0, updatedFolio, pendingFolio,
            pendingEvidence = pendingEvidence, userId = userId, sent = attempted,
        )
    }

    private suspend fun reconcileFolio(draft: InspectionDraftEntity, token: String): String {
        val receipt = api.reconcileFolio(token, FolioReconcileRequest(draft.documentType, draft.documentId, draft.deviceId, draft.folio))
        require(receipt.documentId == draft.documentId && receipt.definitiveFolio.startsWith("${fieldFolioPrefix(draft.documentType)}-"))
        database.withTransaction {
            val current = inspectionRepository.findDraftById(draft.id) ?: return@withTransaction
            val knownVersion = current.serverVersion ?: return@withTransaction
            val queue = database.syncQueueDao()
            val next = pendingAfterReceipt(current)
            val version = receipt.serverVersion?.takeIf { it == knownVersion + 1 } ?: knownVersion
            if (next != null && version != knownVersion) {
                queue.rebasePendingOperation(next.id, knownVersion, version, now())
            }
            val field = isFieldReport(current.documentType)
            val status = if (next == null && current.status == "LISTO_PARA_SINCRONIZAR") {
                if (field) "BORRADOR" else "SINCRONIZADO"
            } else current.status
            database.inspectionDraftDao().applyFolio(current.id, status, if (field) current.updatedAt else now(), version, receipt.definitiveFolio)
        }
        return receipt.definitiveFolio
    }

    private suspend fun syncEvidence(draft: InspectionDraftEntity, deviceId: String, token: String) {
        val retryableStatuses = setOf("PENDIENTE", "ERROR_REINTENTABLE")
        for (evidence in inspectionRepository.getLocalEvidences(draft.id)) {
            val fresh = database.inspectionEvidenceLocalDao().findById(evidence.id) ?: continue
            if (fresh.status !in retryableStatuses) continue
            val validationError = validateEvidenceForUpload(fresh, draft.documentType)
            if (validationError != null) {
                database.inspectionEvidenceLocalDao().updateStatus(fresh.id, "ERROR", null, validationError, now())
                continue
            }
            val result = uploadEvidenceChunksWithResume(draft.documentId, fresh, deviceId, token, draft.documentType, draft.userId)
            if (result?.complete != true || result.serverEvidenceId == null) return

            applyEvidenceReceipt(draft.id, fresh.id, result.serverEvidenceId, result.totalChunks, result.serverVersion)
        }
    }

    suspend fun recoverEvidenceReceipt(
        userId: Long, deviceId: String, draftId: Long, evidenceId: Long, token: String,
    ): Boolean = syncMutex.withLock {
        val draft = checkNotNull(inspectionRepository.findDraftById(draftId)?.takeIf { it.userId == userId && it.deviceId == deviceId })
        val evidence = checkNotNull(database.inspectionEvidenceLocalDao().findById(evidenceId)?.takeIf {
            it.draftId == draftId && it.status == "ERROR" && it.serverEvidenceId == null
        })
        val receipt = api.getEvidenceStatus(token, draft.documentId, evidence.evidenceId, draft.documentType)
        check(receipt.documentId == draft.documentId && receipt.evidenceId == evidence.evidenceId)
        if (!receipt.complete || isFieldReport(draft.documentType) && receipt.serverEvidenceId == null) return@withLock false
        applyEvidenceReceipt(draftId, evidenceId, checkNotNull(receipt.serverEvidenceId), receipt.totalChunks, receipt.serverVersion)
        true
    }

    private suspend fun applyEvidenceReceipt(draftId: Long, evidenceId: Long, serverId: Long, chunkCount: Int, version: Int?) {
        database.withTransaction {
            inspectionRepository.updateEvidenceStatus(evidenceId, "SUBIDO", serverId, (0 until chunkCount).joinToString(","))
            val current = inspectionRepository.findDraftById(draftId) ?: return@withTransaction
            val knownVersion = current.serverVersion ?: return@withTransaction
            if (version != knownVersion + 1) return@withTransaction
            database.inspectionDraftDao().updateVersion(current.id, version, version,
                if (isFieldReport(current.documentType)) current.updatedAt else now())
            val queue = database.syncQueueDao()
            val next = pendingAfterReceipt(current)
            if (next != null) queue.rebasePendingOperation(next.id, knownVersion, version, now())
        }
    }

    private suspend fun pendingAfterReceipt(draft: InspectionDraftEntity): SyncQueueEntity? {
        val queue = database.syncQueueDao()
        if (isFieldReport(draft.documentType)) return queue.findByDocument(draft.userId, draft.deviceId, draft.documentId)
            .firstOrNull { it.status in setOf("PENDIENTE", "ERROR", "EN_SINCRONIZACION", "CONFLICTO", "RECHAZADO") }
        return queue.findPendingUpdateByDocument(draft.userId, draft.documentId)
            ?: queue.findPendingCloseByDocument(draft.userId, draft.documentId)
    }

    private suspend fun recordAudit(userId: Long, deviceId: String, action: String, documentId: String?, details: Map<String, String>) {
        database.auditLogDao().insert(AuditLogEntity(
            eventId = UUID.randomUUID().toString(), userId = userId, deviceId = deviceId,
            eventType = action, entityType = "INSPECCION", entityId = documentId,
            detailsJson = json.encodeToString(details), timestamp = now(),
        ))
    }

    internal suspend fun flushClientAudit(userId: Long, deviceId: String, token: String, appVersion: String) =
        syncMutex.withLock { syncAudit(userId, deviceId, token, appVersion) }

    private val auditCheckpoints by lazy { context.getSharedPreferences("smfi_audit_checkpoints", Context.MODE_PRIVATE) }

    internal suspend fun lastAuditSync(userId: Long, deviceId: String): String? =
        auditCheckpoints.getString("$userId/$deviceId", null) ?: database.auditLogDao().lastReceipt(userId, deviceId)

    private suspend fun syncAudit(userId: Long, deviceId: String, token: String, appVersion: String) {
        val api = auditApi ?: return
        for (queued in database.auditLogDao().findUnsynced(userId).filter { it.deviceId == deviceId }.chunked(100)) {
            val batch = queued.toMutableList()
            while (batch.isNotEmpty()) {
                try {
                    val response = api.submitOfflineEvents(
                        token = token,
                        deviceId = deviceId,
                        appVersion = appVersion,
                        events = batch.map { it.toOfflineAuditEvent() },
                    )
                    val confirmed = response.results
                        .filter { it.status == OfflineAuditEventStatus.APPLIED || it.status == OfflineAuditEventStatus.CONSOLIDATED }
                        .map { it.eventId }
                        .toSet()
                    if (confirmed.isNotEmpty()) {
                        val receivedAt = now()
                        database.withTransaction {
                            batch.filter { it.eventId in confirmed }
                                .forEach { database.auditLogDao().markSynced(it.id, receivedAt) }
                        }
                        auditCheckpoints.edit().putString("$userId/$deviceId", receivedAt).apply()
                    }
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (failure: ApiFailure) {
                    val index = failure.details["index"]?.toIntOrNull()
                    if (index == null || index !in batch.indices || failure.code !in setOf("VALIDATION_ERROR", "FORBIDDEN_ROLE")) return
                    batch.removeAt(index)
                } catch (_: Exception) {
                    return
                }
            }
        }
    }

    private sealed interface SyncResult {
        data class Success(val alreadyApplied: Boolean, val updatedFolio: String?) : SyncResult
        data object Conflict : SyncResult
        data object Rejected : SyncResult
        data object Error : SyncResult
    }

    private suspend fun syncOperation(
        syncId: Long,
        token: String,
        appVersion: String,
        deviceId: String,
    ): SyncResult? {
        val queue = database.syncQueueDao()
        val op = database.withTransaction {
            val current = queue.findById(syncId) ?: return@withTransaction null
            if (current.baseVersion == null || current.deviceId != deviceId ||
                current.status !in setOf("PENDIENTE", "EN_SINCRONIZACION", "ERROR")) {
                return@withTransaction null
            }
            if (current.action == "CLOSE" && current.lastAttemptAt == null &&
                queue.findPendingUpdateByDocument(current.userId, current.documentId) != null) {
                return@withTransaction null
            }
            inspectionRepository.markSyncing(syncId)
            current
        } ?: return null

        return try {
            val action = when (op.action) {
                "CREATE" -> SyncAction.CREATE
                "UPDATE" -> SyncAction.UPDATE
                "CLOSE" -> SyncAction.CLOSE
                "DELETE" -> SyncAction.DELETE
                else -> error("Acción desconocida: ${op.action}")
            }
            val operation = SyncOperation(
                operationId = op.operationId,
                documentId = op.documentId,
                entityType = op.entityType,
                action = action,
                localId = op.id.toString(),
                baseVersion = op.baseVersion,
                payload = op.payloadJson,
                checksum = op.payloadChecksum,
                createdAt = op.createdAt,
            )
            val response = api.submitBatch(token, SyncBatchRequest(deviceId, appVersion, listOf(operation)))
            val receipt = response.results.firstOrNull { it.operationId == op.operationId }
                ?: error("Sin respuesta para la operación")
            when (receipt.status) {
                SyncStatus.APPLIED, SyncStatus.ALREADY_APPLIED -> {
                    val updatedFolio = applyReceipt(op, receipt)
                    SyncResult.Success(receipt.status == SyncStatus.ALREADY_APPLIED, updatedFolio)
                }
                SyncStatus.CONFLICT -> {
                    database.withTransaction {
                        inspectionRepository.markConflict(op.id, receipt.serverVersion, receipt.code, receipt.message)
                        markDraftSyncError(op, receipt.message ?: receipt.code ?: "Conflicto de versión", "CONFLICTO")
                    }
                    SyncResult.Conflict
                }
                SyncStatus.REJECTED -> {
                    database.withTransaction {
                        inspectionRepository.markRejected(op.id, receipt.code, receipt.message)
                        if (operation.action == SyncAction.CREATE) {
                            val dependents = inspectionRepository.getRetryableSyncOps(op.userId)
                                .filter { it.documentId == op.documentId }
                            for (dependent in dependents) {
                                inspectionRepository.markRejected(dependent.id, receipt.code, receipt.message)
                            }
                        }
                        markDraftSyncError(op, receipt.message ?: receipt.code ?: "Operación rechazada")
                    }
                    SyncResult.Rejected
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                queue.markInterrupted(op.id, now())
            }
            throw e
        } catch (e: Exception) {
            val failure = e as? ApiFailure
            val message = when {
                failure?.requiresFullLogin == true || failure?.code == "HTTP_401" ->
                    "Tu sesión ya no está vigente. Inicia sesión nuevamente y reintenta el envío."
                failure?.code == "SYNC_DEVICE_MISMATCH" ->
                    "La sesión no corresponde a este dispositivo. Inicia sesión nuevamente."
                failure != null && !failure.code.startsWith("HTTP_5") -> failure.message
                else -> "No se pudo confirmar el envío. Vuelve a sincronizar."
            }
            database.withTransaction {
                inspectionRepository.markError(op.id, failure?.code ?: "SYNC_ERROR", message)
                val fieldStatus = if (isFieldReport(op.entityType)) {
                    inspectionRepository.findDraftByDocumentId(op.documentId, op.userId)?.status
                } else null
                val status = fieldStatus ?: if (op.action == "CLOSE") "CERRADA" else "ERROR_SINCRONIZACION"
                markDraftSyncError(op, message, status)
            }
            SyncResult.Error
        }
    }

    private suspend fun markDraftSyncError(op: SyncQueueEntity, message: String, status: String = "ERROR_SINCRONIZACION") {
        val draft = inspectionRepository.findDraftByDocumentId(op.documentId, op.userId) ?: return
        database.inspectionDraftDao().markError(draft.id, status, if (isFieldReport(op.entityType)) draft.updatedAt else now(), message)
    }

    private suspend fun applyReceipt(op: SyncQueueEntity, receipt: SyncOperationResult): String? = database.withTransaction {
        val version = requireNotNull(receipt.serverVersion) { "La respuesta no contiene la versión confirmada" }
        inspectionRepository.markSynced(op.id, version, receipt.folio, receipt.folioStatus)

        val queue = database.syncQueueDao()
        if (isFieldReport(op.entityType)) {
            val draft = inspectionRepository.findDraftByDocumentId(op.documentId, op.userId) ?: return@withTransaction null
            val next = pendingAfterReceipt(draft)
            if (next?.baseVersion == null && next != null) queue.setBaseVersion(next.id, version, now())
            val folio = receipt.folio ?: draft.folio
            val folioStatus = receipt.folioStatus ?: draft.folioStatus
            val state = fieldStatusAfterReceipt(op.entityType, op.action, draft.status,
                json.parseToJsonElement(op.payloadJson) as JsonObject, next != null)
            database.inspectionDraftDao().markSynced(draft.id, state, draft.updatedAt, version, version, folio, folioStatus)
            return@withTransaction folio.takeIf { it != draft.folio && folioStatus != "PROVISIONAL" }
        }
        val pendingUpdate = queue.findPendingUpdateByDocument(op.userId, op.documentId)
        val pendingClose = queue.findPendingCloseByDocument(op.userId, op.documentId)
        val next = pendingUpdate ?: pendingClose
        if (op.action != "CLOSE" && next?.status == "PENDIENTE" && next.lastAttemptAt == null) {
            if (next.baseVersion == null) {
                queue.setBaseVersion(next.id, version, now())
            } else if (op.action == "UPDATE" && op.baseVersion != null) {
                queue.rebasePendingOperation(next.id, op.baseVersion, version, now())
            }
        }

        val draft = inspectionRepository.findDraftByDocumentId(op.documentId, op.userId) ?: return@withTransaction null
        val folio = receipt.folio ?: draft.folio
        val folioStatus = receipt.folioStatus ?: draft.folioStatus
        val status = when {
            op.action == "CLOSE" || pendingClose != null || draft.status == "CERRADA" -> "CERRADA"
            pendingUpdate != null -> "LISTO_PARA_SINCRONIZAR"
            draft.payloadChecksum != op.payloadChecksum -> draft.status
            inspectionRepository.cachedInspection(op.userId, op.documentId)?.status == "SINCRONIZADO" ||
                queue.findByDocument(op.userId, op.deviceId, op.documentId).any { it.action == "CLOSE" && it.status == "SINCRONIZADO" } -> "CERRADA"
            folio.isNotBlank() && folioStatus != "PROVISIONAL" -> "SINCRONIZADO"
            else -> "LISTO_PARA_SINCRONIZAR"
        }
        database.inspectionDraftDao().markSynced(draft.id, status, now(), version, version, folio, folioStatus)
        folio.takeIf { it != draft.folio && folioStatus != "PROVISIONAL" }
    }


    private fun validateEvidenceForUpload(evidence: InspectionEvidenceLocalEntity, type: String): String? {
        if (evidence.sizeBytes > MAX_EVIDENCE_BYTES) return "EVIDENCE_TOO_LARGE"

        val totalChunks = ((evidence.sizeBytes + CHUNK_SIZE - 1) / CHUNK_SIZE)
        if (totalChunks > MAX_CHUNKS) return "TOO_MANY_CHUNKS"

        if (evidence.contentType !in setOf("image/jpeg", "image/png") &&
            !(type == FIELD_CITATION && evidence.contentType == "application/pdf")) {
            return "INVALID_CONTENT_TYPE"
        }

        if (evidence.fileName.length > 255) return "INVALID_FILE_NAME"

        return null
    }


    private suspend fun uploadEvidenceChunksWithResume(
        documentId: String,
        evidence: InspectionEvidenceLocalEntity,
        deviceId: String,
        token: String,
        entityType: String,
        userId: Long,
    ): EvidenceChunkResponse? {
        val statusResponse = try {
            api.getEvidenceStatus(token, documentId, evidence.evidenceId, entityType)
                .takeIf { it.documentId == documentId && it.evidenceId == evidence.evidenceId }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (statusResponse?.complete == true && statusResponse.serverEvidenceId != null) {
            val total = statusResponse.totalChunks.takeIf { it > 0 } ?: (evidence.sizeBytes + CHUNK_SIZE - 1) / CHUNK_SIZE
            return EvidenceChunkResponse(
                documentId = documentId, evidenceId = evidence.evidenceId, chunkIndex = -1,
                received = true, replay = true, receivedChunks = total, totalChunks = total, complete = true,
                serverEvidenceId = statusResponse.serverEvidenceId, serverVersion = statusResponse.serverVersion,
            )
        }

        val chunks = try {
            if (entityType in setOf(FIELD_CITATION, FIELD_OCR)) {
                val bytes = if (entityType == FIELD_CITATION) {
                    CitationAttachments.read(context, userId, documentId, evidence.fileName, evidence.contentUri)
                } else OcrImages.read(context, userId, deviceId, documentId, evidence.fileName, evidence.contentUri)
                check(bytes.size == evidence.sizeBytes && sha256(bytes).equals(evidence.sha256, true))
                (bytes.indices step CHUNK_SIZE).map { start -> bytes.copyOfRange(start, minOf(start + CHUNK_SIZE, bytes.size)) }
            } else readEvidenceChunksStream(evidence.contentUri)
        } catch (e: IOException) {
            database.inspectionEvidenceLocalDao().updateStatus(evidence.id, "ERROR_REINTENTABLE", null, evidence.uploadedChunks, now())
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            database.inspectionEvidenceLocalDao().updateStatus(evidence.id, "ERROR", null, evidence.uploadedChunks, now())
            return null
        }
        if (chunks.isEmpty()) {
            database.inspectionEvidenceLocalDao().updateStatus(evidence.id, "ERROR", null, evidence.uploadedChunks, now())
            return null
        }
        val totalChunks = chunks.size

        val receivedIndices = statusResponse?.received.orEmpty().filter { it in chunks.indices }.toMutableSet()
        val missingIndices = chunks.indices.filter { it !in receivedIndices }.ifEmpty { listOf(chunks.lastIndex) }
        var lastResponse: EvidenceChunkResponse? = null

        for (chunkIndex in missingIndices) {
            if (chunkIndex >= chunks.size) break
            val chunk = chunks[chunkIndex]

            if (chunk.size > CHUNK_SIZE) {
                database.inspectionEvidenceLocalDao().updateStatus(evidence.id, "ERROR", null, "CHUNK_TOO_LARGE", now())
                return null
            }

            val chunkSha256 = sha256(chunk.copyOf())
            val chunkBase64 = android.util.Base64.encodeToString(chunk, android.util.Base64.NO_WRAP)

            val estimatedRequestSize = chunkBase64.length + 500
            if (estimatedRequestSize > MAX_REQUEST_BYTES) {
                database.inspectionEvidenceLocalDao().updateStatus(evidence.id, "ERROR", null, "REQUEST_TOO_LARGE", now())
                return null
            }

            val request = EvidenceChunkRequest(
                documentId = documentId,
                evidenceId = evidence.evidenceId,
                chunkIndex = chunkIndex,
                totalChunks = totalChunks,
                chunkSha256 = chunkSha256,
                contentBase64 = chunkBase64,
                contentType = evidence.contentType,
                fileName = evidence.fileName,
                fileSha256 = evidence.sha256,
                capturedAt = evidence.capturedAt,
                deviceId = deviceId,
                entityType = entityType.takeIf(::isFieldReport),
                reason = evidence.reason,
            )

            try {
                val response = api.uploadEvidenceChunk(token, request)

                if (!response.received) {
                    return null
                }

                lastResponse = response

                receivedIndices.add(chunkIndex)
                val uploadedCsv = receivedIndices.sorted().joinToString(",")
                database.inspectionEvidenceLocalDao().updateChunks(
                    evidence.id,
                    chunkIndex,
                    totalChunks,
                    uploadedCsv,
                    now()
                )

                if (response.complete && response.serverEvidenceId != null) {
                    break
                }

            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                return lastResponse
            } catch (e: Exception) {
                database.inspectionEvidenceLocalDao().updateStatus(evidence.id, "ERROR", null, e.message ?: "UNKNOWN_ERROR", now())
                return null
            }
        }

        return lastResponse
    }


    private suspend fun readEvidenceChunksStream(contentUri: String): List<ByteArray> {
        val uri = Uri.parse(contentUri)
        val inputStream = context.contentResolver.openInputStream(uri) ?: return emptyList()

        val chunks = mutableListOf<ByteArray>()
        var totalBytes = 0L

        try {
            val buffer = ByteArray(CHUNK_SIZE)
            while (true) {
                var filled = 0
                while (filled < CHUNK_SIZE) {
                    val read = inputStream.read(buffer, filled, CHUNK_SIZE - filled)
                    if (read <= 0) break
                    filled += read
                }
                if (filled == 0) break
                totalBytes += filled
                if (totalBytes > MAX_EVIDENCE_BYTES || chunks.size >= MAX_CHUNKS) {
                    return emptyList()
                }
                chunks.add(buffer.copyOf(filled))
            }
        } finally {
            inputStream.close()
        }

        return chunks
    }

    @Deprecated("Use readEvidenceChunksStream", ReplaceWith("readEvidenceChunksStream(contentUri)"))
    private suspend fun readEvidenceChunks(contentUri: String): List<ByteArray> = readEvidenceChunksStream(contentUri)


    suspend fun getEvidenceUploadStatus(
        documentId: String,
        evidenceId: String,
        token: String,
    ): EvidenceStatusResponse? {
        return try {
            api.getEvidenceStatus(token, documentId, evidenceId)
        } catch (e: Exception) {
            null
        }
    }
}

data class PendingSummary(val operations: List<PendingQueueRow>, val photos: Int)
