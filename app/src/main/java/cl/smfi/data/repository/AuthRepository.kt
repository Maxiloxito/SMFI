package cl.smfi.data.repository

import androidx.room.withTransaction
import cl.smfi.auth.BiometricOutcome
import cl.smfi.auth.SernaPassLockout
import cl.smfi.auth.SessionPolicy
import cl.smfi.data.api.ApiFailure
import cl.smfi.data.api.AuthApi
import cl.smfi.data.api.SessionDto
import cl.smfi.data.crypto.CodeHasher
import cl.smfi.data.crypto.KeystoreCipher
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.db.LocalSernaPassEntity
import cl.smfi.data.db.CatalogDetailEntity
import cl.smfi.data.db.LocalSessionEntity
import cl.smfi.data.db.PendingRevocationEntity
import cl.smfi.data.db.SmfiDatabase
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

data class LocalSession(
    val token: String,
    val userId: Long,
    val username: String,
    val fullName: String,
    val role: String,
    val deviceId: String,
    val createdAt: String,
    val expiresAt: String,
    val absoluteExpiresAt: String,
    val lastRenewedAt: String,
    val rememberMe: Boolean,
    val locked: Boolean,
)

sealed interface AuthState {
    data object NoSession : AuthState

    data class Locked(val session: LocalSession) : AuthState

    data class Authenticated(val session: LocalSession) : AuthState

    data class Rejected(val code: String, val message: String) : AuthState
}

class AuthRepository(
    private val api: AuthApi,
    private val database: SmfiDatabase,
    private val cipher: KeystoreCipher,
    private val hasher: CodeHasher,
    private val deviceId: String,
    private val lockout: SernaPassLockout = SernaPassLockout(),
    private val clock: () -> Instant = Instant::now,
) {

    suspend fun currentSession(): LocalSession? = database.sessionDao().current()?.toDomain()

    suspend fun localSernaPass(): LocalSernaPassEntity? =
        database.sessionDao().current()?.let { database.sernaPassDao().find(it.userId) }

    suspend fun pendingRevocationCount(): Int = database.pendingRevocationDao().count()

    internal suspend fun completeBiometric(expected: LocalSession, outcome: BiometricOutcome, online: Boolean): AuthState {
        val session = currentSession()
        val now = clock()
        var serverRejectedSession = false
        val verified = when {
            outcome != BiometricOutcome.MATCHED -> AuthState.Rejected(outcome.name, outcome.message)
            session == null || !session.matchesBiometricSession(expected) -> biometricSessionChanged()
            !SessionPolicy.canUnlockOffline(session.expiresAt, session.absoluteExpiresAt, now) -> biometricSessionExpired()
            !online -> AuthState.Authenticated(session)
            else -> try {
                val renew = api.renew(session.token)
                AuthState.Authenticated(session.copy(
                    expiresAt = renew.expiresAt,
                    absoluteExpiresAt = renew.absoluteExpiresAt,
                    lastRenewedAt = if (renew.renewed) now.toString() else session.lastRenewedAt,
                ))
            } catch (failure: ApiFailure) {
                if (failure.isConnectionProblem) AuthState.Authenticated(session) else {
                    serverRejectedSession = failure.requiresFullLogin
                    AuthState.Rejected(failure.code, failure.message)
                }
            }
        }

        return database.withTransaction {
            val current = currentSession()
            val result = if (verified is AuthState.Authenticated) {
                when {
                    current?.matchesBiometricSession(expected) != true -> biometricSessionChanged()
                    !SessionPolicy.canUnlockOffline(verified.session.expiresAt, verified.session.absoluteExpiresAt, clock()) -> biometricSessionExpired()
                    else -> AuthState.Authenticated(verified.session.copy(locked = false)).also { store(it.session) }
                }
            } else verified
            if (serverRejectedSession && current?.matchesBiometricSession(expected) == true) forgetSession()
            if (expected.deviceId == deviceId) {
                val code = (result as? AuthState.Rejected)?.code ?: outcome.name
                database.auditLogDao().insert(AuditLogEntity(
                    eventId = UUID.randomUUID().toString(), userId = expected.userId, deviceId = deviceId,
                    eventType = if (result is AuthState.Authenticated) "BIOMETRIC_UNLOCK" else "BIOMETRIC_UNLOCK_FAILURE",
                    entityType = "SESION", entityId = null,
                    detailsJson = Json.encodeToString(mapOf("resultado" to code)), timestamp = now.toString(),
                ))
            }
            result
        }
    }

    private fun LocalSession.matchesBiometricSession(expected: LocalSession): Boolean =
        locked && deviceId == this@AuthRepository.deviceId && deviceId == expected.deviceId &&
            userId == expected.userId && token == expected.token

    private fun biometricSessionChanged() = AuthState.Rejected(
        "BIOMETRIC_SESSION_CHANGED", "La sesión cambió. Vuelve a iniciar sesión.",
    )

    private fun biometricSessionExpired() = AuthState.Rejected(
        "SESSION_EXPIRED", "La sesión venció. Inicia sesión con conexión.",
    )

    suspend fun loginOnline(username: String, password: String, rememberMe: Boolean): AuthState {
        val previousUserId = currentSession()?.userId
        val dto = api.login(username.trim(), password, rememberMe, deviceId)
        persist(dto)
        if (previousUserId != null && previousUserId != dto.user.id) {
            database.sernaPassDao().delete(previousUserId)
            database.auditLogDao().clearSynced(previousUserId, deviceId)
        }
        return AuthState.Authenticated(checkNotNull(currentSession()))
    }

    suspend fun silentRenew(): AuthState {
        val session = currentSession() ?: return AuthState.NoSession
        val now = clock()
        if (!SessionPolicy.canUnlockOffline(session.expiresAt, session.absoluteExpiresAt, now)) {
            return AuthState.Rejected("SESSION_EXPIRED", "La sesión ha expirado. Se requiere conexión para iniciar sesión nuevamente")
        }
        if (!SessionPolicy.shouldRenew(session.lastRenewedAt, now)) {
            return AuthState.Locked(session)
        }
        return try {
            val renew = api.renew(session.token)
            val updated = session.copy(expiresAt = renew.expiresAt, absoluteExpiresAt = renew.absoluteExpiresAt, lastRenewedAt = now.toString())
            store(updated)
            AuthState.Locked(updated)
        } catch (failure: ApiFailure) {
            if (failure.isConnectionProblem) AuthState.Locked(session)
            else {
                if (failure.requiresFullLogin) database.withTransaction {
                    if (currentSession()?.token == session.token) forgetSession()
                }
                AuthState.Rejected(failure.code, failure.message)
            }
        }
    }

    suspend fun unlockWithSernaPass(username: String, code: String): AuthState {
        val now = clock()
        val session = currentSession()
            ?: return AuthState.Rejected("SESSION_MISSING", "Se requiere autenticación institucional completa")
        if (session.username != username.trim().lowercase()) {
            return AuthState.Rejected("SESSION_OTHER_USER", "Se requiere autenticación institucional completa")
        }
        if (!SessionPolicy.canUnlockOffline(session.expiresAt, session.absoluteExpiresAt, now)) {
            return AuthState.Rejected("SESSION_EXPIRED", "La sesión ha expirado. Se requiere conexión para iniciar sesión nuevamente")
        }
        verifyLocalSernaPass(session, code, now)?.let {
            auditSession(session, "SERNA_PASS_UNLOCK_FAILURE", it.code)
            return it
        }

        return try {
            val renew = api.renew(session.token)
            val updated = session.copy(
                expiresAt = renew.expiresAt,
                absoluteExpiresAt = renew.absoluteExpiresAt,
                lastRenewedAt = now.toString(),
                locked = false,
            )
            store(updated)
            AuthState.Authenticated(updated)
        } catch (failure: ApiFailure) {
            if (failure.isConnectionProblem) {
                val unlocked = session.copy(locked = false)
                database.withTransaction {
                    store(unlocked)
                    auditSession(session, "SERNA_PASS_UNLOCK", "UNLOCKED_OFFLINE")
                }
                AuthState.Authenticated(unlocked)
            } else {
                AuthState.Rejected(failure.code, failure.message)
            }
        }
    }

    internal suspend fun confirmOfflineIdentity(request: LocalSession, code: String): String {
        val current = currentSession()
        val now = clock()
        require(current != null && !current.locked && current.userId == request.userId && current.deviceId == request.deviceId &&
            current.createdAt == request.createdAt && current.role == "ADMINISTRADOR" &&
            SessionPolicy.canUnlockOffline(current.expiresAt, current.absoluteExpiresAt, now)) { "La sesión ya no está disponible." }
        verifyLocalSernaPass(current, code, now)?.let { throw IllegalArgumentException(it.message) }
        val cached = database.catalogDetailDao().value(current.userId, current.deviceId, "CITATION_IDENTITY", 0L)
        requireNotNull(cached) { "Inicia sesión con tu contraseña institucional una vez para autorizar acciones sin conexión." }
        return cipher.decrypt(cached, citationIdentityScope(current.userId, current.deviceId))
    }

    internal suspend fun rememberCitationArchiveKey(request: LocalSession, key: String) {
        val current = currentSession()
        require(current != null && !current.locked && current.userId == request.userId &&
            current.deviceId == request.deviceId && current.createdAt == request.createdAt && current.role == "ADMINISTRADOR")
        storeCitationArchiveKey(current.userId, current.deviceId, key)
    }

    private suspend fun storeCitationArchiveKey(userId: Long, deviceId: String, key: String) {
        database.catalogDetailDao().put(CatalogDetailEntity(userId, deviceId, "CITATION_IDENTITY", 0L,
            cipher.encrypt(key, citationIdentityScope(userId, deviceId))))
    }

    private fun citationIdentityScope(userId: Long, deviceId: String) = "citation-identity/$userId/$deviceId"

    private suspend fun verifyLocalSernaPass(session: LocalSession, code: String, now: Instant): AuthState.Rejected? {
        val record = database.sernaPassDao().find(session.userId)
            ?: return AuthState.Rejected("SERNA_PASS_MISSING", "Este dispositivo no tiene un Serna Pass para tu cuenta. Usa usuario y contraseña.")
        if (!record.enabled) {
            return AuthState.Rejected("SERNA_PASS_DISABLED", "El Serna Pass está deshabilitado para tu cuenta. Usa contraseña/biometría o reactívalo.")
        }
        val verdict = lockout.check(record.failedAttempts, record.lockedUntil, now)
        if (!verdict.allowed) return AuthState.Rejected("SERNA_PASS_LOCKED", verdict.message ?: "Serna Pass bloqueado.")

        val valid = hasher.verify(cipher.decrypt(record.codeHashEncrypted), code)
        if (!valid) {
            val (attempts, lock) = lockout.afterFailure(record.failedAttempts, record.lockedUntil, now)
            database.sernaPassDao().upsert(record.copy(failedAttempts = attempts, lockedUntil = lock, updatedAt = now.toString()))
            val remaining = lockout.check(attempts, lock, now).attemptsRemaining
            return AuthState.Rejected("SERNA_PASS_INVALID", "Serna Pass incorrecto. Intentos restantes: $remaining")
        }
        database.sernaPassDao().upsert(record.copy(failedAttempts = 0, lockedUntil = null, updatedAt = now.toString()))
        return null
    }

    suspend fun lockLocalSession(expectedToken: String? = null) {
        database.withTransaction {
            if (expectedToken == null || currentSession()?.token == expectedToken) database.sessionDao().setLocked(true)
        }
    }

    suspend fun logout(): AuthState {
        val session = currentSession() ?: return AuthState.NoSession
        val revoked = try {
            api.logout(session.token)
            true
        } catch (failure: ApiFailure) {
            failure.code in terminalRevocationCodes
        }
        database.withTransaction {
            if (!revoked) {
                database.pendingRevocationDao().insert(PendingRevocationEntity(
                    tokenEncrypted = cipher.encrypt(session.token),
                    deviceId = session.deviceId,
                    createdAt = clock().toString(),
                ))
                auditSession(session, "CLIENT_SESSION_LOGOUT", "REVOCATION_PENDING")
            }
            database.auditLogDao().clearSynced(session.userId, session.deviceId)
            if (currentSession()?.token == session.token) forgetSession()
        }
        return AuthState.Rejected(
            if (revoked) "LOGOUT" else "LOGOUT_DEFERRED",
            if (revoked) "Sesión cerrada." else "Sesión cerrada sin conexión: la revocación se enviará al recuperar la red.",
        )
    }

    private suspend fun auditSession(session: LocalSession, action: String, result: String) {
        database.auditLogDao().insert(AuditLogEntity(
            eventId = UUID.randomUUID().toString(), userId = session.userId, deviceId = session.deviceId,
            eventType = action, entityType = "SESION", entityId = null,
            detailsJson = Json.encodeToString(mapOf("resultado" to result)), timestamp = clock().toString(),
        ))
    }

    suspend fun flushPendingRevocations() {
        for (pending in database.pendingRevocationDao().all()) {
            try {
                api.logout(cipher.decrypt(pending.tokenEncrypted))
                database.pendingRevocationDao().delete(pending.id)
            } catch (failure: ApiFailure) {
                if (failure.code !in terminalRevocationCodes) return
                database.pendingRevocationDao().delete(pending.id)
            }
        }
    }

    private val terminalRevocationCodes = setOf("SESSION_EXPIRED", "SESSION_REVOKED")


    suspend fun createSernaPass(password: String, code: String, confirmation: String) {
        val session = requireSession()
        api.createSernaPass(session.token, password, code, confirmation)
        val now = clock().toString()
        database.sernaPassDao().upsert(
            LocalSernaPassEntity(
                userId = session.userId,
                codeHashEncrypted = cipher.encrypt(hasher.hash(code)),
                enabled = true,
                failedAttempts = 0,
                lockedUntil = null,
                reuseBlockedUntil = null,
                updatedAt = now,
            ),
        )
    }

    suspend fun changeSernaPass(password: String, code: String, confirmation: String) {
        val session = requireSession()
        val rotated = api.changeSernaPass(session.token, password, code, confirmation)
        persist(rotated)
        val now = clock().toString()
        database.sernaPassDao().upsert(
            LocalSernaPassEntity(
                userId = rotated.user.id,
                codeHashEncrypted = cipher.encrypt(hasher.hash(code)),
                enabled = true,
                failedAttempts = 0,
                lockedUntil = null,
                reuseBlockedUntil = null,
                updatedAt = now,
            ),
        )
    }

    suspend fun disableSernaPass(password: String) {
        val session = requireSession()
        api.disableSernaPass(session.token, password)
        val blockedUntil = clock().plus(24, ChronoUnit.HOURS).toString()
        database.sernaPassDao().setEnabled(session.userId, enabled = false, reuseBlockedUntil = blockedUntil, now = clock().toString())
    }


    private suspend fun requireSession(): LocalSession =
        currentSession() ?: throw ApiFailure("UNAUTHENTICATED", "La sesión no está disponible. Vuelva a iniciar sesión.")

    private suspend fun persist(dto: SessionDto) {
        store(
            LocalSession(
                token = dto.token,
                userId = dto.user.id,
                username = dto.user.username,
                fullName = dto.user.fullName,
                role = dto.user.role,
                deviceId = deviceId,
                createdAt = clock().toString(),
                expiresAt = dto.expiresAt,
                absoluteExpiresAt = dto.absoluteExpiresAt,
                lastRenewedAt = clock().toString(),
                rememberMe = dto.rememberMe,
                locked = false,
            ),
        )
        if (dto.user.role == "ADMINISTRADOR") dto.citationArchiveKey?.let { storeCitationArchiveKey(dto.user.id, deviceId, it) }
    }

    private suspend fun store(session: LocalSession) {
        database.sessionDao().upsert(session.toEntity())
    }

    private suspend fun forgetSession() {
        database.sessionDao().clear()
    }

    private fun LocalSessionEntity.toDomain(): LocalSession = LocalSession(
        token = cipher.decrypt(tokenEncrypted),
        userId = userId,
        username = username,
        fullName = fullName,
        role = role,
        deviceId = deviceId,
        createdAt = createdAt,
        expiresAt = expiresAt,
        absoluteExpiresAt = absoluteExpiresAt,
        lastRenewedAt = lastRenewedAt,
        rememberMe = rememberMe,
        locked = locked,
    )

    private fun LocalSession.toEntity(): LocalSessionEntity = LocalSessionEntity(
        tokenEncrypted = cipher.encrypt(token),
        userId = userId,
        username = username,
        fullName = fullName,
        role = role,
        deviceId = deviceId,
        createdAt = createdAt,
        expiresAt = expiresAt,
        absoluteExpiresAt = absoluteExpiresAt,
        lastRenewedAt = lastRenewedAt,
        rememberMe = rememberMe,
        locked = locked,
    )
}
