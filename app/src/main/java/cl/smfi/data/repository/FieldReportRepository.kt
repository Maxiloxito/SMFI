package cl.smfi.data.repository

import androidx.room.withTransaction
import cl.smfi.auth.SessionPolicy
import cl.smfi.data.api.ApiClient
import cl.smfi.data.api.ApiFailure
import cl.smfi.data.api.FIELD_COMETIDO
import cl.smfi.data.api.FIELD_LANDING
import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.FIELD_OCR
import cl.smfi.data.api.FieldReport
import cl.smfi.data.api.field
import cl.smfi.data.api.fieldEvidenceLimit
import cl.smfi.data.api.fieldTerminalStates
import cl.smfi.data.api.rows
import cl.smfi.data.crypto.KeystoreCipher
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.db.InspectionCacheEntity
import cl.smfi.data.db.InspectionDraftEntity
import cl.smfi.data.db.InspectionEditEntity
import cl.smfi.data.db.InspectionEvidenceLocalEntity
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.db.SyncQueueEntity
import cl.smfi.data.db.effectiveAt
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal data class FieldPhoto(val fileName: String, val size: Int, val sha256: String, val uri: String, val contentType: String = "image/jpeg")

class FieldReportRepository(
    private val db: SmfiDatabase,
    private val api: ApiClient,
    private val cipher: KeystoreCipher?,
    private val folios: FolioRepository,
    private val inspections: InspectionRepository,
    private val catalogs: CatalogRepository? = null,
    private val clock: () -> Instant = Instant::now,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val cache = db.inspectionCacheDao()
    private val drafts = db.inspectionDraftDao()
    private val queue = db.syncQueueDao()
    private val retained = setOf("SINCRONIZADO", "SUPERADO")
    private val terminal = fieldTerminalStates
    private fun now() = clock().toString()
    private fun hash(payload: String) = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private fun parse(raw: String) = json.decodeFromString<JsonObject>(raw)
    private fun root(type: String) = when (type) {
        FIELD_COMETIDO -> "/api/cometidos"
        FIELD_CAPTURE -> "/api/v1/captures"
        FIELD_CITATION -> "/api/v1/citations"
        FIELD_OCR -> "/api/v1/ocr"
        else -> "/api/v1/landings"
    }
    private fun cacheKey(userId: Long, id: String) = "cache/$userId/$id"
    private fun editKey(userId: Long, id: String, operation: String) = "field-edit/$userId/$id/$operation"
    private fun active(session: LocalSession) = with(session) {
        !locked && SessionPolicy.canUnlockOffline(expiresAt, absoluteExpiresAt, clock())
    }

    private suspend fun read(path: String, token: String): JsonObject {
        val response = api.authorizedGetRaw(path, token)
        if (!response.status.isSuccess()) throw ApiFailure("HTTP_${response.status.value}", "No se pudo consultar el documento.")
        return response.body()
    }

    private suspend fun validateSession(session: LocalSession) {
        val current = db.sessionDao().current()
        require(active(session) && current?.userId == session.userId && current.deviceId == session.deviceId &&
            current.role == session.role && current.createdAt == session.createdAt &&
            !current.locked && SessionPolicy.canUnlockOffline(current.expiresAt, current.absoluteExpiresAt, clock())) {
            "Tu sesión ya no está disponible."
        }
    }

    private fun decode(row: InspectionCacheEntity): FieldReport =
        json.decodeFromString(cipher?.decrypt(row.snapshot, cacheKey(row.userId, row.documentId)) ?: row.snapshot)

    suspend fun refresh(userId: Long, type: String, token: String): List<FieldReport> {
        val result = mutableListOf<FieldReport>()
        var offset = 0
        do {
            val snapshot = if (type == FIELD_COMETIDO) "&includeSnapshot=true" else ""
            val page = read("${root(type)}?limit=25&offset=$offset$snapshot", token)
            val items = page.rows("data")
            for (item in items) {
                val report = if (type == FIELD_COMETIDO && item["cometido"] == null) {
                    refreshOne(userId, type, item.field("documentId"), token)
                } else {
                    val detail = remote(type, item)
                    store(userId, detail, full = false)
                    detail
                }
                result.add(report)
            }
            offset += items.size
        } while (items.isNotEmpty() && offset < page.field("total").toLong())
        return result
    }

    suspend fun refreshOne(userId: Long, type: String, id: String, token: String): FieldReport {
        UUID.fromString(id)
        val endpoint = if (type == FIELD_COMETIDO) "${root(type)}/document/$id" else "${root(type)}/$id"
        val report = remote(type, read(endpoint, token))
        check(report.documentId == id) { "El servidor devolvió otro documento." }
        store(userId, report, full = true)
        return report
    }

    internal suspend fun searchCitations(session: LocalSession, filters: CitationFilters, page: Int): Pair<List<FieldReport>, Int> {
        validateSession(session)
        val response = api.httpClient.post("${root(FIELD_CITATION)}/search?page=$page") {
            header(HttpHeaders.Authorization, "Bearer ${session.token}")
            setBody(filters)
        }
        if (!response.status.isSuccess()) throw ApiFailure("HTTP_${response.status.value}", "No se pudieron consultar las citaciones.")
        val raw = response.body<JsonObject>()
        return db.withTransaction {
            validateSession(session)
            val rows = raw.rows("items").map { remote(FIELD_CITATION, it) }
            rows.forEach { store(session.userId, it, full = false) }
            rows to raw.field("total").toInt()
        }
    }

    internal suspend fun evidenceBytes(session: LocalSession, type: String, id: String, evidenceId: Long): ByteArray {
        validateSession(session)
        UUID.fromString(id)
        val response = api.authorizedGetRaw("${root(type)}/$id/evidence/$evidenceId", session.token)
        require(response.status.isSuccess()) { "La evidencia no está disponible." }
        validateSession(session)
        return response.body()
    }

    internal suspend fun refreshCaptureRegulations(session: LocalSession) {
        if (session.role !in setOf("FISCALIZADOR", "CERTIFICADOR")) return
        val data = read("${root(FIELD_CAPTURE)}/regulations", session.token)
        catalogs?.saveDetail(session, "CAPTURE_REGULATIONS", 0L, data)
    }

    internal suspend fun captureVessels(session: LocalSession, online: Boolean): List<JsonObject> {
        validateSession(session)
        if (online) {
            val response = api.authorizedGetRaw("${root(FIELD_CAPTURE)}/vessels", session.token)
            if (response.status.isSuccess()) {
                val rows = response.body<JsonArray>()
                catalogs?.saveDetail(session, "CAPTURE_VESSELS", 0L, buildJsonObject { put("items", rows) })
            }
        }
        val official = catalogs?.cachedDetail(session, "CAPTURE_VESSELS", 0L)?.rows("items").orEmpty()
        val local = visible(session.userId, session.deviceId, FIELD_CAPTURE) + visible(session.userId, session.deviceId, FIELD_LANDING)
        val pending = local.mapNotNull { report ->
            if (report.status in terminal) return@mapNotNull null
            val form = report.payload
            val name = form.field("vesselName")
            val registration = form.field("registrationNumber")
            if (name.isBlank() && registration.isBlank()) null else buildJsonObject {
                put("key", vesselKey(name, registration))
                put("name", name.ifBlank { registration })
                put("registration", registration)
            }
        }
        return (official + pending).distinctBy { it.field("key") }.sortedBy { it.field("name").lowercase() }
    }

    internal suspend fun captureHistory(session: LocalSession, vessel: String, online: Boolean): Pair<List<JsonObject>, Boolean> {
        validateSession(session)
        val scope = "CAPTURE_HISTORY/$vessel"
        if (online) {
            val rows = mutableListOf<JsonObject>()
            do {
                val response = api.httpClient.get("${root(FIELD_CAPTURE)}/history") {
                    header(HttpHeaders.Authorization, "Bearer ${session.token}")
                    parameter("vessel", vessel)
                    parameter("limit", 100)
                    parameter("offset", rows.size)
                }
                if (!response.status.isSuccess()) throw ApiFailure("HTTP_${response.status.value}", "La embarcación aún no está disponible en el registro central.")
                val page = response.body<JsonObject>()
                val items = page.rows("items")
                rows += items
            } while (items.isNotEmpty() && rows.size < page.field("total").toInt())
            val unique = rows.distinctBy { Triple(it.field("documentId"), it.field("speciesId"), it.field("captureId")) }
            catalogs?.saveDetail(session, scope, 0L, buildJsonObject { put("items", JsonArray(unique)) })
        }
        val result = catalogs?.cachedDetail(session, scope, 0L)?.rows("items").orEmpty()
        if (online) return (localCaptureHistory(session, vessel).filter { it.field("draft") == "true" } + result) to false
        val local = localCaptureHistory(session, vessel)
        val covered = local.filter { it.field("captureId").isNotBlank() }.map { it.field("documentId") to it.field("speciesId") }.toSet()
        return (local + result).filterNot { it.field("captureId").isBlank() && (it.field("documentId") to it.field("speciesId")) in covered }
            .distinctBy { Triple(it.field("documentId"), it.field("speciesId"), it.field("captureId")) }
            .sortedWith(compareByDescending<JsonObject> { it.field("date") }.thenByDescending { it.field("eventTime") }) to true
    }

    private suspend fun localCaptureHistory(session: LocalSession, vessel: String): List<JsonObject> {
        val landings = visible(session.userId, session.deviceId, FIELD_LANDING).filter { it.closed && it.status !in terminal }
            .associateBy { it.documentId }
        val inspectionSources = inspections.inbox(session.userId, session.deviceId, InspectionFilters(documentType = "INSPECCION"), null)
            .filter { it.status !in terminal }.associateBy { it.documentId }
        val regulations = catalogs?.cachedDetail(session, "CAPTURE_REGULATIONS", 0L)?.rows("quotas").orEmpty()
        fun row(source: String, type: String, folio: String, mark: String, data: JsonObject, speciesId: String,
                speciesName: String, scientificName: String, date: String, time: String, extra: JsonObject) = buildJsonObject {
            put("documentId", source)
            put("sourceType", type)
            put("folio", folio)
            put("folioStatus", mark)
            put("date", date)
            put("eventTime", time)
            put("place", data.field("landingPlace"))
            put("areaCode", data.field("areaCode"))
            put("vesselKey", vessel)
            put("speciesId", speciesId)
            put("speciesName", speciesName)
            put("scientificName", scientificName)
            put("quotas", JsonArray(regulations.filter { it.field("speciesId") == speciesId && date in it.field("startsOn")..it.field("endsOn") &&
                (it.field("areaCode").isBlank() || it.field("areaCode") == data.field("areaCode")) &&
                (it.field("vesselKey").isBlank() || it.field("vesselKey") == vessel) }))
            extra.forEach { (key, value) -> put(key, value) }
        }
        val captures = visible(session.userId, session.deviceId, FIELD_CAPTURE).filter { it.status !in terminal }.mapNotNull {
            val draft = !it.closed && it.status != "CERRADA"
            val form = it.payload
            if (vesselKey(form.field("vesselName"), form.field("registrationNumber")) != vessel) return@mapNotNull null
            val source = form.field("sourceDocumentId")
            val sourceFolio = if (form.field("sourceType") == "INSPECCION") inspectionSources[source]?.folio else landings[source]?.folio
            val type = if (sourceFolio == null) FIELD_CAPTURE else form.field("sourceType")
            val folio = sourceFolio ?: it.folio.takeIf { draft } ?: return@mapNotNull null
            val status = landings[source]?.folioStatus ?: if (folio.startsWith("PROV-")) "PROVISIONAL" else "DEFINITIVO"
            row(source.takeIf { sourceFolio != null }.orEmpty(), type, folio, status, form, form.field("speciesId"),
                form.field("commonName").ifBlank { form.field("speciesName") }, form.field("scientificName"),
                form.field("eventDate"), form.field("eventTime"), buildJsonObject {
                    put("captureId", it.documentId)
                    if (draft) put("draft", true)
                    put("quantity", form.field("quantity")); put("weightKg", form.field("weightKg"))
                    put("observations", form.field("observations"))
                })
        }
        val landingsByVessel = landings.values.filter {
            vesselKey(it.payload.field("vesselName"), it.payload.field("registrationNumber")) == vessel
        }.flatMap { doc ->
            val form = doc.payload
            form.rows("summary").map { resource ->
                val id = resource.field("speciesId")
                val species = id.toLongOrNull()?.let { db.catalogSpeciesDao().findById(it) }
                val total = landingTotal(resource)?.toBigDecimal()
                row(doc.documentId, FIELD_LANDING, doc.folio, doc.folioStatus, form, id, species?.commonName ?: "#$id",
                    species?.scientificName.orEmpty(), form.field("eventDate"), form.field("unloadingStartTime"), buildJsonObject {
                        total?.let { put("weightKg", it.movePointRight(3).stripTrailingZeros().toPlainString()) }
                    })
            }
        }
        return captures + landingsByVessel
    }

    internal suspend fun captureOrigin(session: LocalSession, type: String, id: String, online: Boolean): JsonObject? {
        validateSession(session)
        UUID.fromString(id)
        require(type in setOf("INSPECCION", FIELD_LANDING))
        val scope = "CAPTURE_ORIGIN/$type/$id"
        if (online) {
            val snapshot = read("${root(FIELD_CAPTURE)}/source/$type/$id", session.token)
            catalogs?.saveDetail(session, scope, 0L, snapshot)
            return snapshot
        }
        return catalogs?.cachedDetail(session, scope, 0L)
    }

    internal suspend fun auditQuery(session: LocalSession, type: String, details: JsonObject) = db.withTransaction {
        validateSession(session)
        db.auditLogDao().insert(AuditLogEntity(
            eventId = UUID.randomUUID().toString(), userId = session.userId, deviceId = session.deviceId,
            eventType = "FIELD_REPORT", entityType = type, entityId = null,
            detailsJson = JsonObject(details + ("action" to JsonPrimitive("SEARCH"))).toString(), timestamp = now(),
        ))
    }

    private suspend fun captureRegulatory(
        payload: JsonObject, bans: List<JsonObject>, session: LocalSession?, documentId: String?,
    ): JsonObject {
        val id = payload.field("speciesId").toLongOrNull()
        val official = id?.let { db.catalogSpeciesDao().findById(it) }
        val regulations = session?.let { catalogs?.cachedDetail(it, "CAPTURE_REGULATIONS", 0L) }
        val protection = regulations?.rows("protections")?.firstOrNull { it.field("speciesId").toLongOrNull() == id }
        val warnings = bans.toMutableList()
        val date = payload.field("eventDate")
        val area = payload.field("areaCode")
        val vessel = vesselKey(payload.field("vesselName"), payload.field("registrationNumber"))
        val weight = payload.field("weightKg").toDoubleOrNull()
        if (id != null && regulations != null && session != null && weight != null) {
            val quotas = regulations.rows("quotas").filter {
                it.field("speciesId").toLongOrNull() == id && date in it.field("startsOn")..it.field("endsOn") &&
                    (it.field("vesselKey").isBlank() || it.field("vesselKey") == vessel) &&
                    (it.field("areaCode").isBlank() || it.field("areaCode") == area)
            }
            if (quotas.isNotEmpty()) {
                val previous = visible(session.userId, session.deviceId, FIELD_CAPTURE).filter {
                    it.documentId != documentId && (it.closed || it.status == "CERRADA")
                }
                val sourcesCovered = previous.map { it.payload.field("sourceDocumentId") }.toSet() + payload.field("sourceDocumentId")
                val known = catalogs?.cachedDetail(session, "CAPTURE_HISTORY/$vessel", 0L)?.rows("items").orEmpty().filter {
                    it.field("documentId") !in sourcesCovered && it.field("captureId") != documentId
                }
                for (quota in quotas) {
                    val limit = quota.field("limitKg").toDoubleOrNull() ?: continue
                    val knownWeight = known.filter { row -> row.rows("quotas").any { it.field("id") == quota.field("id") } }
                        .sumOf { it.field("weightKg").toDoubleOrNull() ?: 0.0 }
                    val used = weight + knownWeight + previous.map { it.payload }.filter {
                        it.field("speciesId").toLongOrNull() == id && it.field("eventDate") in quota.field("startsOn")..quota.field("endsOn") &&
                            vesselKey(it.field("vesselName"), it.field("registrationNumber")) == vessel &&
                            (quota.field("areaCode").isBlank() || it.field("areaCode") == quota.field("areaCode"))
                    }.sumOf { it.field("weightKg").toDoubleOrNull() ?: 0.0 }
                    if (used >= limit) warnings += buildJsonObject {
                        put("type", "CUOTA")
                        put("speciesId", id)
                        put("normativeReference", if (used > limit) "Cuota de pesca excedida" else "Cuota de pesca alcanzada")
                        put("usedKg", used)
                        put("limitKg", limit)
                    }
                }
            }
        }
        protection?.let { warnings += JsonObject(it + ("type" to JsonPrimitive("PROTECCION"))) }
        val unknown = id == null || official == null
        return JsonObject(payload + buildJsonObject {
            put("regulatoryStatus", when {
                unknown || area.isBlank() -> "POR_REVISAR"
                bans.isNotEmpty() -> "EN_VEDA"
                protection != null -> "PROTEGIDA"
                else -> "PERMITIDA"
            })
            put("reviewPending", unknown)
            put("warnings", JsonArray(warnings))
            official?.let {
                put("commonName", it.commonName)
                put("scientificName", it.scientificName)
                put("conservationCategory", it.conservationCategory)
            }
        })
    }

    private suspend fun store(userId: Long, report: FieldReport, full: Boolean) = db.withTransaction {
        val existing = cache.find(userId, report.documentId, report.documentType)
        if (existing == null || existing.version < report.version || existing.version == report.version && (full || !existing.detail)) {
            val stored = if (full || existing == null || report.documentType == FIELD_CITATION) report
                else report.copy(history = decode(existing).history)
            val snapshot = json.encodeToString(stored)
            if (report.documentType == FIELD_CITATION) checkNotNull(cipher)
            cache.put(InspectionCacheEntity(userId, report.documentId, report.version, full,
                cipher?.encrypt(snapshot, cacheKey(userId, report.documentId)) ?: snapshot, report.documentType))
        }
    }

    private fun remote(type: String, raw: JsonObject): FieldReport {
        val head = (raw["cometido"] as? JsonObject) ?: raw
        val rawPayload = if (type == FIELD_COMETIDO) buildJsonObject {
            for (key in COMETIDO_KEYS) head[key]?.let { put(key, it) }
            for (key in listOf("participants", "vehicles")) raw[key]?.let { put(key, it) }
        } else raw["payload"] as JsonObject
        val payload = if (type == FIELD_CITATION && head.field("status") in citationActiveStates) {
            JsonObject(rawPayload + ("status" to JsonPrimitive(head.field("status"))))
        } else rawPayload
        val created = head.field("createdAt")
        return FieldReport(type, head.field("documentId"), head.field("folio"), head.field("folioStatus"),
            head.field("status"), head.field("version").toInt(), head.field("createdBy"), created,
            head.field("updatedAt").ifBlank { created }, normalizeFieldReport(type, payload),
            raw.rows("evidence"), raw.rows("history"), archivedBy = head.field("archivedBy").ifBlank { null },
            archivedAt = head.field("archivedAt").ifBlank { null }, archiveReason = head.field("archiveReason").ifBlank { null },
            closedAt = head.field("closedAt").ifBlank { null },
            reviewPending = head.field("reviewPending") == "true" || payload.field("reviewPending") == "true",
            notificationStatus = head.field("notificationStatus").ifBlank { null }, archiveDevice = head.field("archiveDevice").ifBlank { null })
    }

    suspend fun visible(userId: Long, deviceId: String, type: String): List<FieldReport> = db.withTransaction {
        val session = db.sessionDao().current()?.takeIf {
            it.userId == userId && it.deviceId == deviceId && !it.locked &&
                SessionPolicy.canUnlockOffline(it.expiresAt, it.absoluteExpiresAt, clock())
        } ?: return@withTransaction emptyList()
        if (type == FIELD_CITATION && session.role !in setOf("ADMINISTRADOR", "FISCALIZADOR")) return@withTransaction emptyList()
        val byId = cache.list(userId, type).map(::decode).filter {
            session.role == "ADMINISTRADOR" || it.createdBy == session.username
        }.associateBy { it.documentId }.toMutableMap()
        for (draft in drafts.findAllByUser(userId).filter { it.deviceId == deviceId && it.documentType == type }) {
            val cached = byId[draft.documentId]
            val report = overlay(draft, cached, session.username)
            if (session.role != "ADMINISTRADOR" && !report.createdBy.equals(session.username, true)) continue
            if (report.pending || cached == null || report.version > cached.version) byId[draft.documentId] = report
        }
        byId.values.toList()
    }

    internal suspend fun detail(session: LocalSession, type: String, id: String): FieldReport? = db.withTransaction {
        validateSession(session)
        if (type == FIELD_CITATION && session.role !in setOf("ADMINISTRADOR", "FISCALIZADOR")) return@withTransaction null
        val cached = cache.find(session.userId, id, type)?.let(::decode)
        val sharedCapture = type == FIELD_CAPTURE && session.role == "CERTIFICADOR" && cached?.closed == true &&
            cached.payload.field("sourceDocumentId").isNotBlank()
        if (cached != null && session.role != "ADMINISTRADOR" && cached.createdBy != session.username && !sharedCapture) return@withTransaction null
        val draft = owned(session, id)
        if (draft == null || draft.documentType != type) return@withTransaction cached
        val report = overlay(draft, cached, session.username)
        if (!report.pending && cached != null && cached.version >= report.version) cached else report
    }

    private suspend fun overlay(draft: InspectionDraftEntity, cached: FieldReport?, username: String = ""): FieldReport {
        val ops = queue.findByDocument(draft.userId, draft.deviceId, draft.documentId)
        val localEvidence = photos(draft.id)
        val pending = ops.any { it.status !in retained } || draft.serverVersion == null || draft.lastSyncError != null ||
            localEvidence.any { it.status != "SUBIDO" } || draft.folioStatus == "PROVISIONAL"
        val close = ops.firstOrNull { it.action == "CLOSE" && it.status == "SINCRONIZADO" }
        val closed = cached?.closed == true || close != null ||
            draft.documentType == FIELD_CITATION && (draft.status in cl.smfi.data.api.citationClosedStates ||
                ops.any { it.action == "CLOSE" && it.status !in retained + setOf("CONFLICTO", "RECHAZADO") })
        val uploaded = localEvidence.mapNotNull { it.serverEvidenceId }.toSet()
        val localPayload = parse(draft.payloadJson)
        val removed = (localPayload["removedEvidenceIds"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.toLongOrNull() }.toSet()
        val evidence = cached?.evidence.orEmpty().filterNot { it.field("id").toLongOrNull() in uploaded + removed } +
            localEvidence.filterNot { it.serverEvidenceId in removed }.map { photo ->
                buildJsonObject {
                    put("fileName", photo.fileName)
                    put("capturedAt", photo.capturedAt)
                    put("sha256", photo.sha256)
                    put("sizeBytes", photo.sizeBytes)
                    put("status", photo.status)
                    put("localUri", photo.contentUri)
                    put("localId", photo.id)
                    put("contentType", photo.contentType)
                    photo.serverEvidenceId?.let { put("id", it) }
                }
            }
        val history = cache.edits(draft.userId, draft.documentId).mapNotNull { entry ->
            val operation = ops.firstOrNull { it.operationId == entry.operationId }
            if (operation?.status == "SUPERADO" || (operation?.serverVersion ?: Int.MAX_VALUE) <= (cached?.version ?: 0)) {
                return@mapNotNull null
            }
            parse(cipher?.decrypt(entry.data, editKey(entry.userId, entry.documentId, entry.operationId)) ?: entry.data)
        } + cached?.history.orEmpty()
        val archive = ops.lastOrNull { it.action == "DELETE" && it.status != "SUPERADO" }
        return FieldReport(draft.documentType, draft.documentId, draft.folio, draft.folioStatus, draft.status,
            draft.serverVersion ?: 0, cached?.createdBy ?: username, draft.createdAt, draft.updatedAt,
            localPayload, evidence, history, pending,
            cached?.archivedBy ?: username.takeIf { archive != null },
            cached?.archivedAt ?: archive?.createdAt,
            cached?.archiveReason ?: archive?.let { parse(it.payloadJson).field("reason") },
            draft.lastSyncError, closed, cached?.closedAt ?: close?.updatedAt,
            ops.any { it.status in setOf("CONFLICTO", "RECHAZADO") },
            cached?.reviewPending == true || localPayload.field("reviewPending") == "true",
            cached?.notificationStatus, cached?.archiveDevice ?: draft.deviceId.takeIf { archive != null })
    }

    internal suspend fun create(session: LocalSession, type: String, online: Boolean): FieldReport {
        require(canCreateFieldReport(session.role, type)) { "Tu rol no permite crear este documento." }
        validateSession(session)
        val draft = folios.createWithFolio(session.userId, session.deviceId, session.token.takeIf { online }, type) { id, folio, state ->
            validateSession(session)
            val initial = JsonObject(emptyMap())
            val row = draft(session, type, id, folio, state, "BORRADOR", initial)
            row.copy(id = drafts.insert(row))
        }
        return overlay(draft, null, session.username)
    }

    internal suspend fun queueTranscription(session: LocalSession, id: String, payload: JsonObject, images: List<FieldPhoto>) =
        db.withTransaction {
            validateSession(session)
            require(session.role in setOf("FISCALIZADOR", "ADMINISTRADOR"))
            UUID.fromString(id)
            require(owned(session, id) == null && payload.field("reviewed") == "true")
            require(images.isNotEmpty() && images.size == payload.rows("pages").size * 2 && images.size <= 24)
            require(payload.toString().toByteArray(Charsets.UTF_8).size <= 65536) { "La transcripción supera el tamaño admitido. Divide el informe en dos trabajos." }
            val time = now()
            val row = draft(session, FIELD_OCR, id, "OCR-$id", "DEFINITIVO", "CERRADA", payload, time)
            val local = row.copy(id = drafts.insert(row))
            enqueue(session, local, "CREATE", 0, payload, time)
            for (photo in images) inspections.addLocalEvidence(local.id, UUID.randomUUID().toString(), photo.fileName,
                photo.contentType, photo.size, photo.sha256, time, photo.uri)
            enqueue(session, local, "CLOSE", null, JsonObject(emptyMap()), time)
            audit(session, overlay(local, null, session.username), "OCR_REVIEWED", buildJsonObject {
                put("pages", payload.rows("pages").size)
                put("incomplete", payload.rows("pages").count { it.field("status") == "INCOMPLETE" })
                put("linkedFolio", payload.field("linkFolio"))
            })
        }

    internal suspend fun reopenRejectedTranscription(session: LocalSession, id: String) = db.withTransaction {
        validateSession(session)
        val draft = checkNotNull(owned(session, id))
        val operations = queue.findByDocument(session.userId, session.deviceId, id).filter { it.status !in retained }
        require(draft.documentType == FIELD_OCR && draft.serverVersion == null &&
            operations.any { it.action == "CREATE" && it.status == "RECHAZADO" } &&
            operations.none { it.status in setOf("EN_SINCRONIZACION", "ERROR") }) {
            "El servidor todavía debe confirmar el estado del informe."
        }
        operations.forEach { queue.markSuperseded(it.id, now()) }
        audit(session, overlay(draft, null, session.username), "OCR_REOPENED")
        drafts.delete(draft.id)
    }

    internal suspend fun autosave(session: LocalSession, id: String, payload: JsonObject) = db.withTransaction {
        validateSession(session)
        val draft = owned(session, id) ?: return@withTransaction
        if (draft.status != "BORRADOR" || draft.serverVersion != null ||
            queue.findByDocument(session.userId, session.deviceId, id).isNotEmpty()) return@withTransaction
        val json = payload.toString()
        drafts.updatePayload(draft.id, json, hash(json), now(), "BORRADOR")
    }

    internal suspend fun discardEmpty(session: LocalSession, id: String, autosaved: Boolean = false) = db.withTransaction {
        validateSession(session)
        val draft = owned(session, id) ?: return@withTransaction
        if ((autosaved || draft.payloadJson == "{}") && draft.status == "BORRADOR" && draft.serverVersion == null && photos(draft.id).isEmpty() &&
            queue.findByDocument(session.userId, session.deviceId, id).isEmpty()) {
            db.releaseUnusedInspectionFolio(draft, now())
            drafts.delete(draft.id)
        }
    }

    private fun draft(session: LocalSession, type: String, id: String, folio: String, folioStatus: String, status: String,
                      payload: JsonObject, time: String = now(), version: Int? = null) = InspectionDraftEntity(
        documentId = id, operationId = UUID.randomUUID().toString(), userId = session.userId, deviceId = session.deviceId,
        folio = folio, folioStatus = folioStatus, documentType = type, status = status, version = version ?: 1,
        serverVersion = version, payloadJson = payload.toString(), payloadChecksum = hash(payload.toString()),
        createdAt = time, updatedAt = time,
    )

    private suspend fun owned(session: LocalSession, id: String) = drafts.findByDocumentId(id, session.userId)
        ?.takeIf { it.deviceId == session.deviceId }

    private suspend fun ensureDraft(session: LocalSession, report: FieldReport): InspectionDraftEntity {
        val existing = owned(session, report.documentId)
        if (existing != null) {
            if ((existing.serverVersion ?: 0) >= report.version) return existing
            drafts.updatePayload(existing.id, report.payload.toString(), hash(report.payload.toString()), report.updatedAt, report.status)
            drafts.markSynced(existing.id, report.status, report.updatedAt, report.version, report.version, report.folio, report.folioStatus)
            return checkNotNull(drafts.findById(existing.id))
        }
        val initial = draft(session, report.documentType, report.documentId, report.folio, report.folioStatus,
            report.status, report.payload, report.createdAt, report.version.takeIf { it > 0 })
        return initial.copy(id = drafts.insert(initial))
    }

    internal suspend fun save(
        session: LocalSession, original: FieldReport, input: JsonObject, reason: String, close: Boolean,
        newPhotos: List<FieldPhoto>, keepDraft: Boolean = false, repair: Boolean = false, autosaved: Boolean = false,
    ): FieldReport = db.withTransaction {
        validateSession(session)
        val report = if (repair && original.version > 0) checkNotNull(cache.find(session.userId, original.documentId, original.documentType)?.let(::decode))
            else checkNotNull(detail(session, original.documentType, original.documentId))
        val previous = if (autosaved && report.version == 0) original.payload else report.payload
        require(report.status !in terminal && report.version == original.version && previous == original.payload) {
            "El documento cambió. Vuelve a abrirlo antes de editar."
        }
        require(canEditFieldReport(session, report)) { "Esta fiscalización es de solo lectura." }
        val id = report.documentId
        val local = ensureDraft(session, report)
        val operations = queue.findByDocument(session.userId, session.deviceId, id).filter { it.status !in retained }
        if (repair) {
            require(operations.any { it.status in setOf("CONFLICTO", "RECHAZADO") } &&
                operations.none { it.status == "EN_SINCRONIZACION" || it.status == "ERROR" }) {
                "Espera a recuperar el recibo de los envíos anteriores."
            }
            operations.forEach { queue.markSuperseded(it.id, now()) }
        } else {
            require(operations.none { it.status in setOf("CONFLICTO", "RECHAZADO") }) { "Resuelve el envío antes de guardar más cambios." }
            require(operations.none { it.action in setOf("CLOSE", "DELETE") }) { "Espera la confirmación del cierre o anulación." }
        }
        val pending = operations.takeUnless { repair }.orEmpty()
        val type = report.documentType
        val normalized = withVedaWarnings(type, normalizeFieldReport(type, input), session, id)
        val changes = fieldReportChanges(normalizeFieldReport(type, previous), normalized)
        val removed = (normalized["removedEvidenceIds"] as? JsonArray).orEmpty()
        val photoCount = report.evidence.count { JsonPrimitive(it.field("id").toLongOrNull()) !in removed } + newPhotos.size
        val maxPhotos = fieldEvidenceLimit(type)
        require(photoCount <= maxPhotos) { "Puedes adjuntar hasta $maxPhotos fotos." }
        require(newPhotos.all { it.size in 1..SyncRepository.MAX_EVIDENCE_BYTES }) { "Cada foto admite hasta 500 KB." }
        require(type != FIELD_COMETIDO || !report.closed || newPhotos.isEmpty()) {
            "Las evidencias del Cometido cerrado son de solo lectura."
        }
        val citationIncomplete = type == FIELD_CITATION && normalized.field("inspectionId").isBlank()
        val error = if (citationIncomplete) FieldReportError("Inspección de origen", "Selecciona una inspección de origen.")
            else fieldReportError(type, normalized, close || type == FIELD_CITATION && report.closed, photoCount)
        val canKeepIncomplete = keepDraft && report.version == 0 && pending.isEmpty() && !close
        require(error == null || canKeepIncomplete) { "${error?.field}. ${error?.message}" }
        val justification = reason.trim()
        require(justification.length <= 500) { "El motivo admite hasta 500 caracteres." }
        require(!needsFieldUpdateReason(report, changes, newPhotos.isNotEmpty()) || justification.isNotEmpty()) {
            "Ingresa el motivo de actualización."
        }
        if (report.closed && type == FIELD_LANDING) {
            require(changes.keys.all { it == "observations" }) { "En un control sincronizado solo se permiten observaciones y fotos adicionales." }
        }
        val time = now()
        val action = if (local.serverVersion == null && pending.none { it.action == "CREATE" }) "CREATE" else "UPDATE"
        val signed = listOf("signatureResponsible", "signatureVobo", "signatureRepresentative", "signatureInspector", "signatureRefusal",
            "officerSignature")
        for (key in signed) {
            val current = previous.field(key)
            if (current.isNotBlank() && current != "false") require(current == normalized.field(key)) { "La firma o negativa anterior debe conservarse." }
        }
        if (type == FIELD_COMETIDO && session.role != "ADMINISTRADOR") {
            require(normalized.field("signatureVobo") == previous.field("signatureVobo")) { "Solo el Administrador puede dar el visto bueno." }
        }
        if (changes.keys.any { it in signed }) audit(session, report, "SIGNATURE", buildJsonObject {
            put("changedFields", changes.keys.filter { it in signed }.joinToString())
        })
        newPhotos.forEach { photo ->
            inspections.addLocalEvidence(local.id, UUID.randomUUID().toString(), photo.fileName, photo.contentType,
                photo.size, photo.sha256, time, photo.uri, reason = justification.ifBlank { null })
        }
        if (newPhotos.isNotEmpty()) audit(session, report, "EVIDENCE", buildJsonObject { put("count", newPhotos.size) })
        if (type in setOf(FIELD_LANDING, FIELD_CAPTURE) && normalized.rows("warnings").isNotEmpty()) {
            audit(session, report, "REGULATORY_WARNING", buildJsonObject { put("warnings", JsonArray(normalized.rows("warnings"))) })
        }
        if (error != null) {
            drafts.updatePayload(local.id, normalized.toString(), hash(normalized.toString()), time, "BORRADOR")
            audit(session, report, "DRAFT")
            return@withTransaction checkNotNull(detail(session, type, id))
        }
        val base = if (action == "CREATE") 0 else local.serverVersion.takeIf { pending.isEmpty() }
        val effective = if (type == FIELD_CITATION && report.closed && normalized.field("status").isBlank())
            JsonObject(normalized + ("status" to JsonPrimitive(report.status))) else normalized
        val serverForm = if (type == FIELD_CITATION) {
            val newRemovals = removed - (report.payload["removedEvidenceIds"] as? JsonArray).orEmpty().toSet()
            (effective - "removedEvidenceIds") + if (newRemovals.isEmpty()) emptyMap()
                else mapOf("removedEvidenceIds" to JsonArray(newRemovals))
        } else effective
        val payload = JsonObject(serverForm + ("folio" to JsonPrimitive(local.folio)) +
            if (justification.isBlank()) emptyMap() else mapOf("reason" to JsonPrimitive(justification)))
        val saveForm = action == "CREATE" || changes.isNotEmpty() || newPhotos.isNotEmpty()
        if (saveForm) {
            val operation = enqueue(session, local, action, base, payload, time)
            logEdit(session, report, operation, changes, justification)
        }
        require(close || saveForm) { "No hay cambios para guardar." }
        if (close) {
            require(!report.closed) { "El documento ya estaba cerrado." }
            val nextBase = local.serverVersion.takeIf { !saveForm && pending.isEmpty() }
            val operation = enqueue(session, local, "CLOSE", nextBase, payload, time)
            logEdit(session, report, operation, JsonObject(emptyMap()), justification)
        }
        drafts.updatePayload(local.id, effective.toString(), hash(effective.toString()), time,
            if (close || report.closed) "CERRADA" else "LISTO_PARA_SINCRONIZAR")
        checkNotNull(detail(session, type, id))
    }

    internal suspend fun archive(session: LocalSession, original: FieldReport, reason: String, archive: Boolean, identityKey: String? = null): FieldReport =
        db.withTransaction {
            validateSession(session)
            require(session.role == "ADMINISTRADOR") { "Solo el Administrador puede anular o archivar." }
            val report = checkNotNull(detail(session, original.documentType, original.documentId))
            require(report.documentType != FIELD_CAPTURE && (report.documentType != FIELD_CITATION || identityKey != null && report.closed)) {
                "La acción requiere confirmar tu identidad y una citación emitida."
            }
            require(report.status !in terminal && report.version == original.version && report.version > 0 && !report.pending) {
                "Actualiza el documento y espera a que terminen los envíos pendientes."
            }
            val why = reason.trim()
            require(why.length in 1..500) { "Ingresa el motivo (máximo 500 caracteres)." }
            val time = now()
            val draft = ensureDraft(session, report)
            val operationId = UUID.randomUUID().toString()
            val payload = buildJsonObject {
                put("reason", why)
                put("archive", archive)
                if (report.documentType == FIELD_CITATION) {
                    put("confirm", true)
                    put("identityProof", archiveProof(checkNotNull(identityKey), operationId, report.documentId, report.version, archive, why))
                }
            }
            val op = enqueue(session, draft, "DELETE", report.version, payload, time, operationId)
            val status = fieldStatusAfterReceipt(report.documentType, "DELETE", report.status, payload, false)
            logEdit(session, report, op, fieldReportChanges(buildJsonObject { put("status", report.status) },
                buildJsonObject { put("status", status) }), why)
            drafts.updatePayload(draft.id, draft.payloadJson, draft.payloadChecksum, time, status)
            checkNotNull(detail(session, report.documentType, report.documentId))
        }

    internal suspend fun conflictMerge(session: LocalSession, local: FieldReport, server: FieldReport): FieldMerge = db.withTransaction {
        validateSession(session)
        val type = local.documentType
        val mine = normalizeFieldReport(type, local.payload)
        val theirs = normalizeFieldReport(type, server.payload)
        val operations = queue.findByDocument(session.userId, session.deviceId, local.documentId)
            .filter { it.status !in retained }.map { it.operationId }.toSet()
        val ancestor = linkedMapOf<String, JsonElement?>()
        cache.edits(session.userId, local.documentId).asReversed().filter { it.operationId in operations }.forEach { entry ->
            val changes = parse(cipher?.decrypt(entry.data, editKey(entry.userId, entry.documentId, entry.operationId)) ?: entry.data)["changes"]
            (changes as? JsonObject)?.forEach { (key, edit) -> if (key !in ancestor) ancestor[key] = (edit as? JsonObject)?.get("before") }
        }
        if (ancestor.isEmpty()) fieldReportChanges(mine, theirs).keys.forEach { ancestor[it] = JsonPrimitive("\u0000") }
        mergeFieldReport(ancestor, mine, theirs)
    }

    internal suspend fun acceptServer(session: LocalSession, report: FieldReport) = db.withTransaction {
        validateSession(session)
        val fresh = checkNotNull(cache.find(session.userId, report.documentId, report.documentType)?.let(::decode))
        require(fresh.version == report.version)
        val draft = checkNotNull(owned(session, fresh.documentId))
        val pending = queue.findByDocument(session.userId, session.deviceId, fresh.documentId).filter { it.status !in retained }
        require(pending.any { it.status in setOf("RECHAZADO", "CONFLICTO") } &&
            pending.none { it.status in setOf("EN_SINCRONIZACION", "ERROR") })
        pending.forEach { queue.markSuperseded(it.id, now()) }
        photos(draft.id).filter { it.serverEvidenceId == null }.forEach {
            db.inspectionEvidenceLocalDao().updateStatus(it.id, "SUPERADO", now())
        }
        drafts.updatePayload(draft.id, fresh.payload.toString(), hash(fresh.payload.toString()), fresh.updatedAt, fresh.status)
        drafts.markSynced(draft.id, fresh.status, fresh.updatedAt, fresh.version, fresh.version, fresh.folio, fresh.folioStatus)
        audit(session, fresh, "CONFLICT_RESOLVED")
    }

    internal suspend fun photos(draftId: Long): List<InspectionEvidenceLocalEntity> =
        inspections.getLocalEvidences(draftId).filter { it.status != "SUPERADO" }

    internal suspend fun replaceFailedPhoto(session: LocalSession, report: FieldReport, evidenceId: Long, photo: FieldPhoto) =
        db.withTransaction {
            validateSession(session)
            val current = checkNotNull(detail(session, report.documentType, report.documentId))
            require(canRepairFieldPhoto(session, current))
            require(photo.size in 1..SyncRepository.MAX_EVIDENCE_BYTES) { "La foto admite hasta 500 KB." }
            val draft = checkNotNull(owned(session, report.documentId))
            val previous = checkNotNull(photos(draft.id).find { it.id == evidenceId })
            require(previous.status == "ERROR" && previous.serverEvidenceId == null)
            inspections.addLocalEvidence(draft.id, UUID.randomUUID().toString(), photo.fileName, photo.contentType,
                photo.size, photo.sha256, now(), photo.uri, replaces = previous.id, reason = previous.reason)
            audit(session, report, "EVIDENCE_REPLACED", buildJsonObject { put("previousHash", previous.sha256) })
        }

    internal fun canRepairFieldPhoto(session: LocalSession, report: FieldReport): Boolean =
        canEditFieldReport(session, report) && !(report.documentType == FIELD_COMETIDO && report.closed) ||
            report.documentType in setOf(FIELD_CAPTURE, FIELD_CITATION) && report.status == "CERRADA" && report.pending &&
            session.role == "FISCALIZADOR" && report.createdBy.equals(session.username, ignoreCase = true)

    private suspend fun enqueue(session: LocalSession, local: InspectionDraftEntity, action: String, base: Int?,
                                payload: JsonObject, time: String, operationId: String = UUID.randomUUID().toString()): SyncQueueEntity {
        val operation = SyncQueueEntity(operationId = operationId, documentId = local.documentId,
            userId = session.userId, deviceId = session.deviceId, entityType = local.documentType, action = action,
            baseVersion = base, payloadJson = payload.toString(), payloadChecksum = hash(payload.toString()),
            status = "PENDIENTE", createdAt = time, updatedAt = time)
        return operation.copy(id = queue.insert(operation))
    }

    private fun archiveProof(key: String, operationId: String, id: String, version: Int, archive: Boolean, reason: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(Base64.getUrlDecoder().decode(key), "HmacSHA256")) }
        val data = "$operationId\n$id\n$version\n$archive\n$reason"
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(data.toByteArray(Charsets.UTF_8)))
    }

    private suspend fun logEdit(session: LocalSession, report: FieldReport, op: SyncQueueEntity, changes: JsonObject, reason: String) {
        val info = buildJsonObject {
            put("action", op.action)
            put("changedBy", session.username)
            put("changedAt", op.createdAt)
            put("changes", changes)
            if (reason.isNotBlank()) put("reason", reason)
        }
        val entry = info.toString()
        cache.addEdit(InspectionEditEntity(userId = session.userId, documentId = report.documentId, operationId = op.operationId,
            data = cipher?.encrypt(entry, editKey(session.userId, report.documentId, op.operationId)) ?: entry))
        audit(session, report, op.action, buildJsonObject {
            put("operationId", op.operationId)
            put("changedFields", changes.keys.joinToString())
            if (report.documentType != FIELD_CITATION) put("reason", reason)
        })
    }

    internal suspend fun audit(session: LocalSession, report: FieldReport, event: String, details: JsonObject = JsonObject(emptyMap())) {
        db.auditLogDao().insert(AuditLogEntity(
            eventId = UUID.randomUUID().toString(), userId = session.userId, deviceId = session.deviceId,
            eventType = "FIELD_REPORT", entityType = report.documentType, entityId = report.documentId,
            detailsJson = JsonObject(details + ("action" to JsonPrimitive(event))).toString(), timestamp = now(),
        ))
    }

    internal suspend fun withVedaWarnings(type: String, payload: JsonObject, session: LocalSession? = null, documentId: String? = null): JsonObject {
        if (type != FIELD_LANDING && type != FIELD_CAPTURE) return payload
        val moment = runCatching {
            val date = LocalDate.parse(inspectionDate(payload.field("eventDate")))
            val time = java.time.LocalTime.parse(payload.field(if (type == FIELD_CAPTURE) "eventTime" else "entryTime"))
            date.atTime(time).atZone(ZoneId.of("America/Santiago")).toInstant()
        }.getOrNull() ?: return payload
        val area = payload.field("areaCode")
        val ids = if (type == FIELD_CAPTURE) listOfNotNull(payload.field("speciesId").toLongOrNull())
            else (payload.rows("summary") + payload.rows("announcedResources")).mapNotNull { it.field("speciesId").toLongOrNull() }.distinct()
        val parents = if (type == FIELD_CAPTURE) db.catalogTerritorialDao().all().associate { it.code to it.parentCode } else emptyMap()
        val selected = generateSequence(area.takeIf(String::isNotBlank)) { parents[it] }.take(parents.size + 1).toSet()
        val warnings = db.catalogVedaDao().forSpecies(ids).map { it.effectiveAt(moment.toString()) }.filter { veda ->
            val areas = runCatching { json.decodeFromString<JsonArray>(veda.areas) }.getOrDefault(JsonArray(emptyList()))
            val codes = areas.mapNotNull { areaValue ->
                when (areaValue) {
                    is JsonObject -> areaValue.field("code")
                    is JsonPrimitive -> areaValue.content
                    else -> null
                }
            }
            val start = runCatching { Instant.parse(veda.startsAt) }.getOrNull()
            val end = runCatching { Instant.parse(veda.endsAt) }.getOrNull()
            codes.any { code -> selected.any { it.equals(code, true) } } && start != null && end != null && moment in start..end
        }.map { veda ->
            buildJsonObject {
                put("speciesId", veda.speciesId)
                put("normativeReference", veda.observations ?: "Veda ${veda.id}")
                if (type == FIELD_CAPTURE) put("type", "VEDA")
            }
        }
        if (type == FIELD_LANDING) return JsonObject(payload + ("warnings" to JsonArray(warnings)))
        return captureRegulatory(payload, warnings, session, documentId)
    }

    internal fun canEditFieldReport(session: LocalSession, report: FieldReport): Boolean {
        if (report.status in terminal) return false
        val owns = report.createdBy.isBlank() || report.createdBy.equals(session.username, ignoreCase = true)
        if (report.documentType == FIELD_CAPTURE) return session.role == "FISCALIZADOR" && owns && !report.closed && report.status != "CERRADA"
        if (report.documentType == FIELD_CITATION) {
            return if (report.closed) session.role == "ADMINISTRADOR" && report.payload.field("inspectionId").isNotBlank()
                else session.role == "FISCALIZADOR" && owns
        }
        if (report.documentType == FIELD_COMETIDO) return session.role == "ADMINISTRADOR" || session.role == "FISCALIZADOR" && owns
        if (session.role != "ADMINISTRADOR" && !(session.role == "FISCALIZADOR" && owns)) return false
        if (!report.closed) return true
        val since = runCatching { Instant.parse(report.closedAt ?: report.updatedAt) }.getOrNull() ?: return false
        return clock().isBefore(since.plus(7, ChronoUnit.DAYS))
    }

    private companion object {
        val COMETIDO_KEYS = setOf(
            "cometidoType", "eventDate", "startTime", "endTime", "viaticType", "overtimeType", "overtimeQty",
            "observations", "activities", "signatureResponsible", "signatureVobo", "signatureRefusal",
            "signatureCapturedAt", "signatureRefusalAt", "signatureResponsibleAt", "signatureVoboAt",
        )
    }
}

internal fun canCreateFieldReport(role: String, type: String) =
    when (type) {
        FIELD_COMETIDO -> role in setOf("FISCALIZADOR", "ADMINISTRADOR")
        FIELD_LANDING, FIELD_CAPTURE, FIELD_CITATION -> role == "FISCALIZADOR"
        else -> false
    }

internal fun FieldReport.toInboxItem() = InspectionInboxItem(
    documentId, folio, documentType, if (pending && status == "CERRADA") "LISTO_PARA_SINCRONIZAR" else status,
    payload.field("landingPlace").ifBlank { payload.field("place") }, payload.field("vesselName").ifBlank { payload.rows("participants").firstOrNull()?.field("programInstitution").orEmpty() },
    payload.field("eventDate"), payload.field("observations"),
    ((payload.rows("summary") + payload.rows("announcedResources")).mapNotNull { it.field("speciesId").toLongOrNull() } +
        listOfNotNull(payload.field("speciesId").toLongOrNull())).distinct(),
    createdAt, updatedAt, local = pending, error = lastError, reviewPending = reviewPending,
)
