package cl.smfi.repository

import cl.smfi.entity.SernaPass
import java.sql.ResultSet
import javax.sql.DataSource

class SernaPassRepository(private val dataSource: DataSource) {

    fun findByUserId(userId: Long): SernaPass? =
        dataSource.query("SELECT * FROM serna_pass WHERE user_id = ?", listOf(userId)) { it.toSernaPass() }
            .firstOrNull()

    fun save(record: SernaPass): SernaPass {
        if (findByUserId(record.userId) == null) {
            dataSource.insertReturningId(
                "INSERT INTO serna_pass (user_id, code_hash, enabled, failed_attempts, locked_until, " +
                    "previous_code_hash, reuse_blocked_until, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    record.userId, record.codeHash, record.enabled, record.failedAttempts, record.lockedUntil,
                    record.previousCodeHash, record.reuseBlockedUntil, record.createdAt, record.updatedAt,
                ),
            )
        } else {
            dataSource.update(
                "UPDATE serna_pass SET code_hash = ?, enabled = ?, failed_attempts = ?, locked_until = ?, " +
                    "previous_code_hash = ?, reuse_blocked_until = ?, updated_at = ? WHERE user_id = ?",
                listOf(
                    record.codeHash, record.enabled, record.failedAttempts, record.lockedUntil,
                    record.previousCodeHash, record.reuseBlockedUntil, record.updatedAt, record.userId,
                ),
            )
        }
        return checkNotNull(findByUserId(record.userId)) { "No se pudo leer el Serna Pass guardado" }
    }
}

private fun ResultSet.toSernaPass(): SernaPass = SernaPass(
    id = getLong("id"),
    userId = getLong("user_id"),
    codeHash = getString("code_hash"),
    enabled = getBoolean("enabled"),
    failedAttempts = getInt("failed_attempts"),
    lockedUntil = getString("locked_until"),
    previousCodeHash = getString("previous_code_hash"),
    reuseBlockedUntil = getString("reuse_blocked_until"),
    createdAt = getString("created_at"),
    updatedAt = getString("updated_at"),
)
