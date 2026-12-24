package cl.smfi.data.export

import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.room.withTransaction
import cl.smfi.BuildConfig
import cl.smfi.SmfiApplication
import cl.smfi.auth.SessionPolicy
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.ocr.OcrWork
import cl.smfi.data.ocr.ocrFields
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal data class ExportDownload(val uri: Uri, val name: String, val count: Int, val partial: Boolean, val mimeType: String)
internal class ExportError(message: String) : IllegalStateException(message)
internal val exportDisplayDate: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm z").withZone(ZoneId.systemDefault())

internal class ExportRepository(app: SmfiApplication) {
    private val container = app.container
    private val resolver = app.contentResolver

    suspend fun export(
        requested: LocalSession,
        type: ExportType,
        format: ExportFormat,
        online: Boolean,
        customName: String,
        documentId: String?,
    ): ExportDownload = generate(requested, type.code, format, !online, "${type.code}-REPORTE", customName, documentId) { session ->
        documentId?.let(UUID::fromString)
        val source = ExportSources(container)
        val earlyLocal = if (online && documentId != null) source.local(type, session, documentId) else emptyList()
        val onlyLocal = earlyLocal.singleOrNull()?.let { it.pending && it.version == 0 } == true
        val official = if (online && !onlyLocal) {
            try {
                source.official(type, session, documentId, includePhotos = format == ExportFormat.PDF)
            } catch (_: IOException) {
                null
            }
        } else null
        val records = mergeExportRecords(official, source.local(type, session, documentId, includePhotos = format == ExportFormat.PDF))
        if (documentId != null && records.isEmpty()) throw ExportError("El documento no está disponible para exportar.")
        val partial = official == null
        ExportContent(partial, records.size) { output, started ->
            when (format) {
                ExportFormat.PDF -> writeExportPdf(type, records, exportDisplayDate.format(started), partial, output)
                ExportFormat.CSV -> writeExportCsv(type, records, output, partial)
            }
        }
    }

    suspend fun loadPeriodOptions(requested: LocalSession, online: Boolean): PeriodOptions = withContext(Dispatchers.IO) {
        val session = activeSession(requested)
        requirePeriodRole(session, PeriodReportType.INSPECTORS)
        val (options, _) = periodOptions(session, online)
        activeSession(session)
        options
    }

    suspend fun preview(
        requested: LocalSession, type: PeriodReportType, selection: PeriodCriteria, online: Boolean,
    ): PeriodPreview = withContext(Dispatchers.IO) {
        val session = activeSession(requested)
        requirePeriodRole(session, type)
        val selected = periodCriteria(selection.from, selection.to, selection.inspector, selection.place.takeIf { type == PeriodReportType.SPECIES })
        var partial = !online
        try {
            val source = ExportSources(container)
            val (options, verifiedOnline) = periodOptions(session, online)
            if (selected.inspector != null && options.inspectors.none { it.username == selected.inspector }) {
                throw ExportError("El fiscalizador seleccionado no figura entre las cuentas vigentes disponibles.")
            }
            val place = selected.place?.let { choice ->
                options.places.firstOrNull { it.equals(choice, ignoreCase = true) }
                    ?: throw ExportError("El lugar seleccionado no figura en los lugares de inspección disponibles.")
            }
            val criteria = selected.copy(place = place)
            val official = if (verifiedOnline) {
                try {
                    source.officialPeriod(session, type, criteria)
                } catch (_: IOException) {
                    null
                }
            } else null
            partial = official == null
            val local = source.local(ExportType.INSPECTION, session, null, includeEvidence = false)
            val report = buildPeriodReport(type, criteria, official, local, options.inspectors.associate { it.username to it.label })
            activeSession(session)
            audit(session, type.code, "PREVIEW", partial, report.count, null, report.filters)
            PeriodPreview(report, partial)
        } catch (failure: Exception) {
            if (failure !is kotlinx.coroutines.CancellationException) {
                runCatching { audit(session, type.code, "PREVIEW", partial, 0, null, selected.labels(), failure = failure.javaClass.simpleName) }
            }
            throw failure
        }
    }

    private suspend fun periodOptions(session: LocalSession, online: Boolean): Pair<PeriodOptions, Boolean> {
        val filterKey = "REPORT_FILTERS"
        if (online) {
            try {
                val options = ExportSources(container).periodOptions(session)
                container.catalogRepository.saveDetail(session, filterKey, 0L, Json.encodeToJsonElement(PeriodOptions.serializer(), options).jsonObject)
                return options to true
            } catch (_: IOException) {
            }
        }
        val cached = container.catalogRepository.cachedDetail(session, filterKey, 0L)?.let {
            Json.decodeFromJsonElement(PeriodOptions.serializer(), it)
        }
        if (cached != null) return cached to false
        val inspectors = if (session.role == "FISCALIZADOR") listOf(ReportInspector(session.username, session.fullName)) else emptyList()
        val places = container.catalogRepository.getLocations().map { it.name }.distinct().sorted()
        return PeriodOptions(inspectors, places) to false
    }

    suspend fun exportTable(requested: LocalSession, report: TabularExport, format: ExportFormat, partial: Boolean): ExportDownload =
        generate(requested, report.code, format, partial, report.code, filters = report.filters) { session ->
            val roles = when (report.code) {
                "CAPTURE_HISTORY" -> setOf("FISCALIZADOR", "CERTIFICADOR")
                "AUDITORIA" -> setOf("ADMINISTRADOR")
                "BANDEJA" -> setOf("FISCALIZADOR", "CERTIFICADOR", "ADMINISTRADOR")
                else -> setOf("FISCALIZADOR", "ADMINISTRADOR")
            }
            if (session.role !in roles) throw ExportError("Tu rol no permite exportar este reporte.")
            PeriodReportType.entries.firstOrNull { it.code == report.code }?.let { requirePeriodRole(session, it) }
            ExportContent(partial, report.count) { output, started ->
                when (format) {
                    ExportFormat.PDF -> writeTablePdf(report, exportDisplayDate.format(started), partial, output)
                    ExportFormat.CSV -> writeTableCsv(report, partial, output)
                }
            }
        }

    suspend fun publishCitation(
        requested: LocalSession, format: ExportFormat, content: ByteArray, count: Int, documentId: String?,
        filters: Map<String, String>, requestId: String,
    ): ExportDownload = generate(requested, "CITACION", format, false, "CITACION", customName = "CITACION-${requestId.take(8)}",
        documentId = documentId, filters = filters) { session ->
        require(session.role in setOf("ADMINISTRADOR", "FISCALIZADOR"))
        ExportContent(false, count) { output, _ -> output.write(content) }
    }

    suspend fun prepareOcr(requested: LocalSession, work: OcrWork, format: ExportFormat, requestId: String) = withContext(Dispatchers.IO) {
        val session = activeSession(requested)
        val bytes = ByteArrayOutputStream()
        writeOcr(session, work, format, false, bytes, Instant.now())
        activeSession(session)
        container.ocr.protectExport(session, work.id, requestId, format.name, bytes.toByteArray())
    }

    suspend fun exportOcr(requested: LocalSession, work: OcrWork, format: ExportFormat, requestId: String? = null): ExportDownload =
        generate(requested, "TRANSCRIPCION", format, false, "TRANSCRIPCION", documentId = work.id) { session ->
            require(session.role in setOf("ADMINISTRADOR", "FISCALIZADOR"))
            val current = checkNotNull(container.ocr.read(session, work.id)?.takeIf { it.submitted })
            val report = container.ocr.report(session, current.id)
            val partial = report?.let { it.pending || !it.closed } ?: true
            val prepared = requestId?.let { container.ocr.preparedExport(session, current.id, it) }
            if (requestId != null && prepared == null) throw ExportError("El archivo aún está en cola.")
            ExportContent(partial && prepared == null, 1) { output, now ->
                if (prepared != null) output.write(prepared) else writeOcr(session, current, format, partial, output, now)
            }
        }

    private suspend fun writeOcr(
        session: LocalSession, work: OcrWork, format: ExportFormat, partial: Boolean, output: OutputStream, started: Instant,
    ) {
        val report = container.ocr.report(session, work.id)
        val link = work.linkDocumentId?.let { container.inspectionRepository.cachedInspection(session.userId, it)?.folio }
            ?: work.linkFolio.orEmpty()
        val flags = work.pages.mapIndexedNotNull { index, page ->
            if (page.status == "INCOMPLETE") "Página ${index + 1}: transcripción incompleta"
            else if (page.qualityLow) "Página ${index + 1}: calidad baja" else null
        }.joinToString("\n")
        val corrected = work.pages.mapIndexed { index, page -> "Página ${index + 1}\n${page.correctedText}" }.joinToString("\n\n")
        val fields = work.fields + mapOf("title" to work.title, "linkFolio" to link, "linkDocumentId" to work.linkDocumentId.orEmpty(),
            "freeText" to work.freeText, "correctedText" to corrected, "quality" to flags, "createdBy" to session.username,
            "createdAt" to work.createdAt, "eventDate" to work.fields["Fecha"].orEmpty())
        if (format == ExportFormat.CSV) {
            val columns = listOf("Documento", "Folio vinculado") + ocrFields + listOf("Texto libre sin mapeo", "Texto corregido por página", "Calidad")
            val row = listOf(work.id, link) + ocrFields.map { work.fields[it].orEmpty() } + listOf(work.freeText, corrected, flags)
            writeTableCsv(TabularExport("TRANSCRIPCION", ExportType.OCR.title, emptyMap(), listOf(ExportTable(columns, listOf(row))), 1), partial, output)
        } else {
            val images = work.pages.mapIndexed { index, page ->
                val bytes = container.ocr.image(session, work, page.original)
                ExportEvidence("Página ${index + 1}", "${page.original.size} B", "", page.original.sha256, bytes)
            }
            val record = ExportRecord(work.id, report?.folio ?: "OCR-${work.id}", "DEFINITIVO", report?.status ?: "CERRADA",
                report?.version ?: 0, partial, fields, evidence = images)
            writeExportPdf(ExportType.OCR, listOf(record), exportDisplayDate.format(started), partial, output)
        }
    }

    private fun requirePeriodRole(session: LocalSession, type: PeriodReportType) {
        if (!type.allowed(session.role)) throw ExportError("Tu rol no permite generar este reporte.")
    }

    private data class ExportContent(val partial: Boolean, val count: Int, val write: suspend (OutputStream, Instant) -> Unit)

    private suspend fun generate(
        requested: LocalSession,
        code: String,
        format: ExportFormat,
        initiallyPartial: Boolean,
        prefix: String,
        customName: String = "",
        documentId: String? = null,
        filters: Map<String, String> = emptyMap(),
        load: suspend (LocalSession) -> ExportContent,
    ): ExportDownload = withContext(Dispatchers.IO) {
        val session = activeSession(requested)
        val started = Instant.now()
        var partial = initiallyPartial
        var count = 0
        var download: Uri? = null
        var finished = false
        try {
            val name = name(prefix, format, customName, started)
            val content = load(session)
            partial = content.partial
            count = content.count
            currentCoroutineContext().ensureActive()
            activeSession(session)
            val uri = resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, format.mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                },
            ) ?: throw ExportError("No se pudo crear el archivo en Descargas.")
            download = uri
            val output = resolver.openOutputStream(uri) ?: throw ExportError("No se pudo escribir el archivo.")
            output.use { content.write(it, started) }
            currentCoroutineContext().ensureActive()
            var actualName = name
            withContext(NonCancellable) {
                container.database.withTransaction {
                    activeSession(session)
                    val updated = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    if (updated != 1) throw ExportError("No se pudo finalizar el archivo en Descargas.")
                    actualName = displayName(uri) ?: name
                    audit(session, code, format.name, partial, count, documentId, filters, fileName = actualName)
                }
                finished = true
            }
            ExportDownload(uri, actualName, count, partial, format.mimeType)
        } catch (failure: Exception) {
            if (!finished) withContext(NonCancellable) {
                runCatching { audit(session, code, format.name, partial, count, documentId, filters, failure = failure.javaClass.simpleName) }
            }
            throw failure
        } finally {
            if (!finished) download?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
        }
    }

    suspend fun flushAudit(session: LocalSession) {
        val current = activeSession(session)
        container.syncRepository.flushClientAudit(current.userId, current.deviceId, current.token, BuildConfig.VERSION_NAME)
    }

    private suspend fun activeSession(requested: LocalSession): LocalSession {
        val current = container.repository.currentSession()
        return current?.takeIf {
            !it.locked && it.userId == requested.userId && it.deviceId == requested.deviceId &&
                it.role == requested.role && it.role in roles && it.createdAt == requested.createdAt &&
                SessionPolicy.canUnlockOffline(it.expiresAt, it.absoluteExpiresAt, Instant.now())
        } ?: throw ExportError("Inicie sesión para exportar datos.")
    }

    private suspend fun audit(
        session: LocalSession, code: String, format: String, partial: Boolean, count: Int,
        documentId: String?, filters: Map<String, String>, fileName: String? = null, failure: String? = null,
    ) {
        container.database.auditLogDao().insert(AuditLogEntity(
            eventId = UUID.randomUUID().toString(),
            userId = session.userId,
            deviceId = session.deviceId,
            eventType = when {
                code == "AUDITORIA" && failure == null -> "AUDIT_EXPORTED"
                code == "AUDITORIA" -> "AUDIT_EXPORT_FAILURE"
                failure == null -> "EXPORT_CREATED"
                else -> "EXPORT_FAILURE"
            },
            entityType = if (code == "AUDITORIA") "AUDITORIA" else "EXPORTACIONES",
            entityId = documentId ?: code,
            detailsJson = buildJsonObject {
                put("type", code)
                put("action", if (format == "PREVIEW") "PREVIEW" else "EXPORT")
                put("format", format)
                put("count", count)
                put("source", if (partial) "OFFLINE" else "ONLINE")
                put("result", if (failure != null) "FAILURE" else if (count == 0) "NO_DATA" else "SUCCESS")
                if (filters.isNotEmpty()) put("filters", buildJsonObject {
                    filters.forEach { (name, value) -> put(name.take(80), value.take(180)) }
                })
                fileName?.let { put("fileName", it) }
                failure?.let { put("error", it) }
            }.toString(),
            timestamp = Instant.now().toString(),
        ))
    }

    private fun displayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    private fun name(prefix: String, format: ExportFormat, custom: String, generated: Instant): String {
        val base = custom.trim().ifEmpty { "$prefix-${fileDate.format(generated)}" }
        if (base.length > 100 || base in setOf(".", "..") || base.any { it.isISOControl() || it in "/\\:*?\"<>|" }) {
            throw ExportError("Use un nombre de archivo válido de hasta 100 caracteres.")
        }
        val extension = ".${format.extension}"
        return if (base.endsWith(extension, ignoreCase = true)) base else base + extension
    }

    private companion object {
        val roles = setOf("FISCALIZADOR", "CERTIFICADOR", "ADMINISTRADOR")
        val fileDate = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withZone(ZoneId.systemDefault())
    }
}
