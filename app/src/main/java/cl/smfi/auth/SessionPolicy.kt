package cl.smfi.auth

import java.time.Duration
import java.time.Instant

object SessionPolicy {

    fun isExpired(expiresAt: String, now: Instant): Boolean = Instant.parse(expiresAt).isBefore(now)

    fun isPastAbsoluteCap(absoluteExpiresAt: String, now: Instant): Boolean =
        Instant.parse(absoluteExpiresAt).isBefore(now)

    fun canUnlockOffline(expiresAt: String, absoluteExpiresAt: String, now: Instant): Boolean =
        !isExpired(expiresAt, now) && !isPastAbsoluteCap(absoluteExpiresAt, now)

    fun shouldRenew(lastRenewedAt: String, now: Instant): Boolean =
        Instant.parse(lastRenewedAt).plus(Duration.ofDays(1)).isBefore(now)

    fun minutesUntil(until: String, now: Instant): Long =
        Duration.between(now, Instant.parse(until)).toMinutes().coerceAtLeast(0)

    fun hoursUntil(until: String, now: Instant): Long =
        Duration.between(now, Instant.parse(until)).toHours().coerceAtLeast(0)
}
