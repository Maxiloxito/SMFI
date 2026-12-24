package cl.smfi.data.repository

import cl.smfi.data.api.field
import cl.smfi.data.api.rows
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalTime
import java.util.UUID

internal val citationLaws = linkedMapOf("LGPA" to "LGPA", "LEY_PESCA_RECREATIVA" to "Ley de Pesca Recreativa")
internal val citationNotificationMethods = linkedMapOf("PERSONAL" to "Personal", "CORREO" to "Correo")
internal val citationNotificationRecipients = linkedMapOf(
    "" to "Directa", "REPRESENTANTE_LEGAL" to "Representante legal", "GERENTE" to "Gerente",
    "ADMINISTRADOR" to "Administrador", "OTRO" to "Otro",
)
internal val citationActiveStates = linkedMapOf("PENDIENTE" to "Pendiente", "CUMPLIDA" to "Cumplida")
internal val citationSearchStates = linkedMapOf("" to "Operativas", "BORRADOR" to "Borrador") +
    citationActiveStates + linkedMapOf("ARCHIVADA" to "Archivada", "ANULADA" to "Anulada")
internal val citationSortOptions = linkedMapOf(
    "issuedDate" to "Fecha de emisión", "folio" to "Folio", "inspector" to "Fiscalizador", "offender" to "Infractor",
)

internal fun JsonObject.citationObject(key: String): JsonObject = (get(key) as? JsonObject) ?: JsonObject(emptyMap())

internal fun citationRut(value: String): String? {
    val parts = value.replace(".", "").replace(" ", "").trim().uppercase().split('-')
    val digits = parts.first()
    if (parts.size != 2 || digits.length !in 7..8 || digits.any { it !in '0'..'9' }) return null
    val verifier = 11 - digits.reversed().mapIndexed { i, digit -> digit.digitToInt() * (2 + i % 6) }.sum() % 11
    val expected = when (verifier) { 11 -> "0"; 10 -> "K"; else -> verifier.toString() }
    return "$digits-$expected".takeIf { parts.last() == expected }
}

internal fun citationKnownOffender(previous: JsonObject, next: JsonObject, known: Map<String, JsonObject>): JsonObject {
    val rut = citationRut(next.field("rut"))
    if (rut == null || citationRut(previous.field("rut")) == rut) return next
    val match = known.values.firstOrNull { citationRut(it.field("rut")) == rut } ?: return next
    val filled = listOf("name", "address", "phone", "email").filter { next.field(it).isBlank() && match.field(it).isNotBlank() }
    return JsonObject(next + filled.associateWith { JsonPrimitive(match.field(it)) })
}

internal fun citationFieldError(data: JsonObject, close: Boolean): FieldReportError? = citationFieldErrors(data, close).firstOrNull()

internal fun citationFieldErrors(data: JsonObject, close: Boolean): List<FieldReportError> {
    val errors = mutableListOf<FieldReportError>()
    fun add(error: FieldReportError?) {
        if (error != null && errors.none { it.field == error.field }) errors += error
    }
    fun fail(label: String, error: String = "Completa este campo.") = FieldReportError(label, error)
    fun report(label: String, error: String) = add(fail(label, error))
    fun text(row: JsonObject, key: String, label: String, max: Int, required: Boolean = true): FieldReportError? {
        val value = row.field(key)
        return when {
            required && close && value.isBlank() -> fail(label)
            value.length > max -> fail(label, "Usa hasta $max caracteres.")
            else -> null
        }
    }
    fun validDate(row: JsonObject, key: String, label: String): FieldReportError? {
        text(row, key, label, 10)?.let { return it }
        return if (row.field(key).isNotBlank() && dateOf(row.field(key)) == null) fail(label, "Ingresa una fecha válida.") else null
    }
    fun validTime(row: JsonObject, key: String, label: String, required: Boolean = true): FieldReportError? {
        text(row, key, label, 5, required)?.let { return it }
        return if (row.field(key).isNotBlank() && runCatching { LocalTime.parse(row.field(key).trim()) }.isFailure)
            fail(label, "Usa el formato HH:MM.") else null
    }
    fun rut(row: JsonObject, label: String): FieldReportError? {
        text(row, "rut", label, 16)?.let { return it }
        return if (row.field("rut").isNotBlank() && citationRut(row.field("rut")) == null)
            fail(label, "Revisa el dígito verificador del RUT.") else null
    }
    fun person(row: JsonObject, who: String, emailRequired: Boolean): List<FieldReportError> {
        val found = listOfNotNull(text(row, "name", "Nombre $who", 120), rut(row, "RUT $who"), text(row, "address", "Domicilio $who", 240),
            text(row, "phone", "Teléfono $who", 30), text(row, "email", "Correo $who", 160, emailRequired)).toMutableList()
        val phone = row.field("phone").trim()
        if (phone.isNotBlank() && (!phone.matches(Regex("[+0-9 ()-]+")) || phone.count(Char::isDigit) !in 7..15)) {
            found += fail("Teléfono $who", "Ingresa entre 7 y 15 dígitos.")
        }
        val email = row.field("email").trim()
        if (email.isNotBlank() && !email.matches(Regex("[^\\s@]+@[^\\s@.]+(?:\\.[^\\s@.]+)+"))) {
            found += fail("Correo $who", "Ingresa un correo electrónico válido.")
        }
        return found
    }
    fun choice(key: String, label: String, options: Set<String>, required: Boolean = true): FieldReportError? {
        val value = data.field(key)
        return if ((required && close || value.isNotBlank()) && value !in options) fail(label, "Selecciona una opción.") else null
    }
    fun signature(row: JsonObject, label: String): FieldReportError? {
        val signed = row.field("signature").isNotBlank()
        val refused = row.field("refused") == "true"
        return if (signed && refused || close && !signed && !refused) {
            fail(label, "Registra la firma o deja constancia de negativa.")
        } else null
    }

    if ((close || data.field("inspectionId").isNotBlank()) &&
        runCatching { UUID.fromString(data.field("inspectionId")).toString().equals(data.field("inspectionId"), true) }.getOrDefault(false).not()
    ) report("Inspección de origen", "Selecciona una inspección de origen.")
    val notificationMethod = data.field("notificationMethod")
    val sendOffender = data.field("sendOffender") == "true"
    person(data.citationObject("offender"), "del infractor", sendOffender || notificationMethod == "CORREO").forEach(::add)
    val representative = data["representative"] as? JsonObject
    if (representative != null) person(representative, "del representante", false).forEach(::add)
    if (close && data.field("via") == "REPRESENTANTE_LEGAL" && representative == null) {
        report("Representante legal", "Agrega los datos del representante legal.")
    }

    for ((key, label) in listOf("eventDate" to "Fecha de infracción", "issuedDate" to "Fecha de emisión", "hearingDate" to "Fecha de comparecencia")) {
        validDate(data, key, label).let(::add)
    }
    validTime(data, "eventTime", "Hora de infracción").let(::add)
    validTime(data, "hearingTime", "Hora de comparecencia").let(::add)
    val eventDate = dateOf(data.field("eventDate"))
    val issuedDate = dateOf(data.field("issuedDate"))
    val hearingDate = dateOf(data.field("hearingDate"))
    if (issuedDate != null && eventDate != null && issuedDate < eventDate) {
        report("Fecha de emisión", "Debe ser igual o posterior a la fecha de infracción.")
    }
    if (hearingDate != null && (issuedDate != null && hearingDate < issuedDate || eventDate != null && hearingDate < eventDate)) {
        report("Fecha de comparecencia", "Debe ser igual o posterior a la emisión y a la infracción.")
    }
    val hearingTime = runCatching { LocalTime.parse(data.field("hearingTime").trim()) }.getOrNull()
    val eventTime = runCatching { LocalTime.parse(data.field("eventTime").trim()) }.getOrNull()
    if (hearingDate != null && hearingDate == eventDate && hearingTime != null && eventTime != null && hearingTime <= eventTime) {
        report("Hora de comparecencia", "Debe ser posterior a la hora de infracción.")
    }
    text(data, "court", "Juzgado", 160).let(::add)
    text(data, "place", "Lugar de infracción", 200).let(::add)
    text(data, "description", "Descripción de la infracción", 2_000).let(::add)
    val lat = data.field("latitude")
    val lon = data.field("longitude")
    if (lat.isNotBlank() || lon.isNotBlank()) {
        if (numberOf(lat)?.let { it in -90.0..90.0 } != true) report("Latitud", "Ingresa un valor entre −90 y 90.")
        if (numberOf(lon)?.let { it in -180.0..180.0 } != true) report("Longitud", "Ingresa un valor entre −180 y 180.")
    }
    choice("law", "Normativa", citationLaws.keys).let(::add)
    text(data, "article", "Artículo", 80, false).let(::add)
    text(data, "literal", "Literal", 80, false).let(::add)
    choice("notificationMethod", "Forma de notificación", citationNotificationMethods.keys).let(::add)
    choice("via", "A través de", citationNotificationRecipients.keys, false).let(::add)
    choice("status", "Estado de la citación", citationActiveStates.keys, false).let(::add)

    (data["seizure"] as? JsonObject)?.let { seizure ->
        for ((key, label) in listOf("items" to "Bienes incautados", "condition" to "Estado de los bienes",
            "place" to "Lugar de incautación", "storage" to "Lugar de guarda")) {
            text(seizure, key, label, 400).let(::add)
        }
        validDate(seizure, "date", "Fecha de incautación").let(::add)
        validTime(seizure, "time", "Hora de incautación", false).let(::add)
        val quantity = seizure.field("quantity")
        if ((close || quantity.isNotBlank()) && numberOf(quantity)?.let { it > 0 } != true) {
            report("Cantidad incautada", "Ingresa una cantidad mayor que cero.")
        }
        val weight = seizure.field("weightKg")
        if (weight.isNotBlank() && numberOf(weight)?.let { it > 0 } != true) {
            report("Peso incautado en kg", "Ingresa un peso mayor que cero.")
        }
    }
    for ((index, row) in data.rows("witnesses").withIndex()) {
        val n = index + 1
        text(row, "name", "Nombre del testigo $n", 120).let(::add)
        rut(row, "RUT del testigo $n").let(::add)
        text(row, "institution", "Institución del testigo $n", 160).let(::add)
        signature(row, "Firma del testigo $n").let(::add)
    }
    for ((index, row) in data.rows("vehicles").withIndex()) {
        val n = index + 1
        for ((key, label) in listOf("owner" to "Dueño", "address" to "Domicilio del dueño", "plate" to "Patente",
            "engineNumber" to "Número de motor", "model" to "Modelo")) {
            text(row, key, "$label del vehículo $n", 160).let(::add)
        }
        signature(row, "Firma del vehículo $n").let(::add)
    }
    text(data, "officerName", "Nombre del funcionario denunciante", 120).let(::add)
    add(text(data, "officerSignature", "Firma del funcionario denunciante", 24_000))
    return errors
}

internal fun normalizeCitation(data: JsonObject): JsonObject {
    fun normalize(key: String, value: JsonElement): JsonElement = when (value) {
        is JsonObject -> normalizeCitation(value)
        is JsonArray -> JsonArray(value.map { normalize(key, it) })
        is JsonPrimitive -> if (!value.isString) value else {
            val text = value.content.trim()
            when (key) {
                "latitude", "longitude", "quantity", "weightKg" -> numberOf(text)?.let(::JsonPrimitive) ?: JsonPrimitive(text)
                "eventDate", "issuedDate", "hearingDate", "date" -> JsonPrimitive(dateOf(text) ?: text)
                "rut" -> JsonPrimitive(citationRut(text) ?: text)
                else -> JsonPrimitive(text)
            }
        }
    }
    return JsonObject(data.mapValues { (key, value) -> normalize(key, value) })
}

private fun numberOf(value: String) = value.trim().replace(',', '.').toDoubleOrNull()?.takeIf(Double::isFinite)
private fun dateOf(value: String) = runCatching { inspectionDate(value.trim()) }.getOrNull()
