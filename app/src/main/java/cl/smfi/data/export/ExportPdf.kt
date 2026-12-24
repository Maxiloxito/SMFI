package cl.smfi.data.export

import android.graphics.Color
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import cl.smfi.data.decodeSignature
import cl.smfi.ui.inspectionStatus
import java.io.OutputStream
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun writeExportPdf(
    type: ExportType,
    records: List<ExportRecord>,
    generatedAt: String,
    partial: Boolean,
    output: OutputStream,
) {
    val pdf = PdfDocument()
    try {
        val writer = PdfReport(pdf, type.title)
        writer.summary(records, generatedAt, partial, type)
        for (record in records) {
            currentCoroutineContext().ensureActive()
            writer.document(type, record)
        }
        pdf.writeTo(output)
    } finally {
        pdf.close()
    }
}

internal suspend fun writeTablePdf(report: TabularExport, generatedAt: String, partial: Boolean, output: OutputStream) {
    val pdf = PdfDocument()
    try {
        PdfReport(pdf, report.title).table(report, generatedAt, partial)
        currentCoroutineContext().ensureActive()
        pdf.writeTo(output)
    } finally {
        pdf.close()
    }
}

internal fun columnWidths(minimum: List<Float>, natural: List<Float>, total: Float): List<Float> {
    val floor = minimum.sum()
    if (floor >= total) {
        var rest = total
        var cap = total
        for ((index, width) in minimum.sorted().withIndex()) {
            cap = rest / (minimum.size - index)
            if (width >= cap) break
            rest -= width
        }
        return minimum.map { minOf(it, cap) }
    }
    val extra = natural.zip(minimum) { full, least -> (full - least).coerceAtLeast(0f) }
    val wanted = extra.sum()
    val spare = total - floor
    if (wanted <= 0f) return minimum.map { it + spare / minimum.size }
    val scale = minOf(1f, spare / wanted)
    val widths = minimum.zip(extra) { least, more -> least + more * scale }
    val leftover = total - widths.sum()
    return widths.map { it + leftover / widths.size }
}

private class PdfReport(private val pdf: PdfDocument, private val title: String) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var page: PdfDocument.Page? = null
    private var number = 0
    private var y = 0f
    private var record: ExportRecord? = null
    private var watermark = ""

    fun summary(records: List<ExportRecord>, generatedAt: String, partial: Boolean, type: ExportType) = onPage {
        line("Resumen del reporte", 22f, true)
        line("Generado: $generatedAt")
        line("Cantidad de registros: ${records.size}")
        val dates = records.mapNotNull { report ->
            val date = report.fields["eventDate"].orEmpty()
            runCatching { LocalDate.parse(date) }.getOrElse {
                runCatching { LocalDate.parse(date, CHILEAN_DATE) }.getOrNull()
            }
        }
        if (dates.isNotEmpty()) line("Fechas de registro: ${exportValue("eventDate", dates.min().toString())} a ${exportValue("eventDate", dates.max().toString())}")
        if (type == ExportType.OCR) records.singleOrNull()?.let { work ->
            listOf("title" to "Informe", "Fecha" to "Fecha", "Lugar" to "Lugar", "createdBy" to "Revisado por",
                "linkFolio" to "Inspección vinculada").forEach { (key, label) ->
                work.fields[key]?.takeIf(String::isNotBlank)?.let { line("$label: $it") }
            }
        }
        if (partial) line("Reporte parcial · registros disponibles en el dispositivo", bold = true)
    }

    fun document(type: ExportType, report: ExportRecord) {
        record = report
        onPage {
            line("ID: ${report.documentId}")
            line("Estado: ${inspectionStatus(report.status)} · Versión: ${report.version} · Folio: ${exportCode(report.folioStatus)}")
            (type.columns + exportMetadata).forEach { (field, label) ->
                report.fields[field]?.takeIf(String::isNotBlank)?.let { line("$label: ${exportValue(field, it)}") }
            }
            if (type !in setOf(ExportType.CAPTURE, ExportType.OCR)) heading("Firmas")
            if (report.refusal.isNotBlank()) line("Negativa registrada: ${report.refusal}")
            if (type !in setOf(ExportType.CAPTURE, ExportType.OCR) && report.signatures.isEmpty() && report.refusal.isBlank()) line("Sin firmas registradas")
            report.signatures.forEach { (label, encoded) ->
                val trajectories = decodeSignature(encoded)
                if (trajectories.isEmpty()) {
                    line("$label: ${encoded.take(180)}")
                } else {
                    ensureRoom(85f)
                    line(label)
                    val canvas = checkNotNull(page).canvas
                    paint.color = INK
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 1.2f
                    paint.strokeCap = Paint.Cap.ROUND
                    canvas.save()
                    canvas.translate(LEFT + 4, y)
                    trajectories.forEach { stroke ->
                        val path = Path()
                        for ((index, point) in stroke.withIndex()) {
                            val x = point.first * .18f
                            val y = point.second * .055f
                            if (index == 0) {
                                path.moveTo(x, y)
                                path.lineTo(x + .1f, y)
                            } else {
                                path.lineTo(x, y)
                            }
                        }
                        canvas.drawPath(path, paint)
                    }
                    canvas.restore()
                    paint.style = Paint.Style.FILL
                    y += 62f
                }
            }
            heading("Evidencias")
            if (report.evidence.isEmpty()) line("Sin evidencias registradas")
            report.evidence.forEach {
                line(it.description())
                val photo = it.photo
                if (photo != null) {
                    val bitmap = BitmapFactory.decodeByteArray(photo, 0, photo.size, BitmapFactory.Options().apply {
                        inSampleSize = if (type == ExportType.OCR) 1 else 4
                    })
                    if (bitmap != null) {
                        try {
                            val width = if (type == ExportType.OCR) minOf(WIDTH - 2 * LEFT, 430f * bitmap.width / bitmap.height)
                                else minOf(180f, 100f * bitmap.width / bitmap.height)
                            val height = width * bitmap.height / bitmap.width
                            ensureRoom(height + 8f)
                            checkNotNull(page).canvas.drawBitmap(bitmap, null, RectF(LEFT, y, LEFT + width, y + height), null)
                            y += height + 8f
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            }
        }
    }

    suspend fun table(report: TabularExport, generatedAt: String, partial: Boolean) {
        watermark = report.mark
        onPage { tableBody(report, generatedAt, partial) }
    }

    private suspend fun tableBody(report: TabularExport, generatedAt: String, partial: Boolean) {
        line("Generado: $generatedAt")
        report.filters.forEach { (label, value) -> line("$label: $value") }
        line("Total: ${report.count}", bold = true)
        if (partial) line("Reporte parcial · datos disponibles sin conexión", bold = true)
        if (report.count == 0) line("Sin datos para los filtros indicados.")
        val largest = report.bars.maxOfOrNull { it.second }
        if (largest != null && largest > 0) {
            heading("Especies con mayor frecuencia")
            for ((label, count) in report.bars) {
                ensureRoom(33f)
                line("$label · $count")
                ensureRoom(13f)
                paint.color = ACCENT
                val width = (WIDTH - 2 * LEFT) * count / largest
                checkNotNull(page).canvas.drawRect(LEFT, y, LEFT + width, y + 7, paint)
                y += 13
            }
        }
        for (table in report.sections) {
            table.title?.let(::heading)
            val widths = tableWidths(table)
            ensureRoom(31f)
            tableRow(table.columns, widths, bold = true)
            for (row in table.rows) {
                currentCoroutineContext().ensureActive()
                tableRow(row, widths)
            }
            y += 9f
        }
    }

    private fun tableWidths(table: ExportTable): List<Float> {
        val count = table.columns.size
        val minimum = MutableList(count) { 0f }
        val natural = MutableList(count) { 0f }
        (listOf(table.columns to true) + table.rows.map { it to false }).forEach { (cells, bold) ->
            textStyle(TABLE_TEXT, bold, INK)
            cells.take(count).forEachIndexed { index, text ->
                val word = text.split(' ', '\n').maxOf { paint.measureText(it) }
                val full = text.split('\n').maxOf { paint.measureText(it) }
                minimum[index] = maxOf(minimum[index], word + CELL_PADDING)
                natural[index] = maxOf(natural[index], full + CELL_PADDING)
            }
        }
        return columnWidths(minimum, natural, WIDTH - 2 * LEFT)
    }

    private fun tableRow(cells: List<String>, widths: List<Float>, bold: Boolean = false) {
        if (widths.isEmpty()) return
        val color = if (bold) ACCENT else INK
        textStyle(TABLE_TEXT, bold, color)
        val cellsByLine = cells.take(widths.size).mapIndexed { index, text -> wrap(text, widths[index] - CELL_PADDING) }
        val starts = widths.runningFold(LEFT) { x, width -> x + width }
        val lineHeight = 13.5f
        for (index in 0 until (cellsByLine.maxOfOrNull { it.size } ?: 0)) {
            ensureRoom(lineHeight + 3f)
            textStyle(TABLE_TEXT, bold, color)
            val canvas = checkNotNull(page).canvas
            cellsByLine.forEachIndexed { cell, lines ->
                lines.getOrNull(index)?.let { canvas.drawText(it, starts[cell], y + TABLE_TEXT, paint) }
            }
            y += lineHeight
        }
        paint.color = Color.rgb(213, 224, 227)
        checkNotNull(page).canvas.drawLine(LEFT, y, WIDTH - LEFT, y, paint)
        y += 3f
    }

    private inline fun onPage(block: () -> Unit) {
        startPage()
        try {
            block()
        } finally {
            finishPage()
        }
    }

    private fun startPage() {
        val next = pdf.startPage(PdfDocument.PageInfo.Builder(WIDTH, HEIGHT, ++number).create())
        page = next
        y = 35f
        next.canvas.drawColor(Color.WHITE)
        (record?.archiveMark ?: watermark).takeIf(String::isNotBlank)?.let { mark ->
            textStyle(68f, true, Color.rgb(234, 219, 219))
            next.canvas.save()
            next.canvas.rotate(-25f, WIDTH / 2f, HEIGHT / 2f)
            next.canvas.drawText(mark, (WIDTH - paint.measureText(mark)) / 2f, HEIGHT / 2f, paint)
            next.canvas.restore()
        }
        line("SMFI · Sistema Móvil de Fiscalización Integral", 10f, true, ACCENT)
        line(title, 17f, true, ACCENT)
        record?.let { report ->
            line("Folio ${report.folio}", 15f, true)
            if (report.mark.isNotBlank()) line(report.mark, 11f, true, MARK)
        }
        paint.color = ACCENT
        next.canvas.drawLine(LEFT, y + 2, WIDTH - LEFT, y + 2, paint)
        y += 12f
    }

    private fun finishPage() {
        page?.let { active ->
            textStyle(9f, false, INK)
            active.canvas.drawText("Página $number", LEFT, HEIGHT - 19f, paint)
            pdf.finishPage(active)
        }
        page = null
    }

    private fun heading(title: String) {
        ensureRoom(38f)
        y += 7f
        line(title, 12f, true, ACCENT)
    }

    private fun ensureRoom(height: Float) {
        if (y + height <= HEIGHT - 40f) return
        finishPage()
        startPage()
    }

    private fun line(text: String, size: Float = 10.5f, bold: Boolean = false, color: Int = INK) {
        val lineHeight = size * 1.4f
        textStyle(size, bold, color)
        for (wrapped in wrap(text, WIDTH - 2 * LEFT)) {
            ensureRoom(lineHeight)
            textStyle(size, bold, color)
            checkNotNull(page).canvas.drawText(wrapped, LEFT, y + size, paint)
            y += lineHeight
        }
    }

    private fun wrap(text: String, width: Float): List<String> = buildList {
        for (raw in text.replace('\r', ' ').split('\n')) {
            var remaining = raw
            do {
                val fit = paint.breakText(remaining, true, width, null)
                val space = if (fit < remaining.length) remaining.lastIndexOf(' ', (fit - 1).coerceAtLeast(0)) else -1
                val end = if (space > 0) space else fit.coerceAtLeast(1).coerceAtMost(remaining.length)
                add(remaining.substring(0, end))
                remaining = remaining.substring(end).trimStart()
            } while (remaining.isNotEmpty())
        }
    }

    private fun textStyle(size: Float, bold: Boolean, color: Int) {
        paint.textSize = size
        paint.color = color
        paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private companion object {
        const val WIDTH = 595
        const val HEIGHT = 842
        const val LEFT = 36f
        const val TABLE_TEXT = 9.5f
        const val CELL_PADDING = 8f
        val INK = Color.rgb(29, 39, 45)
        val ACCENT = Color.rgb(0, 77, 96)
        val MARK = Color.rgb(137, 35, 31)
        val CHILEAN_DATE = DateTimeFormatter.ofPattern("dd/MM/uuuu")
    }
}

