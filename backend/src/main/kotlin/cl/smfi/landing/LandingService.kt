package cl.smfi.landing

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.entity.Role
import cl.smfi.error.conflict
import cl.smfi.error.forbidden
import cl.smfi.error.notFound
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.firstInactiveCatalogSpecies
import cl.smfi.repository.inTransaction
import cl.smfi.repository.insertReturningId
import cl.smfi.repository.query
import cl.smfi.repository.resolveFolio
import cl.smfi.repository.update
import cl.smfi.security.Time
import cl.smfi.sync.ArchiveFieldDocument
import cl.smfi.sync.FieldDocumentReceipt
import cl.smfi.sync.SyncAction
import cl.smfi.sync.SyncOperation
import cl.smfi.sync.documentDiff
import cl.smfi.sync.enqueueFieldDocument
import cl.smfi.sync.fieldDocumentJson
import cl.smfi.sync.requireAvailableDocumentId
import cl.smfi.sync.requireChangeReason
import cl.smfi.sync.requireVersion
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import javax.sql.DataSource

@Serializable
data class LandingDocument(
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val status: String,
    val version: Int,
    val createdBy: String,
    val createdAt: String,
    val payload: LandingForm,
    val updatedAt: String? = null,
    val updatedBy: String? = null,
    val closedAt: String? = null,
    val archivedBy: String? = null,
    val archivedAt: String? = null,
    val archiveReason: String? = null,
    val evidence: List<LandingEvidence> = emptyList(),
    val history: List<LandingHistory> = emptyList(),
)

@Serializable
data class LandingEvidence(
    val id: Long,
    val fileName: String,
    val contentType: String,
    val sizeBytes: Int,
    val sha256: String,
    val capturedAt: String,
    val addedBy: String,
    val addedAt: String,
)

@Serializable
data class LandingHistory(
    val version: Int,
    val action: String,
    val changedBy: String,
    val changedAt: String,
    val changes: String,
    val previousSnapshot: String,
    val critical: Boolean,
    val reason: String? = null,
)

@Serializable
data class LandingPage(val data: List<LandingDocument>, val total: Long, val limit: Int, val offset: Int)

class LandingService(
    private val dataSource: DataSource,
    private val audit: AuditRepository,
    private val clock: () -> Instant,
) {
    fun detail(caller: AuthContext, documentId: String): LandingDocument? = dataSource.connection.use { connection ->
        val row = connection.find(documentId) ?: return@use null
        authorize(caller, row.document)
        row.document.copy(evidence = connection.evidence(row.id), history = connection.history(row.id))
    }

    fun list(caller: AuthContext, limit: Int, offset: Int): LandingPage = dataSource.connection.use { connection ->
        val owner = if (caller.user.role == Role.ADMINISTRADOR) null else caller.user.username
        val filter = if (owner == null) "" else " WHERE created_by = ?"
        val args = listOfNotNull(owner)
        val count = connection.query("SELECT COUNT(*) FROM landing_controls$filter", args) { it.getLong(1) }.single()
        val rows = connection.query(
            "SELECT * FROM landing_controls$filter ORDER BY COALESCE(updated_at, created_at) DESC, id DESC LIMIT ? OFFSET ?",
            args + listOf(limit, offset),
        ) { it.toRow() }
        LandingPage(rows.map { it.document.copy(evidence = connection.evidence(it.id)) }, count, limit, offset)
    }

    internal fun assertVisible(caller: AuthContext, documentId: String) {
        dataSource.connection.use { connection ->
            val row = connection.find(documentId) ?: throw missing()
            authorize(caller, row.document)
        }
    }

    internal fun applyOperation(connection: Connection, caller: AuthContext, operation: SyncOperation, documentId: String): FieldDocumentReceipt {
        val timestamp = Time.format(clock())
        val actor = caller.user.username
        val saved = when (operation.action) {
            SyncAction.CREATE -> {
                caller.requireRole(Role.FISCALIZADOR)
                requireAvailableDocumentId(connection, documentId)
                val request = fieldDocumentJson.decodeFromString<LandingForm>(operation.payload)
                val payload = connection.normalize(request, null, timestamp)
                val (folio, folioStatus) = connection.resolveFolio(
                    TYPE, documentId, actor, timestamp, request.folio.orEmpty(), caller.session.deviceId, allowRemap = true,
                )
                val id = connection.insertReturningId(
                    "INSERT INTO landing_controls (document_id, folio, folio_status, status, payload, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    listOf(documentId, folio, folioStatus, DRAFT, json(payload), actor, timestamp),
                )
                connection.record(id, 1, "CREATE", actor, timestamp, json(payload))
                auditChanges(connection, caller, documentId, null, payload, timestamp)
                val local = request.folio?.trim().orEmpty()
                if (local.isNotEmpty() && local != folio) {
                    audit.enqueueFieldDocument(connection, caller, "FOLIOS", documentId, "FOLIO_REMAPPED", timestamp)
                }
                LandingDocument(documentId, folio, folioStatus, DRAFT, 1, actor, timestamp, payload)
            }
            SyncAction.UPDATE, SyncAction.CLOSE, SyncAction.DELETE -> {
                caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
                val row = connection.find(documentId, forUpdate = true) ?: throw missing()
                authorize(caller, row.document)
                requireVersion(operation, row.document.version, row.document.status)
                when (operation.action) {
                    SyncAction.DELETE -> {
                        caller.requireRole(Role.ADMINISTRADOR)
                        val archive = fieldDocumentJson.decodeFromString<ArchiveFieldDocument>(operation.payload)
                        connection.archive(row, archive, actor, timestamp)
                    }
                    SyncAction.UPDATE, SyncAction.CLOSE -> connection.updateForm(
                        row, fieldDocumentJson.decodeFromString<LandingForm>(operation.payload), operation.action, caller, timestamp,
                    )
                    SyncAction.CREATE -> error("El alta se procesa por separado")
                }
            }
        }
        val action = when (operation.action) {
            SyncAction.CREATE -> "DESEMBARQUE_CREAR"
            SyncAction.UPDATE -> "DESEMBARQUE_ACTUALIZAR"
            SyncAction.CLOSE -> "DESEMBARQUE_CERRAR"
            SyncAction.DELETE -> "DESEMBARQUE_${saved.status}"
        }
        audit.enqueueFieldDocument(connection, caller, TYPE, documentId, action, timestamp)
        return FieldDocumentReceipt(documentId, saved.folio, saved.folioStatus, saved.version)
    }

    private fun Connection.updateForm(
        row: Row,
        request: LandingForm,
        action: SyncAction,
        caller: AuthContext,
        timestamp: String,
    ): LandingDocument {
        val current = row.document
        val actor = caller.user.username
        val proposed = normalize(request, current.payload, timestamp)
        val oldForm = fieldDocumentJson.encodeToJsonElement(current.payload).jsonObject
        val diff = documentDiff(oldForm, fieldDocumentJson.encodeToJsonElement(proposed).jsonObject)
        val administrative = setOf("warnings", "automaticObservations")
        val critical = diff.keys.any { it in CRITICAL_FIELDS }
        val closing = action == SyncAction.CLOSE
        val reason = when {
            closing -> {
                if (current.status != DRAFT) throw conflict("DOCUMENT_CLOSED", "El control ya está cerrado.")
                if (diff.keys.any { it !in SIGNATURE_FIELDS && it !in administrative }) {
                    field("reason", "Guarde la edición antes de cerrar el control.")
                }
                proposed.checkSignatures()
                null
            }
            current.status == SYNCED -> {
                requireCorrectionWindow(current)
                if (diff.keys.any { it != "observations" }) {
                    throw conflict("DOCUMENT_LOCKED_FIELDS", "En un control sincronizado solo se permiten corregir observaciones y agregar evidencias.")
                }
                requireChangeReason(request.reason)
            }
            critical || !request.reason.isNullOrBlank() -> requireChangeReason(request.reason)
            else -> null
        }
        val saved = current.copy(
            status = if (closing) SYNCED else current.status,
            version = current.version + 1,
            updatedBy = actor,
            updatedAt = timestamp,
            closedAt = if (closing) timestamp else current.closedAt,
            payload = proposed,
        )
        update(
            "UPDATE landing_controls SET status = ?, version = ?, payload = ?, updated_by = ?, updated_at = ?, closed_at = ? WHERE id = ?",
            listOf(saved.status, saved.version, json(proposed), actor, timestamp, saved.closedAt, row.id),
        )
        record(row.id, saved.version, action.name, actor, timestamp, diff.toString(), oldForm.toString(), critical, reason)
        auditChanges(this, caller, saved.documentId, current.payload, proposed, timestamp)
        return saved
    }

    private fun Connection.archive(row: Row, request: ArchiveFieldDocument, actor: String, timestamp: String): LandingDocument {
        val reason = requireChangeReason(request.reason)
        val status = if (request.archive) "ARCHIVADO" else "ANULADO"
        val version = row.document.version + 1
        update(
            "UPDATE landing_controls SET status = ?, archive_reason = ?, archived_by = ?, archived_at = ?, " +
                "updated_by = ?, updated_at = ?, version = ? WHERE id = ?",
            listOf(status, reason, actor, timestamp, actor, timestamp, version, row.id),
        )
        record(row.id, version, status, actor, timestamp, status, row.document.status, reason = reason)
        return row.document.copy(status = status, version = version, archivedBy = actor, archivedAt = timestamp, archiveReason = reason)
    }

    internal fun addEvidence(
        caller: AuthContext,
        documentId: String,
        fileName: String,
        contentType: String,
        capturedAt: String?,
        bytes: ByteArray,
        sha256: String,
        reason: String?,
        recordApplied: (Connection, Long, Int) -> Unit,
    ) {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val timestamp = Time.format(clock())
        dataSource.inTransaction { connection ->
            val row = connection.find(documentId, forUpdate = true) ?: throw missing()
            authorize(caller, row.document)
            val editReason = when (row.document.status) {
                DRAFT -> null
                SYNCED -> {
                    requireCorrectionWindow(row.document)
                    requireChangeReason(reason)
                }
                else -> throw conflict("DOCUMENT_ARCHIVED", "El control está en solo lectura.")
            }
            val count = connection.query("SELECT COUNT(*) FROM landing_evidence WHERE landing_id = ?", listOf(row.id)) { it.getLong(1) }.single()
            if (count >= 15) throw conflict("EVIDENCE_LIMIT", "El control admite hasta 15 fotos.")
            val actor = caller.user.username
            val id = connection.insertReturningId(
                "INSERT INTO landing_evidence (landing_id, file_name, content_type, size_bytes, sha256, captured_at, added_by, added_at, bytes) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(row.id, fileName, contentType, bytes.size, sha256, capturedAt ?: timestamp, actor, timestamp, bytes),
            )
            val version = row.document.version + 1
            connection.update(
                "UPDATE landing_controls SET version = ?, updated_at = ?, updated_by = ? WHERE id = ?",
                listOf(version, timestamp, actor, row.id),
            )
            connection.record(row.id, version, "EVIDENCE_ADDED", actor, timestamp, "Evidencia $id agregada", reason = editReason)
            audit.enqueueFieldDocument(connection, caller, TYPE, documentId, "DESEMBARQUE_EVIDENCIA_AGREGAR", timestamp)
            recordApplied(connection, id, version)
        }
    }

    private fun requireCorrectionWindow(document: LandingDocument) {
        val closedAt = document.closedAt?.let(Instant::parse)
        if (closedAt == null || !clock().isBefore(closedAt.plus(Duration.ofDays(7)))) {
            throw conflict("DOCUMENT_CORRECTION_EXPIRED", "La ventana de corrección de siete días ya venció.")
        }
    }

    private fun Connection.normalize(request: LandingForm, previous: LandingForm?, timestamp: String): LandingForm {
        val proposed = request.normalize().applySignatures(previous, timestamp)
        if (proposed.areaCode != null && query(
                "SELECT code FROM territorial_units WHERE code = ? AND active = TRUE", listOf(proposed.areaCode),
            ) { it.getString(1) }.isEmpty() && proposed.areaCode != previous?.areaCode) {
            field("areaCode", "Seleccione un área del catálogo territorial.")
        }
        val newSpecies = proposed.speciesIds() - previous?.speciesIds().orEmpty().toSet()
        if (firstInactiveCatalogSpecies(newSpecies) != null) field("summary", "Seleccione especies activas del catálogo.")
        val recheck = previous == null || previous.summary != proposed.summary || previous.announcedResources != proposed.announcedResources ||
            previous.eventDate != proposed.eventDate || previous.entryTime != proposed.entryTime || previous.exitTime != proposed.exitTime ||
            previous.unloadingStartDate != proposed.unloadingStartDate || previous.unloadingEndDate != proposed.unloadingEndDate ||
            previous.unloadingStartTime != proposed.unloadingStartTime || previous.unloadingEndTime != proposed.unloadingEndTime ||
            previous.areaCode != proposed.areaCode || previous.landingPlace != proposed.landingPlace || previous.plant != proposed.plant
        val warnings = if (recheck) warnings(proposed) else previous?.warnings.orEmpty()
        val notes = listOfNotNull(proposed.activationType?.let { "Activación: ${it.replace('_', ' ')}" }) +
            warnings.map { "Advertencia de veda (especie ${it.speciesId}): ${it.normativeReference}" }
        return proposed.copy(warnings = warnings, automaticObservations = notes)
    }

    private fun Connection.warnings(payload: LandingForm): List<LandingWarning> {
        val area = payload.areaCode ?: return emptyList()
        val event = LocalDateTime.parse("${payload.eventDate}T${payload.entryTime}").atZone(CHILE).toInstant()
        val timestamp = Time.format(event)
        val ids = payload.speciesIds()
        val placeholders = ids.joinToString(",") { "?" }
        return query(
            "SELECT cp.id, cp.species_id, cp.comment FROM closure_periods cp " +
                "JOIN closure_period_areas a ON a.closure_id = cp.id " +
                "LEFT JOIN closure_pending p ON p.closure_id = cp.id " +
                "WHERE cp.archived = FALSE AND cp.starts_at <= ? AND cp.ends_at >= ? " +
                "AND (p.starts_at IS NULL OR p.starts_at > ?) AND a.area_code = ? AND cp.species_id IN ($placeholders) " +
                "UNION ALL SELECT cp.id, cp.species_id, p.comment FROM closure_pending p " +
                "JOIN closure_periods cp ON cp.id = p.closure_id JOIN closure_pending_areas a ON a.closure_id = cp.id " +
                "WHERE cp.archived = FALSE AND p.starts_at <= ? AND p.ends_at >= ? AND a.area_code = ? AND cp.species_id IN ($placeholders) " +
                "ORDER BY species_id, id",
            listOf(timestamp, timestamp, timestamp, area) + ids + listOf(timestamp, timestamp, area) + ids,
        ) {
            LandingWarning(it.getLong("species_id"), it.getString("comment")?.takeIf(String::isNotBlank) ?: "Veda registrada #${it.getLong("id")}")
        }.distinct()
    }

    private fun auditChanges(
        connection: Connection,
        caller: AuthContext,
        id: String,
        before: LandingForm?,
        after: LandingForm,
        timestamp: String,
    ) {
        val actions = listOfNotNull(
            "DESEMBARQUE_FIRMA_REPRESENTANTE".takeIf { before?.signatureRepresentative != after.signatureRepresentative },
            "DESEMBARQUE_FIRMA_INSPECTOR".takeIf { before?.signatureInspector != after.signatureInspector },
            "DESEMBARQUE_NEGATIVA_FIRMA".takeIf { after.signatureRefusal && before?.signatureRefusal != true },
            "DESEMBARQUE_ADVERTENCIA_VEDA".takeIf { after.warnings.isNotEmpty() && before?.warnings != after.warnings },
        )
        actions.forEach { audit.enqueueFieldDocument(connection, caller, TYPE, id, it, timestamp) }
    }

    private fun Connection.find(documentId: String, forUpdate: Boolean = false): Row? =
        query("SELECT * FROM landing_controls WHERE document_id = ?" + if (forUpdate) " FOR UPDATE" else "", listOf(documentId)) {
            it.toRow()
        }.firstOrNull()

    private fun Connection.evidence(id: Long): List<LandingEvidence> = query(
        "SELECT id, file_name, content_type, size_bytes, sha256, captured_at, added_by, added_at FROM landing_evidence WHERE landing_id = ? ORDER BY id",
        listOf(id),
    ) {
        LandingEvidence(it.getLong("id"), it.getString("file_name"), it.getString("content_type"), it.getInt("size_bytes"),
            it.getString("sha256"), it.getString("captured_at"), it.getString("added_by"), it.getString("added_at"))
    }

    private fun Connection.history(id: Long): List<LandingHistory> = query(
        "SELECT * FROM landing_history WHERE landing_id = ? ORDER BY version", listOf(id),
    ) {
        LandingHistory(it.getInt("version"), it.getString("action"), it.getString("changed_by"), it.getString("changed_at"),
            it.getString("changes"), it.getString("previous_snapshot"), it.getBoolean("critical"), it.getString("reason"))
    }

    private fun Connection.record(
        id: Long, version: Int, action: String, actor: String, timestamp: String, changes: String,
        previous: String = "{}", critical: Boolean = false, reason: String? = null,
    ) {
        update(
            "INSERT INTO landing_history (landing_id, version, action, changed_by, changed_at, changes, previous_snapshot, critical, reason) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(id, version, action, actor, timestamp, changes, previous, critical, reason),
        )
    }

    private fun authorize(caller: AuthContext, document: LandingDocument) {
        if (caller.user.role != Role.ADMINISTRADOR && caller.user.username != document.createdBy) {
            throw forbidden("LANDING_FORBIDDEN", "No tiene permiso para acceder a este control.")
        }
    }

    private fun missing() = notFound("LANDING_NOT_FOUND", "El control de desembarque no existe.")

    private data class Row(val id: Long, val document: LandingDocument)

    private fun ResultSet.toRow() = Row(getLong("id"), LandingDocument(
        documentId = getString("document_id"), folio = getString("folio"), folioStatus = getString("folio_status"),
        status = getString("status"), version = getInt("version"), createdBy = getString("created_by"),
        createdAt = getString("created_at"), payload = fieldDocumentJson.decodeFromString(getString("payload")),
        updatedAt = getString("updated_at"), updatedBy = getString("updated_by"), closedAt = getString("closed_at"),
        archivedBy = getString("archived_by"), archivedAt = getString("archived_at"), archiveReason = getString("archive_reason"),
    ))

    private fun json(payload: LandingForm) = fieldDocumentJson.encodeToString(payload)

    companion object {
        const val TYPE = "CONTROL_DESEMBARQUE"
        private const val DRAFT = "BORRADOR"
        private const val SYNCED = "SINCRONIZADO"
        private val CHILE = ZoneId.of("America/Santiago")
        private val CRITICAL_FIELDS = setOf(
            "landingPlace", "areaCode", "eventDate", "entryTime", "exitTime", "announcedResources", "summary",
            "unloadingStartDate", "unloadingStartTime", "unloadingEndDate", "unloadingEndTime", "totalUnloaded", "curNumber", "plant",
            "activationType", "activationNumber", "activationDate", "activationTime",
        )
        private val SIGNATURE_FIELDS = setOf(
            "signatureRepresentative", "signatureRepresentativeAt", "signatureInspector", "signatureInspectorAt", "signatureRefusal", "signatureRefusalAt",
        )
    }
}
