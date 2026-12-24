package cl.smfi.sync

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.entity.Role
import cl.smfi.error.ErrorCode
import cl.smfi.error.ApiException
import cl.smfi.error.badRequest
import cl.smfi.error.forbidden
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.inTransaction
import cl.smfi.repository.query
import cl.smfi.repository.update
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.sql.Connection
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import javax.sql.DataSource

class AuditEventsService(
    private val dataSource: DataSource,
    private val audit: AuditRepository,
    private val clock: () -> Instant,
) {
    private fun now(): String = Time.format(clock())

    private val ingestLock = Any()

    fun ingest(context: AuthContext, request: AuditEventsRequest): AuditEventsResponse {
        context.requireRole(Role.FISCALIZADOR, Role.CERTIFICADOR, Role.ADMINISTRADOR)
        if (request.deviceId.isBlank() || request.deviceId != context.session.deviceId) {
            throw forbidden("SYNC_DEVICE_MISMATCH", "El dispositivo del lote debe coincidir con el de la sesión.")
        }
        if (request.events.size !in 1..AuditEventsContract.MAX_EVENTS) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "El lote debe tener de 1 a ${AuditEventsContract.MAX_EVENTS} eventos.")
        }
        val appVersion = request.appVersion?.trim()?.takeIf { it.isNotEmpty() } ?: context.session.appVersion
        if (appVersion.length > 20) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La versión de la app no puede superar 20 caracteres.")
        }
        val validated = request.events.mapIndexed { index, event -> validate(event, index) }
        val forbiddenEvent = validated.firstOrNull {
            it.event.action in FISCAL_ONLY_ACTIONS && context.user.role != Role.FISCALIZADOR ||
                it.event.action in ADMIN_ONLY_ACTIONS && context.user.role != Role.ADMINISTRADOR
        }
        if (forbiddenEvent != null) throw ApiException(HttpStatusCode.Forbidden, ErrorCode.FORBIDDEN_ROLE,
            "El rol de la sesión no autoriza este evento.", mapOf("index" to forbiddenEvent.index))

        audit.flushOutbox()
        val deviceKey = Tokens.sha256(context.session.deviceId)
        val receivedAt = now()
        val results = synchronized(ingestLock) {
            val slots = arrayOfNulls<AuditEventResult>(validated.size)
            validated.sortedBy { it.occurredAt }.forEach { candidate ->
                slots[candidate.index] = apply(context, deviceKey, appVersion, receivedAt, candidate)
            }
            slots.map { checkNotNull(it) }
        }
        dataSource.inTransaction { connection ->
            audit.enqueue(
                connection,
                userId = context.user.username,
                role = context.user.role.name,
                action = ACTION_EVENTS_INGESTED,
                module = MODULE_AUDITORIA,
                objectRef = "applied=${results.count { it.status == AuditEventStatus.APPLIED }} " +
                    "consolidated=${results.count { it.status == AuditEventStatus.CONSOLIDATED }}",
                origin = ORIGIN_OFFLINE,
                deviceId = context.session.deviceId,
                appVersion = appVersion,
                timestamp = now(),
            )
        }
        audit.flushOutbox()
        return AuditEventsResponse(results, now())
    }

    private fun apply(
        context: AuthContext,
        deviceKey: String,
        appVersion: String,
        receivedAt: String,
        candidate: Candidate,
    ): AuditEventResult {
        val eventId = candidate.event.eventId
        return audit.writeTransaction { connection ->
            existingAuditEventId(connection, context.user.id, deviceKey, eventId)?.let { stored ->
                connection.update(
                    "UPDATE audit_client_events SET consolidated = TRUE WHERE user_id = ? AND device_key = ? AND event_id = ?",
                    listOf(context.user.id, deviceKey, eventId),
                )
                AuditEventResult(eventId, AuditEventStatus.CONSOLIDATED, stored)
            } ?: run {
                val appended = audit.append(
                    connection,
                    userId = context.user.username,
                    role = context.user.role.name,
                    action = candidate.event.action,
                    module = candidate.event.module,
                    objectRef = candidate.event.objectRef,
                    result = candidate.result,
                    origin = candidate.event.origin ?: ORIGIN_OFFLINE,
                    deviceId = context.session.deviceId,
                    appVersion = appVersion,
                    timestamp = Time.format(candidate.occurredAt),
                    detailsJson = candidate.event.detailsJson,
                )
                insertClientEvent(connection, context.user.id, deviceKey, eventId, appended.id, receivedAt)
                AuditEventResult(eventId, AuditEventStatus.APPLIED, appended.id)
            }
        }
    }

    private fun validate(event: AuditClientEvent, index: Int): Candidate {
        val eventId = canonicalUuid(event.eventId)
            ?: invalid("eventId", index, "El identificador del evento debe ser un UUID v4.")
        if (UUID.fromString(eventId).version() != 4) {
            invalid("eventId", index, "El identificador del evento debe ser un UUID v4.")
        }
        val action = event.action.trim()
        if (action.isEmpty() || action.length > MAX_ACTION) {
            invalid("action", index, "La acción del evento es obligatoria (máximo $MAX_ACTION caracteres).")
        }
        if (action !in ALLOWED_CLIENT_ACTIONS) {
            invalid("action", index, "La acción '$action' no está permitida para eventos de origen cliente.")
        }
        if (SERVER_RESERVED_ACTION_PREFIXES.any { action.startsWith(it) }) {
            invalid("action", index, "La acción '$action' está reservada al servidor.")
        }
        val module = event.module.trim()
        if (module.isEmpty() || module.length > MAX_MODULE) {
            invalid("module", index, "El módulo del evento es obligatorio (máximo $MAX_MODULE caracteres).")
        }
        if (module !in ALLOWED_CLIENT_MODULES) {
            invalid("module", index, "El módulo '$module' no está permitido para eventos de origen cliente.")
        }
        val auditAction = action in ADMIN_ONLY_ACTIONS
        if (auditAction != (module == MODULE_AUDITORIA)) {
            invalid("module", index, "La acción y el módulo de auditoría deben corresponder.")
        }
        if (event.origin != null && (!(auditAction || action == "DOCUMENTS_EXPORTED") || event.origin !in setOf("ONLINE", ORIGIN_OFFLINE))) {
            invalid("origin", index, "Origen inválido para el evento.")
        }
        val objectRef = event.objectRef?.trim()?.takeIf { it.isNotEmpty() }
        if (objectRef != null && objectRef.length > MAX_OBJECT_REF) {
            invalid("objectRef", index, "La referencia del objeto no puede superar $MAX_OBJECT_REF caracteres.")
        }
        val detailsJson = event.detailsJson?.trim()
        if (detailsJson != null) {
            val validObject = detailsJson.length <= MAX_DETAILS && try {
                Json.parseToJsonElement(detailsJson) is JsonObject
            } catch (_: SerializationException) {
                false
            }
            if (!validObject) invalid("detailsJson", index, "El detalle debe ser un objeto JSON de hasta $MAX_DETAILS caracteres.")
        }
        val result = (event.result ?: RESULT_SUCCESS).trim().uppercase()
        if (result !in RESULTS) {
            invalid("result", index, "El resultado del evento debe ser SUCCESS o FAILURE.")
        }
        val occurredAt = try {
            Time.parse(event.occurredAt.trim())
        } catch (_: DateTimeParseException) {
            invalid("occurredAt", index, "La marca de tiempo del evento no es una fecha ISO-8601 válida.")
        }
        if (occurredAt.isAfter(clock().plusSeconds(MAX_CLOCK_SKEW_SECONDS))) {
            invalid("occurredAt", index, "La marca de tiempo del evento no puede estar en el futuro.")
        }
        val maxAge = clock().minusSeconds(MAX_EVENT_AGE_DAYS * 24 * 60 * 60)
        if (occurredAt.isBefore(maxAge)) {
            invalid("occurredAt", index, "El evento supera la antigüedad máxima permitida de $MAX_EVENT_AGE_DAYS días.")
        }
        return Candidate(
            index = index,
            event = event.copy(eventId = eventId, action = action, module = module, objectRef = objectRef, detailsJson = detailsJson),
            result = result,
            occurredAt = occurredAt,
        )
    }

    private fun existingAuditEventId(connection: Connection, userId: Long, deviceKey: String, eventId: String): Long? =
        connection.query(
            "SELECT audit_event_id FROM audit_client_events WHERE user_id = ? AND device_key = ? AND event_id = ?",
            listOf(userId, deviceKey, eventId),
        ) { it.getLong("audit_event_id") }.firstOrNull()

    private fun insertClientEvent(connection: Connection, userId: Long, deviceKey: String, eventId: String, auditEventId: Long, receivedAt: String) {
        connection.update(
            "INSERT INTO audit_client_events (event_id, user_id, device_key, audit_event_id, consolidated, received_at) " +
                "VALUES (?, ?, ?, ?, ?, ?)",
            listOf(eventId, userId, deviceKey, auditEventId, false, receivedAt),
        )
    }

    private fun invalid(field: String, index: Int, message: String): Nothing =
        throw badRequest(ErrorCode.VALIDATION_ERROR, message, mapOf("field" to field, "index" to index))

    private fun canonicalUuid(value: String): String? {
        if (value.length != 36) return null
        return try {
            UUID.fromString(value).toString().takeIf { it.equals(value, ignoreCase = true) }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private data class Candidate(
        val index: Int,
        val event: AuditClientEvent,
        val result: String,
        val occurredAt: Instant,
    )

    private companion object {
        const val ORIGIN_OFFLINE = "OFFLINE"

        const val MODULE_AUDITORIA = "AUDITORIA"
        const val ACTION_EVENTS_INGESTED = "AUDIT_EVENTS_INGESTED"
        const val RESULT_SUCCESS = "SUCCESS"
        const val MAX_ACTION = 50
        const val MAX_MODULE = 50
        const val MAX_OBJECT_REF = 100
        const val MAX_DETAILS = 2000

        const val MAX_CLOCK_SKEW_SECONDS = 300L
        val RESULTS = setOf("SUCCESS", "FAILURE")

        val FISCAL_ONLY_ACTIONS = setOf("INSPECTION_CONFLICT_RESOLVED", "INSPECTION_SYNC_CORRECTED")
        val ADMIN_ONLY_ACTIONS = setOf("CLIENT_AUDIT_SEARCHED", "CLIENT_AUDIT_EVENT_VIEWED", "CLIENT_AUDIT_EXPORTED")
        val ALLOWED_CLIENT_ACTIONS = FISCAL_ONLY_ACTIONS + ADMIN_ONLY_ACTIONS + setOf(
            "INSPECTION_CREATED", "INSPECTION_UPDATED", "INSPECTION_CLOSED", "INSPECTION_EVIDENCE_ADDED",
            "INSPECTION_SEARCHED", "INSPECTION_VIEWED",
            "INSPECTION_SYNC_STARTED", "INSPECTION_SYNC_FINISHED",
            "SPECIES_CREATED", "SPECIES_UPDATED", "SPECIES_ARCHIVED",
            "CLOSURE_CREATED", "CLOSURE_UPDATED", "CLOSURE_ARCHIVED",
            "DOCUMENTS_EXPORTED",
            "FOLIO_ASSIGNED", "FOLIO_RESERVED", "FOLIO_RECONCILED", "FOLIO_RELEASED",
            "SESSION_STARTED", "SESSION_RENEWED", "SESSION_REVOKED", "CLIENT_SESSION_LOGOUT",
            "SERNA_PASS_CREATED", "SERNA_PASS_UPDATED", "SERNA_PASS_DISABLED",
            "BIOMETRIC_UNLOCK",
            "FIELD_REPORT",
            "CITATION_EXPORT_QUEUED", "CITATION_EXPORT_READY",
            "SPECIES_SEARCHED", "SPECIES_VIEWED", "CLOSURE_SEARCHED", "CLOSURE_VIEWED",
            "CLIENT_CATALOG_REFRESH", "CLIENT_CATALOG_CHANGE",
        )

        val ALLOWED_CLIENT_MODULES = setOf(
            "INSPECCIONES", "ESPECIES", "VEDAS", "FOLIOS", "AUTENTICACION", "SERNA_PASS", "EXPORTACIONES",
            "COMETIDO", "CONTROL_DESEMBARQUE", "CAPTURA", "CAPTURE_HISTORY", "CITACION", "CATALOGOS", "AUDITORIA", "TRANSCRIPCION",
        )

        val SERVER_RESERVED_ACTION_PREFIXES = listOf("SYNC_", "AUDIT_", "BAN_", "CATALOG_")

        const val MAX_EVENT_AGE_DAYS = 30L
    }
}
