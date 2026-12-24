package cl.smfi.repository

import cl.smfi.entity.Role
import cl.smfi.entity.User
import java.sql.ResultSet
import javax.sql.DataSource

class UserRepository(private val dataSource: DataSource) {

    fun findById(id: Long): User? =
        dataSource.query("SELECT * FROM users WHERE id = ?", listOf(id)) { it.toUser() }.firstOrNull()

    fun findByUsername(username: String): User? =
        dataSource.query("SELECT * FROM users WHERE username = ?", listOf(username.lowercase())) { it.toUser() }
            .firstOrNull()

    fun all(): List<User> =
        dataSource.query("SELECT * FROM users ORDER BY username") { it.toUser() }

    fun enabledInspectors(): List<Pair<String, String>> = dataSource.query(
        "SELECT username, full_name FROM users WHERE enabled = TRUE AND role = ? ORDER BY full_name, username",
        listOf(Role.FISCALIZADOR.name),
    ) { it.getString("username") to it.getString("full_name") }

    fun create(username: String, fullName: String, passwordHash: String, role: Role, createdAt: String): User {
        val normalized = username.lowercase()
        dataSource.insertReturningId(
            "INSERT INTO users (username, full_name, password_hash, role, enabled, failed_attempts, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, TRUE, 0, ?, ?)",
            listOf(normalized, fullName, passwordHash, role.name, createdAt, createdAt),
        )
        return checkNotNull(findByUsername(normalized)) { "No se pudo leer la cuenta recién creada" }
    }

    fun registerLoginFailure(id: Long, failedAttempts: Int, lockedUntil: String?, now: String) {
        dataSource.update(
            "UPDATE users SET failed_attempts = ?, locked_until = ?, updated_at = ? WHERE id = ?",
            listOf(failedAttempts, lockedUntil, now, id),
        )
    }

    fun resetLoginFailures(id: Long, now: String) {
        dataSource.update(
            "UPDATE users SET failed_attempts = 0, locked_until = NULL, updated_at = ? WHERE id = ?",
            listOf(now, id),
        )
    }

    fun updatePassword(id: Long, passwordHash: String, now: String) {
        dataSource.update(
            "UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ?",
            listOf(passwordHash, now, id),
        )
    }

    fun setEnabled(id: Long, enabled: Boolean, now: String) {
        dataSource.update(
            "UPDATE users SET enabled = ?, updated_at = ? WHERE id = ?",
            listOf(enabled, now, id),
        )
    }

    fun existsAny(): Boolean =
        dataSource.query("SELECT id FROM users LIMIT 1") { it.getLong("id") }.isNotEmpty()
}

private fun ResultSet.toUser(): User = User(
    id = getLong("id"),
    username = getString("username"),
    fullName = getString("full_name"),
    passwordHash = getString("password_hash"),
    role = Role.parse(getString("role")),
    enabled = getBoolean("enabled"),
    failedAttempts = getInt("failed_attempts"),
    lockedUntil = getString("locked_until"),
    createdAt = getString("created_at"),
    updatedAt = getString("updated_at"),
)
