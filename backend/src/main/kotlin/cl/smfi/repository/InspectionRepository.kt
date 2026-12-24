package cl.smfi.repository

import cl.smfi.entity.Inspection
import cl.smfi.entity.InspectionDetail
import cl.smfi.entity.InspectionEvidence
import cl.smfi.entity.InspectionHistory
import cl.smfi.entity.InspectionSpeciesRef
import cl.smfi.entity.InspectionSummary
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.conflict
import cl.smfi.folio.FolioRules
import cl.smfi.inspection.InspectionRules
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

enum class EvidenceStore { ADDED, NOT_FOUND, NOT_EDITABLE, LIMIT, ARCHIVED }

data class EvidenceOutcome(val store: EvidenceStore, val evidence: InspectionEvidence? = null, val version: Int = 0)

data class InspectionQuery(
    val documentType: String? = null,
    val status: String? = null,
    val from: String? = null,
    val to: String? = null,
    val lugar: String? = null,
    val unit: String? = null,
    val speciesId: Long? = null,
    val q: String? = null,
    val sort: String = "lastModified",
    val direction: String = "desc",
    val page: Int = 1,
    val pageSize: Int = 20,
    val includeSnapshot: Boolean = false,
    val includeEvidence: Boolean = false,
)

class InspectionRepository(private val dataSource: DataSource) {

    fun create(
        inspection: Inspection,
        speciesIds: List<Long>,
        inspectors: List<String>,
        requestedFolio: String,
        deviceId: String,
        recordApplied: ((Connection, Inspection) -> Unit)? = null,
    ): Inspection = try {
        dataSource.inTransaction { connection ->
            connection.checkActiveSpecies(speciesIds)
            connection.query("SELECT id FROM inspections WHERE document_id = ?", listOf(inspection.documentId)) {
                it.getLong("id")
            }.firstOrNull()?.let { existing ->
                throw conflict(
                    ErrorCode.INSPECTION_DUPLICATE,
                    "Ya existe una inspección con ese identificador de documento.",
                    mapOf("existingId" to existing, "documentId" to inspection.documentId),
                )
            }

            val (folio, folioStatus) = connection.resolveFolio(
                inspection.documentType, inspection.documentId, inspection.createdBy, inspection.createdAt,
                requestedFolio, deviceId, allowRemap = recordApplied != null,
            )
            val id = connection.insertReturningId(
                "INSERT INTO inspections (document_id, folio, folio_status, document_type, status, comuna, rut, lugar, " +
                    "place_type, cr, pr, admin_measure, unit, tool, event_date, event_time, observations, signature, " +
                    "cometido_number, latitude, longitude, version, created_by, created_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)",
                listOf(
                    inspection.documentId, folio, folioStatus, inspection.documentType, inspection.status,
                    inspection.comuna, inspection.rut, inspection.lugar, inspection.placeType, inspection.cr,
                    inspection.pr, inspection.adminMeasure, inspection.unit, inspection.tool, inspection.eventDate,
                    inspection.eventTime, inspection.observations, inspection.signature, inspection.cometidoNumber,
                    inspection.latitude, inspection.longitude, inspection.createdBy, inspection.createdAt,
                ),
            )
            speciesIds.forEach { speciesId ->
                connection.insertReturningId(
                    "INSERT INTO inspection_species (inspection_id, species_id) VALUES (?, ?)",
                    listOf(id, speciesId),
                )
            }
            inspectors.forEach { username ->
                connection.insertReturningId(
                    "INSERT INTO inspection_inspectors (inspection_id, username) VALUES (?, ?)",
                    listOf(id, username),
                )
            }
            connection.appendHistory(
                id, 1, "CREATED", inspection.createdBy, inspection.createdAt,
                changes = "alta: folio=$folio estado=${inspection.status} especies=${speciesIds.joinToString(",")}",
                previousSnapshot = "",
            )
            inspection.copy(id = id, folio = folio, folioStatus = folioStatus).also {
                recordApplied?.invoke(connection, it)
            }
        }
    } catch (error: SQLException) {
        if (!error.isDuplicateKey()) throw error
        val existing = dataSource.query(
            "SELECT id FROM inspections WHERE document_id = ?",
            listOf(inspection.documentId),
        ) { it.getLong("id") }.firstOrNull()
        if (existing != null) {
            throw conflict(
                ErrorCode.INSPECTION_DUPLICATE,
                "Ya existe una inspección con ese identificador de documento.",
                mapOf("existingId" to existing, "documentId" to inspection.documentId),
            )
        }
        throw conflict(
            ErrorCode.FOLIO_TAKEN,
            "El folio ${requestedFolio.trim()} ya fue usado por otro documento.",
            mapOf("folio" to requestedFolio.trim()),
        )
    }

    fun findById(id: Long): Inspection? =
        dataSource.query("$SELECT WHERE id = ?", listOf(id)) { it.toInspection() }.firstOrNull()

    fun findByDocumentId(documentId: String): Inspection? =
        dataSource.query("$SELECT WHERE document_id = ?", listOf(documentId)) { it.toInspection() }.firstOrNull()

    fun exists(id: Long): Boolean =
        dataSource.query("SELECT id FROM inspections WHERE id = ?", listOf(id)) { it.getLong("id") }.isNotEmpty()

    fun detail(id: Long): InspectionDetail? {
        val inspection = findById(id) ?: return null
        val snapshot = dataSource.connection.use { it.snapshots(listOf(inspection), includeEvidence = true).getValue(id) }
        val history = dataSource.query(
            "SELECT * FROM inspection_history WHERE inspection_id = ? ORDER BY version, id",
            listOf(id),
        ) { it.toHistory() }
        return snapshot.copy(history = history)
    }

    private fun Connection.snapshots(inspections: List<Inspection>, includeEvidence: Boolean): Map<Long, InspectionDetail> {
        if (inspections.isEmpty()) return emptyMap()
        val ids = inspections.map { it.id }
        val placeholders = ids.joinToString(",") { "?" }
        val species = query(
            "SELECT isx.inspection_id, isx.species_id, s.common_name, s.scientific_name FROM inspection_species isx " +
                "LEFT JOIN species s ON s.id = isx.species_id WHERE isx.inspection_id IN ($placeholders) ORDER BY isx.id",
            ids,
        ) {
            InspectionSpeciesRef(
                inspectionId = it.getLong("inspection_id"),
                speciesId = it.getLong("species_id"),
                commonName = it.getString("common_name"),
                scientificName = it.getString("scientific_name"),
            )
        }.groupBy { it.inspectionId }
        val inspectors = query(
            "SELECT inspection_id, username FROM inspection_inspectors WHERE inspection_id IN ($placeholders) ORDER BY username",
            ids,
        ) { it.getLong("inspection_id") to it.getString("username") }.groupBy({ it.first }, { it.second })
        val evidence = if (includeEvidence) {
            query("$EVIDENCE_SELECT WHERE inspection_id IN ($placeholders) ORDER BY id", ids) { it.toEvidence() }
                .groupBy { it.inspectionId }
        } else {
            emptyMap()
        }
        return inspections.associate { inspection ->
            val id = inspection.id
            id to InspectionDetail(inspection, species[id].orEmpty(), inspectors[id].orEmpty(), evidence[id].orEmpty(), emptyList())
        }
    }

    fun evidenceWithBytes(inspectionId: Long, evidenceId: Long): Pair<InspectionEvidence, ByteArray>? =
        dataSource.query(
            "$EVIDENCE_COLUMNS, bytes FROM inspection_evidence WHERE inspection_id = ? AND id = ?",
            listOf(inspectionId, evidenceId),
        ) { it.toEvidence() to it.getBytes("bytes") }.firstOrNull()

    fun addEvidence(
        inspectionId: Long,
        metadata: InspectionEvidence,
        bytes: ByteArray,
        user: String,
        timestamp: String,
        recordApplied: ((Connection, InspectionEvidence, Int) -> Unit)? = null,
    ): EvidenceOutcome = dataSource.inTransaction { connection ->
        val outcome = insertEvidence(connection, inspectionId, metadata, bytes, user, timestamp)
        if (outcome.store == EvidenceStore.ADDED) {
            recordApplied?.invoke(connection, checkNotNull(outcome.evidence), outcome.version)
        }
        outcome
    }

    private fun insertEvidence(
        connection: Connection,
        inspectionId: Long,
        metadata: InspectionEvidence,
        bytes: ByteArray,
        user: String,
        timestamp: String,
    ): EvidenceOutcome {
        val current = connection.query(
            "SELECT status, version FROM inspections WHERE id = ? FOR UPDATE",
            listOf(inspectionId),
        ) { it.getString("status") to it.getInt("version") }.firstOrNull()
            ?: return EvidenceOutcome(EvidenceStore.NOT_FOUND)
        if (current.first == ANULADO) return EvidenceOutcome(EvidenceStore.ARCHIVED)
        if (current.first != BORRADOR) return EvidenceOutcome(EvidenceStore.NOT_EDITABLE)
        val count = connection.query(
            "SELECT COUNT(*) AS total FROM inspection_evidence WHERE inspection_id = ?",
            listOf(inspectionId),
        ) { it.getInt("total") }.first()
        if (count >= EVIDENCE_MAX) return EvidenceOutcome(EvidenceStore.LIMIT)

        val id = connection.insertReturningId(
            "INSERT INTO inspection_evidence (inspection_id, file_name, content_type, size_bytes, sha256, " +
                "captured_at, added_by, added_at, bytes) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(
                inspectionId, metadata.fileName, metadata.contentType, metadata.sizeBytes, metadata.sha256,
                metadata.capturedAt, user, timestamp, bytes,
            ),
        )
        val version = current.second + 1
        connection.update(
            "UPDATE inspections SET version = ?, updated_by = ?, updated_at = ? WHERE id = ?",
            listOf(version, user, timestamp, inspectionId),
        )
        connection.appendHistory(
            inspectionId, version, "EVIDENCE_ADDED", user, timestamp,
            changes = "evidencia ${metadata.fileName} (${metadata.contentType}, ${metadata.sizeBytes} bytes, sha256=${metadata.sha256})",
            previousSnapshot = "",
        )
        val stored = metadata.copy(id = id, inspectionId = inspectionId, addedBy = user, addedAt = timestamp)
        return EvidenceOutcome(EvidenceStore.ADDED, stored, version)
    }

    fun finalize(
        id: Long,
        expectedVersion: Int,
        user: String,
        timestamp: String,
        changes: String,
        previousSnapshot: String,
        speciesIds: List<Long>,
        recordApplied: ((Connection, Inspection) -> Unit)? = null,
    ): Int? = dataSource.inTransaction { connection ->
        connection.checkActiveSpecies(speciesIds)
        val changed = connection.update(
            "UPDATE inspections SET status = 'SINCRONIZADO', version = version + 1, updated_by = ?, updated_at = ? " +
                "WHERE id = ? AND version = ? AND status = 'BORRADOR'",
            listOf(user, timestamp, id, expectedVersion),
        )
        if (changed == 0) return@inTransaction null
        val version = connection.query("SELECT version FROM inspections WHERE id = ?", listOf(id)) { it.getInt("version") }.first()
        connection.appendHistory(id, version, "FINALIZED", user, timestamp, changes, previousSnapshot)
        recordApplied?.let {
            val saved = connection.query("$SELECT WHERE id = ?", listOf(id)) { rs -> rs.toInspection() }.first()
            it.invoke(connection, saved)
        }
        version
    }


    fun search(query: InspectionQuery): Pair<List<InspectionSummary>, Long> = dataSource.inTransaction { connection ->
        val conditions = mutableListOf<String>()
        val params = mutableListOf<Any?>()
        query.documentType?.let { conditions += "document_type = ?"; params += it }
        query.status?.let { conditions += "status = ?"; params += it }
        query.from?.let { conditions += "event_date >= ?"; params += it }
        query.to?.let { conditions += "event_date <= ?"; params += it }
        query.lugar?.let { conditions += "LOWER(lugar) LIKE ? ESCAPE '!'"; params += likeContains(it) }
        query.unit?.let { conditions += "LOWER(unit) LIKE ? ESCAPE '!'"; params += likeContains(it) }
        query.speciesId?.let {
            conditions += "EXISTS (SELECT 1 FROM inspection_species isx WHERE isx.inspection_id = inspections.id AND isx.species_id = ?)"
            params += it
        }
        query.q?.let {
            val text = likeContains(it)
            val fields = listOf("folio", "document_id", "lugar", "observations")
            val number = it.toLongOrNull()
            val clauses = fields.map { field -> "LOWER($field) LIKE ? ESCAPE '!'" }
            conditions += (clauses + listOfNotNull(number?.let { "id = ?" })).joinToString(" OR ", "(", ")")
            params.addAll(List(fields.size) { text })
            number?.let { params.add(it) }
        }
        val where = if (conditions.isEmpty()) "" else " WHERE " + conditions.joinToString(" AND ")

        val total = connection.query("SELECT COUNT(*) AS total FROM inspections$where", params) { it.getLong("total") }.first()
        val offset = (query.page - 1).toLong() * query.pageSize
        val columns = if (query.includeSnapshot) SELECT else SUMMARY_SELECT
        val rows = connection.query(
            "$columns$where ORDER BY ${columnFor(query.sort)} ${query.direction.uppercase()}, id LIMIT ? OFFSET ?",
            params + listOf(query.pageSize, offset),
        ) { it.toSummary() to if (query.includeSnapshot) it.toInspection() else null }
        val snapshots = connection.snapshots(rows.mapNotNull { it.second }, query.includeEvidence)
        rows.map { (summary, _) -> summary.copy(snapshot = snapshots[summary.id]) } to total
    }


    fun update(
        id: Long,
        inspection: Inspection,
        speciesIds: List<Long>,
        inspectors: List<String>,
        expectedVersion: Int,
        action: String,
        critical: Boolean,
        reason: String?,
        changes: String,
        previousSnapshot: String,
        user: String,
        timestamp: String,
        recordApplied: ((Connection, Inspection) -> Unit)? = null,
    ): Int? = dataSource.inTransaction { connection ->
        connection.checkActiveSpecies(speciesIds)
        val changed = connection.update(
            "UPDATE inspections SET comuna = ?, rut = ?, lugar = ?, place_type = ?, cr = ?, pr = ?, admin_measure = ?, " +
                "unit = ?, tool = ?, event_date = ?, event_time = ?, observations = ?, signature = ?, cometido_number = ?, " +
                "latitude = ?, longitude = ?, " +
                "version = version + 1, review_pending = ?, review_reason = ?, updated_by = ?, updated_at = ? " +
                "WHERE id = ? AND version = ?",
            listOf(
                inspection.comuna, inspection.rut, inspection.lugar, inspection.placeType, inspection.cr, inspection.pr,
                inspection.adminMeasure, inspection.unit, inspection.tool, inspection.eventDate, inspection.eventTime,
                inspection.observations, inspection.signature, inspection.cometidoNumber,
                inspection.latitude, inspection.longitude,
                inspection.reviewPending, inspection.reviewReason, user, timestamp, id, expectedVersion,
            ),
        )
        if (changed == 0) return@inTransaction null
        connection.update("DELETE FROM inspection_species WHERE inspection_id = ?", listOf(id))
        speciesIds.forEach {
            connection.insertReturningId("INSERT INTO inspection_species (inspection_id, species_id) VALUES (?, ?)", listOf(id, it))
        }
        connection.update("DELETE FROM inspection_inspectors WHERE inspection_id = ?", listOf(id))
        inspectors.forEach {
            connection.insertReturningId("INSERT INTO inspection_inspectors (inspection_id, username) VALUES (?, ?)", listOf(id, it))
        }
        val version = expectedVersion + 1
        connection.appendHistory(id, version, action, user, timestamp, changes, previousSnapshot, critical, reason)
        recordApplied?.invoke(connection, inspection.copy(version = version))
        version
    }


    fun review(id: Long, user: String, timestamp: String): Int? = dataSource.inTransaction { connection ->
        val changed = connection.update(
            "UPDATE inspections SET review_pending = FALSE, reviewed_by = ?, reviewed_at = ?, " +
                "version = version + 1, updated_by = ?, updated_at = ? WHERE id = ? AND review_pending = TRUE",
            listOf(user, timestamp, user, timestamp, id),
        )
        if (changed == 0) return@inTransaction null
        val version = connection.query("SELECT version FROM inspections WHERE id = ?", listOf(id)) { it.getInt("version") }.first()
        connection.appendHistory(id, version, "REVIEWED", user, timestamp, "revisión del cambio crítico por $user", "")
        version
    }


    fun archive(id: Long, reason: String, previousSnapshot: String, user: String, timestamp: String): Int? =
        dataSource.inTransaction { connection ->
            val changed = connection.update(
                "UPDATE inspections SET status = 'ANULADO', version = version + 1, archived_by = ?, archived_at = ?, " +
                    "archive_reason = ?, updated_by = ?, updated_at = ? WHERE id = ? AND status <> 'ANULADO'",
                listOf(user, timestamp, reason, user, timestamp, id),
            )
            if (changed == 0) return@inTransaction null
            val version = connection.query("SELECT version FROM inspections WHERE id = ?", listOf(id)) { it.getInt("version") }.first()
            connection.appendHistory(id, version, "ARCHIVED", user, timestamp, "anulación: motivo=$reason", previousSnapshot)
            version
        }


    private fun Connection.checkActiveSpecies(speciesIds: List<Long>) {
        firstInactiveCatalogSpecies(speciesIds)?.let { id ->
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La especie $id ya no está activa.",
                mapOf("field" to "speciesIds", "speciesId" to id))
        }
    }

    private fun Connection.appendHistory(
        inspectionId: Long,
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
            "INSERT INTO inspection_history (inspection_id, version, action, changed_by, changed_at, changes, " +
                "previous_snapshot, critical, reason) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(
                inspectionId, version, action, user, timestamp, changes.take(2000), previousSnapshot.take(4000),
                critical, reason?.take(500),
            ),
        )
    }

    private fun columnFor(sort: String): String = SORTABLE[sort] ?: "COALESCE(updated_at, created_at)"

    private fun likeContains(value: String): String {
        val escaped = value.trim().lowercase().replace("!", "!!").replace("%", "!%").replace("_", "!_")
        return "%$escaped%"
    }

    private companion object {
        const val BORRADOR = "BORRADOR"
        const val ANULADO = "ANULADO"
        const val EVIDENCE_MAX = 5

        const val SELECT = "SELECT * FROM inspections"

        const val SUMMARY_SELECT =
            "SELECT id, document_id, folio, folio_status, document_type, status, lugar, unit, event_date, " +
                "event_time, version, review_pending, created_by, created_at, updated_at FROM inspections"

        val SORTABLE = mapOf(
            "lastModified" to "COALESCE(updated_at, created_at)",
            "createdAt" to "created_at",
            "eventDate" to "event_date",
            "status" to "status",
            "lugar" to "lugar",
            "documentType" to "document_type",
        )

        const val EVIDENCE_COLUMNS =
            "SELECT id, inspection_id, file_name, content_type, size_bytes, sha256, captured_at, added_by, added_at"
        const val EVIDENCE_SELECT = "$EVIDENCE_COLUMNS FROM inspection_evidence"
    }
}

private fun ResultSet.toInspection(): Inspection = Inspection(
    id = getLong("id"),
    documentId = getString("document_id"),
    folio = getString("folio"),
    folioStatus = getString("folio_status"),
    documentType = getString("document_type"),
    status = getString("status"),
    comuna = getString("comuna"),
    rut = getString("rut"),
    lugar = getString("lugar"),
    placeType = getString("place_type"),
    cr = getBoolean("cr"),
    pr = getBoolean("pr"),
    adminMeasure = getString("admin_measure"),
    unit = getString("unit"),
    tool = getString("tool"),
    eventDate = getString("event_date"),
    eventTime = getString("event_time"),
    observations = getString("observations"),
    signature = getString("signature"),
    cometidoNumber = getString("cometido_number"),
    latitude = getString("latitude"),
    longitude = getString("longitude"),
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
)

private fun ResultSet.toSummary(): InspectionSummary = InspectionSummary(
    id = getLong("id"),
    documentId = getString("document_id"),
    folio = getString("folio"),
    folioStatus = getString("folio_status"),
    documentType = getString("document_type"),
    status = getString("status"),
    lugar = getString("lugar"),
    unit = getString("unit"),
    eventDate = getString("event_date"),
    eventTime = getString("event_time"),
    version = getInt("version"),
    reviewPending = getBoolean("review_pending"),
    createdBy = getString("created_by"),
    createdAt = getString("created_at"),
    updatedAt = getString("updated_at"),
)

private fun ResultSet.toEvidence(): InspectionEvidence = InspectionEvidence(
    id = getLong("id"),
    inspectionId = getLong("inspection_id"),
    fileName = getString("file_name"),
    contentType = getString("content_type"),
    sizeBytes = getInt("size_bytes"),
    sha256 = getString("sha256"),
    capturedAt = getString("captured_at"),
    addedBy = getString("added_by"),
    addedAt = getString("added_at"),
)

private fun ResultSet.toHistory(): InspectionHistory = InspectionHistory(
    id = getLong("id"),
    inspectionId = getLong("inspection_id"),
    version = getInt("version"),
    action = getString("action"),
    changedBy = getString("changed_by"),
    changedAt = getString("changed_at"),
    changes = getString("changes"),
    previousSnapshot = getString("previous_snapshot"),
    critical = getBoolean("critical"),
    reason = getString("reason"),
)
