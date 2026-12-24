package cl.smfi.catalog

import cl.smfi.entity.ClosureStatus
import cl.smfi.security.Time
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

object ClosureRules {

    const val CATALOG = "VEDAS"

    val statuses: List<String> = ClosureStatus.entries.map { it.name }

    val sortableColumns: List<String> = listOf("species", "startsAt", "endsAt", "status")

    fun parseInstant(value: String): Instant? {
        val text = value.trim()
        if (text.isEmpty()) return null
        return runCatching { Instant.parse(text) }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(text).toInstant() }.getOrNull()
            ?: runCatching { LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant() }.getOrNull()
    }

    fun toUtc(value: String): String? = parseInstant(value)?.let { Time.format(it) }

    fun effectiveStatus(archived: Boolean, startsAt: String, endsAt: String, now: Instant): ClosureStatus = when {
        archived -> ClosureStatus.ARCHIVADA
        parseInstant(startsAt)?.isAfter(now) == true -> ClosureStatus.PROGRAMADA
        parseInstant(endsAt)?.isBefore(now) == true -> ClosureStatus.EXPIRADA
        else -> ClosureStatus.ACTIVA
    }
}
