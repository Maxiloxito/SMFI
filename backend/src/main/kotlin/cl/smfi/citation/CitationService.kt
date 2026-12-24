package cl.smfi.citation

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.entity.Role
import cl.smfi.error.conflict
import cl.smfi.error.forbidden
import cl.smfi.error.notFound
import cl.smfi.inspection.InspectionRules
import cl.smfi.landing.LandingEvidence
import cl.smfi.landing.LandingHistory
import cl.smfi.repository.*
import cl.smfi.security.Time
import cl.smfi.sync.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.sql.Connection
import java.sql.ResultSet
import java.security.MessageDigest
import java.time.Instant
import javax.sql.DataSource

@Serializable
data class CitationDocument(
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val status: String,
    val version: Int,
    val createdBy: String,
    val createdAt: String,
    val updatedAt: String? = null,
    val payload: JsonObject,
    val closedAt: String? = null,
    val archivedBy: String? = null,
    val archivedAt: String? = null,
    val archiveReason: String? = null,
    val archiveDevice: String? = null,
    val notificationStatus: String? = null,
    val evidence: List<LandingEvidence> = emptyList(),
    val history: List<LandingHistory> = emptyList(),
)

@Serializable
data class CitationPage(val items: List<CitationDocument>, val total: Int, val page: Int, val pageSize: Int = 50)

@Serializable
data class CitationFilters(
    val from: String = "", val to: String = "", val inspector: String = "", val offender: String = "", val law: String = "",
    val folio: String = "", val status: String = "", val sort: String = "", val direction: String = "",
)

@Serializable
data class CitationDelivery(
    val deliveryId: String, val audience: String, val recipient: String?, val folio: String, val action: String,
    val documentId: String, val responsibleUsername: String, val status: String,
)

class CitationService(
    private val dataSource: DataSource,
    private val audit: AuditRepository,
    private val clock: () -> Instant,
    private val cipher: CitationCipher,
) {
    private data class Row(val id: Long, val document: CitationDocument)

    fun list(caller: AuthContext, filters: CitationFilters, page: Int): CitationPage {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val (from, to, inspector, offender, law, folio, status, sort, direction) = filters
        if (listOf(from, to, inspector, offender, law, folio, status).all(String::isBlank)) {
            citationField("filters", "Ingrese al menos un criterio de búsqueda.")
        }
        if (listOf(inspector, offender, folio).any { it.length > 120 }) citationField("filters", "Revise la longitud de los filtros.")
        fun date(key: String, value: String) = value.takeIf(String::isNotBlank)?.let {
            InspectionRules.normalizarFecha(it) ?: citationField(key, "Indique una fecha válida.")
        }
        val start = date("from", from)
        val end = date("to", to)
        if (start != null && end != null && start > end) citationField("to", "El término debe ser igual o posterior al inicio.")
        if (status.isNotBlank() && status !in citationActive + citationTerminal + DRAFT) citationField("status", "Seleccione un estado válido.")
        if (law.isNotBlank() && law !in citationLaws) citationField("law", "Seleccione una normativa válida.")
        val args = mutableListOf<Any>()
        val conditions = mutableListOf(if (status.isBlank()) "status IN ('PENDIENTE','CUMPLIDA')" else "status = ?")
        if (status.isNotBlank()) args += status
        fun add(condition: String, value: String?) {
            if (!value.isNullOrBlank()) {
                conditions += condition
                args += value
            }
        }
        add("created_by = ?", caller.user.username.takeIf { caller.user.role == Role.FISCALIZADOR })
        add("LOCATE(LOWER(?), LOWER(created_by)) > 0", inspector)
        add("LOCATE(UPPER(?), UPPER(folio)) > 0", folio)
        add("law = ?", law)
        add("issued_date >= ?", start)
        add("issued_date <= ?", end)
        val order = when (sort) {
            "", "issuedDate" -> "issued_date"
            "folio" -> "folio"
            "inspector" -> "created_by"
            "offender" -> null
            else -> citationField("sort", "Seleccione un orden válido.")
        }
        val ascending = direction.equals("asc", true)
        val where = conditions.joinToString(" AND ")
        val sql = "SELECT * FROM citations WHERE $where"
        val offset = (page.toLong() - 1) * 50
        val pageResult = dataSource.connection.use { connection ->
            val ordered = "$sql ORDER BY ${order ?: "issued_date"} ${if (ascending) "ASC" else "DESC"}, document_id"
            if (order != null && offender.isBlank()) {
                val total = connection.query("SELECT COUNT(*) FROM citations WHERE $where", args) { it.getInt(1) }.single()
                val items = connection.query("$ordered LIMIT 50 OFFSET ?", args + offset) { it.row().document.summary() }
                CitationPage(items, total, page)
            } else {
                val rut = InspectionRules.normalizarRut(offender)
                val items = connection.query(ordered, args) { it.row().document }.filter {
                    val person = it.payload.objectAt("offender")
                    offender.isBlank() || person?.text("name")?.contains(offender, ignoreCase = true) == true ||
                        (rut != null && person?.text("rut") == rut)
                }.let { documents ->
                    if (order != null) documents else documents.sortedWith(compareBy<CitationDocument> {
                        it.payload.objectAt("offender")?.text("name")?.lowercase().orEmpty()
                    }.let { if (ascending) it else it.reversed() }.thenBy { it.documentId })
                }
                CitationPage(items.drop(offset.coerceAtMost(items.size.toLong()).toInt()).take(50).map { it.summary() }, items.size, page)
            }
        }
        val safeFilters = buildJsonObject {
            listOf("from" to from, "to" to to, "inspector" to inspector, "law" to law, "folio" to folio,
                "status" to status, "sort" to sort, "direction" to direction).filter { it.second.isNotBlank() }
                .forEach { (key, value) -> put(key, value) }
            if (offender.isNotBlank()) put("offenderFilter", true)
            put("page", page)
            put("results", pageResult.total)
        }
        audit.append(caller.user.username, caller.user.role.name, "CITACION_BUSQUEDA", TYPE,
            deviceId = caller.session.deviceId, appVersion = caller.session.appVersion, timestamp = now(), detailsJson = safeFilters.toString())
        return pageResult
    }

    fun detail(caller: AuthContext, documentId: String): CitationDocument = dataSource.connection.use { connection ->
        val row = connection.visible(caller, documentId)
        val sent = connection.query(
            "SELECT sent_at FROM citation_mail_outbox WHERE citation_id = ?", listOf(row.id),
        ) { it.getString(1) }
        row.document.copy(
            notificationStatus = when {
                sent.isEmpty() -> null
                sent.any { it == null } -> "PENDIENTE"
                else -> "ENVIADA"
            },
            evidence = connection.evidence(row),
            history = if (caller.user.role == Role.ADMINISTRADOR) connection.history(row) else emptyList(),
        )
    }

    internal fun assertVisible(caller: AuthContext, documentId: String) {
        dataSource.connection.use { it.visible(caller, documentId) }
    }

    internal fun applyOperation(connection: Connection, caller: AuthContext, op: SyncOperation, documentId: String): FieldDocumentReceipt {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val request = fieldDocumentJson.parseToJsonElement(op.payload) as? JsonObject ?: citationField("payload", "Citación inválida.")
        val actor = caller.user.username
        val timestamp = now()
        val row = if (op.action == SyncAction.CREATE) null else connection.visible(caller, documentId, lock = true)
        val prior = row?.document
        prior?.let { requireVersion(op, it.version, it.status) }
        if (prior == null || prior.status == DRAFT) caller.requireRole(Role.FISCALIZADOR)
        else caller.requireRole(Role.ADMINISTRADOR)
        val before = prior?.payload ?: JsonObject(emptyMap())
        val priorStatus = prior?.status ?: DRAFT
        var reason: String? = null
        val next: String
        val payload: JsonObject
        var critical = false
        when (op.action) {
            SyncAction.CREATE -> {
                next = DRAFT
                payload = request.normalizeCitation(complete = false)
                requireAvailableDocumentId(connection, documentId)
                val inspector = connection.query("SELECT created_by, status FROM inspections WHERE document_id = ?",
                    listOf(payload.text("inspectionId"))) { it.getString(1) to it.getString(2) }.firstOrNull()
                if (inspector?.first != actor || inspector.second in setOf("ANULADO", "ARCHIVADO")) {
                    citationField("inspectionId", "Seleccione una inspección vigente de su cuenta.")
                }
            }
            SyncAction.CLOSE -> {
                if (priorStatus != DRAFT) citationField("status", "La citación ya fue emitida.")
                next = "PENDIENTE"
                payload = request.normalizeCitation(complete = true)
                if (payload != before) citationField("action", "Guarde la edición antes de emitir la citación.")
            }
            SyncAction.UPDATE -> {
                val edited = request.normalizeCitation(complete = priorStatus != DRAFT)
                if (edited.text("inspectionId") != before.text("inspectionId")) citationField("inspectionId", "La inspección de origen queda fija.")
                if (priorStatus == DRAFT) {
                    next = DRAFT
                    payload = edited
                } else {
                    next = request.text("status").ifBlank { priorStatus }
                    if (next !in citationActive) citationField("status", "Seleccione un estado operativo válido.")
                    if (edited.filterKeys { it !in citationEditable } != before.filterKeys { it !in citationEditable }) {
                        citationField("payload", "La edición incluye campos de solo lectura.")
                    }
                    critical = next != priorStatus || listOf("law", "article", "literal").any { edited[it] != before[it] }
                    if (critical) reason = requireChangeReason(request.text("reason"))
                    payload = edited
                }
            }
            SyncAction.DELETE -> {
                checkNotNull(prior)
                if (priorStatus !in citationActive || !request.flag("confirm")) {
                    citationField("confirm", "Confirme el archivo o la anulación de la citación emitida.")
                }
                reason = requireChangeReason(request.text("reason"))
                val archive = request.flag("archive")
                val secret = cipher.archiveKey(caller.user.id, caller.session.deviceId, caller.user.passwordHash)
                val proof = citationArchiveProof(secret, op.operationId, documentId, prior.version, archive, reason)
                if (!MessageDigest.isEqual(proof.toByteArray(), request.text("identityProof").toByteArray())) {
                    throw forbidden("CITATION_IDENTITY_REQUIRED", "Confirme su identidad para autorizar esta operación.")
                }
                next = if (archive) "ARCHIVADA" else "ANULADA"
                payload = before
                critical = true
            }
        }
        val version = (prior?.version ?: 0) + 1
        val sealed = cipher.seal("$documentId/payload", payload.toString())
        val (id, folio, folioStatus) = if (row == null) {
            val (value, state) = connection.resolveFolio(TYPE, documentId, actor, timestamp, request.text("folio"),
                caller.session.deviceId, allowRemap = true)
            val key = connection.insertReturningId(
                "INSERT INTO citations (document_id, folio, folio_status, status, version, payload, inspection_id, issued_date, law, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(documentId, value, state, next, version, sealed, payload.text("inspectionId"), payload.text("issuedDate"), payload.text("law"), actor, timestamp))
            Triple(key, value, state)
        } else {
            val terminal = next in citationTerminal
            connection.update(
                "UPDATE citations SET status = ?, version = ?, payload = ?, issued_date = ?, law = ?, updated_by = ?, updated_at = ?, " +
                    "closed_at = ?, archived_by = ?, archived_at = ?, archive_device = ?, archive_reason = ? WHERE id = ?",
                listOf(next, version, sealed, payload.text("issuedDate"), payload.text("law"), actor, timestamp,
                    if (op.action == SyncAction.CLOSE) timestamp else prior?.closedAt, actor.takeIf { terminal },
                    timestamp.takeIf { terminal }, caller.session.deviceId.takeIf { terminal },
                    reason?.takeIf { terminal }?.let { cipher.seal("$documentId/archive", it) }, row.id))
            Triple(row.id, row.document.folio, row.document.folioStatus)
        }
        val removed = if (op.action == SyncAction.UPDATE) (request["removedEvidenceIds"] as? JsonArray).orEmpty().map {
            (it as? JsonPrimitive)?.longOrNull ?: citationField("removedEvidenceIds", "Evidencia inválida.")
        }.distinct() else emptyList()
        val removedNow = removed.filter { key ->
            val exists = connection.query("SELECT id FROM citation_evidence WHERE citation_id = ? AND id = ?", listOf(id, key)) {
                it.getLong(1)
            }.isNotEmpty()
            if (!exists) citationField("removedEvidenceIds", "La evidencia no pertenece a la citación.")
            connection.update("UPDATE citation_evidence SET removed_at = ? WHERE citation_id = ? AND id = ? AND removed_at IS NULL",
                listOf(timestamp, id, key)) == 1
        }
        val oldSnapshot = JsonObject(before + ("status" to JsonPrimitive(priorStatus)))
        val newSnapshot = JsonObject(payload + ("status" to JsonPrimitive(next)))
        val changes = JsonObject(documentDiff(oldSnapshot, newSnapshot) + if (removedNow.isEmpty()) emptyMap()
            else mapOf("removedEvidenceIds" to JsonArray(removedNow.map(::JsonPrimitive))))
        connection.record(id, documentId, version, op.action.name, actor, timestamp, changes.toString(), oldSnapshot.toString(), critical, reason)
        if (op.action == SyncAction.CLOSE || critical) {
            val recipient = payload.objectAt("offender")?.text("email")?.takeIf(String::isNotBlank)
            val responsible = prior?.createdBy ?: actor
            val audience = if (op.action == SyncAction.CLOSE) "INTERNA" else "FISCALIZADOR"
            connection.enqueue(id, documentId, version, audience, null, folio, op.action.name, responsible, next, timestamp)
            if (payload.flag("sendOffender") && recipient != null) {
                connection.enqueue(id, documentId, version, "INFRACTOR", recipient, folio, op.action.name, responsible, next, timestamp)
            }
        }
        audit.enqueue(connection, actor, caller.user.role.name, "CITACION_${op.action.name}", TYPE, documentId,
            origin = "OFFLINE", deviceId = caller.session.deviceId, appVersion = caller.session.appVersion, timestamp = timestamp,
            detailsJson = buildJsonObject {
                put("folio", folio)
                put("sourceDocumentId", payload.text("inspectionId"))
                put("version", version)
                put("status", next)
                put("hasReason", reason != null)
                put("changedFields", JsonArray(changes.keys.map(::JsonPrimitive)))
                if (op.action == SyncAction.CLOSE) {
                    put("signedByOfficer", payload.text("officerSignature").isNotBlank())
                    put("notificationMethod", payload.text("notificationMethod"))
                    put("notifyOffender", payload.flag("sendOffender"))
                }
            }.toString())
        return FieldDocumentReceipt(documentId, folio, folioStatus, version)
    }

    internal fun addEvidence(
        caller: AuthContext, documentId: String, fileName: String, contentType: String, capturedAt: String?, bytes: ByteArray,
        sha256: String, recordApplied: (Connection, Long, Int) -> Unit,
    ) = dataSource.inTransaction { connection ->
        val row = connection.visible(caller, documentId, lock = true)
        when (row.document.status) {
            DRAFT -> caller.requireRole(Role.FISCALIZADOR)
            in citationActive -> caller.requireRole(Role.ADMINISTRADOR)
            else -> throw conflict("CITATION_ARCHIVED", "La citación está en solo lectura.")
        }
        if (connection.evidence(row).size >= 5) throw conflict("EVIDENCE_LIMIT", "La citación admite hasta 5 evidencias.")
        val timestamp = now()
        val actor = caller.user.username
        val id = connection.insertReturningId(
            "INSERT INTO citation_evidence (citation_id, file_name, content_type, size_bytes, sha256, captured_at, added_by, added_at, bytes) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(row.id, cipher.seal("$documentId/evidence-name", fileName), contentType, bytes.size, sha256, capturedAt ?: timestamp,
                actor, timestamp, cipher.seal("$documentId/evidence", bytes)))
        val version = row.document.version + 1
        connection.update("UPDATE citations SET version = ?, updated_at = ?, updated_by = ? WHERE id = ?", listOf(version, timestamp, actor, row.id))
        connection.record(row.id, documentId, version, "EVIDENCE_ADDED", actor, timestamp, """{"evidenceId":$id}""")
        audit.enqueueFieldDocument(connection, caller, TYPE, documentId, "CITACION_EVIDENCIA_AGREGADA", timestamp)
        recordApplied(connection, id, version)
    }

    fun evidenceBytes(caller: AuthContext, documentId: String, id: Long): Pair<String, ByteArray> = dataSource.connection.use { connection ->
        val row = connection.visible(caller, documentId)
        connection.query("SELECT content_type, bytes FROM citation_evidence WHERE citation_id = ? AND id = ? AND removed_at IS NULL",
            listOf(row.id, id)) { it.getString(1) to cipher.open("$documentId/evidence", it.getBytes(2)) }
            .firstOrNull() ?: throw notFound("CITATION_EVIDENCE_NOT_FOUND", "La evidencia no existe.")
    }

    internal fun protectEvidenceChunk(documentId: String, evidenceId: String, index: Int, bytes: ByteArray) =
        cipher.seal("$documentId/$evidenceId/$index", bytes)

    internal fun openEvidenceChunk(documentId: String, evidenceId: String, index: Int, bytes: ByteArray) =
        cipher.open("$documentId/$evidenceId/$index", bytes)

    fun dispatchNotifications(send: (CitationDelivery) -> Unit) {
        val timestamp = now()
        val pending = dataSource.query("SELECT delivery_id FROM citation_mail_outbox WHERE sent_at IS NULL AND available_at <= ? ORDER BY delivery_id LIMIT 50",
            listOf(timestamp)) { it.getString(1) }
        pending.forEach { deliveryId ->
            dataSource.inTransaction { connection ->
                val row = connection.query("SELECT payload FROM citation_mail_outbox WHERE delivery_id = ? AND sent_at IS NULL AND available_at <= ? FOR UPDATE",
                    listOf(deliveryId, timestamp)) { it.getString(1) }.firstOrNull() ?: return@inTransaction
                val message = fieldDocumentJson.decodeFromString<CitationDelivery>(cipher.open(deliveryId, row))
                val delivered = runCatching { send(message) }.isSuccess
                if (delivered) connection.update("UPDATE citation_mail_outbox SET sent_at = ? WHERE delivery_id = ?", listOf(now(), deliveryId))
                else connection.update("UPDATE citation_mail_outbox SET available_at = ? WHERE delivery_id = ?",
                    listOf(Time.format(clock().plusSeconds(300)), deliveryId))
                audit.enqueue(connection, "smfi", "SISTEMA", "CITACION_CORREO", TYPE, message.documentId,
                    result = if (delivered) "SUCCESS" else "FAILURE", origin = "ONLINE", timestamp = now(),
                    detailsJson = buildJsonObject {
                        put("deliveryId", deliveryId)
                        put("audience", message.audience)
                    }.toString())
            }
        }
        audit.flushOutbox()
    }

    private fun Connection.enqueue(id: Long, documentId: String, version: Int, audience: String, recipient: String?,
                                   folio: String, action: String, responsible: String, status: String, at: String) {
        val deliveryId = "$documentId/$version/$audience"
        val message = CitationDelivery(deliveryId, audience, recipient, folio, action, documentId, responsible, status)
        update("INSERT INTO citation_mail_outbox (delivery_id, citation_id, audience, payload, available_at) VALUES (?, ?, ?, ?, ?)",
            listOf(deliveryId, id, audience, cipher.seal(deliveryId, fieldDocumentJson.encodeToString(message)), at))
    }

    private fun Connection.visible(caller: AuthContext, documentId: String, lock: Boolean = false): Row {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val row = query("SELECT * FROM citations WHERE document_id = ?" + if (lock) " FOR UPDATE" else "", listOf(documentId)) {
            it.row()
        }.firstOrNull() ?: throw notFound("CITATION_NOT_FOUND", "La citación no existe.")
        if (caller.user.role == Role.FISCALIZADOR && caller.user.username != row.document.createdBy) {
            throw forbidden("CITATION_FORBIDDEN", "No puede acceder a esa citación.")
        }
        return row
    }

    private fun ResultSet.row(): Row {
        val id = getString("document_id")
        return Row(getLong("id"), CitationDocument(id, getString("folio"), getString("folio_status"), getString("status"),
            getInt("version"), getString("created_by"), getString("created_at"), getString("updated_at"),
            fieldDocumentJson.decodeFromString(cipher.open("$id/payload", getString("payload"))), getString("closed_at"),
            getString("archived_by"), getString("archived_at"), getString("archive_reason")?.let { cipher.open("$id/archive", it) },
            getString("archive_device")))
    }

    private fun CitationDocument.summary() = copy(archiveReason = null, archiveDevice = null, payload = buildJsonObject {
        listOf("issuedDate", "law").forEach { key -> this@summary.payload[key]?.let { put(key, it) } }
        this@summary.payload.objectAt("offender")?.let { person ->
            put("offender", buildJsonObject { listOf("name", "rut").forEach { key -> person[key]?.let { put(key, it) } } })
        }
    })

    private fun Connection.evidence(row: Row) = query(
        "SELECT id, file_name, content_type, size_bytes, sha256, captured_at, added_by, added_at FROM citation_evidence WHERE citation_id = ? AND removed_at IS NULL ORDER BY id",
        listOf(row.id),
    ) { LandingEvidence(it.getLong(1), cipher.open("${row.document.documentId}/evidence-name", it.getString(2)),
        it.getString(3), it.getInt(4), it.getString(5), it.getString(6), it.getString(7), it.getString(8)) }

    private fun Connection.history(row: Row) = query("SELECT * FROM citation_history WHERE citation_id = ? ORDER BY version", listOf(row.id)) {
        val version = it.getInt("version")
        val action = it.getString("action")
        val scope = "${row.document.documentId}/history/$version"
        fun open(column: String) = it.getString(column)?.let { value -> if (action == "FOLIO_RECONCILED") value else cipher.open(scope, value) }
        LandingHistory(version, action, it.getString("changed_by"), it.getString("changed_at"),
            open("changes").orEmpty(), open("previous_snapshot").orEmpty(), it.getBoolean("critical"), open("reason"))
    }

    private fun Connection.record(id: Long, documentId: String, version: Int, action: String, actor: String, at: String,
                                  changes: String, previous: String = "{}", critical: Boolean = false, reason: String? = null) {
        val scope = "$documentId/history/$version"
        update("INSERT INTO citation_history (citation_id,version,action,changed_by,changed_at,changes,previous_snapshot,critical,reason) VALUES (?,?,?,?,?,?,?,?,?)",
            listOf(id, version, action, actor, at, cipher.seal(scope, changes), cipher.seal(scope, previous), critical, reason?.let { cipher.seal(scope, it) }))
    }

    private fun now() = Time.format(clock())

    companion object {
        const val TYPE = "CITACION"
        private const val DRAFT = "BORRADOR"
    }
}
