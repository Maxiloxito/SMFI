package cl.smfi.inspection

import cl.smfi.security.Time
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

object InspectionRules {

    fun coordenadas(latitude: String?, longitude: String?): Pair<String?, String?>? {
        val lat = latitude?.trim().orEmpty()
        val lon = longitude?.trim().orEmpty()
        if (lat.isEmpty() && lon.isEmpty()) return null to null
        val a = lat.toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
        val b = lon.toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
        return "%.6f".format(Locale.ROOT, a) to "%.6f".format(Locale.ROOT, b)
    }

    const val MAX_SPECIES_PER_INSPECTION = 50
    const val MAX_INSPECTORS_PER_INSPECTION = 50

    val documentTypes: List<String> = listOf("INSPECCION", "CONTROL_DESEMBARQUE", "COMPROBANTE", "COMETIDO", "CAPTURA", "CITACION")

    val folioPrefix: Map<String, String> = mapOf(
        "INSPECCION" to "INS",
        "CONTROL_DESEMBARQUE" to "CDE",
        "COMPROBANTE" to "CPS",
        "COMETIDO" to "CMT",
        "CAPTURA" to "CAP",
        "CITACION" to "CIT",
    )

    const val PROVISIONAL_PREFIX = "PROV-"

    val comunas: List<String> = listOf("IQUIQUE", "HUARA")

    val lugares: List<String> = listOf(
        "Chanavayita", "San Marcos", "Los Verdes", "Caleta Cavancha", "Pisagua", "Caleta Buena",
    )

    val placeTypes: List<String> = listOf("PLANTA", "CALETA", "TRANSPORTADORA")

    val adminMeasures: List<String> = listOf("AOL", "VEDA")

    val storedStatuses: List<String> = listOf("BORRADOR", "SINCRONIZADO", "ANULADO")

    fun comuna(value: String): String? {
        val key = strip(value)
        return comunas.firstOrNull { strip(it) == key }
    }

    fun lugar(value: String): String? = lugares.firstOrNull { it.equals(value.trim(), ignoreCase = true) }

    fun placeType(value: String): String? = placeTypes.firstOrNull { it == value.trim().uppercase() }

    fun adminMeasure(value: String): String? = adminMeasures.firstOrNull { it == value.trim().uppercase() }

    fun normalizarRut(texto: String): String? {
        val clean = texto.replace(".", "").replace(" ", "").trim().uppercase()
        val match = RUT.find(clean) ?: return null
        val body = match.groupValues[1]
        return if (match.groupValues[2] == digitoVerificador(body)) "$body-${match.groupValues[2]}" else null
    }

    fun normalizarFecha(texto: String): String? {
        val value = texto.trim()
        if (value.isEmpty()) return null
        runCatching { LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE) }.getOrNull()?.let { return it.toString() }
        return runCatching { LocalDate.parse(value, DMY) }.getOrNull()?.toString()
    }

    fun normalizarHora(texto: String): String? {
        val match = HORA.find(texto.trim()) ?: return null
        val hour = match.groupValues[1].toInt()
        val minute = match.groupValues[2].toInt()
        if (hour !in 0..23 || minute !in 0..59) return null
        return "%02d:%02d".format(hour, minute)
    }

    fun filterStatus(value: String): String? = when (strip(value).replace('–', '-').replace('—', '-')) {
        "BORRADOR" -> "BORRADOR"
        "EN CURSO", "EN-CURSO", "EN_CURSO" -> "EN_CURSO"
        "LISTO PARA SINCRONIZAR", "LISTO-PARA-SINCRONIZAR", "LISTO_PARA_SINCRONIZAR" -> "LISTO_PARA_SINCRONIZAR"
        "SINCRONIZADO" -> "SINCRONIZADO"
        "ANULADO", "ANULADO-ARCHIVADO", "ANULADO ARCHIVADO" -> "ANULADO"
        else -> null
    }

    fun folio(documentType: String, numero: Long): String =
        (folioPrefix[documentType] ?: documentType.take(3)) + "-" + String.format("%06d", numero)

    fun esUuid(value: String): Boolean = UUID.matches(value.trim())

    fun normalizarMarcaTiempo(texto: String): String? {
        val value = texto.trim()
        if (value.isEmpty()) return null
        val instant = runCatching { Instant.parse(value) }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()
            ?: return null
        return Time.format(instant)
    }

    private fun digitoVerificador(body: String): String {
        var sum = 0
        var weight = 2
        for (digit in body.reversed()) {
            sum += (digit - '0') * weight
            weight = if (weight == 7) 2 else weight + 1
        }
        return when (val remainder = 11 - (sum % 11)) {
            11 -> "0"
            10 -> "K"
            else -> remainder.toString()
        }
    }

    private fun strip(value: String): String =
        Normalizer.normalize(value.trim(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").uppercase()

    private val RUT = Regex("^(\\d{7,8})-([\\dK])$")
    private val DMY = DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT)
    private val HORA = Regex("^(\\d{1,2}):(\\d{2})(?::\\d{2})?$")
    private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
}
