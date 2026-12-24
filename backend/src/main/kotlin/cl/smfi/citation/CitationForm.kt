package cl.smfi.citation

import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.inspection.InspectionRules
import kotlinx.serialization.json.*
import java.util.UUID

internal val citationLaws = setOf("LGPA", "LEY_PESCA_RECREATIVA")
internal val citationActive = setOf("PENDIENTE", "CUMPLIDA")
internal val citationTerminal = setOf("ARCHIVADA", "ANULADA")
internal val citationEditable = setOf("offender", "law", "article", "literal", "description", "eventDate", "eventTime",
    "place", "latitude", "longitude", "hearingDate", "hearingTime")
private val rootFields = citationEditable + setOf("inspectionId", "representative", "court", "issuedDate",
    "notificationMethod", "via", "seizure", "witnesses", "vehicles", "officerName", "officerSignature", "sendOffender")

internal fun JsonObject.text(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true
internal fun JsonObject.objectAt(key: String) = get(key) as? JsonObject
internal fun citationField(key: String, msg: String): Nothing =
    throw badRequest(ErrorCode.VALIDATION_ERROR, msg, mapOf("field" to key))

internal fun citationUuid(value: String): String? =
    runCatching { UUID.fromString(value).toString().takeIf { it.equals(value, true) } }.getOrNull()

internal fun JsonObject.normalizeCitation(complete: Boolean): JsonObject {
    fun normalized(row: JsonObject, fields: Set<String>) = JsonObject(row.filterKeys { it in fields }.mapValues { (key, value) ->
        val text = (value as? JsonPrimitive)?.contentOrNull?.trim()
        when {
            text == null -> value
            key == "rut" && text.isNotBlank() -> JsonPrimitive(InspectionRules.normalizarRut(text) ?: citationField(key, "Indique un RUT válido."))
            key in setOf("eventDate", "issuedDate", "hearingDate", "date") && text.isNotBlank() ->
                JsonPrimitive(InspectionRules.normalizarFecha(text) ?: citationField(key, "Indique una fecha válida."))
            key in setOf("eventTime", "hearingTime", "time") && text.isNotBlank() ->
                JsonPrimitive(InspectionRules.normalizarHora(text) ?: citationField(key, "Indique una hora válida."))
            value.isString -> JsonPrimitive(text)
            else -> value
        }
    })
    fun check(row: JsonObject, key: String, max: Int, required: Boolean = true) {
        val value = row.text(key)
        if (value.length > max || complete && required && value.isBlank() || value.any { it.isISOControl() && it !in "\n\t" }) {
            citationField(key, "Revise el valor de este campo y el máximo de $max caracteres.")
        }
    }
    fun person(raw: JsonObject, emailRequired: Boolean): JsonObject {
        val row = normalized(raw, setOf("name", "rut", "address", "phone", "email"))
        mapOf("name" to 120, "rut" to 16, "address" to 240, "phone" to 30).forEach { (key, max) -> check(row, key, max) }
        check(row, "email", 160, emailRequired)
        val email = row.text("email")
        if (email.isNotBlank() && !Regex("[^\\s@]+@[^\\s@.]+(?:\\.[^\\s@.]+)+").matches(email)) citationField("email", "Indique un correo válido.")
        val phone = row.text("phone")
        if (phone.isNotBlank() && (phone.count(Char::isDigit) !in 7..15 || !Regex("[+0-9 ()-]+").matches(phone))) {
            citationField("phone", "Indique un teléfono válido.")
        }
        return row
    }
    val row = normalized(this, rootFields)
    val inspection = citationUuid(row.text("inspectionId")) ?: citationField("inspectionId", "Seleccione una inspección de origen.")
    mapOf("court" to 160, "description" to 2000, "place" to 200, "officerName" to 120,
        "officerSignature" to 24_000, "issuedDate" to 10, "eventDate" to 10, "hearingDate" to 10,
        "eventTime" to 5, "hearingTime" to 5).forEach { (key, max) -> check(row, key, max) }
    listOf("article", "literal").forEach { check(row, it, 80, false) }
    val law = row.text("law")
    if ((complete || law.isNotBlank()) && law !in citationLaws) citationField("law", "Seleccione una normativa válida.")
    val method = row.text("notificationMethod")
    if ((complete || method.isNotBlank()) && method !in setOf("PERSONAL", "CORREO")) citationField("notificationMethod", "Seleccione la forma de notificación.")
    val via = row.text("via")
    if (via !in setOf("", "REPRESENTANTE_LEGAL", "GERENTE", "ADMINISTRADOR", "OTRO")) citationField("via", "Seleccione un destinatario válido.")
    val offender = person(row.objectAt("offender") ?: JsonObject(emptyMap()), method == "CORREO" || row.flag("sendOffender"))
    val representative = row.objectAt("representative")?.let { person(it, false) }
    if (complete && via == "REPRESENTANTE_LEGAL" && representative == null) citationField("representative", "Indique los datos del representante.")
    val event = row.text("eventDate")
    val issued = row.text("issuedDate")
    val hearing = row.text("hearingDate")
    if (issued.isNotEmpty() && event.isNotEmpty() && issued < event) citationField("issuedDate", "La fecha de emisión precede a la infracción.")
    if (hearing.isNotEmpty() && (hearing < issued || hearing < event || hearing == event &&
            row.text("hearingTime").isNotEmpty() && row.text("eventTime").isNotEmpty() && row.text("hearingTime") <= row.text("eventTime"))) {
        citationField("hearingDate", "La comparecencia debe ser posterior a la infracción y no preceder a la emisión.")
    }
    if (row.text("latitude").isNotBlank() || row.text("longitude").isNotBlank()) {
        if (row.text("latitude").toDoubleOrNull()?.let { it in -90.0..90.0 } != true ||
            row.text("longitude").toDoubleOrNull()?.let { it in -180.0..180.0 } != true) {
            citationField("latitude", "Indique latitud y longitud válidas.")
        }
    }
    fun participants(key: String, fields: Set<String>): JsonArray {
        val entries = row[key] ?: return JsonArray(emptyList())
        if (entries !is JsonArray || entries.size > 20) citationField(key, "Indique hasta 20 registros.")
        return JsonArray(entries.map { value ->
            val participant = normalized(value as? JsonObject ?: citationField(key, "Registro inválido."), fields + setOf("signature", "refused"))
            fields.forEach { check(participant, it, if (it == "rut") 16 else 160) }
            check(participant, "signature", 24_000, false)
            val signed = participant.text("signature").isNotBlank()
            if (signed && participant.flag("refused") || complete && !signed && !participant.flag("refused")) {
                citationField(key, "Registre la firma o la negativa.")
            }
            participant
        })
    }
    val seizure = row.objectAt("seizure")?.let {
        val fields = setOf("items", "quantity", "weightKg", "condition", "seals", "place", "storage", "date", "time")
        val details = normalized(it, fields)
        fields.forEach { key -> check(details, key, 400, key !in setOf("weightKg", "seals", "time")) }
        listOf("quantity", "weightKg").forEach { key ->
            val value = details.text(key)
            if (value.isNotBlank() && value.toDoubleOrNull()?.let { it.isFinite() && it > 0 } != true) {
                citationField(key, "Indique un valor mayor a cero.")
            }
        }
        details
    }
    return JsonObject(row + buildMap {
        put("inspectionId", JsonPrimitive(inspection))
        put("offender", offender)
        representative?.let { put("representative", it) }
        seizure?.let { put("seizure", it) }
        put("witnesses", participants("witnesses", setOf("name", "rut", "institution")))
        put("vehicles", participants("vehicles", setOf("owner", "address", "plate", "engineNumber", "model")))
    })
}
