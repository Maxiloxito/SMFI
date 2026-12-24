package cl.smfi.auth

import java.time.Instant
import java.time.temporal.ChronoUnit

class SernaPassLockout(
    private val maxAttempts: Int = 5,
    private val lockMinutes: Long = 15,
) {
    data class Verdict(val allowed: Boolean, val message: String?, val minutesRemaining: Long = 0, val attemptsRemaining: Int = 0)

    fun check(failedAttempts: Int, lockedUntil: String?, now: Instant): Verdict {
        if (lockedUntil != null && Instant.parse(lockedUntil).isAfter(now)) {
            val minutes = java.time.Duration.between(now, Instant.parse(lockedUntil)).toMinutes() + 1
            return Verdict(
                allowed = false,
                message = "El Serna Pass está bloqueado. Intenta nuevamente en $minutes minuto(s).",
                minutesRemaining = minutes,
            )
        }
        val effective = if (lockedUntil != null) 0 else failedAttempts
        return Verdict(allowed = true, message = null, attemptsRemaining = (maxAttempts - effective).coerceAtLeast(0))
    }

    fun afterFailure(failedAttempts: Int, lockedUntil: String?, now: Instant): Pair<Int, String?> {
        val effective = if (lockedUntil != null && Instant.parse(lockedUntil).isBefore(now)) 0 else failedAttempts
        val attempts = effective + 1
        val lock = if (attempts >= maxAttempts) Instant.parse(now.toString()).plus(lockMinutes, ChronoUnit.MINUTES).toString() else null
        return attempts to lock
    }

    fun reset(): Pair<Int, String?> = 0 to null
}
