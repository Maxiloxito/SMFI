package cl.smfi

import cl.smfi.auth.LockManager
import cl.smfi.auth.SernaPassLockout
import cl.smfi.auth.SessionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class AuthPolicyTest {

    private val now: Instant = Instant.parse("2026-01-01T12:00:00Z")

    @Test
    fun `la sesion estandar vence a las 24 horas`() {
        val expiresAt = now.plus(Duration.ofHours(24)).toString()
        val absolute = now.plus(Duration.ofDays(7)).toString()
        assertTrue(SessionPolicy.canUnlockOffline(expiresAt, absolute, now.plus(Duration.ofHours(23))))
        assertFalse(SessionPolicy.canUnlockOffline(expiresAt, absolute, now.plus(Duration.ofHours(25))))
    }

    @Test
    fun `el tope absoluto de siete dias bloquea aunque la ventana se haya renovado`() {
        val absolute = now.plus(Duration.ofDays(7)).toString()
        val expiresAt = absolute
        assertTrue(SessionPolicy.canUnlockOffline(expiresAt, absolute, now.plus(Duration.ofDays(6))))
        assertFalse(SessionPolicy.canUnlockOffline(expiresAt, absolute, now.plus(Duration.ofDays(8))))
    }

    @Test
    fun `la renovacion silenciosa corresponde una vez al dia`() {
        assertFalse(SessionPolicy.shouldRenew(now.toString(), now.plus(Duration.ofHours(23))))
        assertTrue(SessionPolicy.shouldRenew(now.toString(), now.plus(Duration.ofHours(25))))
    }

    @Test
    fun `cinco minutos sin uso bloquean la sesion sin cerrarla`() {
        var clock = 0L
        val lockManager = LockManager(clock = { clock })

        assertFalse(lockManager.isLocked())
        clock += LockManager.DEFAULT_INACTIVITY_MILLIS - 1
        assertFalse(lockManager.isLocked())
        clock += 2
        assertTrue(lockManager.isLocked())

        lockManager.touch()
        assertFalse(lockManager.isLocked())
    }

    @Test
    fun `el bloqueo manual se levanta solo con desbloqueo`() {
        val lockManager = LockManager(clock = { 0L })
        lockManager.lock()
        assertTrue(lockManager.isLocked())
        lockManager.unlock()
        assertFalse(lockManager.isLocked())
    }

    @Test
    fun `cinco intentos fallidos de serna pass bloquean quince minutos`() {
        val lockout = SernaPassLockout()
        var attempts = 0
        var lockedUntil: String? = null
        repeat(4) {
            val (next, lock) = lockout.afterFailure(attempts, lockedUntil, now)
            attempts = next
            lockedUntil = lock
        }
        assertEquals(4, attempts)
        assertEquals(null, lockedUntil)
        assertEquals(1, lockout.check(attempts, lockedUntil, now).attemptsRemaining)

        val (finalAttempts, lock) = lockout.afterFailure(attempts, lockedUntil, now)
        assertEquals(5, finalAttempts)
        assertTrue(lock != null)

        val verdict = lockout.check(finalAttempts, lock, now)
        assertFalse(verdict.allowed)
        assertTrue(verdict.minutesRemaining >= 15)
    }

    @Test
    fun `cumplido el bloqueo el conteo de intentos parte de cero`() {
        val lockout = SernaPassLockout()
        val lockedUntil = now.plus(Duration.ofMinutes(15)).toString()
        val verdict = lockout.check(5, lockedUntil, now.plus(Duration.ofMinutes(16)))
        assertTrue(verdict.allowed)
        assertEquals(5, verdict.attemptsRemaining)

        val (attempts, lock) = lockout.afterFailure(5, lockedUntil, now.plus(Duration.ofMinutes(16)))
        assertEquals(1, attempts)
        assertEquals(null, lock)
    }
}
