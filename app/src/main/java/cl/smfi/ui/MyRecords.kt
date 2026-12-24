package cl.smfi.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.repository.InspectionInboxItem
import cl.smfi.data.repository.citationObject
import cl.smfi.data.repository.inspectionDate
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.serialization.json.JsonObject

internal fun recordDay(createdAt: String, zone: ZoneId = ZoneId.systemDefault()): LocalDate? =
    instantOrNull(createdAt)?.atZone(zone)?.toLocalDate()

internal fun RecordGroup.tone(): StatusTone = when (this) {
    RecordGroup.UNFINISHED -> SmfiStatus.warning
    RecordGroup.PENDING -> SmfiStatus.info
    RecordGroup.SENT -> SmfiStatus.success
    RecordGroup.PROBLEM -> SmfiStatus.error
}

internal fun daySummary(rows: List<InspectionInboxItem>): String = if (rows.isEmpty()) "Aún no tienes registros hoy." else
    (if (rows.size == 1) "1 registro hoy: " else "${rows.size} registros hoy: ") +
        RecordGroup.entries.mapNotNull { group -> rows.count { it.group() == group }.takeIf { it > 0 }?.let { "${group.label} $it" } }
            .joinToString(" · ")

internal fun JsonObject.fromInspection(request: InspectionRequest): JsonObject {
    val date = runCatching { inspectionDate(request.eventDate.trim()) }.getOrDefault("")
    val data = listOf(
        "inspectionId" to request.documentId.orEmpty(), "place" to request.lugar, "eventDate" to date,
        "eventTime" to request.eventTime, "latitude" to request.latitude.orEmpty(), "longitude" to request.longitude.orEmpty(),
    ).map { (key, value) -> key to value.trim() }.filter { it.second.isNotEmpty() }
        .fold(this) { json, (key, value) -> json.withField(key, value) }
    val rut = request.rut.trim()
    return if (rut.isEmpty()) data else JsonObject(data + ("offender" to data.citationObject("offender").withField("rut", rut)))
}

@Composable
internal fun DayTimeline(rows: List<InspectionInboxItem>, now: ZonedDateTime) {
    val today = rows.mapNotNull { item ->
        instantOrNull(item.createdAt)?.atZone(now.zone)?.takeIf { it.toLocalDate() == now.toLocalDate() }?.let { it.hour * 60 + it.minute to item }
    }
    val nowMinute = now.hour * 60 + now.minute
    val hours = timelineHours(today.map { it.first }, nowMinute)
    val summary = daySummary(today.map { it.second })
    val dots = today.map { (minute, item) -> timelineFraction(minute, hours) to item.group().tone().container }
    val nowAt = timelineFraction(nowMinute, hours)
    FieldPanel {
        Text("Tu día", color = Ink, style = MaterialTheme.typography.titleMedium)
        Text(summary, style = MaterialTheme.typography.bodyMedium)
        Canvas(Modifier.fillMaxWidth().height(40.dp).clearAndSetSemantics { contentDescription = summary }) {
            val y = size.height / 2
            drawLine(Ink, Offset(0f, y), Offset(size.width, y), strokeWidth = 2.dp.toPx())
            for (hour in hours) {
                val x = size.width * timelineFraction(hour * 60, hours)
                val tick = (if (hour % 2 == 0) 7 else 4).dp.toPx()
                drawLine(Ink, Offset(x, y - tick), Offset(x, y + tick), strokeWidth = 1.dp.toPx())
            }
            val x = size.width * nowAt
            drawLine(Chart, Offset(x, 0f), Offset(x, size.height), strokeWidth = 3.dp.toPx())
            dots.forEach { (at, color) ->
                val center = Offset(size.width * at, y)
                drawCircle(color, radius = 7.dp.toPx(), center = center)
                drawCircle(Ink, radius = 7.dp.toPx(), center = center, style = Stroke(1.5.dp.toPx()))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("%02d:00".format(hours.first), style = MaterialTheme.typography.bodySmall)
            Text("Ahora ${"%02d:%02d".format(now.hour, now.minute)}", color = Chart, style = MaterialTheme.typography.labelLarge)
            Text("%02d:00".format(hours.last), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun RecordGroupChips(rows: List<InspectionInboxItem>, selected: RecordGroup?, onSelect: (RecordGroup?) -> Unit) {
    ChipRow {
        FilterChip(selected == null, { onSelect(null) }, label = { Text("Todos (${rows.size})") })
        RecordGroup.entries.forEach { group ->
            FilterChip(
                selected == group,
                { onSelect(if (selected == group) null else group) },
                label = { Text("${group.label} (${rows.count { it.group() == group }})") },
                leadingIcon = { Box(Modifier.size(12.dp).background(group.tone().container, CircleShape).border(1.dp, Ink, CircleShape)) },
            )
        }
    }
}

@Composable
internal fun RecordRow(
    item: InspectionInboxItem,
    species: Map<Long, CatalogSpeciesEntity>,
    enabled: Boolean,
    onOpen: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    val group = item.group()
    val named = item.speciesIds.mapNotNull { species[it] }
    Surface(
        onClick = onOpen,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = Sheet,
        contentColor = Ink,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.widthIn(min = 52.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(instantOrNull(item.createdAt)?.let { clockLabel(it) } ?: "--:--", style = MaterialTheme.typography.titleMedium)
                Box(Modifier.size(14.dp).background(group.tone().container, CircleShape).border(1.5.dp, Ink, CircleShape))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(inspectionType(item.documentType), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(item.lugar.ifBlank { "Lugar por completar" }, style = MaterialTheme.typography.titleMedium)
                ChipRow {
                    StatusChip(item.status)
                    if (item.reviewPending) ToneChip("Revisión pendiente", SmfiStatus.warning)
                }
                Text(item.folio.takeUnless { it.isBlank() || it.startsWith("PROV-") }?.let { "Folio $it" } ?: "Folio por asignar",
                    style = MaterialTheme.typography.bodyMedium)
                item.missing?.takeIf { it.isNotEmpty() && group == RecordGroup.UNFINISHED }?.let {
                    Text("Falta: ${missingSummary(it)}", style = MaterialTheme.typography.bodyMedium)
                }
                item.error?.let { FieldNotice(it, error = true) }
                if (named.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    named.take(3).forEach { SpeciesPhoto(it.scientificName, Modifier.size(40.dp).clip(MaterialTheme.shapes.small)) }
                    Text(named.joinToString(", ") { it.commonName }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (onDelete != null) TextButton(
                    onClick = onDelete,
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Eliminar") }
            }
        }
    }
}
