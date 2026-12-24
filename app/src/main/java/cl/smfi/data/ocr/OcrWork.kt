package cl.smfi.data.ocr

import kotlinx.serialization.Serializable
import java.text.Normalizer
import java.util.Locale

internal const val OCR_MAX_PAGES = 12

@Serializable
internal data class OcrCrop(
    val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f,
    val topInset: Float = 0f, val bottomInset: Float = 0f, val angle: Float = 0f,
) {
    fun valid() = listOf(left, top, right, bottom).all { it in 0f..1f } &&
        right - left >= .15f && bottom - top >= .15f && topInset in 0f..0.44f &&
        bottomInset in 0f..0.44f && angle in -180f..180f
}

@Serializable
internal data class OcrAsset(val name: String, val size: Int, val sha256: String, val file: String)

@Serializable
internal data class OcrSegment(val text: String, val confidence: Float? = null)

@Serializable
internal data class OcrResult(val rawText: String, val lowConfidence: List<OcrSegment> = emptyList())

@Serializable
internal data class OcrPage(
    val id: String, val original: OcrAsset, val processed: OcrAsset,
    val crop: OcrCrop = OcrCrop(), val qualityLow: Boolean = false,
    val status: String = "PENDING", val method: String? = null,
    val rawText: String = "", val correctedText: String = "", val lowConfidence: List<OcrSegment> = emptyList(),
)

@Serializable
internal data class OcrWork(
    val id: String, val createdAt: String, val revision: Int = 0,
    val title: String = "", val pages: List<OcrPage> = emptyList(),
    val fields: Map<String, String> = emptyMap(), val freeText: String = "",
    val linkDocumentId: String? = null, val linkFolio: String? = null,
    val remoteConsent: Boolean = false, val submitted: Boolean = false,
    val exportRequests: Map<String, String> = emptyMap(),
)

@Serializable
internal data class OcrLink(val documentId: String, val folio: String)

internal val ocrFields = listOf("Fecha", "Hora", "Lugar", "Folio", "Fiscalizador", "Embarcación", "Especie", "Cantidad", "Peso", "Observaciones")
private val normalizedFields = ocrFields.associateBy(::ocrKey)

internal data class OcrMapping(val fields: Map<String, String>, val freeText: String)

internal fun mergeReviewedFields(existing: Map<String, String>, corrected: Map<String, String>): Map<String, String> =
    existing.filterValues(String::isNotBlank) + corrected

internal fun mapOcrFields(pages: List<String>): OcrMapping {
    val fields = linkedMapOf<String, String>()
    val free = mutableListOf<String>()
    for (line in pages.asSequence().flatMap(String::lineSequence)) {
        val delimiter = line.indexOf(':')
        val field = if (delimiter > 0) normalizedFields[ocrKey(line.substring(0, delimiter))] else null
        val value = if (field != null) line.substring(delimiter + 1).trim() else ""
        if (field != null && value.isNotBlank() && field !in fields) fields[field] = value
        else free += line
    }
    return OcrMapping(fields, free.joinToString("\n").trim())
}

internal fun ocrKey(value: String): String =
    Normalizer.normalize(value.trim().lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
