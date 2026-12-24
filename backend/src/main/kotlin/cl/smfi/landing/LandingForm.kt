package cl.smfi.landing

import cl.smfi.cometido.CometidoRules
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.inspection.InspectionRules
import kotlinx.serialization.Serializable

@Serializable
data class LandingForm(
    val vesselType: String,
    val eventDate: String,
    val entryTime: String,
    val exitTime: String,
    val vesselName: String,
    val registrationNumber: String? = null,
    val representativeName: String,
    val landingPlace: String,
    val areaCode: String? = null,
    val operationType: String,
    val activationType: String? = null,
    val activationNumber: String? = null,
    val activationDate: String? = null,
    val activationTime: String? = null,
    val announcedResources: List<AnnouncedResource> = emptyList(),
    val unloadingStartDate: String,
    val unloadingStartTime: String,
    val unloadingEndDate: String,
    val unloadingEndTime: String,
    val curNumber: String,
    val plant: String,
    val totalUnloaded: Double,
    val summary: List<LandingSummaryRow>,
    val colleague: String? = null,
    val observations: String? = null,
    val signatureRepresentative: String? = null,
    val signatureInspector: String? = null,
    val signatureRefusal: Boolean = false,
    val signatureCapturedAt: String? = null,
    val signatureRefusalAt: String? = null,
    val signatureRepresentativeAt: String? = null,
    val signatureInspectorAt: String? = null,
    val warnings: List<LandingWarning> = emptyList(),
    val automaticObservations: List<String> = emptyList(),
    val folio: String? = null,
    val reason: String? = null,
    val latitude: String? = null,
    val longitude: String? = null,
) {
    internal fun normalize(): LandingForm {
        val point = InspectionRules.coordenadas(latitude, longitude) ?: field("latitude", "Indique latitud y longitud válidas.")
        val visitDate = date("eventDate", eventDate)
        val start = time("entryTime", entryTime)
        val end = time("exitTime", exitTime)
        if (end <= start) field("exitTime", "La hora de salida debe ser posterior a la de ingreso.")

        val dischargeStart = date("unloadingStartDate", unloadingStartDate)
        val dischargeEnd = date("unloadingEndDate", unloadingEndDate)
        val dischargeStartTime = time("unloadingStartTime", unloadingStartTime)
        val dischargeEndTime = time("unloadingEndTime", unloadingEndTime)
        if ("$dischargeEnd $dischargeEndTime" <= "$dischargeStart $dischargeStartTime") {
            field("unloadingEndTime", "El término de descarga debe ser posterior al inicio.")
        }

        val activation = activationType?.trim()?.takeIf(String::isNotEmpty)
            ?.let { option("activationType", it, "SIN_PESCA", "FALSA_ACTIVACION", "SELLADO") }
        if (announcedResources.size > 50) field("announcedResources", "Máximo 50 recursos anunciados.")
        if (summary.size !in 1..50) field("summary", "Indique entre 1 y 50 filas de resumen.")
        announcedResources.forEachIndexed { index, row ->
            if (row.speciesId <= 0) field("announcedResources[$index].speciesId", "Seleccione una especie.")
            positive("announcedResources[$index].tons", row.tons)
        }
        if (summary.map { it.speciesId }.distinct().size != summary.size) field("summary", "Agregue cada especie una sola vez al resumen.")
        val normalizedSummary = summary.mapIndexed { index, row ->
            val key = "summary[$index]"
            if (row.speciesId <= 0) field("$key.speciesId", "Seleccione una especie.")
            if (row.samples <= 0) field("$key.samples", "Indique un número de muestras mayor a cero.")
            if (row.boxes <= 0) field("$key.boxes", "Indique un número de cajas mayor a cero.")
            positive("$key.average", row.average)
            positive("$key.subtotal", row.subtotal)
            positive("$key.factor", row.factor)
            val calculate = row.calculateTotal ?: (row.totalCaught == null)
            val total = if (calculate) row.subtotal * row.factor
                else row.totalCaught ?: field("$key.totalCaught", "Ingrese el total capturado.")
            row.copy(totalCaught = positive("$key.totalCaught", total))
        }

        return copy(
            vesselType = option("vesselType", vesselType, "INDUSTRIAL_BF", "ARTESANAL", "TRANSPORTADORA"),
            eventDate = visitDate, entryTime = start, exitTime = end,
            vesselName = required("vesselName", vesselName),
            registrationNumber = optional("registrationNumber", registrationNumber, 120),
            representativeName = required("representativeName", representativeName),
            landingPlace = required("landingPlace", landingPlace),
            areaCode = optional("areaCode", areaCode, 12)?.uppercase(),
            operationType = option("operationType", operationType, "NORMAL", "PARCIAL"),
            activationType = activation,
            activationNumber = activation?.let { required("activationNumber", activationNumber.orEmpty()) },
            activationDate = activation?.let { date("activationDate", activationDate.orEmpty()) },
            activationTime = activation?.let { time("activationTime", activationTime.orEmpty()) },
            unloadingStartDate = dischargeStart, unloadingEndDate = dischargeEnd,
            unloadingStartTime = dischargeStartTime, unloadingEndTime = dischargeEndTime,
            curNumber = required("curNumber", curNumber), plant = required("plant", plant),
            totalUnloaded = positive("totalUnloaded", totalUnloaded),
            summary = normalizedSummary,
            colleague = optional("colleague", colleague, 120),
            observations = optional("observations", observations, 2000),
            signatureRepresentative = optional("signatureRepresentative", signatureRepresentative, 24_000),
            signatureInspector = optional("signatureInspector", signatureInspector, 24_000),
            signatureCapturedAt = signatureCapturedAt?.let {
                CometidoRules.normalizarMarcaTiempo(it) ?: field("signatureCapturedAt", "Indique una fecha de firma válida.")
            },
            signatureRefusalAt = null, signatureRepresentativeAt = null, signatureInspectorAt = null,
            warnings = emptyList(), automaticObservations = emptyList(), folio = null, reason = null,
            latitude = point.first, longitude = point.second,
        )
    }

    internal fun speciesIds() = (announcedResources.map { it.speciesId } + summary.map { it.speciesId }).distinct()

    internal fun applySignatures(previous: LandingForm?, timestamp: String): LandingForm {
        val representative = signatureRepresentative ?: previous?.signatureRepresentative
        val inspector = signatureInspector ?: previous?.signatureInspector
        if (previous?.signatureRepresentative != null && representative != previous.signatureRepresentative) {
            field("signatureRepresentative", "La firma del representante es de solo lectura.")
        }
        if (previous?.signatureInspector != null && inspector != previous.signatureInspector) {
            field("signatureInspector", "La firma del inspector es de solo lectura.")
        }
        val refusal = signatureRefusal || previous?.signatureRefusal == true
        if (refusal && representative != null && previous?.signatureRefusal != true) {
            field("signatureRefusal", "Registre la firma del representante o su negativa.")
        }
        if (inspector != null && representative == null && !refusal) {
            field("signatureRepresentative", "Registre la firma o negativa del representante antes de la firma del inspector.")
        }
        val captured = signatureCapturedAt ?: timestamp
        return copy(
            signatureRefusal = refusal, signatureRepresentative = representative, signatureInspector = inspector,
            signatureCapturedAt = null,
            signatureRefusalAt = previous?.signatureRefusalAt ?: captured.takeIf { refusal && previous?.signatureRefusal != true },
            signatureRepresentativeAt = previous?.signatureRepresentativeAt ?: captured.takeIf { representative != null && previous?.signatureRepresentative == null },
            signatureInspectorAt = previous?.signatureInspectorAt ?: captured.takeIf { inspector != null && previous?.signatureInspector == null },
        )
    }

    internal fun checkSignatures() {
        if (signatureRepresentative == null && !signatureRefusal) field("signatureRepresentative", "Registre la firma del representante o su negativa.")
        if (signatureInspector == null) field("signatureInspector", "La firma del inspector es obligatoria.")
    }
}

@Serializable
data class AnnouncedResource(val speciesId: Long, val tons: Double)

@Serializable
data class LandingSummaryRow(
    val speciesId: Long, val samples: Int, val boxes: Int, val average: Double,
    val subtotal: Double, val factor: Double, val totalCaught: Double? = null,
    val calculateTotal: Boolean? = null,
)

@Serializable
data class LandingWarning(val speciesId: Long, val normativeReference: String)

private fun date(field: String, value: String): String =
    CometidoRules.normalizarFecha(value) ?: field(field, "Indique una fecha válida.")

private fun time(field: String, value: String): String =
    CometidoRules.normalizarHora(value) ?: field(field, "Indique una hora válida.")

private fun option(field: String, value: String, vararg options: String): String =
    value.trim().uppercase().takeIf { it in options } ?: field(field, "Seleccione una opción válida.")

private fun required(field: String, value: String): String =
    optional(field, value, 120) ?: field(field, "Complete este campo.")

private fun optional(field: String, value: String?, max: Int): String? =
    value?.trim()?.takeIf(String::isNotEmpty)?.also {
        if (it.length > max) field(field, "Use hasta $max caracteres.")
    }

private fun positive(field: String, value: Double): Double =
    value.takeIf { it.isFinite() && it > 0 } ?: field(field, "Indique una cantidad mayor a cero.")

internal fun field(field: String, message: String): Nothing =
    throw badRequest(ErrorCode.VALIDATION_ERROR, message, mapOf("field" to field))
