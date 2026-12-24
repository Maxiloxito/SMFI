package cl.smfi.inspection

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.entity.Inspection
import cl.smfi.entity.InspectionDetail
import cl.smfi.entity.InspectionEvidence
import cl.smfi.entity.InspectionSummary
import cl.smfi.entity.Role
import cl.smfi.entity.SpeciesStatus
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.conflict
import cl.smfi.error.notFound
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.EvidenceStore
import cl.smfi.repository.InspectionQuery
import cl.smfi.repository.InspectionRepository
import cl.smfi.repository.SpeciesRepository
import cl.smfi.repository.UserRepository
import cl.smfi.repository.inTransaction
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import cl.smfi.sync.foreignDocuments
import cl.smfi.sync.requireDocumentOwner
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.Connection
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource

data class InspectionInput(
    val documentId: String? = null,
    val documentType: String = "INSPECCION",
    val folio: String = "",
    val comuna: String = "",
    val rut: String = "",
    val lugar: String = "",
    val placeType: String = "",
    val cr: Boolean = false,
    val pr: Boolean = false,
    val adminMeasure: String = "",
    val unit: String = "",
    val tool: String = "",
    val eventDate: String = "",
    val eventTime: String = "",
    val observations: String? = null,
    val signature: String? = null,
    val cometidoNumber: String? = null,
    val speciesIds: List<Long> = emptyList(),
    val inspectors: List<String> = emptyList(),
    val latitude: String? = null,
    val longitude: String? = null,
)

data class EvidenceInput(
    val fileName: String = "",
    val contentType: String = "",
    val contentBase64: String = "",
    val capturedAt: String? = null,
)

data class FolioType(val documentType: String, val prefix: String)

data class InspectionPage(
    val items: List<InspectionSummary>,
    val total: Long,
    val page: Int,
    val pageSize: Int,
    val editableDocuments: Set<String>,
)

data class InspectionMetadata(
    val comunas: List<String>,
    val lugares: List<String>,
    val placeTypes: List<String>,
    val adminMeasures: List<String>,
    val statuses: List<String>,
    val documentTypes: List<String>,
    val folioTypes: List<FolioType>,
)

class InspectionService(
    private val dataSource: DataSource,
    private val inspections: InspectionRepository,
    private val species: SpeciesRepository,
    private val users: UserRepository,
    private val audit: AuditRepository,
    private val clock: () -> Instant = Instant::now,
) {
    private fun now(): String = Time.format(clock())


    fun create(
        context: AuthContext,
        input: InspectionInput,
        recordApplied: ((Connection, Inspection) -> Unit)? = null,
    ): InspectionDetail {
        context.requireRole(Role.FISCALIZADOR)
        val timestamp = now()
        if (input.documentType.trim().uppercase() != DOCUMENT_TYPE) {
            throw badRequest(
                ErrorCode.INVALID_DOCUMENT_TYPE,
                "En esta entrega solo se registran documentos de tipo INSPECCION.",
                mapOf("field" to "documentType", "documentType" to input.documentType),
            )
        }
        val data = validate(input, timestamp)
        val documentId = input.documentId?.trim()?.takeIf { it.isNotEmpty() }
            ?.also { if (!InspectionRules.esUuid(it)) field("documentId", "El identificador de documento debe ser un UUID.") }
            ?: UUID.randomUUID().toString()
        val draft = Inspection(
            documentId = documentId,
            folio = "",
            folioStatus = "",
            documentType = DOCUMENT_TYPE,
            status = BORRADOR,
            comuna = data.comuna,
            rut = data.rut,
            lugar = data.lugar,
            placeType = data.placeType,
            cr = input.cr,
            pr = input.pr,
            adminMeasure = data.adminMeasure,
            unit = data.unit,
            tool = data.tool,
            eventDate = data.eventDate,
            eventTime = data.eventTime,
            observations = data.observations,
            signature = data.signature,
            cometidoNumber = data.cometidoNumber,
            latitude = data.latitude,
            longitude = data.longitude,
            createdBy = context.user.username,
            createdAt = timestamp,
        )
        val stored = inspections.create(
            draft, data.speciesIds, data.inspectors, input.folio.trim(), context.session.deviceId, recordApplied,
        )
        if (recordApplied == null) {
            audit.append(
                context.user.username, context.user.role.name, "INSPECTION_DRAFT_SAVED", module = MODULE,
                objectRef = "inspección ${stored.folio} estado=${stored.status} folio=${stored.folioStatus}".take(100),
                origin = "ONLINE",
                deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
            )
        } else {
            dataSource.inTransaction { connection ->
                audit.enqueue(
                    connection,
                    userId = context.user.username,
                    role = context.user.role.name,
                    action = "INSPECTION_DRAFT_SAVED",
                    module = MODULE,
                    objectRef = "inspección ${stored.folio} estado=${stored.status} folio=${stored.folioStatus}".take(100),
                    origin = "OFFLINE",
                    deviceId = context.session.deviceId,
                    appVersion = context.session.appVersion,
                    timestamp = timestamp,
                )
            }
        }
        return readDetail(stored.id)
    }


    fun addEvidence(
        context: AuthContext,
        id: Long,
        input: EvidenceInput,
        recordApplied: ((Connection, InspectionEvidence, Int) -> Unit)? = null,
    ): InspectionEvidence {
        context.requireRole(Role.FISCALIZADOR)
        val current = inspections.findById(id) ?: throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe.")
        requireDocumentOwner(dataSource, context, current.documentId)
        val timestamp = now()
        val contentType = input.contentType.trim().lowercase()
        if (contentType !in ALLOWED_TYPES) {
            throw badRequest(
                ErrorCode.EVIDENCE_INVALID_TYPE,
                "Solo se aceptan imágenes JPEG o PNG.",
                mapOf("field" to "contentType", "contentType" to input.contentType),
            )
        }
        if (input.contentBase64.length > MAX_EVIDENCE_BASE64_CHARS) {
            throw badRequest(
                ErrorCode.EVIDENCE_TOO_LARGE,
                "La imagen supera el máximo de 500 KB.",
                mapOf("field" to "contentBase64", "base64Chars" to input.contentBase64.length),
            )
        }
        val bytes = decodeBase64(input.contentBase64)
        if (bytes.size > MAX_EVIDENCE_BYTES) {
            throw badRequest(
                ErrorCode.EVIDENCE_TOO_LARGE,
                "La imagen supera el máximo de 500 KB.",
                mapOf("field" to "contentBase64", "sizeBytes" to bytes.size),
            )
        }
        if (!matchesImageMagic(bytes, contentType)) {
            throw badRequest(
                ErrorCode.EVIDENCE_INVALID_TYPE,
                "Los bytes recibidos no corresponden a una imagen JPEG o PNG.",
                mapOf("field" to "contentBase64", "contentType" to contentType),
            )
        }
        val capturedAt = input.capturedAt?.trim()?.takeIf { it.isNotEmpty() }?.let {
            InspectionRules.normalizarMarcaTiempo(it)
                ?: field("capturedAt", "La fecha de captura no es una marca de tiempo ISO-8601 válida.")
        } ?: timestamp
        val metadata = InspectionEvidence(
            inspectionId = id,
            fileName = input.fileName.trim().take(120),
            contentType = contentType,
            sizeBytes = bytes.size,
            sha256 = Tokens.sha256(bytes),
            capturedAt = capturedAt,
        )
        val outcome = inspections.addEvidence(id, metadata, bytes, context.user.username, timestamp, recordApplied)
        when (outcome.store) {
            EvidenceStore.NOT_FOUND -> throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe.")
            EvidenceStore.ARCHIVED -> throw conflict(
                ErrorCode.INSPECTION_ARCHIVED,
                "La inspección está anulada: su contenido es de solo lectura.",
            )
            EvidenceStore.NOT_EDITABLE -> throw conflict(
                ErrorCode.INSPECTION_NOT_EDITABLE,
                "Solo se agregan evidencias a una inspección en Borrador.",
            )
            EvidenceStore.LIMIT -> throw conflict(ErrorCode.EVIDENCE_LIMIT, "Se alcanzó el máximo de 5 evidencias por informe.")
            EvidenceStore.ADDED -> Unit
        }
        val stored = checkNotNull(outcome.evidence)
        audit.append(
            context.user.username, context.user.role.name, "INSPECTION_EVIDENCE_ADDED", module = MODULE,
            objectRef = "inspección $id evidencia ${stored.id} (${stored.sizeBytes} bytes)".take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
        )
        return stored
    }

    fun evidenceBytes(context: AuthContext, id: Long, evidenceId: Long): Pair<InspectionEvidence, ByteArray> {
        context.requireRole(Role.FISCALIZADOR, Role.CERTIFICADOR, Role.ADMINISTRADOR)
        if (!inspections.exists(id)) throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe.")
        val found = inspections.evidenceWithBytes(id, evidenceId)
            ?: throw notFound(ErrorCode.EVIDENCE_NOT_FOUND, "La evidencia no existe.")
        audit.append(
            context.user.username, context.user.role.name, "INSPECTION_EVIDENCE_VIEWED", module = MODULE,
            objectRef = "inspección $id evidencia $evidenceId (${found.first.sizeBytes} bytes)".take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = now(),
        )
        return found
    }


    fun finalize(
        context: AuthContext,
        id: Long,
        expectedVersion: Int? = null,
        recordApplied: ((Connection, Inspection) -> Unit)? = null,
    ): InspectionDetail {
        context.requireRole(Role.FISCALIZADOR)
        val timestamp = now()
        val current = inspections.findById(id) ?: throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe.")
        requireDocumentOwner(dataSource, context, current.documentId)
        if (current.status == ANULADO) {
            throw conflict(ErrorCode.INSPECTION_ARCHIVED, "La inspección está anulada: su contenido es de solo lectura.")
        }
        if (current.status != BORRADOR) {
            throw conflict(ErrorCode.INSPECTION_NOT_EDITABLE, "Solo se cierra una inspección en Borrador.")
        }
        if (expectedVersion != null && expectedVersion != current.version) {
            throw conflict(ErrorCode.STALE_VERSION, "La inspección fue modificada por otra operación: vuelva a consultarla e intente de nuevo.")
        }
        val detail = readDetail(id)
        if (detail.evidence.isEmpty()) {
            throw badRequest(
                ErrorCode.VALIDATION_ERROR,
                "La inspección no tiene evidencias: agregue al menos una antes de cerrar.",
                mapOf("missing" to "evidence"),
            )
        }
        if (current.signature.isNullOrEmpty()) {
            throw badRequest(
                ErrorCode.VALIDATION_ERROR,
                "La inspección no tiene firma: regístrela antes de cerrar.",
                mapOf("missing" to "signature"),
            )
        }
        validate(fromStored(current, detail), timestamp)
        val version = inspections.finalize(
            id, current.version, context.user.username, timestamp,
            changes = "cierre: folio=${current.folio} versión=${current.version}→${current.version + 1}",
            previousSnapshot = snapshot(current, detail.species.map { it.speciesId }, detail.inspectors),
            speciesIds = detail.species.map { it.speciesId },
            recordApplied = recordApplied,
        ) ?: throw conflict(
            ErrorCode.STALE_VERSION,
            "La inspección fue modificada por otra operación: vuelva a consultarla e intente de nuevo.",
        )
        audit.append(
            context.user.username, context.user.role.name, "INSPECTION_FINALIZED", module = MODULE,
            objectRef = "inspección $id v${current.version}→v$version".take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
        )
        return readDetail(id)
    }


    fun metadata(context: AuthContext): InspectionMetadata {
        context.requireRole(Role.FISCALIZADOR, Role.CERTIFICADOR, Role.ADMINISTRADOR)
        return InspectionMetadata(
            comunas = InspectionRules.comunas,
            lugares = inspectionPlaces(),
            placeTypes = InspectionRules.placeTypes,
            adminMeasures = InspectionRules.adminMeasures,
            statuses = InspectionRules.storedStatuses,
            documentTypes = InspectionRules.documentTypes,
            folioTypes = InspectionRules.documentTypes.map { FolioType(it, InspectionRules.folioPrefix.getValue(it)) },
        )
    }

    fun reportInspectors(context: AuthContext): List<Pair<String, String>> {
        context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        return users.enabledInspectors()
    }

    fun reportPage(context: AuthContext, kind: String?, from: String?, to: String?, page: Int): InspectionPage {
        when (kind) {
            "INSPECTORS" -> context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
            "SPECIES" -> context.requireRole(Role.ADMINISTRADOR)
            else -> field("kind", "Seleccione un tipo de reporte válido.")
        }
        val start = from?.let { InspectionRules.normalizarFecha(it) } ?: invalidFilterDate("from")
        val end = to?.let { InspectionRules.normalizarFecha(it) } ?: invalidFilterDate("to")
        if (start > end) field("to", "La fecha final debe ser igual o posterior a la inicial.")
        return search(
            context,
            InspectionQuery(documentType = "INSPECCION", from = start, to = end, sort = "createdAt", direction = "asc",
                page = page, pageSize = 100, includeSnapshot = true),
        )
    }

    private fun inspectionPlaces(): List<String> = (InspectionRules.lugares +
        cl.smfi.repository.CatalogRepository(dataSource).locations()
            .filter { it.level != "UNIDAD" }.map { it.name }).distinct()


    fun search(context: AuthContext, query: InspectionQuery): InspectionPage {
        context.requireRole(Role.FISCALIZADOR, Role.CERTIFICADOR, Role.ADMINISTRADOR)
        val normalized = query.copy(
            documentType = query.documentType?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }?.also {
                if (it !in InspectionRules.documentTypes) {
                    throw badRequest(ErrorCode.VALIDATION_ERROR, "Tipo de documento inválido.", mapOf("documentType" to it))
                }
            },
            status = query.status?.trim()?.takeIf { it.isNotEmpty() }?.let {
                InspectionRules.filterStatus(it) ?: throw badRequest(
                    ErrorCode.VALIDATION_ERROR,
                    "Estado inválido: use Borrador, En curso, Listo para sincronizar, Sincronizado o Anulado–Archivado.",
                    mapOf("status" to it),
                )
            },
            from = query.from?.let { InspectionRules.normalizarFecha(it) ?: invalidFilterDate("from") },
            to = query.to?.let { InspectionRules.normalizarFecha(it) ?: invalidFilterDate("to") },
            lugar = query.lugar?.trim()?.takeIf { it.isNotEmpty() },
            unit = query.unit?.trim()?.takeIf { it.isNotEmpty() },
            q = query.q?.trim()?.takeIf { it.isNotEmpty() },
            sort = query.sort.trim().also {
                if (it !in SORTABLE_COLUMNS) {
                    throw badRequest(
                        ErrorCode.VALIDATION_ERROR,
                        "Columna de orden inválida. Use una de: ${SORTABLE_COLUMNS.joinToString(", ")}.",
                        mapOf("sort" to it),
                    )
                }
            },
            direction = query.direction.trim().lowercase().also {
                if (it !in setOf("asc", "desc")) {
                    throw badRequest(ErrorCode.VALIDATION_ERROR, "El orden debe ser asc o desc.", mapOf("direction" to it))
                }
            },
            page = query.page.coerceIn(1, MAX_PAGE),
            pageSize = query.pageSize.coerceIn(1, 100),
        )
        val timestamp = now()
        val (items, total) = inspections.search(normalized)
        val filters = buildMap {
            normalized.documentType?.let { put("tipo", it) }
            normalized.status?.let { put("estado", it) }
            normalized.from?.let { put("desde", it) }
            normalized.to?.let { put("hasta", it) }
            normalized.lugar?.let { put("lugar", it) }
            normalized.unit?.let { put("unidad", it) }
            normalized.speciesId?.let { put("especie", it.toString()) }
            normalized.q?.let { put("texto", it) }
        }
        audit.append(
            context.user.username, context.user.role.name, "INSPECTION_SEARCHED", module = MODULE,
            objectRef = ("filtros[${filters.entries.joinToString("; ").ifEmpty { "ninguno" }}] resultados=$total " +
                "orden=${normalized.sort} ${normalized.direction}").take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
            detailsJson = buildJsonObject {
                filters.forEach { (field, value) -> put(field, value) }
                put("sort", normalized.sort)
                put("direction", normalized.direction)
                put("results", total)
                put("page", normalized.page)
            }.toString(),
        )
        return InspectionPage(
            items, total, normalized.page, normalized.pageSize,
            editableDocuments(context, items.filter { it.status != ANULADO }.map { it.documentId }),
        )
    }

    fun detail(context: AuthContext, id: Long): InspectionDetail {
        context.requireRole(Role.FISCALIZADOR, Role.CERTIFICADOR, Role.ADMINISTRADOR)
        val found = inspections.detail(id) ?: throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe.")
        audit.append(
            context.user.username, context.user.role.name, "INSPECTION_VIEWED", module = MODULE,
            objectRef = "inspección $id ${found.inspection.folio}".take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = now(),
            detailsJson = buildJsonObject {
                put("documentId", found.inspection.documentId)
                put("folio", found.inspection.folio)
            }.toString(),
        )
        return found
    }

    fun detailByDocumentId(context: AuthContext, documentId: String): InspectionDetail {
        context.requireRole(Role.FISCALIZADOR, Role.CERTIFICADOR, Role.ADMINISTRADOR)
        if (!InspectionRules.esUuid(documentId)) field("documentId", "El identificador de documento debe ser un UUID.")
        val found = inspections.findByDocumentId(documentId.trim())
            ?: inspections.findByDocumentId(documentId.trim().lowercase())
            ?: throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe.")
        return detail(context, found.id)
    }

    fun canSyncEdit(context: AuthContext, detail: InspectionDetail): Boolean = with(detail.inspection) {
        status != ANULADO && documentId in editableDocuments(context, listOf(documentId))
    }

    private fun editableDocuments(context: AuthContext, documentIds: List<String>): Set<String> {
        if (context.user.role != Role.FISCALIZADOR) return emptySet()
        return documentIds.toSet() - foreignDocuments(dataSource, context, documentIds)
    }


    fun findByDocumentId(context: AuthContext, documentId: String): Inspection? {
        context.requireRole(Role.FISCALIZADOR)
        return inspections.findByDocumentId(documentId)
    }


    fun update(
        context: AuthContext,
        id: Long,
        input: InspectionInput,
        expectedVersion: Int?,
        reason: String?,
        recordApplied: ((Connection, Inspection) -> Unit)? = null,
    ): InspectionDetail {
        context.requireRole(Role.FISCALIZADOR)
        val timestamp = now()
        val current = inspections.findById(id) ?: throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe.")
        requireDocumentOwner(dataSource, context, current.documentId)
        if (current.status == ANULADO) {
            throw conflict(ErrorCode.INSPECTION_ARCHIVED, "La inspección está anulada: su contenido es de solo lectura.")
        }
        val expected = expectedVersion ?: field("expectedVersion", "Debe indicar expectedVersion para editar la inspección.")
        if (expected != current.version) {
            throw conflict(ErrorCode.STALE_VERSION, "La inspección fue modificada por otra operación: vuelva a consultarla e intente de nuevo.")
        }
        input.documentId?.trim()?.takeIf { it.isNotEmpty() }?.let {
            if (it != current.documentId) field("documentId", "El identificador de documento no es editable.")
        }
        if (input.documentType.trim().uppercase() != current.documentType) {
            field("documentType", "El tipo de documento no es editable.")
        }
        if (input.folio.isNotBlank() && input.folio.trim() != current.folio) {
            field("folio", "El folio no es editable.")
        }
        val data = validate(input, timestamp)
        val signature = data.signature ?: current.signature
        if (current.status == SINCRONIZADO && signature.isNullOrEmpty()) {
            field("signature", "La inspección sincronizada no puede quedar sin firma.")
        }
        val effective = data.copy(signature = signature)
        val detail = readDetail(id)
        val beforeSpecies = detail.species.map { it.speciesId }.sorted()
        val changes = diff(current, beforeSpecies, detail.inspectors, effective, input.cr, input.pr)
        if (changes.isEmpty()) {
            recordApplied?.let { callback ->
                dataSource.inTransaction { connection ->
                    callback(connection, current)
                }
            }
            return readDetail(id)
        }
        val critical = beforeSpecies != effective.speciesIds.sorted() ||
            current.adminMeasure != effective.adminMeasure ||
            current.eventDate != effective.eventDate ||
            current.eventTime != effective.eventTime
        val motivo = reason?.trim()?.takeIf { it.isNotEmpty() }
        if (motivo != null && motivo.length > MAX_REASON) {
            field("reason", "El motivo del cambio no puede superar $MAX_REASON caracteres.")
        }
        if (critical && motivo == null) {
            throw badRequest(
                ErrorCode.REASON_REQUIRED,
                "El cambio es crítico (especies del área, medida de administración, fecha u hora): indique el motivo.",
                mapOf("field" to "reason"),
            )
        }
        val updated = current.copy(
            comuna = effective.comuna, rut = effective.rut, lugar = effective.lugar, placeType = effective.placeType,
            cr = input.cr, pr = input.pr, adminMeasure = effective.adminMeasure, unit = effective.unit, tool = effective.tool,
            eventDate = effective.eventDate, eventTime = effective.eventTime, observations = effective.observations,
            signature = signature, cometidoNumber = effective.cometidoNumber,
            latitude = effective.latitude, longitude = effective.longitude,
            reviewPending = critical || current.reviewPending,
            reviewReason = if (critical) motivo else current.reviewReason,
        )
        val version = inspections.update(
            id = id,
            inspection = updated,
            speciesIds = data.speciesIds,
            inspectors = data.inspectors,
            expectedVersion = expected,
            action = if (critical) "CRITICAL_UPDATED" else "UPDATED",
            critical = critical,
            reason = motivo,
            changes = changes.joinToString("; "),
            previousSnapshot = snapshot(current, beforeSpecies, detail.inspectors),
            user = context.user.username,
            timestamp = timestamp,
            recordApplied = recordApplied,
        ) ?: throw conflict(
            ErrorCode.STALE_VERSION,
            "La inspección fue modificada por otra operación: vuelva a consultarla e intente de nuevo.",
        )
        audit.append(
            context.user.username, context.user.role.name, "INSPECTION_UPDATED", module = MODULE,
            objectRef = "inspección $id v${current.version}→v$version campos=${changes.size}".take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
        )
        if (critical) {
            audit.append(
                context.user.username, context.user.role.name, "INSPECTION_CRITICAL_CHANGE", module = MODULE,
                objectRef = "inspección $id motivo=$motivo".take(100),
                deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
            )
        }
        return readDetail(id)
    }


    fun review(context: AuthContext, id: Long): InspectionDetail {
        context.requireRole(Role.ADMINISTRADOR)
        val timestamp = now()
        val current = inspections.findById(id) ?: throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe.")
        if (current.status == ANULADO) {
            throw conflict(ErrorCode.INSPECTION_ARCHIVED, "La inspección está anulada: su contenido es de solo lectura.")
        }
        if (!current.reviewPending) {
            throw conflict(ErrorCode.REVIEW_NOT_PENDING, "La inspección no tiene un cambio crítico pendiente de revisión.")
        }
        val version = inspections.review(id, context.user.username, timestamp)
            ?: throw conflict(ErrorCode.REVIEW_NOT_PENDING, "La inspección ya no tiene un cambio pendiente de revisión.")
        audit.append(
            context.user.username, context.user.role.name, "INSPECTION_REVIEWED", module = MODULE,
            objectRef = "inspección $id revisión v$version".take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
        )
        return readDetail(id)
    }


    fun archive(context: AuthContext, id: Long, reason: String, confirm: Boolean): InspectionDetail {
        context.requireRole(Role.ADMINISTRADOR)
        val timestamp = now()
        val current = inspections.findById(id) ?: throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe.")
        if (current.status == ANULADO) {
            throw conflict(ErrorCode.INSPECTION_ARCHIVED, "La inspección ya está anulada.")
        }
        if (reason.isBlank()) field("reason", "El motivo de anulación es obligatorio.")
        if (reason.trim().length > 500) field("reason", "El motivo de anulación no puede superar 500 caracteres.")
        if (!confirm) throw badRequest(ErrorCode.CONFIRMATION_REQUIRED, "Debe confirmar explícitamente la anulación.")
        val detail = readDetail(id)
        val version = inspections.archive(
            id = id,
            reason = reason.trim(),
            previousSnapshot = snapshot(current, detail.species.map { it.speciesId }, detail.inspectors),
            user = context.user.username,
            timestamp = timestamp,
        ) ?: throw conflict(ErrorCode.INSPECTION_ARCHIVED, "La inspección ya está anulada.")
        audit.append(
            context.user.username, context.user.role.name, "INSPECTION_ARCHIVED", module = MODULE,
            objectRef = "inspección $id motivo=${reason.trim()} v$version".take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
        )
        return readDetail(id)
    }


    private data class Validated(
        val comuna: String,
        val rut: String,
        val lugar: String,
        val placeType: String,
        val adminMeasure: String,
        val unit: String,
        val tool: String,
        val eventDate: String,
        val eventTime: String,
        val observations: String?,
        val signature: String?,
        val cometidoNumber: String?,
        val speciesIds: List<Long>,
        val inspectors: List<String>,
        val latitude: String?,
        val longitude: String?,
    )

    private fun validate(input: InspectionInput, timestamp: String): Validated {
        val comuna = InspectionRules.comuna(input.comuna)
            ?: field("comuna", "La comuna debe ser Iquique o Huara.")
        val rut = InspectionRules.normalizarRut(input.rut) ?: throw badRequest(
            ErrorCode.INVALID_RUT,
            "El RUT no es válido: use el formato 12345678-5.",
            mapOf("field" to "rut", "rut" to input.rut),
        )
        val lugar = InspectionRules.lugar(input.lugar) ?: inspectionPlaces().firstOrNull { it.equals(input.lugar.trim(), ignoreCase = true) }
            ?: field("lugar", "El lugar no pertenece a la lista del formulario.")
        val placeType = InspectionRules.placeType(input.placeType)
            ?: field("placeType", "El tipo de lugar debe ser PLANTA, CALETA o TRANSPORTADORA.")
        val adminMeasure = InspectionRules.adminMeasure(input.adminMeasure)
            ?: field("adminMeasure", "La medida de administración debe ser AOL o VEDA.")
        val unit = input.unit.trim()
        if (unit.isEmpty()) field("unit", "La unidad inspeccionada es obligatoria.")
        if (unit.length > 120) field("unit", "La unidad no puede superar 120 caracteres.")
        val tool = input.tool.trim()
        if (tool.isEmpty()) field("tool", "La herramienta de fiscalización es obligatoria.")
        if (tool.length > 120) field("tool", "La herramienta no puede superar 120 caracteres.")
        val eventDate = InspectionRules.normalizarFecha(input.eventDate)
            ?: field("eventDate", "La fecha del hecho no es válida (yyyy-MM-dd o dd/MM/yyyy).")
        val eventTime = InspectionRules.normalizarHora(input.eventTime)
            ?: field("eventTime", "La hora del hecho no es válida (HH:mm).")
        val observations = input.observations?.trim()?.takeIf { it.isNotEmpty() }
        if (observations != null && observations.length > 2000) {
            field("observations", "Las observaciones no pueden superar 2000 caracteres.")
        }
        val cometidoNumber = input.cometidoNumber?.trim()?.takeIf { it.isNotEmpty() }
        if (cometidoNumber != null && cometidoNumber.length > 40) {
            field("cometidoNumber", "El número de cometido no puede superar 40 caracteres.")
        }
        val point = InspectionRules.coordenadas(input.latitude, input.longitude)
            ?: field("latitude", "Indique latitud y longitud válidas.")
        val signature = input.signature?.trim()?.takeIf { it.isNotEmpty() }
        if (signature != null && signature.length > 200000) {
            field("signature", "La firma no puede superar 200000 caracteres.")
        }
        val speciesIds = input.speciesIds.distinct()
        if (speciesIds.isEmpty()) field("speciesIds", "Debe asociar al menos una especie.")
        if (speciesIds.size > InspectionRules.MAX_SPECIES_PER_INSPECTION) {
            field("speciesIds", "No puede asociar más de ${InspectionRules.MAX_SPECIES_PER_INSPECTION} especies.")
        }
        speciesIds.forEach { speciesId ->
            val found = species.findById(speciesId, timestamp)
                ?: field("speciesIds", "La especie $speciesId no existe.")
            if (found.status == SpeciesStatus.ARCHIVADA) {
                throw badRequest(
                    ErrorCode.VALIDATION_ERROR,
                    "La especie ${found.commonName} está archivada y no admite fiscalización.",
                    mapOf("field" to "speciesIds", "speciesId" to speciesId),
                )
            }
        }
        val inspectors = input.inspectors.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (inspectors.isEmpty()) field("inspectors", "Debe registrar al menos un fiscalizador.")
        if (inspectors.size > InspectionRules.MAX_INSPECTORS_PER_INSPECTION) {
            field("inspectors", "No puede registrar más de ${InspectionRules.MAX_INSPECTORS_PER_INSPECTION} fiscalizadores.")
        }
        inspectors.forEach { username ->
            val user = users.findByUsername(username)
                ?: throw badRequest(
                    ErrorCode.VALIDATION_ERROR,
                    "El fiscalizador '$username' no existe.",
                    mapOf("field" to "inspectors", "inspector" to username),
                )
            if (!user.enabled) {
                throw badRequest(
                    ErrorCode.VALIDATION_ERROR,
                    "El fiscalizador '$username' está deshabilitado.",
                    mapOf("field" to "inspectors", "inspector" to username),
                )
            }
            if (user.role != Role.FISCALIZADOR) {
                throw badRequest(
                    ErrorCode.VALIDATION_ERROR,
                    "La cuenta '$username' no tiene el rol fiscalizador.",
                    mapOf("field" to "inspectors", "inspector" to username, "role" to user.role.name),
                )
            }
        }
        return Validated(
            comuna, rut, lugar, placeType, adminMeasure, unit, tool, eventDate, eventTime,
            observations, signature, cometidoNumber, speciesIds, inspectors,
            point.first, point.second,
        )
    }

    private fun fromStored(inspection: Inspection, detail: InspectionDetail): InspectionInput = InspectionInput(
        documentId = inspection.documentId,
        documentType = inspection.documentType,
        folio = inspection.folio,
        comuna = inspection.comuna,
        rut = inspection.rut,
        lugar = inspection.lugar,
        placeType = inspection.placeType,
        cr = inspection.cr,
        pr = inspection.pr,
        adminMeasure = inspection.adminMeasure,
        unit = inspection.unit,
        tool = inspection.tool,
        eventDate = inspection.eventDate,
        eventTime = inspection.eventTime,
        observations = inspection.observations,
        signature = inspection.signature,
        cometidoNumber = inspection.cometidoNumber,
        speciesIds = detail.species.map { it.speciesId },
        inspectors = detail.inspectors,
        latitude = inspection.latitude,
        longitude = inspection.longitude,
    )

    private fun readDetail(id: Long): InspectionDetail =
        inspections.detail(id) ?: throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe.")

    private fun decodeBase64(value: String): ByteArray {
        val payload = value.substringAfter("base64,", value).trim()
        return try {
            Base64.getDecoder().decode(payload)
        } catch (error: IllegalArgumentException) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "El contenido de la imagen no es base64 válido.", mapOf("field" to "contentBase64"))
        }
    }

    private fun field(name: String, message: String): Nothing =
        throw badRequest(ErrorCode.VALIDATION_ERROR, message, mapOf("field" to name))

    internal fun matchesImageMagic(bytes: ByteArray, contentType: String): Boolean {
        val jpeg = bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        val png = bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() && bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()
        return when (contentType) {
            "image/jpeg" -> jpeg
            "image/png" -> png
            else -> false
        }
    }

    private fun invalidFilterDate(field: String): Nothing = throw badRequest(
        ErrorCode.VALIDATION_ERROR,
        "La fecha del filtro no es válida: use el formato yyyy-MM-dd.",
        mapOf("field" to field),
    )

    private fun diff(
        before: Inspection,
        beforeSpecies: List<Long>,
        beforeInspectors: List<String>,
        after: Validated,
        cr: Boolean,
        pr: Boolean,
    ): List<String> = buildList {
        if (before.comuna != after.comuna) add("comuna: ${before.comuna} → ${after.comuna}")
        if (before.rut != after.rut) add("rut: ${before.rut} → ${after.rut}")
        if (before.lugar != after.lugar) add("lugar: ${before.lugar} → ${after.lugar}")
        if (before.placeType != after.placeType) add("tipoLugar: ${before.placeType} → ${after.placeType}")
        if (before.cr != cr) add("cr: ${before.cr} → $cr")
        if (before.pr != pr) add("pr: ${before.pr} → $pr")
        if (before.adminMeasure != after.adminMeasure) add("medida: ${before.adminMeasure} → ${after.adminMeasure}")
        if (before.unit != after.unit) add("unidad: ${before.unit} → ${after.unit}")
        if (before.tool != after.tool) add("herramienta: ${before.tool} → ${after.tool}")
        if (before.eventDate != after.eventDate) add("fecha: ${before.eventDate} → ${after.eventDate}")
        if (before.eventTime != after.eventTime) add("hora: ${before.eventTime} → ${after.eventTime}")
        if (before.observations != after.observations) {
            add("observaciones: ${before.observations ?: "—"} → ${after.observations ?: "—"}")
        }
        if (before.cometidoNumber != after.cometidoNumber) {
            add("cometido: ${before.cometidoNumber ?: "—"} → ${after.cometidoNumber ?: "—"}")
        }
        if (before.latitude != after.latitude || before.longitude != after.longitude) {
            add("ubicación: ${before.latitude ?: "—"}, ${before.longitude ?: "—"} → ${after.latitude ?: "—"}, ${after.longitude ?: "—"}")
        }
        if (before.signature != after.signature) add("firma: actualizada")
        val species = beforeSpecies.sorted()
        if (species != after.speciesIds.sorted()) {
            add("especies: ${species.joinToString(",")} → ${after.speciesIds.sorted().joinToString(",")}")
        }
        val inspectors = beforeInspectors.sorted()
        if (inspectors != after.inspectors.sorted()) {
            add("fiscalizadores: ${inspectors.joinToString(",")} → ${after.inspectors.sorted().joinToString(",")}")
        }
    }

    private fun snapshot(
        inspection: Inspection,
        species: List<Long> = emptyList(),
        inspectors: List<String> = emptyList(),
    ): String =
        "folio=${inspection.folio}; comuna=${inspection.comuna}; rut=${inspection.rut}; lugar=${inspection.lugar}; " +
            "tipoLugar=${inspection.placeType}; medida=${inspection.adminMeasure}; unidad=${inspection.unit}; " +
            "herramienta=${inspection.tool}; fecha=${inspection.eventDate}; hora=${inspection.eventTime}; " +
            "especies=${species.sorted().joinToString(",")}; fiscalizadores=${inspectors.sorted().joinToString(",")}; " +
            "versión=${inspection.version}; estado=${inspection.status}"

    private companion object {
        const val MODULE = "INSPECCIONES"
        const val DOCUMENT_TYPE = "INSPECCION"
        const val BORRADOR = "BORRADOR"
        const val ANULADO = "ANULADO"
        const val SINCRONIZADO = "SINCRONIZADO"
        const val MAX_EVIDENCE_BYTES = 512000

        const val MAX_EVIDENCE_BASE64_CHARS = 700_000
        const val MAX_REASON = 500
        const val MAX_PAGE = 1_000_000
        val ALLOWED_TYPES = setOf("image/jpeg", "image/png")

        val SORTABLE_COLUMNS = listOf("lastModified", "createdAt", "eventDate", "status", "lugar", "documentType")
    }
}
