package cl.smfi.data.export

import cl.smfi.data.ocr.ocrFields
import java.io.BufferedWriter
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import cl.smfi.data.repository.activationOptions
import cl.smfi.data.repository.cometidoOptions
import cl.smfi.data.repository.operationOptions
import cl.smfi.data.repository.vesselOptions

internal enum class ExportType(val code: String, val title: String, val columns: List<Pair<String, String>>) {
    COMETIDO("COMETIDO", "Informe de Cometido", listOf(
        "cometidoType" to "Tipo de cometido",
        "eventDate" to "Fecha", "startTime" to "Hora de inicio", "endTime" to "Hora de término",
        "activities" to "Actividades", "participants" to "Participantes", "vehicles" to "Vehículos",
        "viaticType" to "Viático", "overtimeType" to "HHEE (%)", "overtimeQty" to "Cantidad HHEE",
        "observations" to "Observaciones",
    )),
    INSPECTION("INSPECCION", "Informe de Inspección", listOf(
        "eventDate" to "Fecha", "eventTime" to "Hora",
        "comuna" to "Comuna", "lugar" to "Lugar", "placeType" to "Tipo de lugar",
        "rut" to "RUT del titular", "unit" to "Unidad fiscalizada", "tool" to "Arte de pesca",
        "cr" to "CR", "pr" to "PR", "adminMeasure" to "Medida administrativa",
        "cometidoNumber" to "Número de cometido", "species" to "Especies", "inspectors" to "Fiscalizadores",
        "observations" to "Observaciones",
    )),
    LANDING("CONTROL_DESEMBARQUE", "Acta de Control de Desembarque", listOf(
        "vesselType" to "Tipo de embarcación", "eventDate" to "Fecha",
        "entryTime" to "Hora de ingreso", "exitTime" to "Hora de salida",
        "vesselName" to "Embarcación", "registrationNumber" to "Número de registro",
        "representativeName" to "Armador o representante", "landingPlace" to "Lugar de desembarque",
        "areaCode" to "Área", "operationType" to "Tipo de operación",
        "activationType" to "Activación", "activationNumber" to "Número de activación",
        "activationDate" to "Fecha de activación", "activationTime" to "Hora de activación",
        "announcedResources" to "Recursos anunciados (especie / toneladas)",
        "unloadingStartDate" to "Fecha de inicio de descarga", "unloadingStartTime" to "Hora de inicio de descarga",
        "unloadingEndDate" to "Fecha de término de descarga", "unloadingEndTime" to "Hora de término de descarga",
        "curNumber" to "Número CUR", "plant" to "Planta", "totalUnloaded" to "Total descargado (toneladas)",
        "summary" to "Resumen por especie", "colleague" to "Fiscalizador acompañante",
        "warnings" to "Advertencias de veda", "observations" to "Observaciones",
        "automaticObservations" to "Observaciones automáticas",
    )),
    CAPTURE("CAPTURA", "Registro de Captura", listOf(
        "eventDate" to "Fecha", "eventTime" to "Hora", "vesselName" to "Embarcación", "registrationNumber" to "Matrícula",
        "landingPlace" to "Puerto de desembarque", "areaCode" to "Área", "commonName" to "Especie",
        "scientificName" to "Nombre científico", "conservationCategory" to "Conservación", "quantity" to "Cantidad",
        "weightKg" to "Peso (kg)", "regulatoryStatus" to "Estado regulatorio", "warnings" to "Advertencias",
        "observations" to "Observaciones", "sourceDocumentId" to "Documento de origen",
    )),
    CITATION("CITACION", "Citación", listOf(
        "issuedDate" to "Fecha de emisión", "inspectionId" to "Inspección de origen", "offender" to "Infractor",
        "representative" to "Representante", "court" to "Juzgado", "hearingDate" to "Fecha de comparecencia",
        "hearingTime" to "Hora de comparecencia", "eventDate" to "Fecha de infracción", "eventTime" to "Hora de infracción",
        "place" to "Lugar de infracción", "latitude" to "Latitud", "longitude" to "Longitud", "description" to "Descripción",
        "law" to "Normativa", "article" to "Artículo", "literal" to "Literal", "notificationMethod" to "Forma de notificación",
        "via" to "Destinatario", "notificationStatus" to "Estado del correo", "seizure" to "Incautación",
        "witnesses" to "Testigos", "vehicles" to "Vehículos", "officerName" to "Funcionario denunciante",
        "closedAt" to "Fecha y hora de emisión registrada", "archiveDevice" to "Dispositivo de archivo o anulación",
    )),
    OCR("TRANSCRIPCION", "Transcripción de informe físico", listOf(
        "title" to "Informe", "linkFolio" to "Folio vinculado", "linkDocumentId" to "Documento vinculado",
    ) + ocrFields.map { it to it } + listOf("correctedText" to "Texto corregido por página", "freeText" to "Texto libre sin mapeo",
        "quality" to "Observaciones de calidad")),
}

internal enum class ExportFormat(val extension: String, val mimeType: String) {
    PDF("pdf", "application/pdf"), CSV("csv", "text/csv"),
}

internal data class ExportRecord(
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val status: String,
    val version: Int,
    val pending: Boolean = false,
    val fields: Map<String, String> = emptyMap(),
    val signatures: Map<String, String> = emptyMap(),
    val refusal: String = "",
    val evidence: List<ExportEvidence> = emptyList(),
    val inspectorUsernames: List<String> = emptyList(),
    val inspectedSpecies: Map<Long, String> = emptyMap(),
) {
    val provisional: Boolean get() = folioStatus == "PROVISIONAL" || folio.startsWith("PROV-")
    val archiveMark: String
        get() = when (status) {
            "ANULADO", "ANULADA", "ARCHIVADO", "ARCHIVADA" -> status
            else -> ""
        }
    val mark: String get() = listOfNotNull("PROVISIONAL".takeIf { provisional }, archiveMark.takeIf(String::isNotEmpty))
        .joinToString(" / ")
}

internal data class ExportEvidence(val fileName: String, val size: String, val capturedAt: String, val checksum: String, val photo: ByteArray? = null) {
    fun description() = listOf(fileName, size, exportValue("capturedAt", capturedAt), checksum).filter(String::isNotBlank).joinToString(" · ")
}

internal fun mergeExportRecords(official: List<ExportRecord>?, local: List<ExportRecord>): List<ExportRecord> {
    val combined = if (official == null) {
        local.associateBy(ExportRecord::documentId)
    } else {
        val byId = official.associateBy(ExportRecord::documentId).toMutableMap()
        local.filter(ExportRecord::pending).forEach { pending ->
            val central = byId[pending.documentId]
            if (central?.archiveMark.isNullOrEmpty()) {
                val reconciled = central?.takeIf { pending.provisional && !it.provisional }
                byId[pending.documentId] = pending.copy(
                    folio = reconciled?.folio ?: pending.folio,
                    folioStatus = reconciled?.folioStatus ?: pending.folioStatus,
                    evidence = (central?.evidence.orEmpty() + pending.evidence).distinctBy { it.checksum.ifBlank { it.description() } },
                )
            }
        }
        byId
    }
    return combined.values.sortedWith(compareByDescending<ExportRecord> { it.fields["eventDate"].orEmpty() }.thenBy { it.documentId })
}

internal val exportMetadata = listOf(
    "createdBy" to "Creado por", "createdAt" to "Creado el", "updatedAt" to "Última modificación",
    "archivedBy" to "Anulado o archivado por", "archivedAt" to "Anulado o archivado el", "archiveReason" to "Motivo de anulación o archivo",
)

internal data class ExportTable(val columns: List<String>, val rows: List<List<String>>, val title: String? = null)

internal data class TabularExport(
    val code: String,
    val title: String,
    val filters: Map<String, String>,
    val sections: List<ExportTable>,
    val count: Int,
    val bars: List<Pair<String, Int>> = emptyList(),
    val mark: String = "",
)

internal fun writeExportCsv(type: ExportType, records: List<ExportRecord>, output: OutputStream, partial: Boolean = false) {
    val columns = type.columns + exportMetadata
    val writer = output.bufferedWriter(Charsets.UTF_8)
    if (partial && type == ExportType.CAPTURE) writer.writeCsvRow(listOf("Origen", "Parcial (sin conexión)"))
    writer.writeCsvRow(listOf("ID", "Folio", "Estado del folio", "Estado", "Marca", "Versión") +
        columns.map { it.second } + listOf("Firmas registradas", "Negativa de firma", "Evidencias"))
    records.forEach { record ->
        writer.writeCsvRow(listOf(record.documentId, record.folio, record.folioStatus, record.status, record.mark, record.version.toString()) +
            columns.map { record.fields[it.first].orEmpty() } +
            listOf(record.signatures.keys.joinToString(" / "), record.refusal, record.evidence.joinToString(" / ") { it.description() }))
    }
    writer.flush()
}

internal fun writeTableCsv(report: TabularExport, partial: Boolean, output: OutputStream) {
    val writer = output.bufferedWriter(Charsets.UTF_8)
    val width = maxOf(2, report.sections.maxOfOrNull { it.columns.size } ?: 0)
    fun row(cells: List<String>) = writer.writeCsvRow(cells + List(maxOf(0, width - cells.size)) { "" })
    row(listOf("Reporte", report.title))
    row(listOf("Origen", if (partial) "Parcial (sin conexión)" else "En línea"))
    report.filters.forEach { (name, value) -> row(listOf(name, value)) }
    row(listOf("Total", report.count.toString()))
    if (report.count == 0) row(listOf("Resultado", "Sin datos"))
    report.sections.forEach { table ->
        row(emptyList())
        table.title?.let { row(listOf(it)) }
        row(table.columns)
        table.rows.forEach { row(it) }
    }
    writer.flush()
}

private fun BufferedWriter.writeCsvRow(cells: List<String>) {
    append(cells.joinToString(",") { csvValue(it) }).append("\r\n")
}

private fun csvValue(input: String): String {
    val startsFormula = input.trimStart().firstOrNull() in setOf('=', '+', '-', '@') && input.toBigDecimalOrNull() == null
    val value = if (startsFormula || input.startsWith('\t') || input.startsWith('\r')) "'$input" else input
    return if (value.any { it == ',' || it == '\r' || it == '\n' || it == '"' }) {
        "\"" + value.replace("\"", "\"\"") + "\""
    } else {
        value
    }
}


private val exportDateTime = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneId.systemDefault())
private val exportDate = DateTimeFormatter.ofPattern("dd/MM/yyyy")
private val exportCodes = mapOf(
    "IQUIQUE" to "Iquique", "HUARA" to "Huara", "PLANTA" to "Planta", "CALETA" to "Caleta",
    "TRANSPORTADORA" to "Transportadora", "VEDA" to "Veda",
)
private val exportChoices = mapOf(
    "cometidoType" to cometidoOptions, "vesselType" to vesselOptions, "operationType" to operationOptions,
    "activationType" to activationOptions,
)

internal fun exportValue(key: String, value: String): String = when {
    key.endsWith("At") -> runCatching { exportDateTime.format(Instant.parse(value)) }.getOrDefault(value)
    key.endsWith("Date") -> runCatching { exportDate.format(LocalDate.parse(value)) }.getOrDefault(value)
    key in setOf("comuna", "placeType", "adminMeasure") -> exportCodes[value.uppercase()] ?: value
    else -> exportChoices[key]?.get(value)?.takeIf(String::isNotBlank) ?: value
}

internal fun exportCode(value: String): String = value.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }
