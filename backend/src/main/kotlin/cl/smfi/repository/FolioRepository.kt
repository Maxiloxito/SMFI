package cl.smfi.repository

import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.conflict
import cl.smfi.folio.FolioRules
import cl.smfi.inspection.InspectionRules
import cl.smfi.security.Tokens
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource


internal fun Connection.allocateFolio(documentType: String, timestamp: String): Pair<Long, String> {
    update(
        "UPDATE folio_sequences SET next_number = next_number + 1, updated_at = ? WHERE document_type = ?",
        listOf(timestamp, documentType),
    )
    val next = query("SELECT next_number FROM folio_sequences WHERE document_type = ?", listOf(documentType)) {
        it.getLong("next_number")
    }.first()
    val number = next - 1
    return number to InspectionRules.folio(documentType, number)
}

internal fun Connection.insertFolio(
    documentType: String,
    folio: String,
    status: String,
    deviceId: String,
    reservationId: Long?,
    documentId: String?,
    assignedAt: String,
    usedAt: String?,
) {
    update(
        "INSERT INTO folios (document_type, folio, status, device_id, reservation_id, document_id, assigned_at, used_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        listOf(documentType, folio, status, deviceId, reservationId, documentId, assignedAt, usedAt),
    )
}

internal fun Connection.recordFolioRemap(
    documentType: String,
    documentId: String,
    localFolio: String,
    definitiveFolio: String,
    reason: String,
    user: String,
    deviceId: String,
    timestamp: String,
) {
    update(
        "INSERT INTO folio_remaps (document_type, document_id, local_folio, definitive_folio, reason, remapped_by, " +
            "device_id, remapped_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        listOf(documentType, documentId, localFolio, definitiveFolio, reason, user, deviceId, timestamp),
    )
}

internal fun Connection.resolveFolio(
    documentType: String,
    documentId: String,
    username: String,
    timestamp: String,
    requested: String,
    deviceId: String,
    allowRemap: Boolean,
): Pair<String, String> {
    val value = requested.trim()
    if (value.startsWith(InspectionRules.PROVISIONAL_PREFIX)) {
        val uuid = value.removePrefix(InspectionRules.PROVISIONAL_PREFIX)
        if (!InspectionRules.esUuid(uuid)) {
            throw badRequest(ErrorCode.INVALID_FOLIO, "El folio provisional no tiene un UUID válido.", mapOf("folio" to value))
        }
        return value to "PROVISIONAL"
    }
    if (value.isNotEmpty()) {
        val used = update(
            "UPDATE folios SET status = 'USADO', document_id = ?, used_at = ? WHERE document_type = ? AND folio = ? " +
                "AND status IN ('EMITIDO', 'RESERVADO') AND (device_id = '' OR device_id = ?) " +
                "AND (reservation_id IS NULL OR reservation_id IN (SELECT id FROM folio_reservations WHERE reserved_by = ?))",
            listOf(documentId, timestamp, documentType, value, deviceId, username),
        )
        if (used == 1) return value to "DEFINITIVO"

        val number = value.substringAfter('-').toLongOrNull()
        if (!allowRemap || number == null || number < 1 || value != InspectionRules.folio(documentType, number)) {
            val exists = query(
                "SELECT id FROM folios WHERE document_type = ? AND folio = ?",
                listOf(documentType, value),
            ) { it.getLong("id") }.firstOrNull()
            if (exists != null) {
                throw conflict(ErrorCode.FOLIO_TAKEN, "El folio $value ya fue usado o está reservado para otra cuenta o dispositivo.", mapOf("folio" to value))
            }
            throw badRequest(ErrorCode.INVALID_FOLIO, "El folio $value no fue emitido para este tipo de documento.", mapOf("folio" to value))
        }
    }
    val (_, folio) = allocateFolio(documentType, timestamp)
    insertFolio(documentType, folio, "USADO", deviceId, null, documentId, timestamp, timestamp)
    if (value.isNotEmpty() && value != folio) {
        recordFolioRemap(documentType, documentId, value, folio, FolioRules.REASON_COLISION, username, deviceId, timestamp)
    }
    return folio to "DEFINITIVO"
}

sealed class AssignOutcome {
    data class Assigned(val folio: String, val replay: Boolean) : AssignOutcome()
    object KeyReused : AssignOutcome()
}

data class FolioReservation(
    val reservationId: Long,
    val documentType: String,
    val deviceId: String,
    val from: String,
    val to: String,
    val count: Int,
)

data class FolioRelease(val released: List<String>, val skipped: List<String>)

sealed class ReconcileOutcome {
    data class Confirmed(val folio: String, val serverVersion: Int) : ReconcileOutcome()

    data class Remapped(val localFolio: String, val definitiveFolio: String, val reason: String, val serverVersion: Int) : ReconcileOutcome()

    data class Replay(
        val localFolio: String,
        val definitiveFolio: String,
        val remapped: Boolean,
        val reason: String?,
        val serverVersion: Int?,
    ) : ReconcileOutcome()

    object Archived : ReconcileOutcome()

    object NotFound : ReconcileOutcome()
    object WrongOwner : ReconcileOutcome()
}

data class FolioRemapEntry(
    val id: Long,
    val documentType: String,
    val documentId: String,
    val localFolio: String?,
    val definitiveFolio: String?,
    val reason: String?,
    val remappedBy: String?,
    val deviceId: String?,
    val remappedAt: String?,
)

class FolioRepository(private val dataSource: DataSource) {

    fun assign(documentType: String, idempotencyKey: String, deviceId: String, timestamp: String): AssignOutcome =
        try {
            dataSource.inTransaction { connection ->
                val existing = connection.findIdempotency(idempotencyKey, deviceId)
                if (existing != null) return@inTransaction replay(existing, documentType)

                val (_, folio) = connection.allocateFolio(documentType, timestamp)
                connection.insertFolio(documentType, folio, STATUS_EMITIDO, deviceId, null, null, timestamp, null)
                connection.update(
                    "INSERT INTO folio_idempotency (idempotency_key, device_id, document_type, folio, created_at) VALUES (?, ?, ?, ?, ?)",
                    listOf(idempotencyKey, deviceId, documentType, folio, timestamp),
                )
                AssignOutcome.Assigned(folio, replay = false)
            }
        } catch (error: SQLException) {
            if (!error.isDuplicateKey()) throw error
            val existing = dataSource.query(
                "SELECT document_type, folio FROM folio_idempotency WHERE idempotency_key = ? AND device_id = ?",
                listOf(idempotencyKey, deviceId),
            ) { it.getString("document_type") to it.getString("folio") }.firstOrNull() ?: throw error
            replay(existing, documentType)
        }

    fun reserve(documentType: String, deviceId: String, size: Int, user: String, timestamp: String): FolioReservation =
        dataSource.inTransaction { connection ->
            connection.update(
                "UPDATE folio_sequences SET next_number = next_number + ?, updated_at = ? WHERE document_type = ?",
                listOf(size.toLong(), timestamp, documentType),
            )
            val next = connection.query(
                "SELECT next_number FROM folio_sequences WHERE document_type = ?",
                listOf(documentType),
            ) { it.getLong("next_number") }.first()
            val fromNumber = next - size
            val toNumber = next - 1
            val reservationId = connection.insertReturningId(
                "INSERT INTO folio_reservations (document_type, device_id, range_from, range_to, reserved_at, reserved_by) " +
                    "VALUES (?, ?, ?, ?, ?, ?)",
                listOf(documentType, deviceId, fromNumber, toNumber, timestamp, user),
            )
            for (number in fromNumber..toNumber) {
                connection.insertFolio(
                    documentType, InspectionRules.folio(documentType, number), STATUS_RESERVADO,
                    deviceId, reservationId, null, timestamp, null,
                )
            }
            FolioReservation(
                reservationId = reservationId,
                documentType = documentType,
                deviceId = deviceId,
                from = InspectionRules.folio(documentType, fromNumber),
                to = InspectionRules.folio(documentType, toNumber),
                count = size,
            )
        }

    fun release(documentType: String, deviceId: String, user: String, folios: List<String>): FolioRelease =
        dataSource.inTransaction { connection ->
            val released = mutableListOf<String>()
            val skipped = mutableListOf<String>()
            folios.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { folio ->
                val changed = connection.update(
                    "UPDATE folios SET status = ? WHERE document_type = ? AND folio = ? AND status = ? AND device_id = ? " +
                        "AND (reservation_id IS NULL OR reservation_id IN (SELECT id FROM folio_reservations WHERE reserved_by = ?))",
                    listOf(STATUS_DEVUELTO, documentType, folio, STATUS_RESERVADO, deviceId, user),
                )
                if (changed > 0) released += folio else skipped += folio
            }
            FolioRelease(released, skipped)
        }

    fun reconcile(
        documentType: String,
        documentId: String,
        deviceId: String,
        localFolio: String?,
        user: String,
        timestamp: String,
        fiscalUserId: Long?,
    ): ReconcileOutcome = dataSource.inTransaction { connection ->
        val source = when (documentType) {
            "COMETIDO" -> listOf(FolioTable("cometido_reports", "cometido_history", "cometido_id"))
            "CONTROL_DESEMBARQUE" -> listOf(FolioTable("landing_controls", "landing_history", "landing_id"))
            "CAPTURA" -> listOf(FolioTable("capture_records", "capture_history", "capture_id"))
            "CITACION" -> listOf(FolioTable("citations", "citation_history", "citation_id"))
            else -> emptyList()
        } + FolioTable("inspections", "inspection_history", "inspection_id")
        val row = source.firstNotNullOfOrNull { table ->
            val typed = table.documents == "inspections"
            connection.query(
                "SELECT id, folio, folio_status, status, version, created_by FROM ${table.documents} " +
                    "WHERE document_id = ?" + (if (typed) " AND document_type = ?" else "") + " FOR UPDATE",
                if (typed) listOf(documentId, documentType) else listOf(documentId),
            ) {
                DocumentFolioRow(table, it.getLong("id"), it.getString("folio"), it.getString("folio_status"),
                    it.getString("status"), it.getInt("version"), it.getString("created_by"))
            }.firstOrNull()
        } ?: return@inTransaction ReconcileOutcome.NotFound
        val current = row

        if (fiscalUserId != null) {
            if (current.createdBy != user) return@inTransaction ReconcileOutcome.WrongOwner
            val owner = connection.query(
                "SELECT user_id, device_key FROM sync_applied_operations WHERE document_id = ? AND server_version = 1",
                listOf(documentId),
            ) { it.getLong("user_id") to it.getString("device_key") }.firstOrNull()
            if (owner != null && owner != (fiscalUserId to Tokens.sha256(deviceId))) {
                return@inTransaction ReconcileOutcome.WrongOwner
            }
        }

        if (current.status in setOf(ANULADO, "ARCHIVADO", "ANULADA", "ARCHIVADA")) return@inTransaction ReconcileOutcome.Archived

        if (current.folioStatus == FOLIO_DEFINITIVO) {
            val remap = connection.lastRemap(documentType, documentId)
            val version = connection.query(
                "SELECT version FROM ${current.table.history} WHERE ${current.table.documentKey} = ? AND action = 'FOLIO_RECONCILED' ORDER BY version DESC LIMIT 1",
                listOf(current.id),
            ) { it.getInt("version") }.firstOrNull()
            return@inTransaction ReconcileOutcome.Replay(
                localFolio = remap?.first ?: current.folio,
                definitiveFolio = remap?.second ?: current.folio,
                remapped = remap != null,
                reason = remap?.third,
                serverVersion = version,
            )
        }

        val local = localFolio?.trim()?.takeIf { it.isNotEmpty() } ?: current.folio
        val provisional = local.startsWith(InspectionRules.PROVISIONAL_PREFIX)
        val ownedReservation = if (provisional) null else connection.query(
            "SELECT id FROM folios WHERE document_type = ? AND folio = ? AND status IN (?, ?) AND device_id = ? " +
                "AND (? = TRUE OR reservation_id IS NULL OR reservation_id IN (SELECT id FROM folio_reservations WHERE reserved_by = ?)) FOR UPDATE",
            listOf(documentType, local, STATUS_RESERVADO, STATUS_EMITIDO, deviceId, fiscalUserId == null, user),
        ) { it.getLong("id") }.firstOrNull()

        if (ownedReservation != null) {
            val confirmed = connection.update(
                "UPDATE folios SET status = ?, document_id = ?, used_at = ? WHERE id = ? AND status IN (?, ?) AND device_id = ?",
                listOf(STATUS_USADO, documentId, timestamp, ownedReservation, STATUS_RESERVADO, STATUS_EMITIDO, deviceId),
            )
            if (confirmed == 1) {
                connection.reconcileDocument(current, local, user, timestamp, "folio reservado $local confirmado", null)
                return@inTransaction ReconcileOutcome.Confirmed(local, current.version + 1)
            }
        }

        val reason = if (provisional) FolioRules.REASON_CONCILIACION else FolioRules.REASON_COLISION
        val (_, newFolio) = connection.allocateFolio(documentType, timestamp)
        connection.insertFolio(documentType, newFolio, STATUS_USADO, deviceId, null, documentId, timestamp, timestamp)
        connection.recordFolioRemap(documentType, documentId, local, newFolio, reason, user, deviceId, timestamp)
        connection.reconcileDocument(current, newFolio, user, timestamp, "folio $local → $newFolio (motivo=$reason)", reason)
        ReconcileOutcome.Remapped(local, newFolio, reason, current.version + 1)
    }

    fun remaps(documentId: String?, documentType: String?, page: Int, pageSize: Int): Pair<List<FolioRemapEntry>, Long> {
        val conditions = mutableListOf<String>()
        val params = mutableListOf<Any?>()
        documentId?.let { conditions += "document_id = ?"; params += it }
        documentType?.let { conditions += "document_type = ?"; params += it }
        val where = if (conditions.isEmpty()) "" else " WHERE " + conditions.joinToString(" AND ")
        val total = dataSource.query("SELECT COUNT(*) AS total FROM folio_remaps$where", params) { it.getLong("total") }.first()
        val offset = (page - 1).toLong() * pageSize
        val items = dataSource.query(
            "SELECT * FROM folio_remaps$where ORDER BY id DESC LIMIT ? OFFSET ?",
            params + listOf(pageSize, offset),
        ) { it.toRemap() }
        return items to total
    }


    private fun replay(existing: Pair<String, String>, documentType: String): AssignOutcome =
        if (existing.first != documentType) AssignOutcome.KeyReused
        else AssignOutcome.Assigned(existing.second, replay = true)

    private fun Connection.findIdempotency(key: String, deviceId: String): Pair<String, String>? =
        query("SELECT document_type, folio FROM folio_idempotency WHERE idempotency_key = ? AND device_id = ?", listOf(key, deviceId)) {
            it.getString("document_type") to it.getString("folio")
        }.firstOrNull()

    private fun Connection.lastRemap(documentType: String, documentId: String): Triple<String?, String?, String?>? =
        query(
            "SELECT local_folio, definitive_folio, reason FROM folio_remaps WHERE document_type = ? AND document_id = ? ORDER BY id DESC",
            listOf(documentType, documentId),
        ) { Triple(it.getString("local_folio"), it.getString("definitive_folio"), it.getString("reason")) }.firstOrNull()

    private fun Connection.reconcileDocument(
        row: DocumentFolioRow,
        folio: String,
        user: String,
        timestamp: String,
        changes: String,
        reason: String?,
    ) {
        val version = row.version + 1
        update(
            "UPDATE ${row.table.documents} SET folio = ?, folio_status = ?, version = ?, updated_by = ?, updated_at = ? WHERE id = ?",
            listOf(folio, FOLIO_DEFINITIVO, version, user, timestamp, row.id),
        )
        update(
            "INSERT INTO ${row.table.history} (${row.table.documentKey}, version, action, changed_by, changed_at, changes, " +
                "previous_snapshot, critical, reason) VALUES (?, ?, 'FOLIO_RECONCILED', ?, ?, ?, ?, FALSE, ?)",
            listOf(
                row.id, version, user, timestamp, changes.take(2000),
                "folio=${row.folio}; folioStatus=${row.folioStatus}; versión=${row.version}".take(4000), reason,
            ),
        )
    }

    private companion object {
        const val STATUS_EMITIDO = "EMITIDO"
        const val STATUS_RESERVADO = "RESERVADO"
        const val STATUS_USADO = "USADO"
        const val STATUS_DEVUELTO = "DEVUELTO"
        const val FOLIO_DEFINITIVO = "DEFINITIVO"
        const val ANULADO = "ANULADO"
    }
}

private data class FolioTable(val documents: String, val history: String, val documentKey: String)

private data class DocumentFolioRow(
    val table: FolioTable,
    val id: Long,
    val folio: String,
    val folioStatus: String,
    val status: String,
    val version: Int,
    val createdBy: String,
)

private fun ResultSet.toRemap(): FolioRemapEntry = FolioRemapEntry(
    id = getLong("id"),
    documentType = getString("document_type"),
    documentId = getString("document_id"),
    localFolio = getString("local_folio"),
    definitiveFolio = getString("definitive_folio"),
    reason = getString("reason"),
    remappedBy = getString("remapped_by"),
    deviceId = getString("device_id"),
    remappedAt = getString("remapped_at"),
)
