package cl.smfi.auth

import cl.smfi.config.AppConfig
import cl.smfi.citation.CitationCipher
import cl.smfi.entity.Role
import cl.smfi.entity.SernaPass
import cl.smfi.entity.Session
import cl.smfi.entity.User
import cl.smfi.error.ApiException
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.conflict
import cl.smfi.error.forbidden
import cl.smfi.error.notFound
import cl.smfi.error.unauthorized
import cl.smfi.repository.AuditPage
import cl.smfi.repository.AuditQuery

import cl.smfi.repository.AuditRepository
import cl.smfi.repository.SernaPassRepository
import cl.smfi.repository.SessionRepository
import cl.smfi.repository.UserRepository
import cl.smfi.security.PasswordHasher
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.temporal.ChronoUnit

data class AuthContext(val user: User, val session: Session)

data class IssuedSession(val token: String, val session: Session, val user: User, val renewed: Boolean = false,
                         val citationArchiveKey: String? = null)

class AuthService(
    private val config: AppConfig,
    private val users: UserRepository,
    private val sessions: SessionRepository,
    private val sernaPass: SernaPassRepository,
    private val audit: AuditRepository,
    private val hasher: PasswordHasher,
    private val citationCipher: CitationCipher,
    private val clock: () -> Instant = Instant::now,
) {
    private fun now(): Instant = clock()
    private fun iso(): String = Time.format(now())


    fun login(username: String, password: String, deviceId: String, appVersion: String, rememberMe: Boolean): IssuedSession {
        val timestamp = iso()
        requireDevice(deviceId)
        val user = users.findByUsername(username)
        if (user == null) {
            audit.append(username.lowercase(), "", "LOGIN_FAILED", objectRef = "cuenta inexistente", result = "FAILURE", deviceId = deviceId, appVersion = appVersion, timestamp = timestamp)
            throw unauthorized(ErrorCode.INVALID_CREDENTIALS, "Usuario o contraseña inválidos.")
        }
        if (!user.enabled) {
            audit.append(user.username, user.role.name, "LOGIN_FAILED", objectRef = "cuenta deshabilitada", result = "FAILURE", deviceId = deviceId, appVersion = appVersion, timestamp = timestamp)
            throw forbidden(ErrorCode.ACCOUNT_DISABLED, "La cuenta está deshabilitada. Contacte al administrador del SMFI.")
        }
        verifyPassword(user, password, deviceId, appVersion, timestamp)
        val issued = issueSession(user, deviceId, appVersion, rememberMe, timestamp)
        audit.append(user.username, user.role.name, "LOGIN", objectRef = if (rememberMe) "sesión extendida" else "sesión estándar", deviceId = deviceId, appVersion = appVersion, timestamp = timestamp)
        return if (user.role == Role.ADMINISTRADOR) issued.copy(citationArchiveKey = citationCipher.archiveKey(user.id, deviceId, user.passwordHash))
            else issued
    }

    fun confirmCitationIdentity(context: AuthContext, password: String): String {
        context.requireRole(Role.ADMINISTRADOR)
        val timestamp = iso()
        val session = context.session
        val user = users.findByUsername(context.user.username) ?: throw unauthorized(ErrorCode.INVALID_CREDENTIALS, "Cuenta no disponible.")
        verifyPassword(user, password, session.deviceId, session.appVersion, timestamp)
        audit.append(user.username, user.role.name, "CITACION_IDENTIDAD_CONFIRMADA", "CITACION",
            deviceId = session.deviceId, appVersion = session.appVersion, timestamp = timestamp)
        return citationCipher.archiveKey(user.id, session.deviceId, user.passwordHash)
    }

    private fun verifyPassword(user: User, password: String, deviceId: String, appVersion: String, timestamp: String) {
        val lockedUntil = user.lockedUntil
        if (lockedUntil != null && Time.parse(lockedUntil).isAfter(now())) {
            audit.append(user.username, user.role.name, "LOGIN_BLOCKED", result = "FAILURE", deviceId = deviceId, appVersion = appVersion, timestamp = timestamp)
            throw ApiException(
                io.ktor.http.HttpStatusCode.Locked,
                ErrorCode.ACCOUNT_LOCKED,
                "La cuenta está bloqueada temporalmente por intentos fallidos.",
                mapOf("lockedUntil" to lockedUntil, "minutesRemaining" to minutesRemaining(lockedUntil)),
            )
        }
        if (!hasher.verify(user.passwordHash, password)) {
            val previous = if (lockedUntil != null) 0 else user.failedAttempts
            val attempts = previous + 1
            val newLock = if (attempts >= config.maxFailedAttempts) Time.format(now().plus(config.lockMinutes.toLong(), ChronoUnit.MINUTES)) else null
            users.registerLoginFailure(user.id, attempts, newLock, timestamp)
            audit.append(user.username, user.role.name, "LOGIN_FAILED", result = "FAILURE", deviceId = deviceId, appVersion = appVersion, timestamp = timestamp)
            throw unauthorized(
                ErrorCode.INVALID_CREDENTIALS,
                "Usuario o contraseña inválidos.",
                buildMap {
                    put("attemptsRemaining", (config.maxFailedAttempts - attempts).coerceAtLeast(0))
                    if (newLock != null) put("lockedUntil", newLock)
                },
            )
        }
        users.resetLoginFailures(user.id, timestamp)
    }

    fun authenticate(token: String): AuthContext {
        val session = sessions.findByTokenHash(Tokens.sha256(token))
            ?: throw unauthorized(ErrorCode.UNAUTHENTICATED, "Sesión no válida. Vuelva a iniciar sesión.")
        if (session.revoked) {
            throw unauthorized(ErrorCode.SESSION_REVOKED, "La sesión fue revocada. Vuelva a iniciar sesión.")
        }
        if (Time.parse(session.expiresAt).isBefore(now())) {
            throw unauthorized(ErrorCode.SESSION_EXPIRED, "La sesión ha expirado. Se requiere conexión para iniciar sesión nuevamente.")
        }
        val user = users.findById(session.userId)
            ?: throw unauthorized(ErrorCode.UNAUTHENTICATED, "Sesión no válida. Vuelva a iniciar sesión.")
        if (!user.enabled) {
            sessions.revokeAllForUser(user.id, "ACCOUNT_DISABLED")
            throw forbidden(ErrorCode.ACCOUNT_DISABLED, "La cuenta está deshabilitada. Contacte al administrador del SMFI.")
        }
        return AuthContext(user, session)
    }

    fun renew(context: AuthContext): IssuedSession {
        val session = context.session
        val timestamp = now()
        val window = sessionWindow(session.createdAt, session.rememberMe, timestamp)
        val mustRenew = Time.parse(session.lastRenewedAt).plus(1, ChronoUnit.DAYS).isBefore(timestamp)
        if (!mustRenew) {
            return IssuedSession("", session, context.user)
        }
        sessions.renew(session.id, window.first, Time.format(timestamp))
        audit.append(context.user.username, context.user.role.name, "SESSION_RENEWED", origin = "ONLINE", deviceId = session.deviceId, appVersion = session.appVersion, timestamp = Time.format(timestamp))
        return IssuedSession("", session.copy(expiresAt = window.first, lastRenewedAt = Time.format(timestamp)), context.user, renewed = true)
    }

    fun logout(context: AuthContext, reason: String) {
        sessions.revoke(context.session.id, reason)
        audit.append(
            context.user.username, context.user.role.name, "LOGOUT",
            objectRef = reason, deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = iso(),
        )
    }


    fun unlockWithSernaPass(token: String, username: String, code: String, deviceId: String): IssuedSession {
        val context = authenticate(token)
        val user = context.user
        val appVersion = context.session.appVersion
        val timestamp = iso()
        if (user.username != username.trim().lowercase() || context.session.deviceId != deviceId) {
            audit.append(user.username, user.role.name, "SERNA_PASS_LOGIN_FAILED", objectRef = "sesión de otra cuenta o dispositivo",
                result = "FAILURE", deviceId = context.session.deviceId, appVersion = appVersion, timestamp = timestamp)
            throw forbidden(ErrorCode.SERNA_PASS_INVALID, "Se requiere una sesión vigente para esa cuenta y dispositivo.")
        }
        val record = sernaPass.findByUserId(user.id)
            ?: throw notFound(ErrorCode.SERNA_PASS_MISSING, "No hay un Serna Pass activo para esa cuenta. Use su contraseña.")
        if (!record.enabled) {
            audit.append(user.username, user.role.name, "SERNA_PASS_LOGIN_FAILED", objectRef = "deshabilitado", result = "FAILURE", deviceId = deviceId, appVersion = appVersion, timestamp = timestamp)
            throw forbidden(ErrorCode.SERNA_PASS_DISABLED, "El Serna Pass está deshabilitado para tu cuenta. Usa contraseña/biometría o reactívalo.")
        }
        val lockedUntil = record.lockedUntil
        if (lockedUntil != null && Time.parse(lockedUntil).isAfter(now())) {
            throw ApiException(
                io.ktor.http.HttpStatusCode.Locked,
                ErrorCode.SERNA_PASS_LOCKED,
                "El Serna Pass está bloqueado temporalmente.",
                mapOf("lockedUntil" to lockedUntil, "minutesRemaining" to minutesRemaining(lockedUntil)),
            )
        }
        if (!hasher.verify(record.codeHash, code)) {
            val previous = if (lockedUntil != null) 0 else record.failedAttempts
            val attempts = previous + 1
            val newLock = if (attempts >= config.maxFailedAttempts) Time.format(now().plus(config.lockMinutes.toLong(), ChronoUnit.MINUTES)) else null
            sernaPass.save(record.copy(failedAttempts = attempts, lockedUntil = newLock, updatedAt = timestamp))
            audit.append(user.username, user.role.name, "SERNA_PASS_LOGIN_FAILED", result = "FAILURE", deviceId = deviceId, appVersion = appVersion, timestamp = timestamp)
            throw unauthorized(
                ErrorCode.SERNA_PASS_INVALID,
                "Serna Pass incorrecto.",
                buildMap {
                    put("attemptsRemaining", (config.maxFailedAttempts - attempts).coerceAtLeast(0))
                    if (newLock != null) put("lockedUntil", newLock)
                },
            )
        }
        sernaPass.save(record.copy(failedAttempts = 0, lockedUntil = null, updatedAt = timestamp))
        val issued = renew(context).copy(token = token)
        audit.append(user.username, user.role.name, "SERNA_PASS_LOGIN", objectRef = "autenticación con Serna Pass", deviceId = deviceId, appVersion = appVersion, timestamp = timestamp)
        return issued
    }


    fun createSernaPass(context: AuthContext, password: String, code: String, confirmation: String) {
        requirePassword(context, password)
        val timestamp = iso()
        val existing = sernaPass.findByUserId(context.user.id)
        validateNewCode(code, confirmation, existing, reuseGuard = true)
        sernaPass.save(
            SernaPass(
                userId = context.user.id,
                codeHash = hasher.hash(code),
                enabled = true,
                failedAttempts = 0,
                lockedUntil = null,
                previousCodeHash = existing?.previousCodeHash,
                reuseBlockedUntil = existing?.reuseBlockedUntil,
                createdAt = existing?.createdAt ?: timestamp,
                updatedAt = timestamp,
            ),
        )
        audit.append(context.user.username, context.user.role.name, "SERNA_PASS_CREATED", deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp)
    }


    fun changeSernaPass(context: AuthContext, password: String, code: String, confirmation: String): IssuedSession {
        requirePassword(context, password)
        val timestamp = now()
        val existing = sernaPass.findByUserId(context.user.id)
            ?: throw notFound(ErrorCode.SERNA_PASS_MISSING, "No hay un Serna Pass activo. Créelo desde Configuración de seguridad.")
        validateNewCode(code, confirmation, existing, reuseGuard = false)
        sernaPass.save(
            existing.copy(
                codeHash = hasher.hash(code),
                enabled = true,
                failedAttempts = 0,
                lockedUntil = null,
                previousCodeHash = existing.codeHash,
                updatedAt = Time.format(timestamp),
            ),
        )
        sessions.revokeAllForUserExcept(context.user.id, context.session.id, "SERNA_PASS_ROTATED")
        sessions.revoke(context.session.id, "SERNA_PASS_ROTATED")
        val issued = issueSession(context.user, context.session.deviceId, context.session.appVersion, context.session.rememberMe, Time.format(timestamp))
        audit.append(context.user.username, context.user.role.name, "SERNA_PASS_UPDATED", deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = Time.format(timestamp))
        return issued
    }


    fun disableSernaPass(context: AuthContext, password: String) {
        requirePassword(context, password)
        val timestamp = iso()
        val existing = sernaPass.findByUserId(context.user.id)
            ?: throw notFound(ErrorCode.SERNA_PASS_MISSING, "No hay un Serna Pass activo para deshabilitar.")
        sernaPass.save(
            existing.copy(
                enabled = false,
                failedAttempts = 0,
                lockedUntil = null,
                previousCodeHash = existing.codeHash,
                reuseBlockedUntil = Time.format(now().plus(config.sernaPassReuseCooldownHours.toLong(), ChronoUnit.HOURS)),
                updatedAt = timestamp,
            ),
        )
        audit.append(context.user.username, context.user.role.name, "SERNA_PASS_DISABLED", deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp)
    }


    fun createUser(admin: AuthContext, username: String, fullName: String, password: String, role: Role): User {
        admin.requireRole(Role.ADMINISTRADOR)
        if (username.length < 3 || !username.all { it.isLetterOrDigit() || it in "._-" }) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "El usuario debe tener al menos 3 caracteres (letras, números, punto, guion o guion bajo).")
        }
        if (password.length < MIN_PASSWORD_LENGTH) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La contraseña debe tener al menos $MIN_PASSWORD_LENGTH caracteres.")
        }
        if (users.findByUsername(username) != null) {
            throw conflict(ErrorCode.USERNAME_TAKEN, "Ya existe una cuenta con ese usuario.")
        }
        val timestamp = iso()
        val created = users.create(username, fullName, hasher.hash(password), role, timestamp)
        audit.append(created.username, created.role.name, "USER_CREATED", module = "CUENTAS", objectRef = "alta por ${admin.user.username}", deviceId = admin.session.deviceId, appVersion = admin.session.appVersion, timestamp = timestamp)
        return created
    }

    fun listUsers(admin: AuthContext): List<User> {
        admin.requireRole(Role.ADMINISTRADOR)
        return users.all()
    }

    fun setUserEnabled(admin: AuthContext, userId: Long, enabled: Boolean): User {
        admin.requireRole(Role.ADMINISTRADOR)
        val target = users.findById(userId) ?: throw notFound(ErrorCode.USER_NOT_FOUND, "La cuenta no existe.")
        val timestamp = iso()
        users.setEnabled(userId, enabled, timestamp)
        if (enabled) {
            users.resetLoginFailures(userId, timestamp)
        } else {
            sessions.revokeAllForUser(userId, "ACCOUNT_DISABLED")
            sernaPass.findByUserId(userId)?.let {
                sernaPass.save(it.copy(enabled = false, updatedAt = timestamp))
            }
        }
        audit.append(target.username, target.role.name, if (enabled) "USER_ENABLED" else "USER_DISABLED", module = "CUENTAS", objectRef = "por ${admin.user.username}", deviceId = admin.session.deviceId, appVersion = admin.session.appVersion, timestamp = timestamp)
        return checkNotNull(users.findById(userId))
    }

    fun changePassword(context: AuthContext, currentPassword: String?, newPassword: String): IssuedSession {
        val admin = context.user.role == Role.ADMINISTRADOR
        if (currentPassword == null && !admin) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "Debe indicar su contraseña actual.")
        }
        if (currentPassword != null && !hasher.verify(context.user.passwordHash, currentPassword)) {
            throw unauthorized(ErrorCode.REAUTH_FAILED, "Reautenticación fallida. Intente nuevamente.")
        }
        if (newPassword.length < MIN_PASSWORD_LENGTH) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La contraseña debe tener al menos $MIN_PASSWORD_LENGTH caracteres.")
        }
        val timestamp = now()
        users.updatePassword(context.user.id, hasher.hash(newPassword), Time.format(timestamp))
        sessions.revokeAllForUserExcept(context.user.id, context.session.id, "PASSWORD_CHANGED")
        sessions.revoke(context.session.id, "PASSWORD_CHANGED")
        val issued = issueSession(context.user, context.session.deviceId, context.session.appVersion, context.session.rememberMe, Time.format(timestamp))
        audit.append(context.user.username, context.user.role.name, "PASSWORD_CHANGED", module = "CUENTAS", deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = Time.format(timestamp))
        return issued
    }

    internal fun searchAudit(context: AuthContext, query: AuditQuery): AuditPage {
        val page = audit.search(query)
        val filters = listOfNotNull(
            query.from?.let { "desde=$it" },
            query.to?.let { "hasta=$it" },
            query.user?.let { "usuario=$it" },
            query.action?.let { "acción=$it" },
            query.module?.let { "módulo=$it" },
            query.result?.let { "resultado=$it" },
            query.objectRef?.let { "objeto=$it" },
        ).joinToString(", ")
        audit.append(
            context.user.username, context.user.role.name, "AUDIT_SEARCHED", module = "AUDITORIA",
            objectRef = "página=${page.page} resultados=${page.total} filtros[$filters]".take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = iso(),
            detailsJson = buildJsonObject {
                put("filters", buildJsonObject {
                    query.from?.let { put("from", it) }
                    query.to?.let { put("to", it) }
                    query.user?.let { put("user", it) }
                    query.action?.let { put("action", it) }
                    query.module?.let { put("module", it) }
                    query.result?.let { put("result", it) }
                    query.objectRef?.let { put("objectRef", it) }
                    put("sort", if (query.ascending) "asc" else "desc")
                })
                put("page", page.page)
                put("count", page.total)
                put("source", "ONLINE")
            }.toString(),
        )
        return page
    }

    internal fun auditEvent(context: AuthContext, id: Long): cl.smfi.entity.AuditEvent {
        val event = audit.findById(id)
        audit.append(
            context.user.username, context.user.role.name, "AUDIT_EVENT_VIEWED", module = "AUDITORIA",
            objectRef = "evento $id", result = if (event == null) "FAILURE" else "SUCCESS",
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = iso(),
        )
        return event ?: throw notFound("AUDIT_EVENT_NOT_FOUND", "El evento de auditoría no existe.")
    }

    fun auditTrail(context: AuthContext, limit: Int): List<cl.smfi.entity.AuditEvent> {
        return audit.forUser(context.user.username, limit.coerceIn(1, 500))
    }


    private fun requireDevice(deviceId: String) {
        if (deviceId.isBlank()) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "Debe indicar el identificador del dispositivo.", mapOf("field" to "deviceId"))
        }
        if (deviceId.length > MAX_DEVICE_ID) {
            throw badRequest(
                ErrorCode.VALIDATION_ERROR,
                "El identificador del dispositivo no puede superar $MAX_DEVICE_ID caracteres.",
                mapOf("field" to "deviceId"),
            )
        }
    }

    private fun requirePassword(context: AuthContext, password: String) {
        if (!hasher.verify(context.user.passwordHash, password)) {
            audit.append(context.user.username, context.user.role.name, "REAUTH_FAILED", deviceId = context.session.deviceId, appVersion = context.session.appVersion, result = "FAILURE", timestamp = iso())
            throw unauthorized(ErrorCode.REAUTH_FAILED, "Reautenticación fallida. Intente nuevamente.")
        }
    }

    private fun validateNewCode(code: String, confirmation: String, existing: SernaPass?, reuseGuard: Boolean) {
        SernaPassPolicy.weakness(code)?.let { throw badRequest(ErrorCode.SERNA_PASS_WEAK, it) }
        if (code != confirmation) {
            throw badRequest(ErrorCode.SERNA_PASS_MISMATCH, "Los códigos no coinciden. Vuelva a ingresarlo.")
        }
        if (existing != null) {
            if (existing.enabled && hasher.verify(existing.codeHash, code)) {
                throw conflict(ErrorCode.SERNA_PASS_REUSE, "Ese código ya está activo en tu cuenta. Elige uno distinto.")
            }
            val blockedUntil = existing.reuseBlockedUntil
            val previous = existing.previousCodeHash
            if (reuseGuard && blockedUntil != null && previous != null &&
                Time.parse(blockedUntil).isAfter(now()) && hasher.verify(previous, code)
            ) {
                throw conflict(
                    ErrorCode.SERNA_PASS_REUSE_BLOCKED,
                    "El código anterior no puede reutilizarse por 24 horas. Elige uno distinto.",
                    mapOf("reuseBlockedUntil" to blockedUntil),
                )
            }
        }
    }

    private fun issueSession(user: User, deviceId: String, appVersion: String, rememberMe: Boolean, timestamp: String): IssuedSession {
        val token = Tokens.newToken()
        val window = sessionWindow(timestamp, rememberMe, now())
        val session = sessions.insert(
            Session(
                userId = user.id,
                tokenHash = Tokens.sha256(token),
                deviceId = deviceId,
                appVersion = appVersion,
                createdAt = timestamp,
                expiresAt = window.first,
                absoluteExpiresAt = window.second,
                lastRenewedAt = timestamp,
                rememberMe = rememberMe,
            ),
        )
        return IssuedSession(token, session, user)
    }

    private fun sessionWindow(createdAt: String, rememberMe: Boolean, from: Instant): Pair<String, String> {
        val absolute = Time.parse(createdAt).plus(config.sessionExtendedDays.toLong(), ChronoUnit.DAYS)
        val requested = if (rememberMe) {
            absolute
        } else {
            from.plus(config.sessionHours.toLong(), ChronoUnit.HOURS)
        }
        return Time.format(minOf(requested, absolute)) to Time.format(absolute)
    }

    private fun minutesRemaining(until: String): Long =
        java.time.Duration.between(now(), Time.parse(until)).toMinutes().coerceAtLeast(0)

    private companion object {
        const val MIN_PASSWORD_LENGTH = 12

        const val MAX_DEVICE_ID = 64
    }
}
