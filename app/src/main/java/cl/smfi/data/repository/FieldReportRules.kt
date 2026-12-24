package cl.smfi.data.repository

import cl.smfi.data.api.FIELD_COMETIDO
import cl.smfi.data.api.FieldReport
import cl.smfi.data.api.field
import cl.smfi.data.api.rows
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDateTime
import java.time.LocalTime

internal val cometidoOptions = linkedMapOf(
    "FISCALIZACION_EXTRACTIVA" to "Fiscalización extractiva",
    "FISCALIZACION_RECREATIVA" to "Fiscalización recreativa",
    "DIFUSION_INTERNA" to "Difusión interna",
    "DIFUSION_EXTERNA" to "Difusión externa",
    "CAPACITACION" to "Capacitación",
)
internal val vesselOptions = linkedMapOf(
    "INDUSTRIAL_BF" to "Industrial BF", "ARTESANAL" to "Artesanal", "TRANSPORTADORA" to "Transportadora",
)
internal val operationOptions = linkedMapOf("NORMAL" to "Descarga normal", "PARCIAL" to "Descarga parcial")
internal val activationOptions = linkedMapOf(
    "" to "Sin activación", "SIN_PESCA" to "Sin pesca", "FALSA_ACTIVACION" to "Falsa activación", "SELLADO" to "Sellado",
)

internal data class FieldReportError(val field: String, val message: String)

internal fun landingCalculatesTotal(row: JsonObject): Boolean =
    row.field("calculateTotal").toBooleanStrictOrNull() ?: row.field("totalCaught").isBlank()

internal fun landingTotal(row: JsonObject): Double? {
    fun number(key: String) = row.field(key).replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
    if (!landingCalculatesTotal(row)) return number("totalCaught")
    val subtotal = number("subtotal") ?: return null
    val factor = number("factor") ?: return null
    return (subtotal * factor).takeIf { it.isFinite() && it > 0 }
}

internal fun fieldReportError(type: String, data: JsonObject, close: Boolean, photos: Int): FieldReportError? =
    fieldReportErrors(type, data, close, photos).firstOrNull()

internal fun fieldReportErrors(type: String, data: JsonObject, close: Boolean, photos: Int): List<FieldReportError> {
    if (type == cl.smfi.data.api.FIELD_CITATION) return citationFieldErrors(data, close)
    if (type == cl.smfi.data.api.FIELD_CAPTURE) return captureFieldErrors(data)
    val errors = mutableListOf<FieldReportError>()
    fun fail(field: String, message: String = "Completa este campo.") {
        if (errors.none { it.field == field }) errors += FieldReportError(field, message)
    }
    fun validDate(key: String) = runCatching { inspectionDate(data.field(key)) }.getOrNull()
    fun time(key: String) = runCatching { LocalTime.parse(data.field(key)) }.getOrNull()
    fun positive(row: JsonObject, key: String) = row.field(key).replace(',', '.').toDoubleOrNull()?.let {
        it.isFinite() && it > 0
    } == true
    fun moment(date: String, hour: String) = validDate(date)?.let { d ->
        time(hour)?.let { LocalDateTime.of(java.time.LocalDate.parse(d), it) }
    }
    if (validDate("eventDate") == null) fail("Fecha", "Ingresa una fecha válida (DD/MM/AAAA).")
    if (data.field("observations").length > 2000) fail("Observaciones", "Máximo 2.000 caracteres.")
    val refused = data.field("signatureRefusal") == "true"
    if (type == FIELD_COMETIDO) {
        if (data.field("cometidoType") !in cometidoOptions) fail("Tipo de Cometido")
        val start = time("startTime").also { if (it == null) fail("Hora inicio", "Ingresa una hora válida (HH:MM).") }
        val end = time("endTime").also { if (it == null) fail("Hora término", "Ingresa una hora válida (HH:MM).") }
        if (start != null && end != null && end <= start) fail("Hora término", "Debe ser posterior a la hora de inicio.")
        for (row in data.rows("participants")) {
            if (row.field("programInstitution").isBlank()) fail("Programa o institución")
            if (row.field("rut").isNotBlank() && !validFieldRut(row.field("rut"))) fail("RUT", "Revisa el dígito verificador.")
        }
        for (row in data.rows("vehicles")) {
            if (row.field("plate").isBlank()) fail("Patente")
            val first = row.field("kmStart").toLongOrNull()?.takeIf { it >= 0 }.also { if (it == null) fail("Km inicio", "Ingresa un kilometraje válido.") }
            if (first != null && row.field("kmEnd").toLongOrNull()?.let { it >= first } != true) {
                fail("Km término", "Debe ser mayor o igual al kilometraje de inicio.")
            }
        }
        if (data.field("overtimeType").isNotBlank() || data.field("overtimeQty").isNotBlank()) {
            if (data.field("overtimeType") !in setOf("PORC_25", "PORC_50")) fail("Horas extra")
            if (data.field("overtimeQty").toIntOrNull() !in 1..24) fail("Cantidad de horas extra", "Ingresa de 1 a 24 horas.")
        }
        if (close) {
            if (!refused && data.field("signatureResponsible").isBlank()) fail("Firma del responsable")
            if (!refused && data.field("signatureVobo").isBlank()) fail("Visto bueno", "Se requiere el visto bueno del Administrador.")
            if (photos == 0) fail("Fotos", "Adjunta al menos una foto para cerrar el Cometido.")
        }
        return errors
    }

    if (data.field("vesselType") !in vesselOptions) fail("Tipo de embarcación")
    val entry = time("entryTime").also { if (it == null) fail("Hora ingreso", "Ingresa una hora válida (HH:MM).") }
    val exit = time("exitTime").also { if (it == null) fail("Hora salida", "Ingresa una hora válida (HH:MM).") }
    if (entry != null && exit != null && exit <= entry) fail("Hora salida", "Debe ser posterior a la hora de ingreso.")
    for ((key, label) in listOf(
        "vesselName" to "Embarcación o nave", "representativeName" to "Armador o representante",
        "landingPlace" to "Lugar de desembarque", "curNumber" to "Número CUR", "plant" to "Planta",
    )) {
        if (data.field(key).isBlank()) fail(label)
    }
    if (data.field("operationType") !in operationOptions) fail("Tipo de operación")
    val activation = data.field("activationType")
    if (activation.isNotBlank()) {
        if (activation !in activationOptions) fail("Activación")
        if (data.field("activationNumber").isBlank()) fail("Número de activación")
        if (validDate("activationDate") == null) fail("Fecha de activación", "Ingresa una fecha válida.")
        if (time("activationTime") == null) fail("Hora de activación", "Ingresa una hora válida.")
    }
    val unloadingStart = moment("unloadingStartDate", "unloadingStartTime")
        .also { if (it == null) fail("Inicio de descarga", "Ingresa fecha y hora de inicio válidas.") }
    val unloadingEnd = moment("unloadingEndDate", "unloadingEndTime")
        .also { if (it == null) fail("Término de descarga", "Ingresa fecha y hora de término válidas.") }
    if (unloadingStart != null && unloadingEnd != null && unloadingEnd <= unloadingStart) fail("Término de descarga", "Debe ser posterior al inicio de descarga.")
    if (!positive(data, "totalUnloaded")) fail("Total descargado (t)", "Ingresa una cantidad mayor que cero.")
    for (row in data.rows("announcedResources")) {
        if (row.field("speciesId").toLongOrNull()?.let { it > 0 } != true) fail("Especie anunciada")
        if (!positive(row, "tons")) fail("Toneladas anunciadas", "Ingresa una cantidad mayor que cero.")
    }
    val summary = data.rows("summary")
    if (summary.isEmpty()) fail("Resumen del desembarque", "Agrega al menos una especie al resumen.")
    for (row in summary) {
        if (row.field("speciesId").toLongOrNull()?.let { it > 0 } != true) fail("Especie del resumen")
        for ((key, label) in listOf("samples" to "Muestras", "boxes" to "Cajas")) {
            if (row.field(key).toIntOrNull()?.let { it > 0 } != true) fail(label, "Ingresa un entero mayor que cero.")
        }
        for ((key, label) in listOf("average" to "Promedio o porcentaje", "subtotal" to "Subtotal", "factor" to "Factor")) {
            if (!positive(row, key)) fail(label, "Ingresa una cantidad mayor que cero.")
        }
        if (landingTotal(row) == null) {
            fail("Total capturado", "Ingresa una cantidad mayor que cero.")
        }
    }
    if (close) {
        if (!refused && data.field("signatureRepresentative").isBlank()) fail("Firma del armador o representante")
        if (data.field("signatureInspector").isBlank()) fail("Firma del inspector")
    }
    return errors
}

private fun validFieldRut(value: String): Boolean {
    val parts = value.replace(".", "").trim().uppercase().split('-')
    val body = parts.first()
    if (parts.size != 2 || body.length !in 7..8 || body.any { it !in '0'..'9' }) return false
    val check = 11 - body.reversed().mapIndexed { i, digit -> digit.digitToInt() * (2 + i % 6) }.sum() % 11
    return parts.last() == when (check) { 11 -> "0"; 10 -> "K"; else -> check.toString() }
}

internal fun normalizeFieldReport(data: JsonObject): JsonObject {
    fun clean(key: String, value: JsonElement): JsonElement? {
        if (value == JsonNull) return null
        if (value is JsonArray) return JsonArray(value.map {
            if (it !is JsonObject) return@map it
            val row = normalizeFieldReport(it)
            if (key != "summary" || !landingCalculatesTotal(row)) return@map row
            val calculated = JsonObject((row - "totalCaught") + ("calculateTotal" to JsonPrimitive(true)))
            val total = landingTotal(calculated)
            if (total == null) calculated else JsonObject(calculated + ("totalCaught" to JsonPrimitive(total)))
        })
        if (value !is JsonPrimitive || !value.isString) return value
        val text = value.content.trim().ifEmpty { return null }
        return when (key) {
            "eventDate", "activationDate", "unloadingStartDate", "unloadingEndDate" ->
                JsonPrimitive(runCatching { inspectionDate(text) }.getOrDefault(text))
            "speciesId", "kmStart", "kmEnd" -> text.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(text)
            "samples", "boxes", "overtimeQty", "quantity" -> text.toIntOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(text)
            "tons", "average", "subtotal", "factor", "totalCaught", "totalUnloaded", "weightKg" ->
                text.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }?.let(::JsonPrimitive) ?: JsonPrimitive(text)
            else -> JsonPrimitive(text)
        }
    }
    return buildJsonObject {
        for ((key, value) in data) {
            if (key in setOf("id", "cometidoId", "displayOrder", "folio", "reason")) continue
            if (key in setOf("activationNumber", "activationDate", "activationTime") && data.field("activationType").isBlank()) continue
            clean(key, value)?.let { put(key, it) }
        }
    }
}

internal fun fieldReportChanges(before: JsonObject, after: JsonObject): JsonObject = buildJsonObject {
    for (key in before.keys + after.keys) {
        if (key in setOf("warnings", "automaticObservations", "commonName", "scientificName", "conservationCategory",
                "regulatoryStatus", "reviewPending") || before[key] == after[key]) continue
        put(key, buildJsonObject {
            before[key]?.let { put("before", it) }
            after[key]?.let { put("after", it) }
        })
    }
}

internal fun needsFieldUpdateReason(report: FieldReport, changes: JsonObject, hasNewPhotos: Boolean): Boolean {
    if (report.version == 0 && report.history.isEmpty()) return false
    if (changes.isEmpty() && !hasNewPhotos) return false
    if (report.documentType == cl.smfi.data.api.FIELD_CITATION) {
        return report.closed && changes.keys.any { it in setOf("law", "article", "literal", "status") }
    }
    if (report.documentType == cl.smfi.data.api.FIELD_CAPTURE) return false
    if (report.documentType == FIELD_COMETIDO || report.closed) return true
    return changes.keys.any { it in criticalLandingFields }
}

internal fun normalizeFieldReport(type: String, payload: JsonObject) =
    if (type == cl.smfi.data.api.FIELD_CITATION) normalizeCitation(payload) else normalizeFieldReport(payload)

internal fun fieldStatusAfterReceipt(type: String, action: String, localStatus: String, payload: JsonObject, hasNext: Boolean): String {
    val citation = type == cl.smfi.data.api.FIELD_CITATION
    return when {
        action == "DELETE" && citation -> if (payload.field("archive") == "true") "ARCHIVADA" else "ANULADA"
        action == "DELETE" -> if (payload.field("archive") == "true") "ARCHIVADO" else "ANULADO"
        action == "CLOSE" -> if (citation) "PENDIENTE" else "SINCRONIZADO"
        hasNext -> localStatus
        citation && action == "UPDATE" && localStatus == "CERRADA" -> payload.field("status").ifBlank { "PENDIENTE" }
        localStatus == "CERRADA" -> "SINCRONIZADO"
        else -> "BORRADOR"
    }
}

private val criticalLandingFields = setOf(
    "landingPlace", "areaCode", "eventDate", "entryTime", "exitTime", "announcedResources", "summary",
    "unloadingStartDate", "unloadingStartTime", "unloadingEndDate", "unloadingEndTime", "totalUnloaded", "curNumber", "plant",
    "activationType", "activationNumber", "activationDate", "activationTime",
)

internal data class FieldMerge(val merged: JsonObject, val conflicts: List<String>, val fromServer: List<String>)

private val serverOwnedFields = setOf(
    "signatureResponsible", "signatureVobo", "signatureRepresentative", "signatureInspector", "signatureRefusal",
    "signatureRefusalAt", "signatureCapturedAt", "officerSignature",
)

internal fun mergeFieldReport(ancestor: Map<String, JsonElement?>, local: JsonObject, server: JsonObject): FieldMerge {
    val result = server.toMutableMap()
    val conflicts = mutableListOf<String>()
    fun keepMine(key: String) {
        val mine = local[key]
        if (mine == null) result.remove(key) else result[key] = mine
    }
    for ((key, before) in ancestor) {
        val mine = local[key]
        val theirs = server[key]
        when {
            key in serverOwnedFields && theirs != null && theirs != before -> Unit
            theirs == before || theirs == mine -> keepMine(key)
            else -> {
                conflicts += key
                keepMine(key)
            }
        }
    }
    val fromServer = fieldReportChanges(local, server).keys.filter { it !in ancestor }
    return FieldMerge(JsonObject(result), conflicts, fromServer)
}
