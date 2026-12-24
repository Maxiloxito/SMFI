package cl.smfi.repository

import cl.smfi.entity.Session
import java.sql.ResultSet
import javax.sql.DataSource

class SessionRepository(private val dataSource: DataSource) {

    fun insert(session: Session): Session {
        val id = dataSource.insertReturningId(
            "INSERT INTO sessions (user_id, token_hash, device_id, app_version, created_at, expires_at, " +
                "absolute_expires_at, last_renewed_at, remember_me, revoked) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)",
            listOf(
                session.userId, session.tokenHash, session.deviceId, session.appVersion,
                session.createdAt, session.expiresAt, session.absoluteExpiresAt, session.lastRenewedAt,
                session.rememberMe,
            ),
        )
        return checkNotNull(findById(id)) { "No se pudo leer la sesión recién creada" }
    }

    fun findById(id: Long): Session? =
        dataSource.query("SELECT * FROM sessions WHERE id = ?", listOf(id)) { it.toSession() }.firstOrNull()

    fun findByTokenHash(tokenHash: String): Session? =
        dataSource.query("SELECT * FROM sessions WHERE token_hash = ?", listOf(tokenHash)) { it.toSession() }
            .firstOrNull()

    fun renew(id: Long, expiresAt: String, lastRenewedAt: String) {
        dataSource.update(
            "UPDATE sessions SET expires_at = ?, last_renewed_at = ? WHERE id = ?",
            listOf(expiresAt, lastRenewedAt, id),
        )
    }

    fun revoke(id: Long, reason: String) {
        dataSource.update(
            "UPDATE sessions SET revoked = TRUE, revoked_reason = ? WHERE id = ?",
            listOf(reason, id),
        )
    }

    fun revokeAllForUser(userId: Long, reason: String) {
        dataSource.update(
            "UPDATE sessions SET revoked = TRUE, revoked_reason = ? WHERE user_id = ? AND revoked = FALSE",
            listOf(reason, userId),
        )
    }

    fun revokeAllForUserExcept(userId: Long, keepSessionId: Long, reason: String) {
        dataSource.update(
            "UPDATE sessions SET revoked = TRUE, revoked_reason = ? WHERE user_id = ? AND revoked = FALSE AND id <> ?",
            listOf(reason, userId, keepSessionId),
        )
    }

    fun activeForUser(userId: Long): List<Session> =
        dataSource.query(
            "SELECT * FROM sessions WHERE user_id = ? AND revoked = FALSE ORDER BY created_at DESC",
            listOf(userId),
        ) { it.toSession() }
}

private fun ResultSet.toSession(): Session = Session(
    id = getLong("id"),
    userId = getLong("user_id"),
    tokenHash = getString("token_hash"),
    deviceId = getString("device_id"),
    appVersion = getString("app_version"),
    createdAt = getString("created_at"),
    expiresAt = getString("expires_at"),
    absoluteExpiresAt = getString("absolute_expires_at"),
    lastRenewedAt = getString("last_renewed_at"),
    rememberMe = getBoolean("remember_me"),
    revoked = getBoolean("revoked"),
    revokedReason = getString("revoked_reason"),
)
