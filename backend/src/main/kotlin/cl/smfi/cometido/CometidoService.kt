package cl.smfi.cometido

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.entity.CometidoDetail
import cl.smfi.entity.CometidoEvidence
import cl.smfi.entity.CometidoHistory
import cl.smfi.entity.CometidoParticipant
import cl.smfi.entity.CometidoReport
import cl.smfi.entity.CometidoSummary
import cl.smfi.entity.CometidoVehicle
import cl.smfi.entity.Role
import cl.smfi.error.forbidden
import cl.smfi.error.notFound
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.CometidoRepository
import cl.smfi.repository.UserRepository
import cl.smfi.repository.inTransaction
import cl.smfi.routes.CometidoEvidenceRequest
import cl.smfi.routes.CometidoCreateRequest
import cl.smfi.routes.CometidoParticipantRequest
import cl.smfi.routes.CometidoVehicleRequest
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
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest
import java.sql.Connection
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource

class CometidoService(
    private val dataSource: DataSource,
    private val repo: CometidoRepository,
    private val users: UserRepository,
    private val audit: AuditRepository,
    private val clock: () -> java.time.Instant = java.time.Instant::now,
) {

    companion object {
        const val ACTION_CREATE = "CREAR_BORRADOR"
        const val RESOURCE_TYPE = "COMETIDO"
    }

    fun createDraft(
        caller: AuthContext,
        cometidoType: String,
        eventDate: String,
        startTime: String,
        endTime: String,
        viaticType: String?,
        overtimeType: String?,
        overtimeQty: Int?,
        observations: String?,
        participants: List<CreateParticipant>,
        vehicles: List<CreateVehicle>,
        activities: String? = null,
    ): CometidoReport {

        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)

        val form = normalizeForm(cometidoType, eventDate, startTime, endTime, viaticType, overtimeType,
            overtimeQty, observations, participants, vehicles)
        require(CometidoRules.validarObservaciones(activities)) { "Actividades exceden 2000 caracteres" }
        val documentId = UUID.randomUUID().toString()
        val timestamp = Time.now()
        val createdBy = caller.user.username

        val report = CometidoReport(
            documentId = documentId,
            folio = "",
            folioStatus = "DEFINITIVO",
            status = CometidoRules.BORRADOR,
            cometidoType = cometidoType.trim().uppercase(),
            eventDate = form.date,
            startTime = form.start,
            endTime = form.end,
            viaticType = viaticType?.trim()?.uppercase(),
            overtimeType = overtimeType?.trim()?.uppercase(),
            overtimeQty = overtimeQty,
            observations = observations?.trim()?.takeIf { it.isNotBlank() },
            activities = activities?.trim()?.takeIf { it.isNotBlank() },
            createdBy = createdBy,
            createdAt = timestamp,
        )

        return dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                val created = repo.createInTransaction(conn, report, form.participants, form.vehicles, timestamp, createdBy, caller.session.deviceId)

                audit.append(
                    connection = conn,
                    userId = createdBy,
                    role = caller.user.role.name,
                    action = "COMETIDO_CREAR_BORRADOR",
                    module = RESOURCE_TYPE,
                    objectRef = documentId,
                    result = "SUCCESS",
                    origin = "ONLINE",
                    deviceId = caller.session.deviceId,
                    appVersion = caller.session.appVersion,
                    timestamp = timestamp,
                )

                conn.commit()
                return@use created
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
    }

    private fun normalizeForm(
        cometidoType: String,
        eventDate: String,
        startTime: String,
        endTime: String,
        viaticType: String?,
        overtimeType: String?,
        overtimeQty: Int?,
        observations: String?,
        participants: List<CreateParticipant>,
        vehicles: List<CreateVehicle>,
    ): NormalizedForm {
        if (!CometidoRules.isValidCometidoType(cometidoType)) {
            throw IllegalArgumentException("Tipo de cometido inválido: $cometidoType")
        }
        if (!CometidoRules.isValidViaticType(viaticType)) {
            throw IllegalArgumentException("Tipo de viático inválido: $viaticType")
        }
        if (!CometidoRules.isValidOvertimeType(overtimeType)) {
            throw IllegalArgumentException("Tipo de horas extras inválido: $overtimeType")
        }
        if (overtimeQty != null && overtimeQty !in 1..CometidoRules.MAX_OVERTIME_QTY) {
            throw IllegalArgumentException("Horas extras fuera de rango (1..${CometidoRules.MAX_OVERTIME_QTY}): $overtimeQty")
        }
        if (!CometidoRules.validarObservaciones(observations)) {
            throw IllegalArgumentException("Observaciones exceden 2000 caracteres")
        }

        val normEventDate = CometidoRules.normalizarFecha(eventDate)
            ?: throw IllegalArgumentException("Fecha de evento inválida: $eventDate")

        if (!CometidoRules.validarHorario(startTime, endTime)) {
            throw IllegalArgumentException("La hora de término debe ser posterior a la de inicio")
        }
        val normStartTime = CometidoRules.normalizarHora(startTime)!!
        val normEndTime = CometidoRules.normalizarHora(endTime)!!

        if (participants.size > CometidoRules.MAX_PARTICIPANTS) {
            throw IllegalArgumentException("Demasiados participantes (máx ${CometidoRules.MAX_PARTICIPANTS})")
        }
        val normParticipants = participants.mapIndexed { idx, p ->
            val normRut = CometidoRules.normalizarRut(p.rut)
            if (normRut == null && p.rut?.isNotBlank() == true) {
                throw IllegalArgumentException("RUT inválido: ${p.rut}")
            }
            CometidoParticipant(
                cometidoId = 0,
                programInstitution = p.programInstitution.trim(),
                rut = normRut,
                fullName = p.fullName?.trim(),
                displayOrder = idx,
            )
        }

        if (vehicles.size > CometidoRules.MAX_VEHICLES) {
            throw IllegalArgumentException("Demasiados vehículos (máx ${CometidoRules.MAX_VEHICLES})")
        }
        val normVehicles = vehicles.mapIndexed { idx, v ->
            val normPlate = CometidoRules.normalizarPatente(v.plate)
            if (!CometidoRules.validarKilometraje(v.kmStart, v.kmEnd)) {
                throw IllegalArgumentException("Kilometraje final debe ser >= inicial para patente $normPlate")
            }
            CometidoVehicle(
                cometidoId = 0,
                plate = normPlate,
                kmStart = v.kmStart,
                kmEnd = v.kmEnd,
                observations = v.observations?.trim(),
                displayOrder = idx,
            )
        }

        return NormalizedForm(normEventDate, normStartTime, normEndTime, normParticipants, normVehicles)
    }

    private data class NormalizedForm(
        val date: String,
        val start: String,
        val end: String,
        val participants: List<CometidoParticipant>,
        val vehicles: List<CometidoVehicle>,
    )

    internal fun applyOperation(
        connection: Connection,
        caller: AuthContext,
        operation: SyncOperation,
        documentId: String,
    ): FieldDocumentReceipt {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val timestamp = Time.format(clock())
        val actor = caller.user.username
        val current = if (operation.action == SyncAction.CREATE) null else lockOwned(connection, caller, documentId)
        if (current != null) requireVersion(operation, current.version, current.status)
        val updated = if (operation.action == SyncAction.DELETE) {
            caller.requireRole(Role.ADMINISTRADOR)
            val archive = fieldDocumentJson.decodeFromString<ArchiveFieldDocument>(operation.payload)
            val status = if (archive.archive) "ARCHIVADO" else "ANULADO"
            repo.archive(connection, checkNotNull(current), status, requireChangeReason(archive.reason), actor, timestamp)
        } else {
            val body = fieldDocumentJson.decodeFromString<CometidoCreateRequest>(operation.payload)
            val form = normalizeForm(
                body.cometidoType, body.eventDate, body.startTime, body.endTime, body.viaticType,
                body.overtimeType, body.overtimeQty, body.observations,
                body.participants.map { CreateParticipant(it.programInstitution, it.rut, it.fullName) },
                body.vehicles.map { CreateVehicle(it.plate, it.kmStart, it.kmEnd, it.observations) },
            )
            require(CometidoRules.validarObservaciones(body.activities)) { "Actividades exceden 2000 caracteres" }
            require((body.overtimeType == null) == (body.overtimeQty == null)) { "Indique porcentaje y cantidad de horas extras" }
            require(form.participants.all { it.programInstitution.length in 1..120 && (it.fullName?.length ?: 0) <= 120 }) {
                "Indique un programa o institución válido para cada participante"
            }
            require(form.vehicles.all { it.plate.length in 1..12 && it.kmStart >= 0 && (it.observations?.length ?: 0) <= 500 }) {
                "Revise patente, kilometraje y observaciones de los vehículos"
            }
            val proposed = (current ?: CometidoReport(
                documentId = documentId, folio = "", folioStatus = "DEFINITIVO", status = CometidoRules.BORRADOR,
                cometidoType = "", eventDate = "", startTime = "", endTime = "", createdBy = actor, createdAt = timestamp,
            )).copy(
                cometidoType = body.cometidoType.trim().uppercase(), eventDate = form.date,
                startTime = form.start, endTime = form.end, viaticType = body.viaticType?.trim()?.uppercase(),
                overtimeType = body.overtimeType?.trim()?.uppercase(), overtimeQty = body.overtimeQty,
                observations = body.observations?.trim()?.takeIf(String::isNotEmpty),
                activities = body.activities?.trim()?.takeIf(String::isNotEmpty),
            )
            val signed = applySignatures(proposed, body, caller, timestamp)
            when (operation.action) {
                SyncAction.CREATE -> {
                    requireAvailableDocumentId(connection, documentId)
                    val saved = repo.createInTransaction(
                        connection, signed, form.participants, form.vehicles, timestamp, actor,
                        caller.session.deviceId, body.folio.orEmpty(),
                    )
                    auditSignatures(connection, caller, proposed, signed, timestamp)
                    val local = body.folio?.trim().orEmpty()
                    if (local.isNotEmpty() && local != saved.folio) {
                        audit.enqueueFieldDocument(connection, caller, "FOLIOS", documentId, "FOLIO_REMAPPED", timestamp)
                    }
                    saved
                }
                SyncAction.UPDATE, SyncAction.CLOSE -> {
                    val before = checkNotNull(repo.detail(connection, checkNotNull(current).id, includeHistory = false))
                    val oldForm = snapshot(current, before.participants, before.vehicles)
                    val newForm = snapshot(proposed, form.participants, form.vehicles)
                    val changes = documentDiff(oldForm, newForm)
                    if (operation.action == SyncAction.CLOSE) {
                        check(current.status in setOf(CometidoRules.BORRADOR, "LISTO_PARA_SINCRONIZAR")) { "El informe ya está cerrado" }
                        require(changes.isEmpty()) { "Guarde la edición antes de cerrar" }
                        requireClosable(connection, signed)
                    }
                    val formVersion = if (operation.action == SyncAction.UPDATE) {
                        check(current.status == CometidoRules.BORRADOR || current.eventDate == proposed.eventDate) {
                            "La fecha del informe cerrado es de solo lectura"
                        }
                        val critical = changes.keys.any { it in setOf("participants", "viaticType", "overtimeType", "overtimeQty") }
                        repo.updateForm(connection, proposed, changes.toString(), oldForm.toString(), requireChangeReason(body.reason),
                            critical, form.participants, form.vehicles, actor, timestamp)
                    } else current
                    var saved = formVersion
                    if (signed.signatureResponsible != current.signatureResponsible) {
                        saved = repo.updateSignatureResponsible(connection, current.id, checkNotNull(signed.signatureResponsible),
                            checkNotNull(signed.signatureResponsibleAt), actor, timestamp)
                    }
                    if (signed.signatureVobo != current.signatureVobo) {
                        saved = repo.updateSignatureVobo(connection, current.id, checkNotNull(signed.signatureVobo),
                            checkNotNull(signed.signatureVoboAt), actor, timestamp)
                    }
                    if (signed.signatureRefusal != current.signatureRefusal) {
                        saved = repo.updateSignatureRefusal(connection, current.id, checkNotNull(signed.signatureRefusalAt), actor, timestamp)
                    }
                    auditSignatures(connection, caller, current, signed, timestamp)
                    if (operation.action == SyncAction.CLOSE) repo.updateStatus(connection, current.id, "SINCRONIZADO", timestamp, actor, timestamp) else saved
                }
                SyncAction.DELETE -> error("La anulación se procesa por separado")
            }
        }
        val action = when (operation.action) {
            SyncAction.CREATE -> "COMETIDO_CREAR_BORRADOR"
            SyncAction.UPDATE -> "COMETIDO_ACTUALIZAR"
            SyncAction.DELETE -> "COMETIDO_${updated.status}"
            SyncAction.CLOSE -> "COMETIDO_CERRAR"
        }
        audit.enqueueFieldDocument(connection, caller, RESOURCE_TYPE, documentId, action, timestamp)
        return FieldDocumentReceipt(documentId, updated.folio, updated.folioStatus, updated.version)
    }

    private fun applySignatures(
        current: CometidoReport,
        body: CometidoCreateRequest,
        caller: AuthContext,
        timestamp: String,
    ): CometidoReport {
        val responsible = body.signatureResponsible?.trim()?.takeIf(String::isNotEmpty)
        val vobo = body.signatureVobo?.trim()?.takeIf(String::isNotEmpty)
        require((responsible?.length ?: 0) <= 24_000 && (vobo?.length ?: 0) <= 24_000) { "La firma excede el tamaño permitido" }
        require(responsible == null || current.signatureResponsible == null || responsible == current.signatureResponsible) {
            "La firma del responsable es de solo lectura"
        }
        require(vobo == null || current.signatureVobo == null || vobo == current.signatureVobo) { "El V°B° es de solo lectura" }
        if (vobo != null && current.signatureVobo == null) caller.requireRole(Role.ADMINISTRADOR)
        val at = body.signatureCapturedAt?.let {
            CometidoRules.normalizarMarcaTiempo(it) ?: throw IllegalArgumentException("Marca de tiempo de firma inválida")
        } ?: timestamp
        val signed = current.copy(
            signatureResponsible = current.signatureResponsible ?: responsible,
            signatureVobo = current.signatureVobo ?: vobo,
            signatureRefusal = current.signatureRefusal || body.signatureRefusal,
            signatureResponsibleAt = current.signatureResponsibleAt ?: at.takeIf { current.signatureResponsible == null && responsible != null },
            signatureVoboAt = current.signatureVoboAt ?: at.takeIf { current.signatureVobo == null && vobo != null },
            signatureRefusalAt = current.signatureRefusalAt ?: at.takeIf { !current.signatureRefusal && body.signatureRefusal },
        )
        require(!signed.signatureRefusal || (signed.signatureResponsible == null && signed.signatureVobo == null)) {
            "La negativa no puede reemplazar las firmas existentes"
        }
        require(signed.signatureVobo == null || signed.signatureResponsible != null) { "Debe existir firma del responsable antes del V°B°" }
        return signed
    }

    private fun auditSignatures(connection: Connection, caller: AuthContext, before: CometidoReport, after: CometidoReport, timestamp: String) {
        val actions = listOfNotNull(
            "COMETIDO_FIRMA_RESPONSABLE".takeIf { before.signatureResponsible != after.signatureResponsible },
            "COMETIDO_FIRMA_VOBO".takeIf { before.signatureVobo != after.signatureVobo },
            "COMETIDO_NEGATIVA_FIRMA".takeIf { before.signatureRefusal != after.signatureRefusal },
        )
        actions.forEach { audit.enqueueFieldDocument(connection, caller, RESOURCE_TYPE, after.documentId, it, timestamp) }
    }

    private fun snapshot(report: CometidoReport, participants: List<CometidoParticipant>, vehicles: List<CometidoVehicle>) =
        fieldDocumentJson.encodeToJsonElement(CometidoCreateRequest(
            report.cometidoType, report.eventDate, report.startTime, report.endTime, report.viaticType, report.overtimeType,
            report.overtimeQty, report.observations,
            participants.map { CometidoParticipantRequest(it.programInstitution, it.rut, it.fullName) },
            vehicles.map { CometidoVehicleRequest(it.plate, it.kmStart, it.kmEnd, it.observations) },
            activities = report.activities,
        )).jsonObject

    fun findById(caller: AuthContext, id: Long): CometidoDetail? {
        return repo.detail(id)?.also { detail ->
            if (caller.user.role != Role.ADMINISTRADOR && detail.cometido.createdBy != caller.user.username) {
                throw forbidden("COMETIDO_FORBIDDEN", "No tiene permiso para ver este cometido")
            }
        }
    }

    fun findByFolio(caller: AuthContext, folio: String): CometidoDetail? {
        return repo.findByFolio(folio)?.let { report ->
            findById(caller, report.id)
        }
    }

    fun findByDocumentId(caller: AuthContext, documentId: String): CometidoDetail? {
        return repo.findByDocumentId(documentId)?.let { report ->
            findById(caller, report.id)
        }
    }

    internal fun assertVisible(caller: AuthContext, documentId: String) {
        val report = repo.findByDocumentId(documentId) ?: throw notFound("COMETIDO_NOT_FOUND", "El cometido no existe.")
        if (caller.user.role != Role.ADMINISTRADOR && report.createdBy != caller.user.username) {
            throw forbidden("COMETIDO_FORBIDDEN", "No tiene permiso para ver este cometido")
        }
    }

    fun listSummaries(
        caller: AuthContext,
        status: String? = null,
        fromDate: String? = null,
        toDate: String? = null,
        createdBy: String? = null,
        limit: Int = 50,
        offset: Int = 0,
    ): List<CometidoSummary> {
        val effectiveCreatedBy = if (caller.user.role == Role.ADMINISTRADOR) createdBy else caller.user.username
        return repo.listSummaries(
            status = status,
            fromDate = fromDate,
            toDate = toDate,
            createdBy = effectiveCreatedBy,
            limit = limit,
            offset = offset,
        )
    }

    internal fun snapshots(summaries: List<CometidoSummary>): List<CometidoDetail> = dataSource.connection.use { connection ->
        summaries.mapNotNull { repo.detail(connection, it.id, includeHistory = false) }
    }

    fun countSummaries(
        caller: AuthContext,
        status: String? = null,
        fromDate: String? = null,
        toDate: String? = null,
        createdBy: String? = null,
    ): Long {
        val effectiveCreatedBy = if (caller.user.role == Role.ADMINISTRADOR) createdBy else caller.user.username
        return repo.countSummaries(
            status = status,
            fromDate = fromDate,
            toDate = toDate,
            createdBy = effectiveCreatedBy,
        )
    }

    data class CreateParticipant(
        val programInstitution: String,
        val rut: String? = null,
        val fullName: String? = null,
    )

    data class CreateVehicle(
        val plate: String,
        val kmStart: Long,
        val kmEnd: Long,
        val observations: String? = null,
    )

    fun create(
        caller: AuthContext,
        cometidoType: String,
        eventDate: String,
        startTime: String,
        endTime: String,
        viaticType: String?,
        overtimeType: String?,
        overtimeQty: Int?,
        observations: String?,
        participants: List<CreateParticipant>,
        vehicles: List<CreateVehicle>,
    ): CometidoReport = createDraft(
        caller, cometidoType, eventDate, startTime, endTime,
        viaticType, overtimeType, overtimeQty, observations,
        participants, vehicles,
    )

    fun addSignatureResponsible(
        caller: AuthContext,
        id: Long,
        signature: String,
        timestamp: String,
    ): CometidoReport = mutateDraft(caller, id, "firmar") { connection, report ->
        check(report.signatureResponsible.isNullOrBlank()) { "Ya existe firma del responsable" }
        check(!report.signatureRefusal) { "Ya existe negativa registrada" }
        val updated = repo.updateSignatureResponsible(connection, id, signature, timestamp, caller.user.username, Time.now())
        auditDraftAction(connection, caller, report, "COMETIDO_FIRMA_RESPONSABLE")
        updated
    }

    fun addSignatureVobo(
        caller: AuthContext,
        id: Long,
        signature: String,
        timestamp: String,
    ): CometidoReport {
        caller.requireRole(Role.ADMINISTRADOR)
        return mutateDraft(caller, id, "firmar V°B°") { connection, report ->
            check(report.signatureVobo.isNullOrBlank()) { "Ya existe V°B°" }
            check(!report.signatureResponsible.isNullOrBlank()) { "Debe existir firma del responsable antes del V°B°" }
            val updated = repo.updateSignatureVobo(connection, id, signature, timestamp, caller.user.username, Time.now())
            auditDraftAction(connection, caller, report, "COMETIDO_FIRMA_VOBO")
            updated
        }
    }

    fun addSignatureRefusal(
        caller: AuthContext,
        id: Long,
        timestamp: String,
    ): CometidoReport = mutateDraft(caller, id, "registrar negativa") { connection, report ->
        check(!report.signatureRefusal) { "Ya existe negativa registrada" }
        check(report.signatureResponsible.isNullOrBlank() && report.signatureVobo.isNullOrBlank()) {
            "Ya existe firma registrada"
        }
        val updated = repo.updateSignatureRefusal(connection, id, timestamp, caller.user.username, Time.now())
        auditDraftAction(connection, caller, report, "COMETIDO_NEGATIVA_FIRMA")
        updated
    }

    fun addEvidence(
        caller: AuthContext,
        id: Long,
        request: CometidoEvidenceRequest,
        capturedAt: String,
    ): CometidoEvidence {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val bytes = Base64.getDecoder().decode(request.bytesBase64)
        require(bytes.isNotEmpty() && bytes.size == request.sizeBytes) { "Tamaño no coincide con sizeBytes declarado" }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        require(sha256 == request.sha256) { "SHA-256 no coincide" }

        return mutateDraft(caller, id, "agregar evidencia") { connection, report ->
            val evidence = insertEvidence(connection, report, caller.user.username, Time.now(), request.fileName,
                request.contentType, capturedAt, bytes, sha256)
            auditDraftAction(connection, caller, report, "COMETIDO_EVIDENCIA_AGREGAR")
            evidence
        }
    }

    internal fun addSyncedEvidence(
        caller: AuthContext,
        documentId: String,
        fileName: String,
        contentType: String,
        capturedAt: String?,
        bytes: ByteArray,
        sha256: String,
        recordApplied: (Connection, Long, Int) -> Unit,
    ) {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val timestamp = Time.format(clock())
        dataSource.inTransaction { connection ->
            val report = lockOwned(connection, caller, documentId)
            if (report.status != CometidoRules.BORRADOR) {
                throw cl.smfi.error.conflict("DOCUMENT_LOCKED_FIELDS", "Solo se pueden adjuntar fotos a un informe en borrador.")
            }
            val evidence = insertEvidence(connection, report, caller.user.username, timestamp, fileName, contentType,
                capturedAt ?: timestamp, bytes, sha256)
            audit.enqueueFieldDocument(connection, caller, RESOURCE_TYPE, documentId, "COMETIDO_EVIDENCIA_AGREGAR", timestamp)
            recordApplied(connection, evidence.id, report.version + 1)
        }
    }

    private fun insertEvidence(
        connection: Connection,
        report: CometidoReport,
        actor: String,
        timestamp: String,
        fileName: String,
        contentType: String,
        capturedAt: String,
        bytes: ByteArray,
        sha256: String,
    ): CometidoEvidence {
        check(repo.countEvidence(connection, report.id) < CometidoRules.MAX_EVIDENCE_PER_COMETIDO) {
            "Límite de evidencias alcanzado (máx 10)"
        }
        return repo.insertEvidence(connection, report.id, report.version, fileName, contentType, bytes.size, sha256,
            capturedAt, bytes, actor, timestamp)
    }

    fun removeEvidence(caller: AuthContext, id: Long, evidenceId: Long) {
        mutateDraft(caller, id, "eliminar evidencia") { connection, report ->
            repo.deleteEvidence(connection, report, evidenceId, caller.user.username, Time.now())
            auditDraftAction(connection, caller, report, "COMETIDO_EVIDENCIA_ELIMINAR")
        }
    }

    fun closeReport(caller: AuthContext, id: Long, timestamp: String): CometidoReport =
        mutateDraft(caller, id, "cerrar un informe") { connection, report ->
            requireClosable(connection, report)
            val updated = repo.updateStatus(connection, id, "LISTO_PARA_SINCRONIZAR", timestamp, caller.user.username, Time.now())
            auditDraftAction(connection, caller, report, "COMETIDO_CERRAR")
            updated
        }

    private fun requireClosable(connection: Connection, report: CometidoReport) {
        val fullySigned = !report.signatureResponsible.isNullOrBlank() && !report.signatureVobo.isNullOrBlank()
        check(fullySigned || report.signatureRefusal) { "Debe tener firma del responsable y V°B° o negativa registrada" }
        check(repo.countEvidence(connection, report.id) > 0) { "Debe tener al menos 1 evidencia" }
    }

    private fun lockOwned(connection: Connection, caller: AuthContext, documentId: String): CometidoReport {
        val report = repo.lockByDocumentId(connection, documentId)
            ?: throw notFound("COMETIDO_NOT_FOUND", "El cometido no existe.")
        if (caller.user.role != Role.ADMINISTRADOR && report.createdBy != caller.user.username) {
            throw forbidden("COMETIDO_FORBIDDEN", "No tiene permiso para modificar este cometido")
        }
        return report
    }

    private fun <T> mutateDraft(
        caller: AuthContext,
        id: Long,
        action: String,
        block: (Connection, CometidoReport) -> T,
    ): T {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        return dataSource.inTransaction { connection ->
            val report = repo.lockById(connection, id)
                ?: throw IllegalArgumentException("Cometido no encontrado: $id")
            if (caller.user.role != Role.ADMINISTRADOR && report.createdBy != caller.user.username) {
                throw forbidden("COMETIDO_FORBIDDEN", "No tiene permiso para modificar este cometido")
            }
            check(report.status == CometidoRules.BORRADOR) { "Solo se puede $action en estado BORRADOR" }
            block(connection, report)
        }
    }

    private fun auditDraftAction(connection: Connection, caller: AuthContext, report: CometidoReport, action: String) {
        audit.append(
            connection = connection,
            userId = caller.user.username,
            role = caller.user.role.name,
            action = action,
            module = RESOURCE_TYPE,
            objectRef = report.documentId,
            result = "SUCCESS",
            origin = "ONLINE",
            deviceId = caller.session.deviceId,
            appVersion = caller.session.appVersion,
            timestamp = Time.now(),
        )
    }
}
