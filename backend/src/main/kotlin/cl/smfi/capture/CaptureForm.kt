package cl.smfi.capture

import cl.smfi.catalog.SpeciesRules
import cl.smfi.cometido.CometidoRules
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.inspection.InspectionRules
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class CaptureForm(
    val vesselName: String = "",
    val registrationNumber: String? = null,
    val landingPlace: String = "",
    val areaCode: String? = null,
    val eventDate: String = "",
    val eventTime: String = "",
    val speciesId: Long? = null,
    val speciesName: String? = null,
    val quantity: Int = 0,
    val weightKg: Double = 0.0,
    val observations: String? = null,
    val sourceDocumentId: String? = null,
    val sourceType: String? = null,
    val folio: String? = null,
    val reason: String? = null,
    val commonName: String? = null,
    val scientificName: String? = null,
    val conservationCategory: String? = null,
    val regulatoryStatus: String? = null,
    val reviewPending: Boolean = false,
    val warnings: List<CaptureWarning> = emptyList(),
    val latitude: String? = null,
    val longitude: String? = null,
) {
    internal fun normalized(): CaptureForm {
        val point = InspectionRules.coordenadas(latitude, longitude)
            ?: captureField("latitude", "Indique latitud y longitud válidas.")
        val registration = registrationNumber.clean("registrationNumber", 120)
        if (registration != null && captureRegistrationKey(registration).isBlank()) {
            captureField("registrationNumber", "Ingrese una matrícula con letras o números.")
        }
        val name = vesselName.clean("vesselName", 120) ?: registration
            ?: captureField("vesselName", "Indique el nombre o la matrícula de la embarcación.")
        if ((speciesId ?: 1) <= 0) captureField("speciesId", "Seleccione una especie válida.")
        val manual = if (speciesId == null) speciesName.clean("speciesName", 120)
            ?.takeIf { it.length >= 2 && it.any(Char::isLetter) }
            ?: captureField("speciesName", "Seleccione una especie o indique el nombre para revisión.")
        else null
        if (quantity <= 0) captureField("quantity", "Indique una cantidad entera mayor a cero.")
        if (!weightKg.isFinite() || weightKg <= 0 || weightKg > 1_000_000_000) {
            captureField("weightKg", "Indique un peso válido mayor a cero en kilogramos.")
        }
        val date = CometidoRules.normalizarFecha(eventDate) ?: captureField("eventDate", "Indique una fecha válida.")
        val time = CometidoRules.normalizarHora(eventTime) ?: captureField("eventTime", "Indique una hora válida.")
        val source = sourceDocumentId.clean("sourceDocumentId", 36)?.let {
            runCatching { UUID.fromString(it).toString() }.getOrNull()?.takeIf { id -> id.equals(it, true) }
                ?: captureField("sourceDocumentId", "Identificador del documento de origen inválido.")
        }
        val type = sourceType.clean("sourceType", 24)
        if ((source == null) != (type == null) || type != null && type !in setOf("INSPECCION", "CONTROL_DESEMBARQUE")) {
            captureField("sourceType", "El origen debe ser una inspección o un control de desembarque.")
        }
        return copy(
            vesselName = name, registrationNumber = registration, landingPlace = landingPlace.clean("landingPlace", 120)
                ?: captureField("landingPlace", "Indique el puerto de desembarque."),
            areaCode = areaCode.clean("areaCode", 12)?.uppercase(), eventDate = date, eventTime = time,
            speciesName = manual, observations = observations.clean("observations", 2000),
            sourceDocumentId = source, sourceType = type, folio = null, reason = null,
            commonName = null, scientificName = null, conservationCategory = null, regulatoryStatus = null,
            reviewPending = false, warnings = emptyList(), latitude = point.first, longitude = point.second,
        )
    }
}

@Serializable
data class CaptureWarning(
    val type: String,
    val speciesId: Long,
    val normativeReference: String,
    val usedKg: Double? = null,
    val limitKg: Double? = null,
)

internal fun captureField(key: String, message: String): Nothing =
    throw badRequest(ErrorCode.VALIDATION_ERROR, message, mapOf("field" to key))

private fun String?.clean(field: String, max: Int): String? {
    val clean = this?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (clean.length > max || clean.any { it.isISOControl() && it !in "\n\t" }) {
        captureField(field, "Revise el formato y el máximo de $max caracteres.")
    }
    return clean
}

internal fun captureRegistrationKey(value: String) = value.uppercase().filter(Char::isLetterOrDigit)
internal fun captureVesselKey(name: String, registration: String?) =
    registration?.let(::captureRegistrationKey)?.takeIf(String::isNotEmpty)?.let { "R:$it" } ?: "N:${SpeciesRules.normalize(name)}"
