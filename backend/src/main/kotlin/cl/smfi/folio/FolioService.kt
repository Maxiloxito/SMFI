package cl.smfi.folio

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.entity.Role
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.conflict
import cl.smfi.error.forbidden
import cl.smfi.error.notFound
import cl.smfi.inspection.InspectionRules
import cl.smfi.repository.AssignOutcome
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.FolioRelease
import cl.smfi.repository.FolioRemapEntry
import cl.smfi.repository.FolioRepository
import cl.smfi.repository.FolioReservation
import cl.smfi.repository.ReconcileOutcome
import cl.smfi.security.Time
import java.time.Instant

data class FolioAssignInput(val documentType: String, val idempotencyKey: String, val deviceId: String? = null)

data class FolioReserveInput(val documentType: String, val deviceId: String? = null, val size: Int? = null)

data class FolioReleaseInput(val documentType: String, val deviceId: String? = null, val folios: List<String>)

data class FolioReconcileInput(
    val documentType: String,
    val documentId: String,
    val deviceId: String? = null,
    val localFolio: String? = null,
)

data class FolioAssignResult(val documentType: String, val folio: String, val status: String, val replay: Boolean)

data class FolioReconcileResult(
    val documentId: String,
    val documentType: String,
    val localFolio: String?,
    val definitiveFolio: String,
    val remapped: Boolean,
    val reason: String?,
    val replay: Boolean,
    val serverVersion: Int?,
)

data class FolioRemapPage(val items: List<FolioRemapEntry>, val total: Long, val page: Int, val pageSize: Int)

class FolioService(
    private val folios: FolioRepository,
    private val audit: AuditRepository,
    private val clock: () -> Instant = Instant::now,
) {
    private fun now(): String = Time.format(clock())


    fun assign(context: AuthContext, input: FolioAssignInput): FolioAssignResult {
        context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val documentType = normalizeType(input.documentType)
        val key = input.idempotencyKey.trim()
        if (key.isEmpty()) {
            throw badRequest(ErrorCode.INVALID_IDEMPOTENCY_KEY, "Debe indicar una clave de idempotencia no vacía.")
        }
        if (key.length > MAX_IDEMPOTENCY_KEY) {
            field("idempotencyKey", "La clave de idempotencia no puede superar $MAX_IDEMPOTENCY_KEY caracteres.")
        }
        val deviceId = sessionDevice(context, input.deviceId)
        val timestamp = now()
        return when (val outcome = folios.assign(documentType, key, deviceId, timestamp)) {
            AssignOutcome.KeyReused -> throw conflict(
                ErrorCode.IDEMPOTENCY_KEY_REUSED,
                "La clave de idempotencia ya fue usada con otro tipo de documento.",
                mapOf("idempotencyKey" to key, "documentType" to documentType),
            )
            is AssignOutcome.Assigned -> {
                audit.append(
                    context.user.username, context.user.role.name,
                    if (outcome.replay) "FOLIO_ASSIGN_REPLAYED" else "FOLIO_ASSIGNED", module = MODULE,
                    objectRef = "folio ${outcome.folio} tipo=$documentType replay=${outcome.replay}".take(100),
                    deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
                )
                FolioAssignResult(documentType, outcome.folio, STATUS_EMITIDO, outcome.replay)
            }
        }
    }


    fun reserve(context: AuthContext, input: FolioReserveInput): FolioReservation {
        context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val documentType = normalizeType(input.documentType)
        val deviceId = sessionDevice(context, input.deviceId)
        val size = input.size ?: FolioRules.DEFAULT_POOL_SIZE
        if (size < 1) field("size", "El tamaño de la reserva debe ser al menos 1.")
        if (size > FolioRules.MAX_POOL_SIZE) {
            throw badRequest(
                ErrorCode.FOLIO_RANGE_TOO_LARGE,
                "La reserva supera el máximo de ${FolioRules.MAX_POOL_SIZE} folios.",
                mapOf("field" to "size", "max" to FolioRules.MAX_POOL_SIZE),
            )
        }
        val timestamp = now()
        val reservation = folios.reserve(documentType, deviceId, size, context.user.username, timestamp)
        audit.append(
            context.user.username, context.user.role.name, "FOLIO_RESERVED", module = MODULE,
            objectRef = ("reserva ${reservation.reservationId} tipo=$documentType ${reservation.from}→${reservation.to} " +
                "(count=${reservation.count})").take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
        )
        return reservation
    }


    fun release(context: AuthContext, input: FolioReleaseInput): FolioRelease {
        context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val documentType = normalizeType(input.documentType)
        val deviceId = sessionDevice(context, input.deviceId)
        if (input.folios.size > MAX_RELEASE_FOLIOS) {
            field("folios", "No se pueden devolver más de $MAX_RELEASE_FOLIOS folios en una operación.")
        }
        input.folios.filter { it.trim().length > MAX_LOCAL_FOLIO }.takeIf { it.isNotEmpty() }?.let {
            field("folios", "Cada folio puede tener hasta $MAX_LOCAL_FOLIO caracteres.")
        }
        val timestamp = now()
        val result = folios.release(documentType, deviceId, context.user.username, input.folios)
        audit.append(
            context.user.username, context.user.role.name, "FOLIO_RELEASED", module = MODULE,
            objectRef = "tipo=$documentType devueltos=${result.released.size} omitidos=${result.skipped.size}".take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
        )
        return result
    }


    fun reconcile(context: AuthContext, input: FolioReconcileInput): FolioReconcileResult {
        context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val documentType = normalizeType(input.documentType)
        val documentId = input.documentId.trim()
        if (documentId.isEmpty()) field("documentId", "Debe indicar el documento a conciliar.")
        val deviceId = sessionDevice(context, input.deviceId)
        val localFolio = input.localFolio?.trim()?.takeIf { it.isNotEmpty() }
        if (localFolio != null && localFolio.length > MAX_LOCAL_FOLIO) {
            field("localFolio", "El folio local no puede superar $MAX_LOCAL_FOLIO caracteres.")
        }
        val timestamp = now()
        val outcome = folios.reconcile(
            documentType, documentId, deviceId, localFolio,
            context.user.username, timestamp,
            context.user.id.takeIf { context.user.role == Role.FISCALIZADOR },
        )
        return when (outcome) {
            ReconcileOutcome.NotFound -> throw notFound(ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe.")
            ReconcileOutcome.WrongOwner -> throw forbidden("SYNC_OWNER_MISMATCH", "La inspección pertenece a otra cuenta o dispositivo.")
            ReconcileOutcome.Archived -> throw conflict(
                ErrorCode.INSPECTION_ARCHIVED,
                "La inspección está anulada: su contenido es de solo lectura.",
            )
            is ReconcileOutcome.Confirmed -> {
                auditReconciled(context, documentId, documentType, outcome.folio, remapped = false, reason = null, timestamp)
                FolioReconcileResult(documentId, documentType, outcome.folio, outcome.folio, remapped = false, reason = null, replay = false, serverVersion = outcome.serverVersion)
            }
            is ReconcileOutcome.Remapped -> {
                auditReconciled(context, documentId, documentType, outcome.definitiveFolio, remapped = true, reason = outcome.reason, timestamp)
                FolioReconcileResult(
                    documentId, documentType, outcome.localFolio, outcome.definitiveFolio,
                    remapped = true, reason = outcome.reason, replay = false, serverVersion = outcome.serverVersion,
                )
            }
            is ReconcileOutcome.Replay -> {
                FolioReconcileResult(
                    documentId, documentType, outcome.localFolio, outcome.definitiveFolio,
                    remapped = outcome.remapped, reason = outcome.reason, replay = true, serverVersion = outcome.serverVersion,
                )
            }
        }
    }


    fun remaps(context: AuthContext, documentId: String?, documentType: String?, page: Int, pageSize: Int): FolioRemapPage {
        context.requireRole(Role.ADMINISTRADOR)
        val type = documentType?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }?.also {
            if (it !in InspectionRules.documentTypes) {
                throw badRequest(ErrorCode.INVALID_DOCUMENT_TYPE, "Tipo de documento inválido.", mapOf("documentType" to it))
            }
        }
        val id = documentId?.trim()?.takeIf { it.isNotEmpty() }
        val currentPage = page.coerceIn(1, MAX_PAGE)
        val size = pageSize.coerceIn(1, 100)
        val (items, total) = folios.remaps(id, type, currentPage, size)
        audit.append(
            context.user.username, context.user.role.name, "FOLIO_REMAPS_VIEWED", module = MODULE,
            objectRef = "bitácora de remapeo filtros[documento=${id ?: "—"} tipo=${type ?: "—"}] resultados=$total".take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = now(),
        )
        return FolioRemapPage(items, total, currentPage, size)
    }


    private fun auditReconciled(
        context: AuthContext,
        documentId: String,
        documentType: String,
        folio: String,
        remapped: Boolean,
        reason: String?,
        timestamp: String,
    ) {
        audit.append(
            context.user.username, context.user.role.name, "FOLIO_RECONCILED", module = MODULE,
            objectRef = "documento $documentId folio=$folio motivo=${reason ?: "confirmado"}".take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
        )
        if (remapped) {
            audit.append(
                context.user.username, context.user.role.name, "FOLIO_REMAPPED", module = MODULE,
                objectRef = "documento $documentId remapeo motivo=$reason folio=$folio".take(100),
                deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
            )
        }
    }

    private fun normalizeType(raw: String): String =
        raw.trim().uppercase().takeIf { it in InspectionRules.documentTypes }
            ?: throw badRequest(
                ErrorCode.INVALID_DOCUMENT_TYPE,
                "Tipo de documento inválido: use ${InspectionRules.documentTypes.joinToString()}.",
                mapOf("documentType" to raw),
            )

    private fun sessionDevice(context: AuthContext, bodyDeviceId: String?): String {
        val body = bodyDeviceId?.trim().orEmpty()
        if (body.length > MAX_DEVICE_ID) {
            field("deviceId", "El identificador de dispositivo no puede superar $MAX_DEVICE_ID caracteres.")
        }
        if (body.isNotEmpty() && body != context.session.deviceId) {
            field("deviceId", "El dispositivo lo determina la sesión; no puede operar en nombre de otro dispositivo.")
        }
        return context.session.deviceId
    }

    private fun field(name: String, message: String): Nothing =
        throw badRequest(ErrorCode.VALIDATION_ERROR, message, mapOf("field" to name))

    private companion object {
        const val MODULE = "FOLIOS"
        const val STATUS_EMITIDO = "EMITIDO"
        const val MAX_IDEMPOTENCY_KEY = 64
        const val MAX_DEVICE_ID = 64
        const val MAX_LOCAL_FOLIO = 48
        const val MAX_RELEASE_FOLIOS = 500
        const val MAX_PAGE = 1_000_000
    }
}
