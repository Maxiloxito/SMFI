package cl.smfi.entity

data class Session(
    val id: Long = 0,
    val userId: Long,
    val tokenHash: String,
    val deviceId: String,
    val appVersion: String,
    val createdAt: String,
    val expiresAt: String,
    val absoluteExpiresAt: String,
    val lastRenewedAt: String,
    val rememberMe: Boolean = false,
    val revoked: Boolean = false,
    val revokedReason: String? = null,
)
