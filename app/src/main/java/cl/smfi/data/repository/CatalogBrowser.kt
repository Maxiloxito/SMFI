package cl.smfi.data.repository

import cl.smfi.AppContainer
import cl.smfi.auth.SessionPolicy
import cl.smfi.data.api.ApiFailure
import cl.smfi.data.api.ClosureAreaResponse
import cl.smfi.data.api.ClosureResponse
import cl.smfi.data.api.PendingClosureResponse
import cl.smfi.data.api.SpeciesResponse
import cl.smfi.data.api.field
import cl.smfi.data.api.rows
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.db.CatalogVedaEntity
import io.ktor.client.call.body
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant
import java.util.UUID

internal data class CatalogPage(
    val rows: List<CatalogRecord> = emptyList(),
    val total: Long = 0,
    val catalogVersion: Int? = null,
    val partial: Boolean = false,
    val downloadedAt: String? = null,
)

internal const val CATALOG_PAGE_SIZE = 20

internal class CatalogBrowser(private val container: AppContainer) {
    private val catalog = container.catalogRepository
    private val db = container.database
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun search(
        expected: LocalSession, online: Boolean, kind: CatalogKind, filters: CatalogFilters, page: Int, quick: String,
        audit: Boolean = true,
    ): CatalogPage {
        val session = checkSession(expected)
        filters.validationError(kind)?.let { throw IllegalArgumentException(it) }
        val result = if (online) {
            try {
                centralPage(session, kind, filters, page)
            } catch (_: IOException) {
                localPage(kind, filters, page)
            }
        } else localPage(kind, filters, page)
        checkSession(expected)
        val visible = result.copy(rows = result.rows.filter { it.matchesQuick(quick) })
        if (audit) audit(session, kind, "SEARCHED", null, result.partial, filters.labels(kind, quick), result.total)
        return visible
    }

    suspend fun allForExport(
        session: LocalSession, online: Boolean, kind: CatalogKind, filters: CatalogFilters, quick: String,
    ): List<CatalogRecord> {
        val collected = linkedMapOf<Long, CatalogRecord>()
        var page = 1
        do {
            val current = search(session, online, kind, filters, page, quick, audit = false)
            if (online && current.partial) throw IOException("Se perdió la conexión al descargar la consulta.")
            current.rows.forEach { collected[it.id] = it }
            page++
        } while ((page - 1).toLong() * CATALOG_PAGE_SIZE < current.total)
        return collected.values.toList()
    }

    suspend fun detail(
        expected: LocalSession, online: Boolean, kind: CatalogKind, id: Long, summary: CatalogRecord?,
    ): Pair<CatalogRecord, Boolean> {
        val session = checkSession(expected)
        if (online) {
            try {
                val raw = read("${kind.path}/$id", session.token)
                val detail = raw.toCatalogRecord(kind)
                checkSession(expected)
                catalog.saveDetail(session, kind.code, id, raw)
                audit(session, kind, "VIEWED", id, false)
                return detail to false
            } catch (_: IOException) {
            }
        }
        val cached = catalog.cachedDetail(session, kind.code, id)?.toCatalogRecord(kind)
        val local = (summary ?: localRecords(kind).find { it.id == id })?.effective(Instant.now())
        val detail = when {
            cached == null -> local
            local == null || cached.version >= local.version -> cached.effective(Instant.now())
            else -> local.copy(history = cached.history)
        } ?: throw IllegalArgumentException("El detalle todavía no está disponible en la caché.")
        audit(session, kind, "VIEWED", id, true)
        return detail to true
    }

    suspend fun localRecords(kind: CatalogKind): List<CatalogRecord> {
        val now = Instant.now()
        val closures = db.catalogVedaDao().all().map { it.toCatalogRecord().effective(now) }
        if (kind == CatalogKind.CLOSURES) return closures
        val closureStates = closures.filterNot { it.archived }.groupBy({ it.speciesId }, { it.status })
        val hasClosures = db.catalogMetadataDao().find(CatalogKind.CLOSURES.code) != null
        return db.catalogSpeciesDao().all().map { species ->
            val states = closureStates[species.id].orEmpty()
            val status = when {
                species.status == "ARCHIVADA" -> "ARCHIVADA"
                "ACTIVA" in states -> "ACTIVA"
                "PROGRAMADA" in states -> "PROGRAMADA"
                "EXPIRADA" in states -> "EXPIRADA"
                hasClosures -> "SIN_VEDA"
                else -> species.vedaStatus
            }
            species.toCatalogRecord(status)
        }
    }

    private suspend fun localPage(kind: CatalogKind, filters: CatalogFilters, page: Int): CatalogPage {
        val matches = localRecords(kind).filter { it.matches(filters) }.sortedWith(filters.comparator(kind))
        val stamp = db.catalogMetadataDao().find(kind.code)
        return CatalogPage(matches.drop((page - 1) * CATALOG_PAGE_SIZE).take(CATALOG_PAGE_SIZE),
            matches.size.toLong(), stamp?.version, partial = true, downloadedAt = stamp?.downloadedAt)
    }

    private suspend fun centralPage(
        session: LocalSession, kind: CatalogKind, filters: CatalogFilters, page: Int,
    ): CatalogPage {
        val parameters = filters.apiParameters(kind) + mapOf(
            "page" to page.toString(), "pageSize" to CATALOG_PAGE_SIZE.toString(),
        )
        val query = parameters.filterValues { it.isNotBlank() }.entries.joinToString("&") {
            "${it.key}=${it.value.encodeURLParameter()}"
        }
        val raw = read("${kind.path}?$query", session.token)
        val version = raw.field("catalogVersion").toIntOrNull()
        return CatalogPage(raw.rows("items").map {
            val record = it.toCatalogRecord(kind)
            record.copy(catalogVersion = record.catalogVersion ?: version)
        }, raw.field("total").toLong(), version)
    }

    private suspend fun read(path: String, token: String): JsonObject {
        val response = container.apiClient.authorizedGetRaw(path, token)
        if (response.status.value in 500..599) throw IOException("El servidor no está disponible.")
        if (!response.status.isSuccess()) {
            val reason = response.body<JsonObject>()
            throw ApiFailure(reason.field("code").ifBlank { "HTTP_${response.status.value}" },
                reason.field("message").ifBlank { "El servidor rechazó la consulta." })
        }
        return response.body()
    }

    private suspend fun checkSession(expected: LocalSession): LocalSession {
        val current = container.repository.currentSession()
        require(current != null && !current.locked && current.userId == expected.userId &&
            current.deviceId == expected.deviceId && current.createdAt == expected.createdAt &&
            current.role in setOf("ADMINISTRADOR", "FISCALIZADOR") &&
            SessionPolicy.canUnlockOffline(current.expiresAt, current.absoluteExpiresAt, Instant.now())) {
            "Inicia sesión para consultar especies y vedas."
        }
        return current
    }

    private suspend fun audit(
        session: LocalSession, kind: CatalogKind, action: String, id: Long?, partial: Boolean,
        filters: Map<String, String> = emptyMap(), total: Long? = null,
    ) {
        checkSession(session)
        db.auditLogDao().insert(AuditLogEntity(
            eventId = UUID.randomUUID().toString(), userId = session.userId, deviceId = session.deviceId,
            eventType = if (kind == CatalogKind.SPECIES) "SPECIES_$action" else "CLOSURE_$action",
            entityType = kind.code, entityId = id?.toString(), timestamp = Instant.now().toString(),
            detailsJson = buildJsonObject {
                put("origen", if (partial) "OFFLINE" else "ONLINE")
                put("filtros", buildJsonObject { filters.forEach { (key, value) -> put(key, value.take(120)) } })
                total?.let { put("resultados", it) }
            }.toString(),
        ))
    }

    private fun JsonObject.toCatalogRecord(kind: CatalogKind): CatalogRecord =
        if (kind == CatalogKind.SPECIES) {
            val s = json.decodeFromJsonElement(SpeciesResponse.serializer(), this)
            CatalogRecord(kind, s.id, s.id, s.commonName, s.scientificName, s.status, s.version,
                category = s.conservationCategory, family = s.family.orEmpty(), notes = s.notes.orEmpty(),
                vedaStatus = s.vedaStatus, archiveReason = s.archiveReason.orEmpty(),
                history = s.history.map { CatalogHistory(it.version, it.action, it.changedBy, it.changedAt, it.changes, it.previousSnapshot) },
                updatedAt = s.updatedAt ?: s.createdAt)
        } else {
            val c = json.decodeFromJsonElement(ClosureResponse.serializer(), this)
            CatalogRecord(kind, c.id, c.speciesId, c.speciesCommonName, c.speciesScientificName, c.status, c.version,
                notes = c.comment.orEmpty(), window = CatalogWindow(c.startsAt, c.endsAt, c.areas),
                pending = c.pending, archiveReason = c.archiveReason.orEmpty(),
                history = c.history.map { CatalogHistory(it.version, it.action, it.changedBy, it.changedAt, it.changes, it.previousSnapshot) },
                updatedAt = c.updatedAt ?: c.createdAt, catalogVersion = c.catalogVersion)
        }

    private fun CatalogSpeciesEntity.toCatalogRecord(statusVeda: String) = CatalogRecord(
        CatalogKind.SPECIES, id, id, commonName, scientificName, status, version, conservationCategory,
        family.orEmpty(), notes.orEmpty(), statusVeda, updatedAt = updatedAt ?: createdAt, catalogVersion = catalogVersion,
    )

    private fun CatalogVedaEntity.toCatalogRecord(): CatalogRecord {
        val regions = runCatching { json.decodeFromString<List<ClosureAreaResponse>>(areas) }.getOrElse {
            runCatching { json.decodeFromString<List<String>>(areas) }.getOrDefault(emptyList())
                .map { ClosureAreaResponse(it, it, "") }
        }
        val scheduled = pending?.let { runCatching { json.decodeFromString<PendingClosureResponse>(it) }.getOrNull() }
        return CatalogRecord(CatalogKind.CLOSURES, id, speciesId, commonName.orEmpty(), scientificName.orEmpty(),
            status, version, notes = observations.orEmpty(), window = CatalogWindow(startsAt, endsAt, regions),
            pending = scheduled, updatedAt = updatedAt ?: createdAt, catalogVersion = catalogVersion)
    }
}

private fun CatalogRecord.matches(filters: CatalogFilters): Boolean {
    if (kind == CatalogKind.SPECIES) {
        return (filters.includeArchived || !archived || filters.status == "ARCHIVADA") &&
            commonName.contains(filters.commonName.trim(), ignoreCase = true) &&
            normalizedCatalogName(scientificName).contains(normalizedCatalogName(filters.scientificName)) &&
            (filters.family.isBlank() || family.equals(filters.family, ignoreCase = true)) &&
            (filters.category.isBlank() || category.equals(filters.category, ignoreCase = true)) &&
            (filters.status.isBlank() || filters.status == vedaStatus)
    }
    val current = window ?: return false
    val from = catalogInstant(filters.from)
    val to = catalogInstant(filters.to, endOfDay = true)
    val search = normalizedCatalogName(filters.speciesText)
    return (filters.speciesId == null || filters.speciesId == speciesId) &&
        (search.isBlank() || listOf(commonName, scientificName).any { normalizedCatalogName(it).contains(search) }) &&
        (from == null || catalogInstant(current.endsAt)?.let { it >= from } == true) &&
        (to == null || catalogInstant(current.startsAt)?.let { it <= to } == true) &&
        (filters.areaCodes.isEmpty() || (current.areas + pending?.areas.orEmpty()).any { it.code in filters.areaCodes }) &&
        (filters.effectiveStatus().isBlank() || status == filters.effectiveStatus())
}

private fun CatalogFilters.comparator(kind: CatalogKind): Comparator<CatalogRecord> {
    val order = compareBy<CatalogRecord> {
        when (effectiveSort(kind)) {
            "scientificName" -> it.scientificName
            "family" -> it.family
            "conservationCategory" -> it.category
            "vedaStatus" -> it.vedaStatus
            "startsAt" -> it.window?.startsAt.orEmpty()
            "endsAt" -> it.window?.endsAt.orEmpty()
            "status" -> it.status
            else -> it.commonName
        }.lowercase()
    }
    return (if (descending) order.reversed() else order).thenBy { it.id }
}

private fun CatalogFilters.apiParameters(kind: CatalogKind): Map<String, String> {
    val order = mapOf("sort" to effectiveSort(kind), "direction" to if (descending) "desc" else "asc")
    return order + if (kind == CatalogKind.SPECIES) {
        mapOf("commonName" to commonName.trim(), "scientificName" to scientificName.trim(), "category" to category,
            "family" to family, "vedaStatus" to status, "includeArchived" to includeArchived.toString())
    } else {
        mapOf("speciesId" to speciesId?.toString().orEmpty(), "speciesText" to speciesText.trim(),
            "from" to (catalogInstant(from)?.toString() ?: from.trim()),
            "to" to (catalogInstant(to, endOfDay = true)?.toString() ?: to.trim()), "area" to areaCodes.joinToString(","), "status" to status, "allActive" to allActive.toString())
    }
}

internal fun CatalogFilters.labels(kind: CatalogKind, quick: String, areas: Map<String, String> = emptyMap()): Map<String, String> = buildMap {
    fun include(label: String, value: String) {
        if (value.isNotBlank()) put(label, value)
    }
    if (kind == CatalogKind.SPECIES) {
        include("Nombre común", commonName)
        include("Nombre científico", scientificName)
        include("Familia", family)
        include("Categoría", category)
        if (includeArchived) put("Incluir archivadas", "Sí")
    } else {
        include("Especie", speciesText.ifBlank { speciesId?.toString().orEmpty() })
        include("Desde", catalogDateText(from))
        include("Hasta", catalogDateText(to, endOfDay = true))
        include("Áreas", areaCodes.joinToString(", ") { areas[it] ?: it })
    }
    include("Estado", catalogStatusLabel(effectiveStatus()))
    include("Búsqueda rápida", quick)
    put("Orden", "${kind.sorts[effectiveSort(kind)]} · ${if (descending) "Descendente" else "Ascendente"}")
}
