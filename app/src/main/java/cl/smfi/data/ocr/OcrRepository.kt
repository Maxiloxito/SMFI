package cl.smfi.data.ocr

import android.content.Context
import android.util.Base64
import androidx.room.withTransaction
import cl.smfi.AppContainer
import cl.smfi.data.api.ApiConfig
import cl.smfi.data.api.FIELD_OCR
import cl.smfi.data.api.FieldReport
import cl.smfi.data.api.field
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.repository.FieldPhoto
import cl.smfi.data.repository.InspectionFilters
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.inspectionDate
import com.google.mlkit.common.MlKitException
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.File
import java.time.Instant
import java.util.UUID

internal class OcrRepository(private val context: Context, private val app: AppContainer) {
    private val mutex = Mutex()
    private val background = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun works(session: LocalSession): List<OcrWork> {
        require(session.role in setOf("FISCALIZADOR", "ADMINISTRADOR"))
        return app.database.withTransaction { ids(session).mapNotNull { read(session, it) } }
    }

    suspend fun read(session: LocalSession, id: String): OcrWork? {
        UUID.fromString(id)
        require(session.role in setOf("FISCALIZADOR", "ADMINISTRADOR"))
        return app.catalogRepository.cachedDetail(session, "OCR/$id", 0L)?.let { json.decodeFromJsonElement(it) }
    }

    suspend fun create(session: LocalSession): OcrWork = mutex.withLock {
        require(session.role in setOf("FISCALIZADOR", "ADMINISTRADOR"))
        val work = OcrWork(UUID.randomUUID().toString(), Instant.now().toString())
        app.database.withTransaction {
            val existing = ids(session)
            store(session, work)
            app.catalogRepository.saveDetail(session, "OCR", 0L, buildJsonObject {
                put("ids", JsonArray((listOf(work.id) + existing).map(::JsonPrimitive)))
            })
        }
        work
    }

    suspend fun capture(session: LocalSession, work: OcrWork, bytes: ByteArray, replace: String?): OcrWork {
        val old = work.pages.firstOrNull { it.id == replace }
        require(!work.submitted && (replace == null || old != null))
        require(old != null || work.pages.size < OCR_MAX_PAGES) { "Cada trabajo admite hasta $OCR_MAX_PAGES páginas." }
        val prepared = preparePage(bytes, OcrCrop())
        val id = old?.id ?: UUID.randomUUID().toString()
        val original = OcrImages.store(context, session.userId, session.deviceId, work.id, "$id-original.jpg", bytes)
        var processed: OcrAsset? = null
        val updated = try {
            val asset = OcrImages.store(context, session.userId, session.deviceId, work.id, "$id-processed.jpg", prepared.jpeg)
            processed = asset
            val page = OcrPage(id, original, asset, qualityLow = prepared.qualityLow,
                correctedText = old?.correctedText?.takeIf { it != old.rawText }.orEmpty())
            update(session, work.copy(pages = if (old == null) work.pages + page else work.pages.map { if (it.id == id) page else it }))
        } catch (failure: Exception) {
            OcrImages.remove(context, session.userId, work.id, original)
            processed?.let { OcrImages.remove(context, session.userId, work.id, it) }
            throw failure
        }
        old?.let {
            OcrImages.remove(context, session.userId, work.id, it.original)
            OcrImages.remove(context, session.userId, work.id, it.processed)
        }
        return updated
    }

    suspend fun crop(session: LocalSession, work: OcrWork, page: OcrPage, crop: OcrCrop): OcrWork {
        val prepared = preparePage(image(session, work, page.original), crop)
        val processed = OcrImages.store(context, session.userId, session.deviceId, work.id, page.processed.name, prepared.jpeg)
        val edited = page.copy(processed = processed, crop = crop, qualityLow = prepared.qualityLow, status = "PENDING",
            method = null, rawText = "", lowConfidence = emptyList(), correctedText = page.correctedText.takeIf { it != page.rawText }.orEmpty())
        val updated = try {
            update(session, work.replace(edited))
        } catch (failure: Exception) {
            OcrImages.remove(context, session.userId, work.id, processed)
            throw failure
        }
        OcrImages.remove(context, session.userId, work.id, page.processed)
        return updated
    }

    suspend fun removePage(session: LocalSession, work: OcrWork, page: OcrPage): OcrWork {
        val remaining = work.pages.filterNot { it.id == page.id }
        val result = update(session, work.copy(pages = remaining))
        withContext(Dispatchers.IO) {
            OcrImages.remove(context, session.userId, work.id, page.original)
            OcrImages.remove(context, session.userId, work.id, page.processed)
        }
        return result
    }

    suspend fun image(session: LocalSession, work: OcrWork, asset: OcrAsset): ByteArray {
        require(read(session, work.id) != null)
        return OcrImages.read(context, session.userId, session.deviceId, work.id, asset.name, asset.file)
    }

    suspend fun update(session: LocalSession, work: OcrWork): OcrWork = mutex.withLock {
        app.database.withTransaction {
            val current = checkNotNull(read(session, work.id))
            require(!current.submitted && work.revision == current.revision) { "El trabajo cambió. Vuelve a abrirlo." }
            store(session, work.copy(revision = work.revision + 1))
        }
    }

    suspend fun recognize(session: LocalSession, work: OcrWork, page: OcrPage, online: Boolean): OcrWork {
        require(!work.submitted)
        val bytes = image(session, work, page.processed)
        var engineUnavailable = false
        val recognized = try {
            withContext(Dispatchers.Default) { recognizePageLocally(bytes) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LinkageError) {
            engineUnavailable = true
            null
        } catch (failure: MlKitException) {
            engineUnavailable = failure.errorCode in setOf(MlKitException.UNAVAILABLE, MlKitException.UNIMPLEMENTED)
            null
        } catch (_: Exception) {
            null
        }
        if (recognized != null) return applyRecognition(session, work, page, recognized, "ON_DEVICE")
        if (!engineUnavailable) return update(session, work.replace(page.copy(status = "INCOMPLETE")))
        if (work.remoteConsent && online) remote(session, work.id, page, bytes)?.let {
            return applyRecognition(session, work, page, it, "REMOTE")
        }
        return update(session, work.replace(page.copy(status = if (work.remoteConsent) "QUEUED" else "WAITING_ENGINE")))
    }

    suspend fun remoteConsent(session: LocalSession, work: OcrWork, value: Boolean): OcrWork =
        update(session, work.copy(remoteConsent = value, pages = work.pages.map {
            when {
                value && it.status == "WAITING_ENGINE" -> it.copy(status = "QUEUED")
                !value && it.status == "QUEUED" -> it.copy(status = "WAITING_ENGINE")
                else -> it
            }
        }))

    private suspend fun applyRecognition(session: LocalSession, work: OcrWork, page: OcrPage, result: OcrResult, method: String): OcrWork {
        val raw = result.rawText
        val edited = page.copy(
            rawText = raw, correctedText = page.correctedText.takeIf { it != page.rawText && it.isNotBlank() } ?: raw,
            lowConfidence = result.lowConfidence.take(100).map { it.copy(text = it.text.take(240)) },
            status = if (raw.isBlank()) "INCOMPLETE" else if (page.qualityLow) "LOW_QUALITY" else "COMPLETE", method = method,
        )
        val next = work.replace(edited)
        val projected = mapOcrFields(next.pages.map { it.correctedText })
        val prior = mapOcrFields(work.pages.map { it.correctedText })
        val mergedFields = work.fields.filter { (key, value) -> value != prior.fields[key] } + projected.fields.filterKeys {
            it !in work.fields || work.fields[it] == prior.fields[it]
        }
        return update(session, next.copy(fields = normalize(mergedFields),
            freeText = if (work.freeText.isBlank() || work.freeText == prior.freeText) projected.freeText else work.freeText))
    }

    suspend fun mapReviewedText(work: OcrWork): OcrWork {
        val mapped = mapOcrFields(work.pages.map { it.correctedText })
        val original = mapOcrFields(work.pages.map { it.rawText })
        return work.copy(fields = mergeReviewedFields(work.fields, normalize(mapped.fields)),
            freeText = if (work.freeText.isBlank() || work.freeText == original.freeText) mapped.freeText else
                (work.freeText.lineSequence() + mapped.freeText.lineSequence()).filter(String::isNotBlank).distinct().joinToString("\n"))
    }

    private suspend fun normalize(fields: Map<String, String>): Map<String, String> {
        val species = fields["Especie"]
        val place = fields["Lugar"]
        val out = fields.toMutableMap()
        if (!species.isNullOrBlank()) app.catalogRepository.getActiveSpecies().firstOrNull {
            ocrKey(it.commonName) == ocrKey(species) || ocrKey(it.scientificName) == ocrKey(species)
        }?.let { out["Especie"] = it.commonName }
        if (!place.isNullOrBlank()) app.catalogRepository.getLocations().firstOrNull {
            ocrKey(it.name) == ocrKey(place)
        }?.let { out["Lugar"] = it.name }
        fields["Fecha"]?.let { runCatching { inspectionDate(it) }.getOrNull()?.let { date -> out["Fecha"] = date } }
        return out
    }

    suspend fun resolveLink(session: LocalSession, reference: String, online: Boolean): OcrLink {
        val target = reference.trim()
        require(target.length in 1..80) { "Ingresa un folio o ID de inspección." }
        val local = app.inspectionRepository.inbox(session.userId, session.deviceId, InspectionFilters(documentType = "INSPECCION"), null).firstOrNull {
            (it.documentId.equals(target, true) || it.folio.equals(target, true)) && it.status !in setOf("ANULADO", "ARCHIVADO")
        }
        if (!online) return local?.let { OcrLink(it.documentId, it.folio) }
            ?: throw IllegalArgumentException("El informe no está disponible en este dispositivo.")
        return try {
            val response = app.apiClient.httpClient.get("/api/v1/ocr/link") {
                header(HttpHeaders.Authorization, "Bearer ${session.token}")
                parameter("reference", target)
            }
            if (!response.status.isSuccess()) {
                if (local?.local == true && response.status.value == 404) OcrLink(local.documentId, local.folio)
                else throw IllegalArgumentException("El informe no existe, está archivado o no está disponible para tu cuenta.")
            } else response.body()
        } catch (failure: java.io.IOException) {
            local?.let { OcrLink(it.documentId, it.folio) } ?: throw failure
        }
    }

    suspend fun linkOptions(session: LocalSession, query: String): Map<String, String> =
        app.inspectionRepository.inbox(session.userId, session.deviceId, InspectionFilters(documentType = "INSPECCION"), null)
            .asSequence().filter { it.status !in setOf("ANULADO", "ARCHIVADO") && (query.isBlank() ||
                it.folio.contains(query.trim(), true) || it.documentId.contains(query.trim(), true)) }
            .take(25).associate { it.documentId to listOf(it.folio, it.lugar, it.eventDate).filter(String::isNotBlank).joinToString(" · ") }

    suspend fun remoteDocument(session: LocalSession, id: String): JsonObject? {
        UUID.fromString(id)
        require(session.role in setOf("FISCALIZADOR", "ADMINISTRADOR"))
        app.catalogRepository.cachedDetail(session, "OCR", 0L)
        val response = app.apiClient.authorizedGetRaw("/api/v1/ocr/$id", session.token)
        if (!response.status.isSuccess()) return null
        val document = response.body<JsonObject>()
        app.catalogRepository.cachedDetail(session, "OCR", 0L)
        return document.takeIf { it.field("documentId") == id }
    }

    suspend fun submit(session: LocalSession, work: OcrWork, reviewed: Boolean): OcrWork = mutex.withLock {
        require(reviewed && !work.submitted && work.pages.isNotEmpty()) { "Revisa todas las páginas antes de confirmar." }
        require(work.title.length <= 160 && work.freeText.length <= 20000 && work.pages.all { it.correctedText.length <= 12000 }) {
            "Revisa la longitud del título y los textos."
        }
        require(work.fields.values.all { it.length <= 2000 }) { "Cada campo estructurado admite hasta 2.000 caracteres." }
        app.database.withTransaction {
            val current = checkNotNull(read(session, work.id))
            require(!current.submitted && current.revision == work.revision) { "El trabajo cambió. Vuelve a abrirlo para revisar la última versión." }
            val pages = work.pages.map {
                it.copy(status = if (it.status in setOf("COMPLETE", "LOW_QUALITY")) it.status else "INCOMPLETE",
                    method = it.method ?: if (it.correctedText.isNotBlank()) "MANUAL" else null)
            }
            val synced = work.copy(pages = pages, submitted = true, revision = work.revision + 1)
            val photos = pages.flatMap { listOf(it.original, it.processed) }.map { FieldPhoto(it.name, it.size, it.sha256, it.file) }
            app.fieldReports.queueTranscription(session, work.id, synced.payload(), photos)
            store(session, synced)
        }
    }

    suspend fun report(session: LocalSession, id: String): FieldReport? = app.fieldReports.detail(session, FIELD_OCR, id)

    suspend fun reopenRejected(session: LocalSession, id: String): OcrWork = mutex.withLock {
        app.database.withTransaction {
            val work = checkNotNull(read(session, id)?.takeIf { it.submitted })
            app.fieldReports.reopenRejectedTranscription(session, id)
            store(session, work.copy(submitted = false, revision = work.revision + 1))
        }
    }

    suspend fun deferExport(session: LocalSession, work: OcrWork, format: String): OcrWork = mutex.withLock {
        require(format in setOf("PDF", "CSV"))
        app.database.withTransaction {
            val stored = checkNotNull(read(session, work.id))
            require(stored.submitted)
            val updated = store(session, stored.copy(revision = stored.revision + 1, exportRequests = stored.exportRequests +
                (format to (stored.exportRequests[format] ?: UUID.randomUUID().toString()))))
            audit(session, work.id, "OCR_EXPORT_REQUESTED", format)
            updated
        }
    }

    suspend fun reconnect(session: LocalSession, prepareExport: suspend (OcrWork, String, String) -> Unit) =
        background.withLock {
            for (work in works(session)) {
                if (!work.submitted && work.remoteConsent) {
                    for (id in work.pages.filter { it.status == "QUEUED" }.map { it.id }) {
                        val latest = read(session, work.id) ?: break
                        val page = latest.pages.firstOrNull { it.id == id && it.status == "QUEUED" } ?: continue
                        if (latest.submitted || !latest.remoteConsent) break
                        val result = remote(session, latest.id, page, image(session, latest, page.processed)) ?: break
                        try {
                            applyRecognition(session, latest, page, result, "REMOTE")
                        } catch (_: IllegalArgumentException) {
                            break
                        }
                    }
                } else if (work.submitted && work.exportRequests.isNotEmpty()) {
                    val synced = report(session, work.id)?.let { it.closed && !it.pending } == true
                    if (synced) for ((format, id) in work.exportRequests) {
                        if (!exportFile(session, id).isFile) prepareExport(work, format, id)
                    }
                }
            }
        }

    suspend fun protectExport(session: LocalSession, workId: String, id: String, format: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        require(read(session, workId)?.exportRequests?.get(format) == id)
        val file = exportFile(session, id)
        val temp = File(file.parentFile, "$id.tmp")
        try {
            temp.writeText(app.cipher.encrypt(Base64.encodeToString(bytes, Base64.NO_WRAP), exportScope(session, id)))
            check(temp.renameTo(file)) { "No se pudo conservar el archivo preparado." }
            audit(session, workId, "OCR_EXPORT_READY", format)
        } finally {
            temp.delete()
        }
    }

    suspend fun preparedExport(session: LocalSession, workId: String, id: String): ByteArray? = withContext(Dispatchers.IO) {
        require(read(session, workId)?.exportRequests?.containsValue(id) == true)
        val file = exportFile(session, id)
        if (!file.isFile) null else Base64.decode(app.cipher.decrypt(file.readText(), exportScope(session, id)), Base64.NO_WRAP)
    }

    fun isReady(session: LocalSession, id: String) = exportFile(session, id).isFile

    private fun exportScope(session: LocalSession, id: String) = "ocr-export/${session.userId}/${session.deviceId}/$id"

    private fun exportFile(session: LocalSession, id: String): File {
        UUID.fromString(id)
        return File(File(context.filesDir, "ocr-exports/${session.userId}").apply { mkdirs() }, "$id.sealed")
    }

    private suspend fun remote(session: LocalSession, workId: String, page: OcrPage, bytes: ByteArray): OcrResult? {
        if (!ApiConfig.BASE_URL.startsWith("https://", true)) return null
        return try {
            val capabilities = app.apiClient.authorizedGetRaw("/api/v1/ocr/capabilities", session.token)
            if (!capabilities.status.isSuccess() || capabilities.body<JsonObject>().field("remoteAvailable") != "true") return null
            mutex.withLock {
                val work = read(session, workId)
                if (work == null || work.submitted || !work.remoteConsent ||
                    work.pages.none { it.id == page.id && it.processed.sha256 == page.processed.sha256 }) return@withLock null
                val response = app.apiClient.httpClient.post("/api/v1/ocr/recognize") {
                    header(HttpHeaders.Authorization, "Bearer ${session.token}")
                    setBody(buildJsonObject {
                        put("consent", true)
                        put("contentType", "image/jpeg")
                        put("contentBase64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    })
                }
                if (response.status.isSuccess()) response.body<OcrResult>() else null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun audit(session: LocalSession, workId: String, event: String, format: String) {
        app.database.auditLogDao().insert(AuditLogEntity(
            eventId = UUID.randomUUID().toString(), userId = session.userId, deviceId = session.deviceId,
            eventType = "FIELD_REPORT", entityType = FIELD_OCR, entityId = workId, timestamp = Instant.now().toString(),
            detailsJson = buildJsonObject { put("action", event); put("format", format) }.toString(),
        ))
    }

    private fun OcrWork.replace(page: OcrPage) = copy(pages = pages.map { if (it.id == page.id) page else it })

    private fun OcrWork.payload() = buildJsonObject {
        put("title", title.trim())
        put("fields", json.encodeToJsonElement(fields.filterValues(String::isNotBlank)))
        put("freeText", freeText)
        linkDocumentId?.let { put("linkDocumentId", it) }
        linkFolio?.let { put("linkFolio", it) }
        put("reviewed", true)
        put("pages", buildJsonArray {
            for (page in pages) add(buildJsonObject {
                put("id", page.id)
                put("originalSha256", page.original.sha256)
                put("processedSha256", page.processed.sha256)
                put("rawText", page.rawText)
                put("correctedText", page.correctedText)
                put("status", page.status)
                put("qualityLow", page.qualityLow)
                page.method?.let { put("method", it) }
                put("lowConfidence", json.encodeToJsonElement(page.lowConfidence))
            })
        })
    }

    private suspend fun ids(session: LocalSession): List<String> =
        (app.catalogRepository.cachedDetail(session, "OCR", 0L)?.get("ids") as? JsonArray).orEmpty().map { it.jsonPrimitive.content }

    private suspend fun store(session: LocalSession, work: OcrWork): OcrWork {
        app.catalogRepository.saveDetail(session, "OCR/${work.id}", 0L, json.encodeToJsonElement(work).jsonObject)
        return work
    }
}
