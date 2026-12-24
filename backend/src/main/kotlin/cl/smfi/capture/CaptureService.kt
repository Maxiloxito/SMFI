package cl.smfi.capture

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.entity.Role
import cl.smfi.error.conflict
import cl.smfi.error.forbidden
import cl.smfi.error.notFound
import cl.smfi.landing.LandingEvidence
import cl.smfi.landing.LandingHistory
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.firstInactiveCatalogSpecies
import cl.smfi.repository.inTransaction
import cl.smfi.repository.insertReturningId
import cl.smfi.repository.query
import cl.smfi.repository.resolveFolio
import cl.smfi.repository.update
import cl.smfi.security.Time
import cl.smfi.sync.FieldDocumentReceipt
import cl.smfi.sync.SyncAction
import cl.smfi.sync.SyncOperation
import cl.smfi.sync.documentDiff
import cl.smfi.sync.enqueueFieldDocument
import cl.smfi.sync.fieldDocumentJson
import cl.smfi.sync.requireAvailableDocumentId
import cl.smfi.sync.requireVersion
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import javax.sql.DataSource

@Serializable
data class CaptureDocument(
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val status: String,
    val version: Int,
    val createdBy: String,
    val createdAt: String,
    val updatedAt: String? = null,
    val payload: CaptureForm,
    val evidence: List<LandingEvidence> = emptyList(),
    val history: List<LandingHistory> = emptyList(),
)

@Serializable
data class CapturePage(val data: List<CaptureDocument>, val total: Long)

internal data class CaptureRow(val id: Long, val document: CaptureDocument)

class CaptureService(
    private val dataSource: DataSource,
    private val audit: AuditRepository,
    private val clock: () -> Instant,
) {
    private val histories = CaptureHistory(dataSource, audit, clock)

    fun list(caller: AuthContext, limit: Int, offset: Int): CapturePage {
        caller.requireRole(Role.FISCALIZADOR)
        return dataSource.connection.use { connection ->
            val args = listOf(caller.user.username)
            val count = connection.query("SELECT COUNT(*) FROM capture_records WHERE created_by = ?", args) { it.getLong(1) }.single()
            val rows = connection.query(
                "SELECT * FROM capture_records WHERE created_by = ? ORDER BY COALESCE(updated_at, created_at) DESC, id DESC LIMIT ? OFFSET ?",
                args + listOf(limit, offset), ResultSet::captureRow,
            )
            CapturePage(rows.map { it.document.copy(evidence = connection.evidence(it.id)) }, count)
        }
    }

    fun detail(caller: AuthContext, documentId: String): CaptureDocument? = dataSource.connection.use { connection ->
        val row = connection.find(documentId) ?: return@use null
        authorizeRead(caller, row.document)
        row.document.copy(evidence = connection.evidence(row.id), history = connection.history(row.id))
    }

    fun evidenceBytes(caller: AuthContext, documentId: String, id: Long): Pair<String, ByteArray> = dataSource.connection.use { connection ->
        val row = connection.find(documentId) ?: throw missing()
        authorizeRead(caller, row.document)
        connection.query("SELECT content_type, bytes FROM capture_evidence WHERE capture_id = ? AND id = ?", listOf(row.id, id)) {
            it.getString("content_type") to it.getBytes("bytes")
        }.firstOrNull() ?: throw notFound("CAPTURE_EVIDENCE_NOT_FOUND", "La evidencia no existe.")
    }

    fun quotaCatalog(caller: AuthContext): CaptureRegulations {
        caller.requireRole(Role.FISCALIZADOR, Role.CERTIFICADOR)
        return dataSource.connection.use { connection ->
            CaptureRegulations(connection.captureQuotas(), connection.query(
                "SELECT species_id, normative_reference FROM capture_protected_species ORDER BY species_id",
            ) { CaptureProtection(it.getLong("species_id"), it.getString("normative_reference")) })
        }
    }

    fun vessels(caller: AuthContext) = histories.vessels(caller)

    fun source(caller: AuthContext, type: String, id: String) = histories.source(caller, type, id)

    fun history(caller: AuthContext, filters: CaptureHistoryFilters, limit: Int, offset: Int): CaptureHistoryPage =
        histories.search(caller, filters, limit, offset)

    internal fun assertVisible(caller: AuthContext, documentId: String) {
        val row = dataSource.connection.use { it.find(documentId) } ?: throw missing()
        authorizeRead(caller, row.document)
    }

    internal fun applyOperation(connection: Connection, caller: AuthContext, operation: SyncOperation, documentId: String): FieldDocumentReceipt {
        caller.requireRole(Role.FISCALIZADOR)
        val timestamp = Time.format(clock())
        val actor = caller.user.username
        val req = fieldDocumentJson.decodeFromString<CaptureForm>(operation.payload)
        val row = if (operation.action == SyncAction.CREATE) null else connection.find(documentId, true) ?: throw missing()
        row?.document?.let { current ->
            authorizeOwner(caller, current)
            requireVersion(operation, current.version, current.status)
            if (current.status != DRAFT) throw conflict("CAPTURE_CLOSED", "La captura ya está sincronizada.")
        }
        if (operation.action == SyncAction.DELETE) captureField("action", "La captura no admite anulación.")
        val prior = row?.document?.payload
        val proposed = connection.validate(req.normalized(), actor, documentId)
        if (operation.action == SyncAction.CLOSE && proposed.withoutDerived() != prior?.withoutDerived()) {
            captureField("action", "Guarde la edición de la captura antes de finalizarla.")
        }
        val version = (row?.document?.version ?: 0) + 1
        val (id, folio, folioStatus) = if (row == null) {
            requireAvailableDocumentId(connection, documentId)
            val (allocated, status) = connection.resolveFolio(TYPE, documentId, actor, timestamp,
                req.folio.orEmpty(), caller.session.deviceId, allowRemap = true)
            val inserted = connection.insertReturningId(
                "INSERT INTO capture_records (document_id, folio, folio_status, status, version, payload, created_by, created_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(documentId, allocated, status, DRAFT, version, encode(proposed), actor, timestamp),
            )
            Triple(inserted, allocated, status)
        } else {
            connection.update(
                "UPDATE capture_records SET status = ?, version = ?, payload = ?, updated_by = ?, updated_at = ? WHERE id = ?",
                listOf(if (operation.action == SyncAction.CLOSE) SYNCED else DRAFT, version, encode(proposed), actor, timestamp, row.id),
            )
            Triple(row.id, row.document.folio, row.document.folioStatus)
        }
        val before = prior?.let { fieldDocumentJson.encodeToJsonElement(it).jsonObject } ?: kotlinx.serialization.json.JsonObject(emptyMap())
        val changes = documentDiff(before, fieldDocumentJson.encodeToJsonElement(proposed).jsonObject).toString()
        connection.record(id, version, operation.action.name, actor, timestamp, changes, before.toString(), req.reason)
        audit.enqueueFieldDocument(connection, caller, TYPE, documentId, "CAPTURA_${operation.action.name}", timestamp)
        proposed.warnings.map { it.type }.distinct().forEach {
            audit.enqueueFieldDocument(connection, caller, TYPE, documentId, "CAPTURA_ADVERTENCIA_$it", timestamp)
        }
        return FieldDocumentReceipt(documentId, folio, folioStatus, version)
    }

    internal fun addEvidence(
        caller: AuthContext, documentId: String, fileName: String, contentType: String, capturedAt: String?,
        bytes: ByteArray, sha256: String, reason: String?, recordApplied: (Connection, Long, Int) -> Unit,
    ) {
        caller.requireRole(Role.FISCALIZADOR)
        val timestamp = Time.format(clock())
        dataSource.inTransaction { connection ->
            val row = connection.find(documentId, true) ?: throw missing()
            authorizeOwner(caller, row.document)
            if (row.document.status != DRAFT) throw conflict("CAPTURE_CLOSED", "La captura ya está sincronizada.")
            val count = connection.query("SELECT COUNT(*) FROM capture_evidence WHERE capture_id = ?", listOf(row.id)) { it.getInt(1) }.single()
            if (count >= 5) throw conflict("EVIDENCE_LIMIT", "La captura admite hasta 5 fotos.")
            val actor = caller.user.username
            val evidenceId = connection.insertReturningId(
                "INSERT INTO capture_evidence (capture_id, file_name, content_type, size_bytes, sha256, captured_at, added_by, added_at, bytes) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(row.id, fileName, contentType, bytes.size, sha256, capturedAt ?: timestamp, actor, timestamp, bytes),
            )
            val version = row.document.version + 1
            connection.update("UPDATE capture_records SET version = ?, updated_by = ?, updated_at = ? WHERE id = ?",
                listOf(version, actor, timestamp, row.id))
            connection.record(row.id, version, "EVIDENCE_ADDED", actor, timestamp, "Foto $evidenceId agregada", reason = reason)
            audit.enqueueFieldDocument(connection, caller, TYPE, documentId, "CAPTURA_EVIDENCIA_AGREGADA", timestamp)
            recordApplied(connection, evidenceId, version)
        }
    }

    private fun Connection.validate(request: CaptureForm, actor: String, documentId: String): CaptureForm {
        val vessel = registerVessel(request)
        val port = query(
            "SELECT name, parent_code FROM territorial_units WHERE LOWER(name) = ? AND active = TRUE " +
                "AND level IN ('PUERTO','LUGAR','CALETA') ORDER BY code",
            listOf(request.landingPlace.lowercase()),
        ) { it.getString("name") to it.getString("parent_code") }.firstOrNull()
        val area = request.areaCode ?: port?.second
        if (area != null && query("SELECT code FROM territorial_units WHERE code = ? AND active = TRUE", listOf(area)) {
                it.getString(1)
            }.isEmpty()) captureField("areaCode", "Seleccione un área vigente del catálogo.")
        checkSource(request, actor, vessel.key)
        val species = if (request.speciesId != null) {
            if (firstInactiveCatalogSpecies(listOf(request.speciesId)) != null) captureField("speciesId", "Seleccione una especie vigente.")
            findSpecies(request.speciesId)
        } else {
            val name = request.speciesName.orEmpty().lowercase()
            query(
                "SELECT id FROM species WHERE status = 'ACTIVA' AND (LOWER(common_name) = ? OR LOWER(scientific_name) = ?) ORDER BY id",
                listOf(name, name),
            ) { it.getLong(1) }.singleOrNull()?.let { id ->
                if (firstInactiveCatalogSpecies(listOf(id)) != null) null else findSpecies(id)
            }
        }
        val base = request.copy(vesselName = vessel.name, registrationNumber = vessel.registration,
            landingPlace = port?.first ?: request.landingPlace, areaCode = area)
        if (species == null) return base.copy(reviewPending = true, regulatoryStatus = "POR_REVISAR")
        val official = base.copy(speciesId = species.id, speciesName = null,
            commonName = species.common, scientificName = species.scientific, conservationCategory = species.category)
        val recordedAt = LocalDateTime.parse("${official.eventDate}T${official.eventTime}").atZone(CHILE).toInstant()
        val bans = area?.let { captureClosures(species.id, it, recordedAt) }.orEmpty()
        val protectiveRule = query("SELECT normative_reference FROM capture_protected_species WHERE species_id = ?", listOf(species.id)) {
            it.getString(1)
        }.firstOrNull()
        val quotas = captureQuotas().filter { it.applies(species.id, vessel.key, area, official.eventDate) }
        val quotaWarnings = quotas.mapNotNull { quota ->
            val consumed = captureQuotaWeight(quota, vessel.key, documentId, official) + official.weightKg
            if (consumed > quota.limitKg && official.observations.isNullOrBlank()) {
                captureField("observations", "La captura supera la cuota. Indique una observación para continuar.")
            }
            if (consumed < quota.limitKg) return@mapNotNull null
            CaptureWarning("CUOTA", species.id, if (consumed > quota.limitKg) "Cuota de pesca excedida" else "Cuota de pesca alcanzada para esta especie",
                consumed, quota.limitKg)
        }
        return official.copy(regulatoryStatus = when {
            bans.isNotEmpty() -> "EN_VEDA"
            protectiveRule != null -> "PROTEGIDA"
            else -> "PERMITIDA"
        }, warnings = bans.map { CaptureWarning("VEDA", species.id, it) } +
            listOfNotNull(protectiveRule?.let { CaptureWarning("PROTECCION", species.id, it) }) + quotaWarnings)
    }

    private fun Connection.checkSource(form: CaptureForm, actor: String, vesselKey: String) {
        val id = form.sourceDocumentId ?: return
        val landing = form.sourceType == "CONTROL_DESEMBARQUE"
        val table = if (landing) "landing_controls" else "inspections"
        val columns = if (landing) "status, created_by, payload" else "status, created_by"
        val source = query("SELECT $columns FROM $table WHERE document_id = ?", listOf(id)) {
            Triple(it.getString("status"), it.getString("created_by"), if (landing) it.getString("payload") else null)
        }.firstOrNull() ?: captureField("sourceDocumentId", "El documento de origen aún no está disponible.")
        if (source.first in setOf("ANULADO", "ARCHIVADO") || source.second != actor) {
            throw forbidden("CAPTURE_SOURCE_FORBIDDEN", "No puede vincular esa fiscalización.")
        }
        source.third?.let {
            val row = fieldDocumentJson.decodeFromString<cl.smfi.landing.LandingForm>(it)
            val landingKey = captureVesselKey(row.vesselName, row.registrationNumber)
            val registrationKnown = !row.registrationNumber.isNullOrBlank() && !form.registrationNumber.isNullOrBlank()
            if (landingKey != vesselKey && (registrationKnown || !row.vesselName.equals(form.vesselName, true))) {
                captureField("vesselName", "La embarcación debe coincidir con el desembarque de origen.")
            }
        }
    }

    private fun Connection.findSpecies(id: Long): SpeciesNames? = query(
        "SELECT id, common_name, scientific_name, conservation_category FROM species WHERE id = ?", listOf(id),
    ) { SpeciesNames(it.getLong("id"), it.getString("common_name"), it.getString("scientific_name"), it.getString("conservation_category")) }
        .firstOrNull()

    private fun Connection.find(documentId: String, forUpdate: Boolean = false): CaptureRow? = query(
        "SELECT * FROM capture_records WHERE document_id = ?" + if (forUpdate) " FOR UPDATE" else "",
        listOf(documentId), ResultSet::captureRow,
    ).firstOrNull()

    private fun Connection.evidence(id: Long): List<LandingEvidence> = query(
        "SELECT id, file_name, content_type, size_bytes, sha256, captured_at, added_by, added_at FROM capture_evidence WHERE capture_id = ? ORDER BY id",
        listOf(id),
    ) { LandingEvidence(it.getLong("id"), it.getString("file_name"), it.getString("content_type"), it.getInt("size_bytes"),
        it.getString("sha256"), it.getString("captured_at"), it.getString("added_by"), it.getString("added_at")) }

    private fun Connection.history(id: Long): List<LandingHistory> = query(
        "SELECT * FROM capture_history WHERE capture_id = ? ORDER BY version", listOf(id),
    ) { LandingHistory(it.getInt("version"), it.getString("action"), it.getString("changed_by"), it.getString("changed_at"),
        it.getString("changes"), it.getString("previous_snapshot"), it.getBoolean("critical"), it.getString("reason")) }

    private fun Connection.record(
        id: Long, version: Int, action: String, actor: String, timestamp: String, changes: String,
        previous: String = "{}", reason: String? = null,
    ) {
        update("INSERT INTO capture_history (capture_id, version, action, changed_by, changed_at, changes, previous_snapshot, reason) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", listOf(id, version, action, actor, timestamp, changes, previous, reason?.trim()?.take(500)))
    }

    private fun authorizeRead(caller: AuthContext, doc: CaptureDocument) {
        caller.requireRole(Role.FISCALIZADOR, Role.CERTIFICADOR)
        if (caller.user.role == Role.CERTIFICADOR && doc.status == SYNCED && doc.payload.sourceDocumentId != null) return
        authorizeOwner(caller, doc)
    }

    private fun authorizeOwner(caller: AuthContext, doc: CaptureDocument) {
        if (caller.user.username != doc.createdBy) throw forbidden("CAPTURE_FORBIDDEN", "No puede acceder a esa captura.")
    }

    private fun CaptureForm.withoutDerived() = copy(commonName = null, scientificName = null, conservationCategory = null,
        regulatoryStatus = null, reviewPending = false, warnings = emptyList())

    private fun encode(form: CaptureForm) = fieldDocumentJson.encodeToString(form)
    private fun missing() = notFound("CAPTURE_NOT_FOUND", "La captura no existe.")
    private data class SpeciesNames(val id: Long, val common: String, val scientific: String, val category: String)

    companion object {
        const val TYPE = "CAPTURA"
        private const val DRAFT = "BORRADOR"
        private const val SYNCED = "SINCRONIZADO"
        private val CHILE = ZoneId.of("America/Santiago")
    }
}

internal fun ResultSet.captureRow() = CaptureRow(getLong("id"), CaptureDocument(
    documentId = getString("document_id"), folio = getString("folio"), folioStatus = getString("folio_status"),
    status = getString("status"), version = getInt("version"), createdBy = getString("created_by"),
    createdAt = getString("created_at"), updatedAt = getString("updated_at"),
    payload = fieldDocumentJson.decodeFromString(getString("payload")),
))
