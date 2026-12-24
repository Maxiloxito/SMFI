package cl.smfi.entity

enum class Role {
    FISCALIZADOR,
    CERTIFICADOR,
    ADMINISTRADOR;

    companion object {
        fun parse(value: String): Role = entries.firstOrNull { it.name == value.uppercase() }
            ?: throw IllegalArgumentException("Rol desconocido: $value")
    }
}

data class User(
    val id: Long = 0,
    val username: String,
    val fullName: String,
    val passwordHash: String,
    val role: Role = Role.FISCALIZADOR,
    val enabled: Boolean = true,
    val failedAttempts: Int = 0,
    val lockedUntil: String? = null,
    val createdAt: String,
    val updatedAt: String? = null,
)
