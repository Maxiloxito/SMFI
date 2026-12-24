package cl.smfi.ui

import cl.smfi.data.repository.inspectionDate
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")
private val shortDate = DateTimeFormatter.ofPattern("dd/MM/uuuu")
private val longDay = DateTimeFormatter.ofPattern("EEEE d 'de' MMMM", Locale.forLanguageTag("es-CL"))

internal fun instantOrNull(value: String): Instant? = runCatching { Instant.parse(value) }.getOrNull()

internal fun clockLabel(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): String = clockFormat.format(instant.atZone(zone))

internal fun createdLabel(createdAt: String, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val created = instantOrNull(createdAt) ?: return ""
    val day = created.atZone(zone).toLocalDate()
    val today = now.atZone(zone).toLocalDate()
    val time = clockLabel(created, zone)
    val minutes = Duration.between(created, now).toMinutes()
    return when (day) {
        today -> "hoy a las $time · " + when {
            minutes < 1 -> "recién"
            minutes < 60 -> "hace $minutes min"
            else -> "hace ${minutes / 60} h"
        }
        today.minusDays(1) -> "ayer a las $time"
        else -> "el ${shortDate.format(day)} a las $time"
    }
}

internal fun dayLabel(day: LocalDate, today: LocalDate): String = when (day) {
    today -> "Hoy"
    today.minusDays(1) -> "Ayer"
    else -> longDay.format(day).replaceFirstChar { it.uppercase() }
}

internal fun eventDefaults(createdAt: String, zone: ZoneId = ZoneId.systemDefault()): Pair<String, String>? =
    instantOrNull(createdAt)?.atZone(zone)?.let { shortDate.format(it) to clockFormat.format(it) }

internal fun pickerMillis(date: String): Long? =
    runCatching { LocalDate.parse(inspectionDate(date.trim())) }.getOrNull()?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli()

internal fun pickerDate(millis: Long): String = shortDate.format(Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate())

internal fun timelineHours(minutes: List<Int>, nowMinute: Int): IntRange {
    val all = minutes + nowMinute
    return minOf(6, all.min() / 60)..maxOf(20, all.max() / 60 + 1).coerceAtMost(24)
}

internal fun timelineFraction(minute: Int, hours: IntRange): Float =
    ((minute - hours.first * 60).toFloat() / ((hours.last - hours.first) * 60)).coerceIn(0f, 1f)
