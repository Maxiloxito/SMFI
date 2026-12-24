package cl.smfi.data.repository

import cl.smfi.data.api.ClosureAreaResponse
import cl.smfi.data.api.PendingClosureResponse
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

internal enum class CatalogKind(
    val code: String,
    val path: String,
    val title: String,
    val singular: String,
    val sorts: Map<String, String>,
) {
    SPECIES("ESPECIES", "/api/v1/species", "Especies", "especie", linkedMapOf(
        "commonName" to "Nombre común", "scientificName" to "Nombre científico", "family" to "Familia",
        "conservationCategory" to "Categoría", "vedaStatus" to "Estado de veda",
    )),
    CLOSURES("VEDAS", "/api/v1/bans", "Vedas", "veda", linkedMapOf(
        "startsAt" to "Inicio", "endsAt" to "Término", "species" to "Especie", "status" to "Estado",
    )),
}

internal data class CatalogFilters(
    val commonName: String = "",
    val scientificName: String = "",
    val category: String = "",
    val family: String = "",
    val speciesId: Long? = null,
    val speciesText: String = "",
    val from: String = "",
    val to: String = "",
    val areaCodes: Set<String> = emptySet(),
    val status: String = "",
    val allActive: Boolean = false,
    val includeArchived: Boolean = false,
    val sort: String = "",
    val descending: Boolean = false,
) {
    fun validationError(kind: CatalogKind): String? {
        if (kind == CatalogKind.SPECIES) return null
        if (speciesId == null && speciesText.isBlank() && from.isBlank() && to.isBlank() &&
            areaCodes.isEmpty() && status.isBlank() && !allActive) {
            return "Ingresa un filtro o selecciona «Mostrar todas las activas»."
        }
        val first = catalogInstant(from)
        val last = catalogInstant(to, endOfDay = true)
        if (from.isNotBlank() && first == null || to.isNotBlank() && last == null) {
            return "Ingresa fechas válidas en formato DD/MM/AAAA."
        }
        if (first != null && last != null && last < first) return "La fecha de término debe ser igual o posterior al inicio."
        return null
    }

    fun effectiveSort(kind: CatalogKind) = sort.takeIf { it in kind.sorts } ?: kind.sorts.keys.first()
    fun effectiveStatus() = status.ifBlank { if (allActive) "ACTIVA" else "" }
}

internal data class CatalogWindow(
    val startsAt: String,
    val endsAt: String,
    val areas: List<ClosureAreaResponse>,
)

internal data class CatalogHistory(
    val version: Int,
    val action: String,
    val changedBy: String,
    val changedAt: String,
    val changes: String,
    val previousSnapshot: String,
)

internal data class CatalogRecord(
    val kind: CatalogKind,
    val id: Long,
    val speciesId: Long,
    val commonName: String,
    val scientificName: String,
    val status: String,
    val version: Int,
    val category: String = "",
    val family: String = "",
    val notes: String = "",
    val vedaStatus: String = "",
    val window: CatalogWindow? = null,
    val pending: PendingClosureResponse? = null,
    val archiveReason: String = "",
    val history: List<CatalogHistory> = emptyList(),
    val updatedAt: String = "",
    val catalogVersion: Int? = null,
) {
    val archived get() = status == "ARCHIVADA"

    fun effective(now: Instant): CatalogRecord {
        if (kind != CatalogKind.CLOSURES || archived || window == null) return this
        val scheduled = pending?.takeIf { catalogInstant(it.startsAt)?.let { start -> start <= now } == true }
        val visible = scheduled?.asWindow(window.areas) ?: window
        val status = when {
            catalogInstant(visible.startsAt)?.let { it > now } == true -> "PROGRAMADA"
            catalogInstant(visible.endsAt)?.let { it < now } == true -> "EXPIRADA"
            else -> "ACTIVA"
        }
        return copy(window = visible, status = status, notes = if (scheduled == null) notes else scheduled.comment.orEmpty(),
            pending = pending?.copy(inForce = scheduled != null))
    }
}

internal fun PendingClosureResponse.asWindow(fallback: List<ClosureAreaResponse>) =
    CatalogWindow(startsAt, endsAt, areas.ifEmpty { fallback })

internal data class CatalogOverlap(val record: CatalogRecord, val window: CatalogWindow)

internal fun catalogOverlap(
    closures: List<CatalogRecord>, speciesId: Long, codes: List<String>, from: Instant, to: Instant,
    exceptId: Long?, now: Instant,
): CatalogOverlap? {
    for (record in closures) {
        if (record.id == exceptId || record.speciesId != speciesId || record.archived) continue
        val base = record.window ?: continue
        val scheduled = record.pending?.asWindow(base.areas)
        val windows = listOfNotNull(scheduled, base.takeUnless { scheduled != null && catalogInstant(scheduled.startsAt)?.let { it <= now } == true })
        for (window in windows) {
            val start = catalogInstant(window.startsAt) ?: continue
            val end = catalogInstant(window.endsAt) ?: continue
            if (start <= to && end >= from && window.areas.any { it.code in codes }) return CatalogOverlap(record, window)
        }
    }
    return null
}

private val catalogDay = DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT)
private val catalogDayTime = DateTimeFormatter.ofPattern("dd/MM/uuuu HH:mm[:ss]").withResolverStyle(ResolverStyle.STRICT)
private val catalogMinute = DateTimeFormatter.ofPattern("dd/MM/uuuu HH:mm")
private val catalogDayEnd = LocalTime.of(23, 59, 59)

internal fun catalogInstant(value: String, endOfDay: Boolean = false, zone: ZoneId = ZoneId.systemDefault()): Instant? {
    val text = value.trim()
    if (text.isEmpty()) return null
    return runCatching { Instant.parse(text) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(text).toInstant() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(text, catalogDayTime).atZone(zone).toInstant() }.getOrNull()
        ?: (runCatching { LocalDate.parse(text, catalogDay) }.getOrNull() ?: runCatching { LocalDate.parse(text) }.getOrNull())
            ?.let { day -> day.atTime(if (endOfDay) catalogDayEnd else LocalTime.MIDNIGHT).atZone(zone).toInstant() }
}

internal fun catalogDateText(value: String, endOfDay: Boolean = false, zone: ZoneId = ZoneId.systemDefault()): String {
    val local = catalogInstant(value, endOfDay, zone)?.atZone(zone) ?: return value
    return local.format(when {
        local.toLocalTime() == if (endOfDay) catalogDayEnd else LocalTime.MIDNIGHT -> catalogDay
        local.second == 0 -> catalogMinute
        else -> catalogDayTime
    })
}

internal fun catalogStatusLabel(status: String): String = when (status) {
    "ACTIVA" -> "Activa"
    "PROGRAMADA" -> "Programada"
    "EXPIRADA" -> "Expirada"
    "ARCHIVADA" -> "Archivada"
    "SIN_VEDA" -> "Sin veda"
    else -> status
}

internal val catalogClosureStatuses = listOf("ACTIVA", "PROGRAMADA", "EXPIRADA", "ARCHIVADA")
internal fun canonicalCatalogName(value: String) = value.trim().replace(Regex("\\s+"), " ")
internal fun normalizedCatalogName(value: String) = Normalizer.normalize(canonicalCatalogName(value), Normalizer.Form.NFD)
    .replace(Regex("\\p{M}+"), "").lowercase()

internal fun catalogBinomialError(scientificName: String): String? {
    val words = canonicalCatalogName(scientificName).split(" ")
    return when {
        words.size != 2 -> "Ingresa el nombre científico en formato «Género especie»."
        !Regex("^\\p{Lu}\\p{Ll}+$").matches(words[0]) -> "El género comienza con mayúscula y continúa en minúsculas."
        !Regex("^\\p{Ll}+$").matches(words[1]) -> "El epíteto se escribe en minúsculas, sin números ni símbolos."
        else -> null
    }
}

internal fun CatalogRecord.matchesQuick(query: String): Boolean {
    val text = normalizedCatalogName(query)
    return text.isEmpty() || listOf(commonName, scientificName, family, category, catalogStatusLabel(status), catalogStatusLabel(vedaStatus))
        .plus(window?.areas.orEmpty().map { "${it.name} ${it.code}" })
        .any { normalizedCatalogName(it).contains(text) }
}
