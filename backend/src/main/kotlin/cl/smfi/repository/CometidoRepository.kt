package cl.smfi.repository

import cl.smfi.cometido.CometidoRules
import cl.smfi.entity.CometidoDetail
import cl.smfi.entity.CometidoEvidence
import cl.smfi.entity.CometidoHistory
import cl.smfi.entity.CometidoParticipant
import cl.smfi.entity.CometidoReport
import cl.smfi.entity.CometidoSummary
import cl.smfi.entity.CometidoVehicle
import cl.smfi.inspection.InspectionRules
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

class CometidoRepository(private val dataSource: DataSource) {

    fun createInTransaction(
        connection: Connection,
        report: CometidoReport,
        participants: List<CometidoParticipant>,
        vehicles: List<CometidoVehicle>,
        timestamp: String,
        user: String,
        deviceId: String = "",
        requestedFolio: String = "",
    ): CometidoReport {
        connection.query(
            "SELECT id FROM cometido_reports WHERE document_id = ?",
            listOf(report.documentId)
        ) { it.getLong("id") }.firstOrNull()?.let { existing ->
            throw SQLException("Duplicate entry", "23505", 1062)
        }

        val (folio, folioStatus) = connection.resolveFolio(
            CometidoRules.DOCUMENT_TYPE, report.documentId, user, timestamp, requestedFolio, deviceId,
            allowRemap = requestedFolio.isNotEmpty(),
        )

        val id = connection.insertReturningId(
            """
            INSERT INTO cometido_reports (
                document_id, folio, folio_status, document_type, status,
                cometido_type, event_date, start_time, end_time,
                viatic_type, overtime_type, overtime_qty,
                observations, signature_responsible, signature_vobo, signature_refusal,
                version, review_pending, review_reason, reviewed_by, reviewed_at,
                created_by, created_at, updated_by, updated_at,
                archived_by, archived_at, archive_reason, activities, signature_responsible_at, signature_vobo_at, signature_refusal_at
            ) VALUES (?,?,?,?,?, ?,?,?,?, ?,?,?, ?,?,?,?, ?,?,?,?,?, ?,?,?,?, ?,?,?,?, ?,?,?)
            """.trimIndent(),
            listOf(
                report.documentId, folio, folioStatus, CometidoRules.DOCUMENT_TYPE, report.status,
                report.cometidoType, report.eventDate, report.startTime, report.endTime,
                report.viaticType, report.overtimeType, report.overtimeQty,
                report.observations, report.signatureResponsible, report.signatureVobo, report.signatureRefusal,
                report.version, report.reviewPending, report.reviewReason, report.reviewedBy, report.reviewedAt,
                report.createdBy, report.createdAt, report.updatedBy, report.updatedAt,
                report.archivedBy, report.archivedAt, report.archiveReason, report.activities,
                report.signatureResponsibleAt, report.signatureVoboAt, report.signatureRefusalAt,
            ),
        )

        connection.writeChildren(id, participants, vehicles)
        connection.appendHistory(
            id, 1, "CREAR_BORRADOR", user, timestamp,
            changes = "Creación de borrador",
            previousSnapshot = "{}",
        )
        return report.copy(id = id, folio = folio, folioStatus = folioStatus)
    }

    private fun Connection.writeChildren(id: Long, participants: List<CometidoParticipant>, vehicles: List<CometidoVehicle>) {
        participants.forEach { p ->
            insertReturningId(
                "INSERT INTO cometido_participants (cometido_id, program_institution, rut, full_name, display_order) VALUES (?,?,?,?,?)",
                listOf(id, p.programInstitution, p.rut, p.fullName, p.displayOrder),
            )
        }

        vehicles.forEach { v ->
            insertReturningId(
                "INSERT INTO cometido_vehicles (cometido_id, plate, km_start, km_end, observations, display_order) VALUES (?,?,?,?,?,?)",
                listOf(id, v.plate, v.kmStart, v.kmEnd, v.observations, v.displayOrder),
            )
        }

    }

    fun create(
        report: CometidoReport,
        participants: List<CometidoParticipant>,
        vehicles: List<CometidoVehicle>,
        timestamp: String,
        user: String,
    ): CometidoReport = try {
        dataSource.inTransaction { connection ->
            createInTransaction(connection, report, participants, vehicles, timestamp, user)
        }
    } catch (error: SQLException) {
        if (!error.isDuplicateKey()) throw error
        val existing = dataSource.query(
            "SELECT id FROM cometido_reports WHERE document_id = ?",
            listOf(report.documentId),
        ) { it.getLong("id") }.firstOrNull()
        if (existing != null) {
            throw SQLException("Duplicate entry", "23505", 1062)
        }
        throw SQLException("Folio taken", "23505", 1062)
    }

    fun findById(id: Long): CometidoReport? =
        dataSource.query("$SELECT WHERE id = ?", listOf(id)) { it.toReport() }.firstOrNull()

    fun findById(connection: Connection, id: Long): CometidoReport? =
        connection.query("$SELECT WHERE id = ?", listOf(id)) { it.toReport() }.firstOrNull()

    fun lockById(connection: Connection, id: Long): CometidoReport? =
        connection.query("$SELECT WHERE id = ? FOR UPDATE", listOf(id)) { it.toReport() }.firstOrNull()

    fun lockByDocumentId(connection: Connection, documentId: String): CometidoReport? =
        connection.query("$SELECT WHERE document_id = ? FOR UPDATE", listOf(documentId)) { it.toReport() }.firstOrNull()

    fun countEvidence(connection: Connection, id: Long): Long =
        connection.query("SELECT COUNT(*) FROM cometido_evidence WHERE cometido_id = ?", listOf(id)) { it.getLong(1) }.single()

    fun findByDocumentId(documentId: String): CometidoReport? =
        dataSource.query("$SELECT WHERE document_id = ?", listOf(documentId)) { it.toReport() }.firstOrNull()

    fun findByFolio(folio: String): CometidoReport? =
        dataSource.query("$SELECT WHERE document_type = 'COMETIDO' AND folio = ?", listOf(folio)) { it.toReport() }.firstOrNull()

    fun detail(id: Long): CometidoDetail? = dataSource.connection.use { connection -> detail(connection, id) }

    fun detail(connection: Connection, id: Long, includeHistory: Boolean = true): CometidoDetail? {
        val report = findById(connection, id) ?: return null
        val participants = connection.query(
            "SELECT * FROM cometido_participants WHERE cometido_id = ? ORDER BY display_order, id",
            listOf(id),
        ) { it.toParticipant() }
        val vehicles = connection.query(
            "SELECT * FROM cometido_vehicles WHERE cometido_id = ? ORDER BY display_order, id",
            listOf(id),
        ) { it.toVehicle() }
        val evidence = connection.query(
            "SELECT id, cometido_id, file_name, content_type, size_bytes, sha256, captured_at, added_by, added_at FROM cometido_evidence WHERE cometido_id = ? ORDER BY id",
            listOf(id),
        ) { it.toEvidenceMeta() }
        val history = if (includeHistory) connection.query(
            "SELECT * FROM cometido_history WHERE cometido_id = ? ORDER BY version, id",
            listOf(id),
        ) { it.toHistory() } else emptyList()
        return CometidoDetail(report, participants, vehicles, evidence, history)
    }

    fun listSummaries(
        status: String? = null,
        fromDate: String? = null,
        toDate: String? = null,
        createdBy: String? = null,
        limit: Int = 50,
        offset: Int = 0,
    ): List<CometidoSummary> {
        val where = StringBuilder("WHERE 1=1")
        val args = mutableListOf<Any?>()
        if (status != null) { where.append(" AND status = ?"); args.add(status) }
        if (fromDate != null) { where.append(" AND event_date >= ?"); args.add(fromDate) }
        if (toDate != null) { where.append(" AND event_date <= ?"); args.add(toDate) }
        if (createdBy != null) { where.append(" AND created_by = ?"); args.add(createdBy) }
        val sql = """
            SELECT id, document_id, folio, folio_status, document_type, status,
                   cometido_type, event_date, start_time, end_time,
                   version, review_pending, created_by, created_at, updated_at
            FROM cometido_reports
            $where
            ORDER BY COALESCE(updated_at, created_at) DESC, id DESC
            LIMIT ? OFFSET ?
        """.trimIndent()
        args.add(limit)
        args.add(offset)
        return dataSource.query(sql, args) { it.toSummary() }
    }

    fun countSummaries(
        status: String? = null,
        fromDate: String? = null,
        toDate: String? = null,
        createdBy: String? = null,
    ): Long {
        val where = StringBuilder("WHERE 1=1")
        val args = mutableListOf<Any?>()
        if (status != null) { where.append(" AND status = ?"); args.add(status) }
        if (fromDate != null) { where.append(" AND event_date >= ?"); args.add(fromDate) }
        if (toDate != null) { where.append(" AND event_date <= ?"); args.add(toDate) }
        if (createdBy != null) { where.append(" AND created_by = ?"); args.add(createdBy) }
        val sql = "SELECT COUNT(*) AS total FROM cometido_reports $where"
        return dataSource.query(sql, args) { it.getLong("total") }.firstOrNull() ?: 0L
    }


    private fun Connection.appendHistory(
        cometidoId: Long,
        version: Int,
        action: String,
        user: String,
        timestamp: String,
        changes: String,
        previousSnapshot: String,
        critical: Boolean = false,
        reason: String? = null,
    ) {
        insertReturningId(
            """
            INSERT INTO cometido_history (cometido_id, version, action, changed_by, changed_at, changes, previous_snapshot, critical, reason)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            listOf(
                cometidoId, version, action, user, timestamp, changes, previousSnapshot,
                critical, reason?.take(500),
            ),
        )
    }

    companion object {
        private const val SELECT = "SELECT * FROM cometido_reports"
    }

    fun updateSignatureResponsible(
        connection: Connection,
        id: Long,
        signature: String,
        timestamp: String,
        updatedBy: String,
        updatedAt: String,
    ): CometidoReport {
        connection.update(
            "UPDATE cometido_reports SET signature_responsible = ?, signature_responsible_at = ?, updated_by = ?, updated_at = ?, version = version + 1 WHERE id = ?",
            listOf(signature, timestamp, updatedBy, updatedAt, id),
        )
        val updated = requireNotNull(findById(connection, id))
        connection.appendHistory(id, updated.version, "FIRMA_RESPONSABLE", updatedBy, timestamp, "Firma del responsable agregada", "{}")
        return updated
    }

    fun updateSignatureVobo(
        connection: Connection,
        id: Long,
        signature: String,
        timestamp: String,
        updatedBy: String,
        updatedAt: String,
    ): CometidoReport {
        connection.update(
            "UPDATE cometido_reports SET signature_vobo = ?, signature_vobo_at = ?, updated_by = ?, updated_at = ?, version = version + 1 WHERE id = ?",
            listOf(signature, timestamp, updatedBy, updatedAt, id),
        )
        val updated = requireNotNull(findById(connection, id))
        connection.appendHistory(id, updated.version, "FIRMA_VOBO", updatedBy, timestamp, "V°B° del Administrador agregado", "{}")
        return updated
    }

    fun updateSignatureRefusal(
        connection: Connection,
        id: Long,
        timestamp: String,
        updatedBy: String,
        updatedAt: String,
    ): CometidoReport {
        connection.update(
            "UPDATE cometido_reports SET signature_refusal = TRUE, signature_refusal_at = ?, updated_by = ?, updated_at = ?, version = version + 1 WHERE id = ?",
            listOf(timestamp, updatedBy, updatedAt, id),
        )
        val updated = requireNotNull(findById(connection, id))
        connection.appendHistory(id, updated.version, "NEGATIVA_FIRMA", updatedBy, timestamp, "Negativa a firmar registrada", "{}")
        return updated
    }

    fun insertEvidence(
        connection: Connection,
        cometidoId: Long,
        version: Int,
        fileName: String,
        contentType: String,
        sizeBytes: Int,
        sha256: String,
        capturedAt: String,
        bytes: ByteArray,
        addedBy: String,
        addedAt: String,
    ): CometidoEvidence {
        val id = connection.insertReturningId(
            "INSERT INTO cometido_evidence (cometido_id, file_name, content_type, size_bytes, sha256, captured_at, bytes, added_by, added_at) VALUES (?,?,?,?,?,?,?,?,?)",
            listOf(cometidoId, fileName, contentType, sizeBytes, sha256, capturedAt, bytes, addedBy, addedAt),
        )
        connection.recordEvidenceChange(cometidoId, version, "COMETIDO_EVIDENCIA_AGREGAR", addedBy, addedAt, "Evidencia $id agregada")
        return CometidoEvidence(
            id = id,
            cometidoId = cometidoId,
            fileName = fileName,
            contentType = contentType,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            capturedAt = capturedAt,
            addedBy = addedBy,
            addedAt = addedAt,
        )
    }

    fun deleteEvidence(connection: Connection, report: CometidoReport, evidenceId: Long, actor: String, timestamp: String) {
        val deleted = connection.update(
            "DELETE FROM cometido_evidence WHERE id = ? AND cometido_id = ?",
            listOf(evidenceId, report.id),
        )
        require(deleted == 1) { "Evidencia no encontrada: $evidenceId" }
        connection.recordEvidenceChange(report.id, report.version, "COMETIDO_EVIDENCIA_ELIMINAR", actor, timestamp, "Evidencia $evidenceId eliminada")
    }

    private fun Connection.recordEvidenceChange(
        cometidoId: Long,
        version: Int,
        action: String,
        actor: String,
        timestamp: String,
        changes: String,
    ) {
        update(
            "UPDATE cometido_reports SET version = version + 1, updated_by = ?, updated_at = ? WHERE id = ?",
            listOf(actor, timestamp, cometidoId),
        )
        appendHistory(cometidoId, version + 1, action, actor, timestamp, changes, "{}")
    }

    fun updateStatus(
        connection: Connection,
        id: Long,
        status: String,
        timestamp: String,
        updatedBy: String,
        updatedAt: String,
    ): CometidoReport {
        connection.update(
            "UPDATE cometido_reports SET status = ?, updated_by = ?, updated_at = ?, version = version + 1 WHERE id = ?",
            listOf(status, updatedBy, updatedAt, id),
        )
        val updated = requireNotNull(findById(connection, id))
        connection.appendHistory(id, updated.version, "CERRAR", updatedBy, timestamp, "Informe cerrado: $status", "{}")
        return updated
    }

    fun updateForm(
        connection: Connection,
        report: CometidoReport,
        changes: String,
        previousSnapshot: String,
        reason: String,
        critical: Boolean,
        participants: List<CometidoParticipant>,
        vehicles: List<CometidoVehicle>,
        actor: String,
        timestamp: String,
    ): CometidoReport {
        connection.update(
            "UPDATE cometido_reports SET cometido_type = ?, event_date = ?, start_time = ?, end_time = ?, viatic_type = ?, " +
                "overtime_type = ?, overtime_qty = ?, observations = ?, activities = ?, updated_by = ?, updated_at = ?, " +
                "review_pending = ?, review_reason = ?, version = version + 1 WHERE id = ?",
            listOf(report.cometidoType, report.eventDate, report.startTime, report.endTime, report.viaticType, report.overtimeType, report.overtimeQty,
                report.observations, report.activities, actor, timestamp, critical || report.reviewPending,
                if (critical) reason else report.reviewReason, report.id),
        )
        connection.update("DELETE FROM cometido_participants WHERE cometido_id = ?", listOf(report.id))
        connection.update("DELETE FROM cometido_vehicles WHERE cometido_id = ?", listOf(report.id))
        connection.writeChildren(report.id, participants, vehicles)
        connection.appendHistory(report.id, report.version + 1, "ACTUALIZAR", actor, timestamp, changes, previousSnapshot, critical, reason)
        return checkNotNull(findById(connection, report.id))
    }

    fun archive(connection: Connection, report: CometidoReport, status: String, reason: String, actor: String, at: String): CometidoReport {
        connection.update(
            "UPDATE cometido_reports SET status = ?, archive_reason = ?, archived_by = ?, archived_at = ?, " +
                "updated_by = ?, updated_at = ?, version = version + 1 WHERE id = ?",
            listOf(status, reason, actor, at, actor, at, report.id),
        )
        connection.appendHistory(report.id, report.version + 1, status, actor, at, status, report.status, reason = reason)
        return checkNotNull(findById(connection, report.id))
    }
}

private fun ResultSet.toReport(): CometidoReport = CometidoReport(
    id = getLong("id"),
    documentId = getString("document_id"),
    folio = getString("folio"),
    folioStatus = getString("folio_status"),
    documentType = getString("document_type"),
    status = getString("status"),
    cometidoType = getString("cometido_type"),
    eventDate = getString("event_date"),
    startTime = getString("start_time"),
    endTime = getString("end_time"),
    viaticType = getString("viatic_type"),
    overtimeType = getString("overtime_type"),
    overtimeQty = getObject("overtime_qty") as? Int,
    observations = getString("observations"),
    signatureResponsible = getString("signature_responsible"),
    signatureVobo = getString("signature_vobo"),
    signatureRefusal = getBoolean("signature_refusal"),
    version = getInt("version"),
    reviewPending = getBoolean("review_pending"),
    reviewReason = getString("review_reason"),
    reviewedBy = getString("reviewed_by"),
    reviewedAt = getString("reviewed_at"),
    createdBy = getString("created_by"),
    createdAt = getString("created_at"),
    updatedBy = getString("updated_by"),
    updatedAt = getString("updated_at"),
    archivedBy = getString("archived_by"),
    archivedAt = getString("archived_at"),
    archiveReason = getString("archive_reason"),
    activities = getString("activities"),
    signatureResponsibleAt = getString("signature_responsible_at"),
    signatureVoboAt = getString("signature_vobo_at"),
    signatureRefusalAt = getString("signature_refusal_at"),
)

private fun ResultSet.toSummary(): CometidoSummary = CometidoSummary(
    id = getLong("id"),
    documentId = getString("document_id"),
    folio = getString("folio"),
    folioStatus = getString("folio_status"),
    documentType = getString("document_type"),
    status = getString("status"),
    cometidoType = getString("cometido_type"),
    eventDate = getString("event_date"),
    startTime = getString("start_time"),
    endTime = getString("end_time"),
    version = getInt("version"),
    reviewPending = getBoolean("review_pending"),
    createdBy = getString("created_by"),
    createdAt = getString("created_at"),
    updatedAt = getString("updated_at"),
)

private fun ResultSet.toParticipant(): CometidoParticipant = CometidoParticipant(
    id = getLong("id"),
    cometidoId = getLong("cometido_id"),
    programInstitution = getString("program_institution"),
    rut = getString("rut"),
    fullName = getString("full_name"),
    displayOrder = getInt("display_order"),
)

private fun ResultSet.toVehicle(): CometidoVehicle = CometidoVehicle(
    id = getLong("id"),
    cometidoId = getLong("cometido_id"),
    plate = getString("plate"),
    kmStart = getLong("km_start"),
    kmEnd = getLong("km_end"),
    observations = getString("observations"),
    displayOrder = getInt("display_order"),
)

private fun ResultSet.toEvidenceMeta(): CometidoEvidence = CometidoEvidence(
    id = getLong("id"),
    cometidoId = getLong("cometido_id"),
    fileName = getString("file_name"),
    contentType = getString("content_type"),
    sizeBytes = getInt("size_bytes"),
    sha256 = getString("sha256"),
    capturedAt = getString("captured_at"),
    addedBy = getString("added_by"),
    addedAt = getString("added_at"),
)

private fun ResultSet.toHistory(): CometidoHistory = CometidoHistory(
    id = getLong("id"),
    cometidoId = getLong("cometido_id"),
    version = getInt("version"),
    action = getString("action"),
    changedBy = getString("changed_by"),
    changedAt = getString("changed_at"),
    changes = getString("changes"),
    previousSnapshot = getString("previous_snapshot"),
    critical = getBoolean("critical"),
    reason = getString("reason"),
)

private fun CometidoRules.folio(documentType: String, number: Long): String =
    InspectionRules.folio(documentType, number)
