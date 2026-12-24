package cl.smfi.data.repository

import androidx.room.withTransaction
import cl.smfi.data.api.FolioApi
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.api.fieldFolioPrefix
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.db.InspectionDraftEntity
import cl.smfi.data.db.ReservedFolioEntity
import cl.smfi.data.db.SmfiDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

class FolioRepository(
    private val database: SmfiDatabase,
    private val api: FolioApi,
    private val inspections: InspectionRepository,
    private val lowBalance: Int = 10,
) {
    private val pool = database.reservedFolioDao()
    private val replenishMutex = Mutex()

    fun observeBalance(userId: Long, deviceId: String): Flow<Int> = pool.observeBalance(userId, deviceId, TYPE)

    suspend fun createDraft(userId: Long, deviceId: String, token: String?): InspectionDraftEntity =
        createWithFolio(userId, deviceId, token, TYPE) { documentId, folio, status ->
            inspections.createDraft(
                userId, deviceId, InspectionRequest(documentId = documentId, folio = folio),
                folio = folio, folioStatus = status,
            )
        }

    internal suspend fun createWithFolio(
        userId: Long, deviceId: String, token: String?, type: String,
        create: suspend (documentId: String, folio: String, status: String) -> InspectionDraftEntity,
    ): InspectionDraftEntity {
        val documentId = UUID.randomUUID().toString()
        val returned = pool.nextReturned(userId, deviceId, type)
        val assigned = token?.takeIf { returned == null }?.let {
            requestFolio { api.assign(it, deviceId, documentId, type) }
                ?.takeIf { it.documentType == type && it.status == "EMITIDO" && numberOf(it.folio, type) != null }
        }
        return database.withTransaction {
            val reserved = if (assigned == null) pool.nextReturned(userId, deviceId, type) ?: pool.nextNumber(userId, deviceId, type) else null
            if (reserved != null) check(pool.take(userId, deviceId, type, reserved, documentId) == 1)
            val folio = assigned?.folio ?: reserved?.let { formatNumber(it, type) } ?: "PROV-$documentId"
            val status = when {
                assigned != null -> "EMITIDO"
                reserved != null -> "RESERVADO"
                else -> "PROVISIONAL"
            }
            val draft = create(documentId, folio, status)
            if (assigned == null) {
                database.auditFolio(draft, "FOLIO_ASSIGNED", draft.createdAt, pool.balance(userId, deviceId, type), token != null)
            }
            draft
        }
    }

    suspend fun replenish(userId: Long, deviceId: String, token: String, type: String = TYPE) = replenishMutex.withLock {
        if (pool.balance(userId, deviceId, type) >= lowBalance) return@withLock
        val range = requestFolio { api.reserve(token, deviceId, type) } ?: return@withLock
        if (range.documentType != type || range.deviceId != deviceId || range.count !in 1..500) return@withLock
        val first = numberOf(range.from, type) ?: return@withLock
        val last = numberOf(range.to, type) ?: return@withLock
        if (last < first || last - first != range.count - 1L) return@withLock
        pool.insert((first..last).map { ReservedFolioEntity(userId, deviceId, type, it) })
    }

    private suspend fun <T> requestFolio(request: suspend () -> T): T? = try {
        withTimeoutOrNull(8_000) { request() }
    } catch (exception: CancellationException) {
        throw exception
    } catch (_: Exception) {
        null
    }

    private fun numberOf(folio: String, type: String): Long? = folio.removePrefix("${fieldFolioPrefix(type)}-").toLongOrNull()
        ?.takeIf { it > 0 && formatNumber(it, type) == folio }

    private fun formatNumber(number: Long, type: String): String = "${fieldFolioPrefix(type)}-${number.toString().padStart(6, '0')}"

    private companion object {
        const val TYPE = "INSPECCION"
    }
}

internal suspend fun SmfiDatabase.releaseUnusedInspectionFolio(draft: InspectionDraftEntity, timestamp: String) {
    if (draft.serverVersion != null) return
    val pool = reservedFolioDao()
    val released = when (draft.folioStatus) {
        "RESERVADO" -> pool.returnUnused(draft.userId, draft.deviceId, draft.documentType, draft.documentId) == 1
        "EMITIDO" -> {
            val number = draft.folio.removePrefix("${fieldFolioPrefix(draft.documentType)}-").toLongOrNull()
            number != null && pool.returnIssued(ReservedFolioEntity(draft.userId, draft.deviceId, draft.documentType, number, returned = true)) != -1L
        }
        else -> false
    }
    if (released) {
        auditFolio(draft, "FOLIO_RELEASED", timestamp, pool.balance(draft.userId, draft.deviceId, draft.documentType))
    }
}

private suspend fun SmfiDatabase.auditFolio(
    draft: InspectionDraftEntity,
    event: String,
    timestamp: String,
    balance: Int,
    onlineAssignmentFailed: Boolean = false,
) {
    auditLogDao().insert(
        AuditLogEntity(
            eventId = UUID.randomUUID().toString(), userId = draft.userId, deviceId = draft.deviceId,
            eventType = event, entityType = "FOLIOS", entityId = draft.documentId, timestamp = timestamp,
            detailsJson = buildJsonObject {
                put("folio", draft.folio)
                put("folioStatus", draft.folioStatus)
                put("balance", balance)
                if (onlineAssignmentFailed) put("onlineAssignmentFailed", true)
            }.toString(),
        ),
    )
}
