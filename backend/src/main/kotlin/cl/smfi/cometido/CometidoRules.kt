package cl.smfi.cometido

import cl.smfi.security.Time
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

object CometidoRules {

    val cometidoTypes: List<String> = listOf(
        "FISCALIZACION_EXTRACTIVA",
        "FISCALIZACION_RECREATIVA",
        "DIFUSION_INTERNA",
        "DIFUSION_EXTERNA",
        "CAPACITACION",
    )

    val viaticTypes: List<String> = listOf("MEDIO_DIA", "UN_DIA")

    val overtimeTypes: List<String> = listOf("PORC_25", "PORC_50")

    val storedStatuses: List<String> = listOf("BORRADOR", "LISTO_PARA_SINCRONIZAR", "SINCRONIZADO", "ANULADO", "ARCHIVADO")

    const val DOCUMENT_TYPE = "COMETIDO"

    const val BORRADOR = "BORRADOR"

    const val MAX_EVIDENCE_PER_COMETIDO = 10

    const val MAX_EVIDENCE_BYTES = 500 * 1024

    const val MAX_EVIDENCE_BASE64_CHARS = (MAX_EVIDENCE_BYTES * 4 / 3) + 100

    val allowedEvidenceTypes: List<String> = listOf("image/jpeg", "image/png")

    const val MAX_PARTICIPANTS = 50
    const val MAX_VEHICLES = 50

    const val MAX_OVERTIME_QTY = 24

    fun isValidCometidoType(value: String): Boolean =
        cometidoTypes.contains(value.trim().uppercase())

    fun isValidViaticType(value: String?): Boolean =
        value == null || viaticTypes.contains(value.trim().uppercase())

    fun isValidOvertimeType(value: String?): Boolean =
        value == null || overtimeTypes.contains(value.trim().uppercase())

    fun isValidStatus(value: String): Boolean =
        storedStatuses.contains(value.trim().uppercase())

    fun normalizarFecha(texto: String): String? {
        val value = texto.trim()
        if (value.isEmpty()) return null
        return runCatching { LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE) }.getOrNull()?.toString()
            ?: runCatching { LocalDate.parse(value, DMY) }.getOrNull()?.toString()
    }

    fun normalizarHora(texto: String): String? {
        val match = HORA.find(texto.trim()) ?: return null
        val hour = match.groupValues[1].toInt()
        val minute = match.groupValues[2].toInt()
        if (hour !in 0..23 || minute !in 0..59) return null
        return "%02d:%02d".format(hour, minute)
    }

    fun validarHorario(inicio: String, termino: String): Boolean {
        val hi = normalizarHora(inicio) ?: return false
        val ht = normalizarHora(termino) ?: return false
        val ti = LocalTime.parse(hi, HORA_FMT)
        val tt = LocalTime.parse(ht, HORA_FMT)
        return tt.isAfter(ti)
    }

    fun validarKilometraje(kmInicio: Long, kmTermino: Long): Boolean = kmTermino >= kmInicio

    fun normalizarPatente(texto: String): String = texto.trim().uppercase().replace(" ", "")

    fun normalizarRut(texto: String?): String? {
        val value = texto?.trim() ?: return null
        if (value.isEmpty()) return null
        val clean = value.replace(".", "").replace(" ", "").uppercase()
        val match = RUT.find(clean) ?: return null
        val body = match.groupValues[1]
        return if (match.groupValues[2] == digitoVerificador(body)) "$body-${match.groupValues[2]}" else null
    }

    fun validarObservaciones(texto: String?): Boolean = texto?.length ?: 0 <= 2000

    fun validarMotivo(texto: String?): Boolean = texto?.length ?: 0 <= 500

    fun normalizarMarcaTiempo(texto: String): String? {
        val value = texto.trim()
        if (value.isEmpty()) return null
        val instant = runCatching { java.time.Instant.parse(value) }.getOrNull()
            ?: runCatching { java.time.OffsetDateTime.parse(value).toInstant() }.getOrNull()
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

    private val DMY = DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT)
    private val HORA = Regex("^(\\d{1,2}):(\\d{2})(?::\\d{2})?$")
    private val HORA_FMT = DateTimeFormatter.ofPattern("HH:mm")
    private val RUT = Regex("^(\\d{7,8})-([\\dK])$")
}