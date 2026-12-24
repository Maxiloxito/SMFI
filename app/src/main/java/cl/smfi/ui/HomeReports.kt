package cl.smfi.ui

import androidx.room.withTransaction
import cl.smfi.AppContainer
import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.FIELD_COMETIDO
import cl.smfi.data.api.FIELD_LANDING
import cl.smfi.data.repository.InspectionFilters
import cl.smfi.data.repository.InspectionInboxItem
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.inspectionInbox
import cl.smfi.data.repository.toInboxItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

data class HomePendingCounts(val incomplete: Int, val awaitingSync: Int, val needsAttention: Int)

private val unfinished = setOf("BORRADOR", "EN_PROGRESO", "EN_CURSO")
private val failed = setOf("CONFLICTO", "ERROR_SINCRONIZACION", "RECHAZADO")

internal enum class RecordGroup(val label: String) {
    UNFINISHED("Sin terminar"), PENDING("Por enviar"), SENT("Enviados"), PROBLEM("Con problemas")
}

internal fun InspectionInboxItem.group(): RecordGroup = when {
    error != null || status in failed -> RecordGroup.PROBLEM
    status in unfinished -> RecordGroup.UNFINISHED
    local -> RecordGroup.PENDING
    else -> RecordGroup.SENT
}

internal fun List<InspectionInboxItem>.homeCounts(): HomePendingCounts {
    val errors = count { it.error != null || it.status in failed }
    val drafts = count { it.error == null && it.status in unfinished }
    return HomePendingCounts(drafts, size - drafts - errors, errors)
}

internal fun AppContainer.observeHomeReports(session: LocalSession) = database.invalidationTracker
    .createFlow("inspection_draft", "sync_queue", "inspection_evidence_local", "inspection_cache")
    .onStart {
        try {
            inspectionRepository.discardEmptyDrafts(session.userId, session.deviceId, startedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("SMFI", "Limpieza de borradores vacíos: ${e.javaClass.simpleName}")
        }
    }
    .map {
        try {
            val reports = database.withTransaction {
                val inspections = inspectionRepository.pendingInbox(session.userId, session.deviceId, includeDrafts = true)
                val fields = listOf(FIELD_COMETIDO, FIELD_LANDING, FIELD_CAPTURE, FIELD_CITATION).flatMap { type ->
                    fieldReports.visible(session.userId, session.deviceId, type)
                        .filter { it.pending }
                        .map { it.toInboxItem() }
                }
                inspectionInbox(inspections, fields, InspectionFilters())
            }
            Result.success(reports)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }.distinctUntilChanged()
