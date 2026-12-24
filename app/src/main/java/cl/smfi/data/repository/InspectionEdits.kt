package cl.smfi.data.repository

import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.api.InspectionResponse
import kotlinx.serialization.Serializable
import java.time.LocalTime

@Serializable
data class InspectionChange(val field: String, val before: String, val after: String, val critical: Boolean = false)

@Serializable
data class InspectionLocalEdit(
    val version: Int,
    val author: String,
    val timestamp: String,
    val reason: String?,
    val changes: List<InspectionChange>,
    val base: InspectionRequest,
    val pending: Boolean = true,
)

internal fun InspectionResponse.toRequest() = InspectionRequest(
    documentId, documentType, folio, comuna, rut, lugar, placeType, cr, pr, adminMeasure, unit, tool,
    eventDate, eventTime, observations, signature, cometidoNumber, species.map { it.speciesId }, inspectors,
    latitude = latitude, longitude = longitude,
)

internal fun InspectionRequest.normalizedForEdit() = copy(
    comuna = comuna.trim().uppercase(), rut = rut.replace(".", "").replace(" ", "").uppercase(), lugar = lugar.trim(),
    placeType = placeType.trim().uppercase(), adminMeasure = adminMeasure.trim().uppercase(), unit = unit.trim(), tool = tool.trim(),
    eventDate = runCatching { inspectionDate(eventDate.trim()) }.getOrDefault(eventDate.trim()),
    eventTime = runCatching { LocalTime.parse(eventTime.trim().padStart(5, '0')).withSecond(0).withNano(0).toString() }
        .getOrDefault(eventTime.trim()),
    observations = observations?.trim()?.ifBlank { null }, signature = signature?.trim()?.ifBlank { null },
    cometidoNumber = cometidoNumber?.trim()?.ifBlank { null }, speciesIds = speciesIds.distinct().sorted(),
    inspectors = inspectors.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().sorted(),
    reason = reason?.trim()?.ifBlank { null }, expectedVersion = null,
    latitude = latitude?.trim()?.ifBlank { null }, longitude = longitude?.trim()?.ifBlank { null },
)

internal fun inspectionChanges(before: InspectionRequest, after: InspectionRequest): List<InspectionChange> = buildList {
    val a = before.normalizedForEdit()
    val b = after.normalizedForEdit()
    fun change(field: String, previous: Any?, current: Any?, critical: Boolean = false) {
        if (previous != current) add(InspectionChange(field, previous?.toString().orEmpty(), current?.toString().orEmpty(), critical))
    }
    change("Comuna", a.comuna, b.comuna)
    change("RUT", a.rut, b.rut)
    change("Lugar", a.lugar, b.lugar)
    change("Tipo de lugar", a.placeType, b.placeType)
    change("CR", a.cr, b.cr)
    change("PR", a.pr, b.pr)
    change("Unidad inspeccionada", a.unit, b.unit)
    change("Herramienta", a.tool, b.tool)
    change("Medida administrativa", a.adminMeasure.lowercase(), b.adminMeasure.lowercase(), critical = true)
    change("Fecha del hecho", a.eventDate, b.eventDate, critical = true)
    change("Hora del hecho", a.eventTime, b.eventTime, critical = true)
    change("Especies", a.speciesIds, b.speciesIds, critical = true)
    change("Fiscalizadores", a.inspectors, b.inspectors)
    change("Observaciones", a.observations, b.observations)
    change("Número de cometido", a.cometidoNumber, b.cometidoNumber)
    change("Ubicación", listOfNotNull(a.latitude, a.longitude).joinToString(", "), listOfNotNull(b.latitude, b.longitude).joinToString(", "))
    if (a.signature != b.signature) add(InspectionChange("Firma", "", "Modificada"))
}
