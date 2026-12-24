package cl.smfi.data.repository

import cl.smfi.data.api.field
import cl.smfi.data.api.rows
import kotlinx.serialization.json.JsonObject
import java.text.Normalizer
import java.time.LocalTime
import java.util.UUID

internal fun captureFieldError(data: JsonObject): FieldReportError? = captureFieldErrors(data).firstOrNull()

internal fun captureFieldErrors(data: JsonObject): List<FieldReportError> {
    val errors = mutableListOf<FieldReportError>()
    fun fail(label: String, issue: String = "Completa este campo.") {
        if (errors.none { it.field == label }) errors += FieldReportError(label, issue)
    }
    if (data.field("vesselName").isBlank() && data.field("registrationNumber").isBlank()) fail("Nombre o matrícula")
    if (data.field("landingPlace").isBlank()) fail("Puerto de desembarque")
    if (runCatching { inspectionDate(data.field("eventDate")) }.isFailure) fail("Fecha de captura", "Indica una fecha válida.")
    if (runCatching { LocalTime.parse(data.field("eventTime")) }.isFailure) fail("Hora de captura", "Usa el formato HH:MM.")
    if (data.field("speciesId").toLongOrNull()?.let { it > 0 } != true && data.field("speciesName").trim().length < 2) {
        fail("Especie", "Selecciona una especie o indica un nombre para revisión.")
    }
    if (data.field("quantity").toIntOrNull()?.let { it > 0 } != true) fail("Cantidad", "Usa un entero mayor que cero.")
    if (data.field("weightKg").replace(',', '.').toDoubleOrNull()?.let { it > 0 && it <= 1_000_000_000 } != true) {
        fail("Peso en kg", "Indica un peso válido mayor que cero.")
    }
    if (data.field("observations").length > 2000) fail("Observaciones", "Usa hasta 2000 caracteres.")
    if (data.field("observations").isBlank() && data.rows("warnings").any {
            it.field("type") == "CUOTA" && (it.field("usedKg").toDoubleOrNull() ?: 0.0) > (it.field("limitKg").toDoubleOrNull() ?: Double.MAX_VALUE)
        }) fail("Observaciones", "Indica una observación para registrar la captura que supera la cuota.")
    val source = data.field("sourceDocumentId")
    if (source.isNotBlank() && (runCatching { UUID.fromString(source).toString() }.getOrNull() != source ||
            data.field("sourceType") !in setOf("INSPECCION", "CONTROL_DESEMBARQUE"))) {
        fail("Documento de origen", "Selecciona una inspección o un desembarque.")
    }
    return errors
}

internal fun registrationKey(value: String) = value.uppercase().filter(Char::isLetterOrDigit)
internal fun vesselNameKey(value: String) = Normalizer.normalize(value.trim().lowercase(), Normalizer.Form.NFD)
    .replace(Regex("\\p{M}+"), "").replace(Regex("\\s+"), " ")
internal fun vesselKey(name: String, registration: String) = registrationKey(registration).takeIf(String::isNotBlank)
    ?.let { "R:$it" } ?: "N:${vesselNameKey(name)}"
