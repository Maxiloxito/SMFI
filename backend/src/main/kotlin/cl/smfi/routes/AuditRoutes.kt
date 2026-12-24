package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.auth.requireRole
import cl.smfi.entity.AuditEvent
import cl.smfi.entity.Role
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.repository.AuditQuery
import cl.smfi.security.Time
import io.ktor.http.Parameters
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import java.time.format.DateTimeParseException

internal fun Route.auditRoutes(service: AuthService) {
    route("/audit") {
        get {
            val context = call.authContext(service)
            context.requireRole(Role.ADMINISTRADOR)
            val page = service.searchAudit(context, call.request.queryParameters.toAuditQuery())
            call.respond(AuditPageResponse(page.items.map { it.toAdminResponse() }, page.total, page.page, page.pageSize, page.snapshot))
        }
        get("/{id}") {
            val context = call.authContext(service)
            context.requireRole(Role.ADMINISTRADOR)
            val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it > 0 } ?: invalidField("id")
            call.respond(service.auditEvent(context, id).toAdminResponse())
        }
    }
}

private fun Parameters.toAuditQuery(): AuditQuery {
    val from = auditDate("from")
    val to = auditDate("to")
    val user = auditTerm("user", 50)?.lowercase()
    val action = auditTerm("action", 50)?.uppercase()
    val module = auditTerm("module", 50)?.uppercase()
    val result = auditTerm("result", 20)?.uppercase()
    val objectRef = auditTerm("objectRef", 100)
    if (listOf(user, action, module, result, objectRef).all { it == null } && (from == null || to == null)) {
        throw badRequest(ErrorCode.REQUIRED_FILTER, "Indique un rango de fechas u otro filtro de auditoría.")
    }
    if (from != null && to != null && from > to) invalidField("to")
    val page = this["page"]?.let { it.toIntOrNull()?.takeIf { number -> number > 0 } ?: invalidField("page") } ?: 1
    val snapshot = this["snapshot"]?.let { it.toLongOrNull()?.takeIf { id -> id >= 0 } ?: invalidField("snapshot") }
    val ascending = when (this["sort"]?.lowercase()) {
        "asc" -> true
        "desc", null -> false
        else -> invalidField("sort")
    }
    return AuditQuery(from, to, user, action, module, result, objectRef, page, snapshot, ascending)
}

private fun Parameters.auditTerm(field: String, maxLength: Int): String? =
    this[field]?.trim()?.takeIf(String::isNotEmpty)?.also {
        if (it.length > maxLength) invalidField(field)
    }

private fun Parameters.auditDate(field: String): String? =
    this[field]?.let { value ->
        try {
            Time.format(Time.parse(value))
        } catch (_: DateTimeParseException) {
            invalidField(field)
        }
    }

private fun invalidField(field: String): Nothing =
    throw badRequest(ErrorCode.VALIDATION_ERROR, "Filtro de auditoría inválido.", mapOf("field" to field))

@Serializable
private data class AuditPageResponse(
    val items: List<AdminAuditEventResponse>,
    val total: Long,
    val page: Int,
    val pageSize: Int,
    val snapshot: Long,
)

@Serializable
private data class AdminAuditEventResponse(
    val id: Long,
    val userId: String,
    val role: String,
    val action: String,
    val module: String,
    val objectRef: String?,
    val result: String,
    val origin: String,
    val deviceId: String,
    val appVersion: String,
    val timestamp: String,
    val hash: String,
    val prevHash: String,
    val detailsJson: String? = null,
    val clientEventId: String? = null,
    val consolidated: Boolean = false,
    val previousHashMatches: Boolean? = null,
)

private fun AuditEvent.toAdminResponse() =
    AdminAuditEventResponse(id, userId, role, action, module, objectRef, result, origin, deviceId, appVersion, timestamp, hash, prevHash,
        detailsJson, clientEventId, consolidated, previousHashMatches)
