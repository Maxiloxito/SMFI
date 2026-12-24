package cl.smfi.data.export

import android.util.Base64
import androidx.room.withTransaction
import cl.smfi.SmfiApplication
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.FieldReport
import cl.smfi.data.api.field
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.repository.CitationFilters
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.citationLaws
import cl.smfi.data.repository.citationObject
import cl.smfi.data.repository.mergeCitationResults
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.UUID

@Serializable
internal data class CitationExportJob(
    val id: String, val format: ExportFormat, val documentId: String?, val filters: CitationFilters?,
    val createdAt: String, val count: Int? = null,
)

internal class CitationExports(private val app: SmfiApplication) {
    private val container get() = app.container
    private val mutex = Mutex()

    suspend fun jobs(session: LocalSession): List<CitationExportJob> {
        require(session.role in setOf("FISCALIZADOR", "ADMINISTRADOR"))
        val list = container.catalogRepository.cachedDetail(session, KEY, 0L)?.get("jobs") ?: return emptyList()
        return Json.decodeFromJsonElement(list)
    }

    suspend fun enqueue(session: LocalSession, format: ExportFormat, documentId: String?, filters: CitationFilters?): CitationExportJob =
        container.database.withTransaction {
            require((documentId != null) xor (filters?.hasCriteria() == true))
            val job = CitationExportJob(UUID.randomUUID().toString(), format, documentId, filters, Instant.now().toString())
            storeJobs(session, jobs(session) + job)
            audit(session, "CITATION_EXPORT_QUEUED", job)
            job
        }

    suspend fun prepare(session: LocalSession) = withContext(Dispatchers.IO) {
        if (session.role !in setOf("FISCALIZADOR", "ADMINISTRADOR")) return@withContext
        mutex.withLock {
            for (job in jobs(session).filter { it.count == null }) {
                try {
                    val completed = prepareOne(session, job) ?: continue
                    container.database.withTransaction {
                        storeJobs(session, jobs(session).map { if (it.id == completed.id) completed else it })
                        audit(session, "CITATION_EXPORT_READY", completed)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    private suspend fun prepareOne(session: LocalSession, job: CitationExportJob): CitationExportJob? {
        val content = ByteArrayOutputStream()
        val now = exportDisplayDate.format(Instant.now())
        val id = job.documentId
        val count: Int
        if (id != null) {
            val source = ExportSources(container)
            if (container.fieldReports.detail(session, FIELD_CITATION, id)?.pending == true) return null
            val records = source.official(ExportType.CITATION, session, id)
            count = records.size
            when (job.format) {
                ExportFormat.PDF -> writeExportPdf(ExportType.CITATION, records, now, false, content)
                ExportFormat.CSV -> writeExportCsv(ExportType.CITATION, records, content)
            }
        } else {
            val filters = checkNotNull(job.filters)
            val records = citationSearchAll(session, filters)
            val report = citationTable(records, filters)
            count = report.count
            when (job.format) {
                ExportFormat.PDF -> writeTablePdf(report, now, false, content)
                ExportFormat.CSV -> writeTableCsv(report, false, content)
            }
        }
        val file = file(session, job)
        val data = Base64.encodeToString(content.toByteArray(), Base64.NO_WRAP)
        file.writeText(container.cipher.encrypt(data, key(session, job)))
        return job.copy(count = count)
    }

    suspend fun citationSearchAll(session: LocalSession, filters: CitationFilters): List<FieldReport> {
        val official = mutableListOf<FieldReport>()
        var page = 1
        do {
            val (items, total) = container.fieldReports.searchCitations(session, filters, page++)
            official += items
        } while (items.isNotEmpty() && official.size < total)
        val local = container.fieldReports.visible(session.userId, session.deviceId, FIELD_CITATION).filter { it.pending }
        return mergeCitationResults(official, local, filters)
    }

    suspend fun download(session: LocalSession, job: CitationExportJob): ExportDownload = withContext(Dispatchers.IO) {
        mutex.withLock {
            val requested = checkNotNull(jobs(session).firstOrNull { it.id == job.id && it.count != null })
            val ready = prepareOne(session, requested) ?: throw ExportError("Hay cambios pendientes en la citación.")
            container.database.withTransaction { storeJobs(session, jobs(session).map { if (it.id == ready.id) ready else it }) }
            val content = Base64.decode(container.cipher.decrypt(file(session, ready).readText(), key(session, ready)), Base64.NO_WRAP)
            ExportRepository(app).publishCitation(session, ready.format, content, checkNotNull(ready.count), ready.documentId,
                ready.filters?.safeLabels().orEmpty(), ready.id)
        }
    }

    suspend fun remove(session: LocalSession, job: CitationExportJob) = mutex.withLock {
        container.database.withTransaction { storeJobs(session, jobs(session).filterNot { it.id == job.id }) }
        withContext(Dispatchers.IO) { file(session, job).delete() }
    }

    private fun file(session: LocalSession, job: CitationExportJob): File {
        UUID.fromString(job.id)
        return File(File(app.filesDir, "citacion-exportaciones/${session.userId}").apply { mkdirs() }, "${job.id}.sealed")
    }

    private suspend fun storeJobs(session: LocalSession, jobs: List<CitationExportJob>) =
        container.catalogRepository.saveDetail(session, KEY, 0L, buildJsonObject { put("jobs", Json.encodeToJsonElement(jobs)) })

    private fun key(session: LocalSession, job: CitationExportJob) = "$KEY/${session.userId}/${session.deviceId}/${job.id}"

    private suspend fun audit(session: LocalSession, event: String, job: CitationExportJob) {
        container.database.auditLogDao().insert(AuditLogEntity(
            eventId = UUID.randomUUID().toString(), userId = session.userId, deviceId = session.deviceId, eventType = event,
            entityType = FIELD_CITATION, entityId = job.documentId ?: job.id, timestamp = Instant.now().toString(),
            detailsJson = buildJsonObject {
                put("requestId", job.id)
                put("format", job.format.name)
                put("filters", Json.encodeToJsonElement(job.filters?.safeLabels().orEmpty()))
                job.count?.let { put("count", it) }
            }.toString(),
        ))
    }

    private companion object { const val KEY = "CITATION_EXPORTS" }
}

internal fun citationTable(rows: List<FieldReport>, filters: CitationFilters): TabularExport {
    val records = rows.map { ExportRecord(it.documentId, it.folio, it.folioStatus, it.status, it.version) }
    val table = ExportTable(listOf("Folio", "Emisión", "Fiscalizador", "Infractor", "Normativa", "Estado", "Marca"),
        rows.zip(records) { it, report ->
            listOf(it.folio, exportValue("issuedDate", it.payload.field("issuedDate")), it.createdBy, it.payload.citationObject("offender").field("name"),
                citationLaws[it.payload.field("law")].orEmpty(), it.status, report.mark)
        })
    val mark = records.map { it.archiveMark }.distinct().singleOrNull().orEmpty()
    return TabularExport(FIELD_CITATION, "Listado de citaciones", filters.safeLabels(), listOf(table), rows.size, mark = mark)
}
