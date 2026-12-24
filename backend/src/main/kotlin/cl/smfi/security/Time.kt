package cl.smfi.security

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

object Time {
    private val FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    fun now(): String = format(Instant.now())

    fun format(instant: Instant): String = FORMATTER.format(instant)

    fun parse(value: String): Instant = Instant.parse(value)

    fun isPast(value: String?): Boolean = value != null && parse(value).isBefore(Instant.now())

    fun plusMinutes(minutes: Long): String = format(Instant.now().plusSeconds(minutes * 60))

    fun plusHours(hours: Long): String = plusMinutes(hours * 60)

    fun plusDays(days: Long): String = plusHours(days * 24)
}
