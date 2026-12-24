package cl.smfi.entity

data class SernaPass(
    val id: Long = 0,
    val userId: Long,
    val codeHash: String,
    val enabled: Boolean = true,
    val failedAttempts: Int = 0,
    val lockedUntil: String? = null,
    val previousCodeHash: String? = null,
    val reuseBlockedUntil: String? = null,
    val createdAt: String,
    val updatedAt: String? = null,
)
