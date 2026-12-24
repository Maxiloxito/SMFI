package cl.smfi.entity

data class AuditEvent(
    val id: Long = 0,
    val userId: String,
    val role: String,
    val action: String,
    val module: String,
    val objectRef: String? = null,
    val result: String,
    val origin: String = "ONLINE",
    val deviceId: String,
    val appVersion: String = "2.0.0",
    val hash: String,
    val prevHash: String,
    val timestamp: String,
    val detailsJson: String? = null,
    val clientEventId: String? = null,
    val consolidated: Boolean = false,
    val previousHashMatches: Boolean? = null,
)
