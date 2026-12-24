package cl.smfi.data.repository

import androidx.room.withTransaction
import cl.smfi.data.api.CatalogApi
import cl.smfi.data.api.CatalogDownloadResponse
import cl.smfi.data.api.CatalogListResponse
import cl.smfi.data.api.CatalogMutationRequest
import cl.smfi.data.api.ApiFailure
import cl.smfi.data.api.FIELD_LANDING
import cl.smfi.data.api.field
import cl.smfi.data.api.rows
import cl.smfi.auth.SessionPolicy
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.db.CatalogDetailEntity
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.db.CatalogVedaEntity
import cl.smfi.data.db.CatalogTerritorialEntity
import cl.smfi.data.db.CatalogMetadataEntity
import cl.smfi.data.db.SyncQueueEntity
import cl.smfi.data.db.effectiveAt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

internal const val SPECIES_CATALOG = "ESPECIES"
internal const val VEDAS_CATALOG = "VEDAS"
internal const val TERRITORIAL_CATALOG = "UNIDADES_TERRITORIALES"
internal const val LOCATIONS_CATALOG = "PUERTOS"
internal val operationalCatalogs = setOf(SPECIES_CATALOG, VEDAS_CATALOG, TERRITORIAL_CATALOG, LOCATIONS_CATALOG)
internal fun isCatalogChange(entityType: String) = entityType == SPECIES_CATALOG || entityType == VEDAS_CATALOG

data class CatalogPendingChange(
    val operationId: String,
    val catalog: String,
    val action: String,
    val recordId: Long?,
    val expectedVersion: Int?,
    val payload: JsonObject,
    val status: String,
    val error: String?,
    val serverId: Long?,
    val details: Map<String, String> = emptyMap(),
    val canCancel: Boolean = false,
)

@Serializable
data class CatalogRefreshPolicy(
    val automatic: Boolean = true,
    val fromHour: Int = 0,
    val throughHour: Int = 23,
    val ttlDays: Int = 30,
) {
    internal fun allows(at: Instant): Boolean {
        if (!automatic) return false
        val hour = at.atZone(ZoneId.of("America/Santiago")).hour
        return if (fromHour <= throughHour) hour in fromHour..throughHour else hour >= fromHour || hour <= throughHour
    }
}

class CatalogRepository(
    private val database: SmfiDatabase,
    private val api: CatalogApi,
    private val clock: () -> Instant = Instant::now,
) {
    private val refreshMutex = Mutex()
    private val mutationMutex = Mutex()
    private val queue = database.syncQueueDao()
    private val json = Json { ignoreUnknownKeys = true }

    private fun normalizeScientificName(name: String): String =
        Normalizer.normalize(name, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .trim().lowercase().replace(Regex("\\s+"), " ")

    suspend fun refreshCatalogs(token: String, full: Boolean) {
        refreshSelected(token, full, operationalCatalogs)
    }

    private suspend fun refreshSelected(token: String, full: Boolean, selected: Set<String>) = refreshMutex.withLock {
        for (name in operationalCatalogs.filter { it in selected }) {
            val since = downloadCursor(name, full)
            when (name) {
                SPECIES_CATALOG -> refreshSpeciesCatalog(token, since, full)
                VEDAS_CATALOG -> refreshVedasCatalog(token, since, full)
                else -> refreshTerritorialCatalog(token, since, name, full)
            }
        }
    }

    suspend fun refreshForSession(session: LocalSession, force: Boolean = false, selected: Set<String> = operationalCatalogs) {
        validateSession(session)
        require(!force || session.role == "ADMINISTRADOR") { "Solo Administradores pueden forzar la descarga." }
        require(selected.isNotEmpty() && selected.all { it in operationalCatalogs })
        if (!force && !refreshPolicy(session).allows(clock())) return
        try {
            refreshSelected(session.token, force, selected)
            audit(session, "CLIENT_CATALOG_REFRESH", "CATALOGOS", null, buildJsonObject {
                put("mode", if (force) "MANUAL" else "AUTOMATICO")
                for (catalog in selected) database.catalogMetadataDao().find(catalog)?.let { put(catalog, it.version) }
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            audit(session, "CLIENT_CATALOG_REFRESH_FAILURE", "CATALOGOS", null, buildJsonObject {
                put("catalogs", selected.joinToString())
                put("mode", if (force) "MANUAL" else "AUTOMATICO")
            })
            throw e
        }
    }

    private suspend fun downloadCursor(name: String, full: Boolean): String? =
        if (full) null else database.catalogMetadataDao().find(name)?.takeIf { it.downloadedAt != null }?.updatedAt

    private suspend fun updateStamp(response: CatalogDownloadResponse, name: String) {
        val ttl = database.catalogMetadataDao().find(name)?.ttlDays ?: 30
        database.catalogMetadataDao().upsert(
            CatalogMetadataEntity(name, response.version, response.updatedAt, ttlDays = ttl, downloadedAt = clock().toString())
        )
    }

    private suspend fun download(token: String, name: String, since: String?, force: Boolean): CatalogDownloadResponse {
        val version = database.catalogMetadataDao().find(name)?.takeIf { since != null && it.updatedAt == since }?.version
        return api.downloadCatalog(token, name, since, force, version).also { check(it.name == name) }
    }


    suspend fun refreshSpeciesCatalog(token: String, since: String? = null, force: Boolean = false): Int {
        val response = download(token, SPECIES_CATALOG, since, force)
        val entities = response.species.map { s ->
            CatalogSpeciesEntity(
                id = s.id,
                commonName = s.commonName,
                scientificName = s.scientificName,
                scientificNameNormalized = normalizeScientificName(s.scientificName),
                conservationCategory = s.conservationCategory,
                family = s.family,
                notes = s.notes,
                status = s.status,
                vedaStatus = s.vedaStatus,
                version = s.version,
                catalogVersion = response.version,
                createdAt = s.createdAt,
                updatedAt = s.updatedAt,
                archivedAt = s.archivedAt,
            )
        }
        database.withTransaction {
            if ((database.catalogMetadataDao().find("ESPECIES")?.version ?: 0) > response.version) return@withTransaction
            val dao = database.catalogSpeciesDao()
            if (response.full) dao.clear()
            dao.upsertAll(entities)
            updateStamp(response, "ESPECIES")
        }
        return response.version
    }

    suspend fun getActiveSpecies(): List<CatalogSpeciesEntity> =
        database.catalogSpeciesDao().findActive()

    suspend fun getSpeciesById(id: Long): CatalogSpeciesEntity? =
        database.catalogSpeciesDao().findById(id)

    suspend fun searchSpeciesByCommonName(query: String): List<CatalogSpeciesEntity> =
        database.catalogSpeciesDao().searchByCommonName("%$query%")

    suspend fun searchSpeciesByScientificName(query: String): List<CatalogSpeciesEntity> =
        database.catalogSpeciesDao().searchByScientificName("%$query%")

    suspend fun getSpeciesCatalogVersion(): Int? =
        database.catalogMetadataDao().find("ESPECIES")?.version

    suspend fun getSpeciesCatalogUpdatedAt(): String? =
        database.catalogMetadataDao().find("ESPECIES")?.downloadedAt


    suspend fun refreshVedasCatalog(token: String, since: String? = null, force: Boolean = false): Int {
        val response = download(token, VEDAS_CATALOG, since, force)
        val entities = response.bans.map { b ->
            CatalogVedaEntity(
                id = b.id,
                speciesId = b.speciesId,
                commonName = b.speciesCommonName,
                scientificName = b.speciesScientificName,
                startsAt = b.startsAt,
                endsAt = b.endsAt,
                areas = kotlinx.serialization.json.Json.encodeToString(b.areas),
                observations = b.comment,
                status = b.status,
                version = b.version,
                catalogVersion = response.version,
                createdAt = b.createdAt,
                updatedAt = b.updatedAt,
                archivedAt = b.archivedAt,
                pending = b.pending?.let { Json.encodeToString(it) },
            )
        }
        database.withTransaction {
            if ((database.catalogMetadataDao().find("VEDAS")?.version ?: 0) > response.version) return@withTransaction
            val dao = database.catalogVedaDao()
            if (response.full) dao.clear()
            dao.upsertAll(entities)
            updateStamp(response, "VEDAS")
        }
        return response.version
    }

    suspend fun getActiveVedasForSpecies(speciesId: Long): List<CatalogVedaEntity> {
        val now = clock().toString()
        return database.catalogVedaDao().findActiveBySpecies(speciesId, now)
    }

    internal suspend fun inspectionVedas(eventDate: String, eventTime: String, place: String, speciesIds: List<Long>): List<CatalogVedaEntity> {
        if (place.isBlank() || speciesIds.isEmpty()) return emptyList()
        val moment = runCatching {
            val date = LocalDate.parse(inspectionDate(eventDate.trim()))
            val time = eventTime.trim().let { if (it.getOrNull(1) == ':') "0$it" else it }
            date.atTime(LocalTime.parse(time).withSecond(0).withNano(0)).atZone(ZoneId.of("America/Santiago")).toInstant()
        }.getOrNull() ?: return emptyList()

        return database.withTransaction {
            val territories = database.catalogTerritorialDao().all()
            val location = territories.singleOrNull {
                it.source == LOCATIONS_CATALOG && it.level != "UNIDAD" && it.name.equals(place.trim(), ignoreCase = true)
            } ?: return@withTransaction emptyList()
            val parents = territories.associate { it.code to it.parentCode }
            val areaCodes = generateSequence(location.code) { parents[it] }.take(parents.size + 1).toSet()
            database.catalogVedaDao().forSpecies(speciesIds).map { it.effectiveAt(moment.toString()) }.filter { veda ->
                if (veda.status != "ACTIVA") return@filter false
                val areas = runCatching { json.decodeFromString<JsonArray>(veda.areas) }.getOrNull().orEmpty()
                areas.any { area ->
                    val code = when (area) {
                        is JsonObject -> area.field("code")
                        is JsonPrimitive -> area.content
                        else -> ""
                    }
                    areaCodes.any { it.equals(code, ignoreCase = true) }
                }
            }
        }
    }

    suspend fun getVedaById(id: Long): CatalogVedaEntity? =
        database.catalogVedaDao().findById(id)

    suspend fun getVedasCatalogVersion(): Int? =
        database.catalogMetadataDao().find("VEDAS")?.version

    suspend fun getVedasCatalogUpdatedAt(): String? =
        database.catalogMetadataDao().find("VEDAS")?.updatedAt


    suspend fun refreshTerritorialCatalog(token: String, since: String? = null, source: String = TERRITORIAL_CATALOG, force: Boolean = false): Int {
        val response = download(token, source, since, force)
        val entities = response.areas.map { a ->
            CatalogTerritorialEntity(
                code = a.code,
                name = a.name,
                level = a.level,
                source = source,
                parentCode = a.parentCode,
            )
        }
        database.withTransaction {
            if ((database.catalogMetadataDao().find(source)?.version ?: 0) > response.version) return@withTransaction
            val dao = database.catalogTerritorialDao()
            if (response.full) dao.clearSource(source)
            dao.upsertAll(entities)
            updateStamp(response, source)
        }
        return response.version
    }

    suspend fun getTerritorialByName(name: String): CatalogTerritorialEntity? =
        database.catalogTerritorialDao().findByName(name)

    suspend fun getTerritorialCatalogVersion(): Int? =
        database.catalogMetadataDao().find("UNIDADES_TERRITORIALES")?.version

    suspend fun getTerritorialCatalogUpdatedAt(): String? =
        database.catalogMetadataDao().find("UNIDADES_TERRITORIALES")?.updatedAt


    suspend fun getAllCatalogMetadata(): List<CatalogMetadataEntity> =
        database.catalogMetadataDao().all()

    suspend fun isCatalogStale(name: String, ttlDays: Int? = null): Boolean {
        val meta = database.catalogMetadataDao().find(name) ?: return true
        val updated = meta.downloadedAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return true
        val now = clock()
        return now >= updated.plusSeconds((ttlDays ?: meta.ttlDays).toLong() * 24 * 60 * 60)
    }

    suspend fun listCatalogStamps(token: String): CatalogListResponse =
        api.listCatalogs(token)

    suspend fun getLocations(): List<CatalogTerritorialEntity> =
        database.catalogTerritorialDao().all().filter { it.source == LOCATIONS_CATALOG }

    suspend fun refreshPolicy(session: LocalSession): CatalogRefreshPolicy =
        cachedDetail(session, "CONFIGURACION", 0)?.let { json.decodeFromString<CatalogRefreshPolicy>(it.toString()) }
            ?: CatalogRefreshPolicy(ttlDays = database.catalogMetadataDao().find(SPECIES_CATALOG)?.ttlDays ?: 30)

    suspend fun saveRefreshPolicy(session: LocalSession, policy: CatalogRefreshPolicy) = database.withTransaction {
        validateSession(session, admin = true)
        require(policy.fromHour in 0..23 && policy.throughHour in 0..23 && policy.ttlDays in 1..365) {
            "Indica horas entre 0 y 23 y una vigencia entre 1 y 365 días."
        }
        saveDetail(session, "CONFIGURACION", 0, json.decodeFromString<JsonObject>(json.encodeToString(policy)))
        val metadata = database.catalogMetadataDao()
        for (name in operationalCatalogs) {
            val current = metadata.find(name) ?: CatalogMetadataEntity(name, version = 0, updatedAt = "")
            metadata.upsert(current.copy(ttlDays = policy.ttlDays))
        }
    }

    suspend fun enqueue(
        session: LocalSession, catalog: String, action: String, recordId: Long?, expectedVersion: Int?,
        payload: JsonObject, online: Boolean,
    ): CatalogPendingChange {
        require(isCatalogChange(catalog) && action in setOf("CREATE", "UPDATE", "ARCHIVE"))
        require(if (action == "CREATE") recordId == null && expectedVersion == null
            else recordId != null && recordId > 0 && expectedVersion != null && expectedVersion > 0)
        val raw = payload.toString()
        require(raw.toByteArray().size <= 64 * 1024) { "El cambio supera el tamaño máximo." }
        val queued = database.withTransaction {
            validateSession(session, admin = true)
            if (catalog == SPECIES_CATALOG && action == "ARCHIVE") ensureNoLocalDependencies(session, checkNotNull(recordId))
            val id = UUID.randomUUID().toString()
            val documentId = "$catalog:${recordId?.toString() ?: id}"
            val previous = queue.findByDocument(session.userId, session.deviceId, documentId)
            require(previous.none { it.status !in setOf("SINCRONIZADO", "SUPERADO") }) {
                "Resuelve el cambio pendiente antes de editar este registro."
            }
            val now = clock().toString()
            val item = SyncQueueEntity(operationId = id, documentId = documentId, userId = session.userId,
                deviceId = session.deviceId, entityType = catalog, action = action, baseVersion = expectedVersion,
                payloadJson = raw, payloadChecksum = sha256(raw), status = "PENDIENTE", createdAt = now, updatedAt = now,
                origin = if (online) "ONLINE" else "OFFLINE")
            val rowId = queue.insert(item)
            audit(session, "CLIENT_CATALOG_CHANGE", catalog, id, buildJsonObject {
                put("action", action)
                put("status", "PENDIENTE")
                put("origin", item.origin)
                recordId?.let { put("recordId", it) }
            })
            item.copy(id = rowId)
        }
        if (online) retryChanges(session)
        return checkNotNull(queue.findById(queued.id)).toUi()
    }

    suspend fun pendingChanges(session: LocalSession): List<CatalogPendingChange> {
        validateSession(session)
        if (session.role != "ADMINISTRADOR") return emptyList()
        return queue.pendingCatalogChanges(session.userId, session.deviceId).map { it.toUi() }
    }

    suspend fun hasPending(session: LocalSession): Boolean =
        session.role == "ADMINISTRADOR" && queue.pendingCatalogChanges(session.userId, session.deviceId).isNotEmpty()

    suspend fun retryChanges(session: LocalSession) = mutationMutex.withLock {
        if (session.role != "ADMINISTRADOR") return@withLock
        validateSession(session, admin = true)
        val refreshed = mutableSetOf<String>()
        for (op in queue.pendingCatalogChanges(session.userId, session.deviceId)) {
            if (op.status !in setOf("PENDIENTE", "EN_SINCRONIZACION", "ERROR")) continue
            val attempt = database.withTransaction {
                validateSession(session, admin = true)
                val current = checkNotNull(queue.findById(op.id))
                if (current.status !in setOf("PENDIENTE", "EN_SINCRONIZACION", "ERROR")) return@withTransaction null
                val now = clock().toString()
                queue.markSyncing(current.id, "EN_SINCRONIZACION", now, now)
                current
            } ?: continue
            try {
                val receipt = api.mutate(session.token, CatalogMutationRequest(
                    attempt.operationId, attempt.deviceId, attempt.entityType, attempt.action, attempt.recordId(),
                    attempt.baseVersion, attempt.payloadJson, attempt.payloadChecksum, attempt.origin ?: "OFFLINE",
                ))
                check(receipt.operationId == attempt.operationId && receipt.entityId > 0 && receipt.version > 0)
                check(attempt.recordId()?.let { it == receipt.entityId } != false)
                database.withTransaction {
                    queue.markCatalogSynced(attempt.id, receipt.entityId, receipt.version, clock().toString())
                    audit(session, "CLIENT_CATALOG_CHANGE", attempt.entityType, attempt.operationId, buildJsonObject {
                        put("action", attempt.action)
                        put("status", "SINCRONIZADO")
                        put("version", receipt.version)
                        put("catalogVersion", receipt.catalogVersion)
                        put("replay", receipt.replay)
                    })
                }
                refreshed += attempt.entityType
            } catch (e: CancellationException) {
                withContext(NonCancellable) { queue.markInterrupted(attempt.id, clock().toString()) }
                throw e
            } catch (e: Exception) {
                val apiError = e as? ApiFailure
                val retryable = apiError == null || apiError.code.startsWith("HTTP_5") ||
                    apiError.code in setOf("HTTP_401", "HTTP_408", "HTTP_429", ApiFailure.NO_CONNECTION) || apiError.requiresFullLogin
                val text = apiError?.message ?: "El servidor no confirmó el cambio. Vuelve a sincronizar."
                val message = protect(json.encodeToString(mapOf("message" to text) + apiError?.details.orEmpty()), errorKey(attempt))
                database.withTransaction {
                    val time = clock().toString()
                    when {
                        retryable -> queue.markError(attempt.id, time, apiError?.code ?: "SYNC_ERROR", message, time)
                        apiError?.code in setOf("STALE_VERSION", "CATALOG_VERSION_CONFLICT") ->
                            queue.markConflict(attempt.id, time, null, apiError?.code, message)
                        else -> queue.markRejected(attempt.id, time, apiError?.code, message)
                    }
                    if (!retryable) audit(session, "CLIENT_CATALOG_CHANGE_FAILURE", attempt.entityType, attempt.operationId,
                        buildJsonObject { put("action", attempt.action); put("code", apiError?.code) })
                }
                if (retryable) break
            }
        }
        if (refreshed.isNotEmpty()) {
            try {
                refreshSelected(session.token, false, refreshed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    suspend fun cancelChange(session: LocalSession, operationId: String) = mutationMutex.withLock {
        database.withTransaction {
            validateSession(session, admin = true)
            val op = checkNotNull(queue.findByOperationId(operationId, session.userId)?.takeIf {
                it.deviceId == session.deviceId && isCatalogChange(it.entityType)
            })
            require(op.canCancel()) { "El envío requiere recuperar el recibo antes de descartarlo." }
            queue.markSuperseded(op.id, clock().toString())
            audit(session, "CLIENT_CATALOG_CHANGE", op.entityType, op.operationId, buildJsonObject {
                put("action", op.action)
                put("status", "CANCELADO")
            })
        }
    }

    suspend fun saveDetail(session: LocalSession, catalog: String, id: Long, data: JsonObject) = database.withTransaction {
        validateSession(session)
        val key = "catalog-detail/${session.userId}/${session.deviceId}/$catalog/$id"
        database.catalogDetailDao().put(CatalogDetailEntity(session.userId, session.deviceId, catalog, id, protect(data.toString(), key)))
    }

    suspend fun cachedDetail(session: LocalSession, catalog: String, id: Long): JsonObject? {
        validateSession(session)
        val key = "catalog-detail/${session.userId}/${session.deviceId}/$catalog/$id"
        return database.catalogDetailDao().value(session.userId, session.deviceId, catalog, id)?.let {
            json.decodeFromString<JsonObject>(unprotect(it, key))
        }
    }

    private suspend fun validateSession(session: LocalSession, admin: Boolean = false) {
        val stored = database.sessionDao().current()
        require(stored != null && !stored.locked && !session.locked && stored.userId == session.userId &&
            stored.deviceId == session.deviceId && stored.role == session.role && stored.createdAt == session.createdAt &&
            SessionPolicy.canUnlockOffline(stored.expiresAt, stored.absoluteExpiresAt, clock())) { "Tu sesión ya no está disponible." }
        require(!admin || stored.role == "ADMINISTRADOR") { "Solo Administradores pueden modificar catálogos." }
    }

    private suspend fun ensureNoLocalDependencies(session: LocalSession, speciesId: Long) {
        val pending = queue.outstandingDocuments(session.userId, session.deviceId).toSet()
        val matches = database.inspectionDraftDao().findAllByUser(session.userId).filter { draft ->
            draft.deviceId == session.deviceId && draft.status !in setOf("ANULADO", "ARCHIVADO") &&
                (draft.status in setOf("BORRADOR", "LISTO_PARA_SINCRONIZAR") || draft.documentId in pending)
        }.filter { draft ->
            val payload = json.decodeFromString<JsonObject>(draft.payloadJson)
            if (draft.documentType == FIELD_LANDING) {
                (payload.rows("summary") + payload.rows("announcedResources")).any { it.field("speciesId").toLongOrNull() == speciesId }
            } else {
                (payload["speciesIds"] as? JsonArray)?.any { (it as? JsonPrimitive)?.longOrNull == speciesId } == true
            }
        }
        require(matches.isEmpty()) { "La especie figura en borradores pendientes: ${matches.joinToString { it.folio }}." }
    }

    private fun SyncQueueEntity.recordId() = documentId.substringAfter(':').toLongOrNull()
    private fun errorKey(op: SyncQueueEntity) = "catalog-error/${op.userId}/${op.deviceId}/${op.operationId}"
    private fun protect(value: String, key: String) = database.catalogEncryption?.encrypt(value, key) ?: value
    private fun unprotect(value: String, key: String) = database.catalogEncryption?.decrypt(value, key) ?: value
    private fun SyncQueueEntity.canCancel() =
        status in setOf("CONFLICTO", "RECHAZADO") || status == "PENDIENTE" && lastAttemptAt == null

    private fun SyncQueueEntity.toUi(): CatalogPendingChange {
        val explanation = errorMessage?.let { json.decodeFromString<Map<String, String>>(unprotect(it, errorKey(this))) }.orEmpty()
        return CatalogPendingChange(operationId, entityType, action, recordId(), baseVersion, json.decodeFromString(payloadJson),
            status, explanation["message"], serverEntityId, explanation - "message", canCancel())
    }

    private suspend fun audit(session: LocalSession, type: String, catalog: String, reference: String?, details: JsonObject) {
        database.auditLogDao().insert(AuditLogEntity(eventId = UUID.randomUUID().toString(), userId = session.userId,
            deviceId = session.deviceId, eventType = type, entityType = catalog, entityId = reference,
            detailsJson = details.toString(), timestamp = clock().toString()))
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
}
