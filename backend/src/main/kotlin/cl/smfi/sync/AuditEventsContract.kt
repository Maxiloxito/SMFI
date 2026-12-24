package cl.smfi.sync

import kotlinx.serialization.Serializable

@Serializable
data class AuditEventsRequest(
    val deviceId: String,
    val appVersion: String? = null,
    val events: List<AuditClientEvent>,
)

@Serializable
data class AuditClientEvent(
    val eventId: String,
    val action: String,
    val module: String,
    val objectRef: String? = null,
    val result: String? = null,
    val occurredAt: String,
    val detailsJson: String? = null,
    val origin: String? = null,
)

@Serializable
data class AuditEventsResponse(
    val results: List<AuditEventResult>,
    val serverTime: String,
)

@Serializable
data class AuditEventResult(
    val eventId: String,
    val status: AuditEventStatus,
    val auditEventId: Long,
)

@Serializable
enum class AuditEventStatus { APPLIED, CONSOLIDATED }

object AuditEventsContract {
    const val PATH = "/api/v1/audit/events"

    const val MAX_EVENTS = 100

    const val MAX_BODY_BYTES = 512 * 1024
}
