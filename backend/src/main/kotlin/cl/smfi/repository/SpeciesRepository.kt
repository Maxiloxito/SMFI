package cl.smfi.repository

import cl.smfi.catalog.SpeciesRules
import cl.smfi.entity.Species
import cl.smfi.entity.SpeciesDependency
import cl.smfi.entity.SpeciesHistory
import cl.smfi.entity.SpeciesStatus
import cl.smfi.error.ErrorCode
import cl.smfi.error.conflict
import cl.smfi.landing.LandingForm
import cl.smfi.sync.fieldDocumentJson
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

data class SpeciesQuery(
    val commonName: String? = null,
    val scientificName: String? = null,
    val family: String? = null,
    val category: String? = null,
    val vedaStatus: String? = null,
    val includeArchived: Boolean = false,
    val sort: String = "commonName",
    val direction: String = "asc",
    val page: Int = 1,
    val pageSize: Int = 20,
)

data class SpeciesWrite(val id: Long, val catalogVersion: Int)

data class SpeciesArchiveOutcome(val dependencies: List<SpeciesDependency>, val write: SpeciesWrite?)

class SpeciesRepository private constructor(private val dataSource: DataSource, private val transaction: Connection?) {
    constructor(dataSource: DataSource) : this(dataSource, null)

    internal fun on(connection: Connection) = SpeciesRepository(dataSource, connection)

    fun create(species: Species, history: SpeciesHistory, user: String, timestamp: String): SpeciesWrite =
        try {
            dataSource.writeOn(transaction) { connection ->
                val id = connection.insertReturningId(
                    "INSERT INTO species (common_name, scientific_name, scientific_name_norm, conservation_category, " +
                        "family, notes, status, version, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    listOf(
                        species.commonName, species.scientificName, species.scientificNameNormalized,
                        species.conservationCategory, species.family, species.notes, species.status.name,
                        species.version, species.createdBy, species.createdAt,
                    ),
                )
                connection.appendHistory(history.copy(speciesId = id))
                SpeciesWrite(id, connection.bumpCatalogVersion(CATALOG, user, timestamp))
            }
        } catch (error: SQLException) {
            if (!error.isDuplicateSpeciesName()) throw error
            val existing = findByNormalizedName(species.scientificNameNormalized, timestamp)
            throw conflict(
                ErrorCode.SPECIES_DUPLICATE,
                "Ya existe una especie con ese nombre científico: ${existing?.scientificName ?: species.scientificName} " +
                    "(nombre común: ${existing?.commonName ?: "—"}).",
                mapOf("existingId" to existing?.id, "existingScientificName" to (existing?.scientificName ?: species.scientificName)),
            )
        }

    fun findById(id: Long, now: String): Species? =
        dataSource.queryOn(transaction, "$SELECT WHERE s.id = ?", selectParams(now) + id) { it.toSpecies() }.firstOrNull()

    fun findByNormalizedName(normalized: String, now: String): Species? =
        dataSource.queryOn(transaction, "$SELECT WHERE s.scientific_name_norm = ?", selectParams(now) + normalized) { it.toSpecies() }.firstOrNull()

    fun update(species: Species, expectedVersion: Int, history: SpeciesHistory, user: String, timestamp: String): SpeciesWrite? =
        try {
            dataSource.writeOn(transaction) { connection ->
                val changed = connection.update(
                    "UPDATE species SET common_name = ?, scientific_name = ?, scientific_name_norm = ?, " +
                        "conservation_category = ?, family = ?, notes = ?, version = ?, updated_by = ?, updated_at = ? " +
                        "WHERE id = ? AND version = ?",
                    listOf(
                        species.commonName, species.scientificName, species.scientificNameNormalized,
                        species.conservationCategory, species.family, species.notes, species.version,
                        species.updatedBy, species.updatedAt, species.id, expectedVersion,
                    ),
                )
                if (changed == 0) return@writeOn null
                connection.appendHistory(history)
                SpeciesWrite(species.id, connection.bumpCatalogVersion(CATALOG, user, timestamp))
            }
        } catch (error: SQLException) {
            if (!error.isDuplicateSpeciesName()) throw error
            val other = findByNormalizedName(species.scientificNameNormalized, timestamp)
            throw conflict(
                ErrorCode.SPECIES_DUPLICATE,
                "El nombre científico ya lo usa otra especie: ${other?.scientificName ?: species.scientificName} " +
                    "(nombre común: ${other?.commonName ?: "—"}).",
                mapOf("conflictId" to other?.id, "conflictScientificName" to (other?.scientificName ?: species.scientificName)),
            )
        }

    fun archive(
        species: Species,
        expectedVersion: Int,
        history: SpeciesHistory,
        now: String,
        user: String,
        timestamp: String,
    ): SpeciesArchiveOutcome = dataSource.writeOn(transaction) { connection ->
        connection.lockSpeciesRow(species.id)
        val dependencies = connection.activeDependencies(species.id, now)
        if (dependencies.isNotEmpty()) return@writeOn SpeciesArchiveOutcome(dependencies, null)
        val changed = connection.update(
            "UPDATE species SET status = ?, version = ?, archived_by = ?, archived_at = ?, archive_reason = ?, " +
                "updated_by = ?, updated_at = ? WHERE id = ? AND version = ?",
            listOf(
                species.status.name, species.version, species.archivedBy, species.archivedAt,
                species.archiveReason, species.updatedBy, species.updatedAt, species.id, expectedVersion,
            ),
        )
        if (changed == 0) return@writeOn SpeciesArchiveOutcome(emptyList(), null)
        connection.appendHistory(history)
        SpeciesArchiveOutcome(emptyList(), SpeciesWrite(species.id, connection.bumpCatalogVersion(CATALOG, user, timestamp)))
    }

    fun history(speciesId: Long): List<SpeciesHistory> = dataSource.queryOn(transaction, 
        "SELECT * FROM species_history WHERE species_id = ? ORDER BY version, id",
        listOf(speciesId),
    ) { rs ->
        SpeciesHistory(
            id = rs.getLong("id"),
            speciesId = rs.getLong("species_id"),
            version = rs.getInt("version"),
            action = rs.getString("action"),
            changedBy = rs.getString("changed_by"),
            changedAt = rs.getString("changed_at"),
            changes = rs.getString("changes"),
            previousSnapshot = rs.getString("previous_snapshot"),
        )
    }

    fun search(query: SpeciesQuery, now: String): Pair<List<Species>, Long> {
        val conditions = mutableListOf<String>()
        val params = mutableListOf<Any?>()
        query.commonName?.let { conditions += "LOWER(s.common_name) LIKE ?"; params += "%${it.trim().lowercase()}%" }
        query.scientificName?.let { conditions += "s.scientific_name_norm LIKE ?"; params += "%${SpeciesRules.normalize(it)}%" }
        query.family?.let { conditions += "LOWER(s.family) = ?"; params += it.trim().lowercase() }
        query.category?.let { conditions += "LOWER(s.conservation_category) = ?"; params += it.trim().lowercase() }
        query.vedaStatus?.let { status ->
            if (status == SpeciesRules.ARCHIVED) {
                conditions += "s.status = 'ARCHIVADA'"
            } else {
                conditions += "$VEDA_STATUS = ?"
                params += now; params += now; params += now; params += now
                params += status
            }
        }
        if (query.vedaStatus != SpeciesRules.ARCHIVED && !query.includeArchived) {
            conditions += "s.status <> 'ARCHIVADA'"
        }
        val where = if (conditions.isEmpty()) "" else " WHERE " + conditions.joinToString(" AND ")

        val total = dataSource.queryOn(transaction, "SELECT COUNT(*) AS total FROM species s$where", params) { it.getLong("total") }.first()
        val items = dataSource.queryOn(transaction, 
            "$SELECT$where ORDER BY ${columnFor(query.sort)} ${query.direction.uppercase()}, s.id LIMIT ? OFFSET ?",
            selectParams(now) + params + listOf(query.pageSize, (query.page - 1) * query.pageSize),
        ) { it.toSpecies() }
        return items to total
    }

    fun changedSince(since: String?, now: String): List<Species> {
        val where = if (since == null) "" else " WHERE s.created_at > ? OR s.updated_at > ? OR s.archived_at > ?"
        val params = if (since == null) emptyList() else listOf<Any?>(since, since, since)
        return dataSource.queryOn(transaction, "$SELECT$where ORDER BY s.id", selectParams(now) + params) { it.toSpecies() }
    }

    fun catalogVersion(module: String): Int =
        dataSource.queryOn(transaction, "SELECT version FROM catalog_versions WHERE module = ?", listOf(module)) { it.getInt(1) }
            .firstOrNull() ?: 0

    fun bumpCatalogVersion(module: String, user: String, timestamp: String): Int {
        val changed = dataSource.update(
            "UPDATE catalog_versions SET version = version + 1, updated_at = ?, updated_by = ? WHERE module = ?",
            listOf(timestamp, user, module),
        )
        if (changed == 0) {
            dataSource.update(
                "INSERT INTO catalog_versions (module, version, updated_at, updated_by) VALUES (?, 1, ?, ?)",
                listOf(module, timestamp, user),
            )
        }
        return catalogVersion(module)
    }

    private fun columnFor(sort: String): String = SORTABLE[sort] ?: "common_name"

    private fun Connection.appendHistory(entry: SpeciesHistory) {
        insertReturningId(
            "INSERT INTO species_history (species_id, version, action, changed_by, changed_at, changes, " +
                "previous_snapshot) VALUES (?, ?, ?, ?, ?, ?, ?)",
            listOf(entry.speciesId, entry.version, entry.action, entry.changedBy, entry.changedAt, entry.changes, entry.previousSnapshot),
        )
    }

    private fun Connection.lockSpeciesRow(speciesId: Long) {
        query("SELECT id FROM species WHERE id = ? FOR UPDATE", listOf(speciesId)) { it.getLong("id") }
            .firstOrNull() ?: error("La especie $speciesId no existe")
    }

    private fun Connection.activeDependencies(speciesId: Long, now: String): List<SpeciesDependency> {
        val bans = query(
            "SELECT cp.id, cp.status, cp.starts_at, cp.ends_at, p.starts_at AS pending_start, p.ends_at AS pending_end " +
                "FROM closure_periods cp LEFT JOIN closure_pending p ON p.closure_id = cp.id " +
                "WHERE cp.species_id = ? AND cp.archived = FALSE " +
                "AND (((p.starts_at IS NULL OR p.starts_at > ?) AND (cp.ends_at IS NULL OR cp.ends_at >= ?)) OR p.ends_at >= ?) " +
                "ORDER BY cp.starts_at, cp.id",
            listOf(speciesId, now, now, now),
        ) { rs ->
            val endsAt = rs.getString("ends_at")
            val pendingStart = rs.getString("pending_start")
            val showPending = pendingStart != null && (pendingStart <= now || endsAt != null && endsAt < now)
            val start = if (showPending) pendingStart else rs.getString("starts_at")
            val end = if (showPending) rs.getString("pending_end") else endsAt
            val status = if (start != null && start > now) "PROGRAMADA" else "ACTIVA"
            SpeciesDependency("VEDA", "veda ${rs.getLong("id")} ($status ${start ?: "sin inicio"} → ${end ?: "sin fin"})", status)
        }
        val inspections = query(
            "SELECT i.folio, i.status FROM inspection_species s JOIN inspections i ON i.id = s.inspection_id " +
                "WHERE s.species_id = ? AND i.status IN ('BORRADOR', 'LISTO_PARA_SINCRONIZAR') ORDER BY i.id",
            listOf(speciesId),
        ) {
            val status = it.getString("status")
            SpeciesDependency("INSPECCION", "inspección ${it.getString("folio")} ($status)", status)
        }
        val landings = query(
            "SELECT folio, status, payload FROM landing_controls WHERE status IN ('BORRADOR', 'LISTO_PARA_SINCRONIZAR') " +
                "AND payload LIKE ? ORDER BY id",
            listOf("%\"speciesId\":$speciesId%"),
        ) {
            val form = fieldDocumentJson.decodeFromString<LandingForm>(it.getString("payload"))
            val status = it.getString("status")
            if (speciesId in form.speciesIds()) SpeciesDependency("CONTROL_DESEMBARQUE", "desembarque ${it.getString("folio")} ($status)", status)
            else null
        }.filterNotNull()
        return bans + inspections + landings
    }

    private fun Connection.bumpCatalogVersion(module: String, user: String, timestamp: String): Int {
        val changed = update(
            "UPDATE catalog_versions SET version = version + 1, updated_at = ?, updated_by = ? WHERE module = ?",
            listOf(timestamp, user, module),
        )
        if (changed == 0) {
            update(
                "INSERT INTO catalog_versions (module, version, updated_at, updated_by) VALUES (?, 1, ?, ?)",
                listOf(module, timestamp, user),
            )
        }
        return query("SELECT version FROM catalog_versions WHERE module = ?", listOf(module)) { it.getInt(1) }.first()
    }

    private companion object {
        const val CATALOG = "ESPECIES"

        val SORTABLE = mapOf(
            "commonName" to "s.common_name",
            "scientificName" to "s.scientific_name",
            "family" to "s.family",
            "conservationCategory" to "s.conservation_category",
            "vedaStatus" to "veda_status",
            "version" to "s.version",
            "createdAt" to "s.created_at",
        )

        const val VEDA_STATUS = "(SELECT CASE " +
            "WHEN COUNT(CASE WHEN cp.archived = FALSE AND cp.starts_at <= ? AND cp.ends_at >= ? THEN 1 END) > 0 THEN 'ACTIVA' " +
            "WHEN COUNT(CASE WHEN cp.archived = FALSE AND cp.starts_at > ? THEN 1 END) > 0 THEN 'PROGRAMADA' " +
            "WHEN COUNT(CASE WHEN cp.archived = FALSE AND cp.ends_at < ? THEN 1 END) > 0 THEN 'EXPIRADA' " +
            "WHEN COUNT(CASE WHEN cp.archived = TRUE THEN 1 END) > 0 THEN 'ARCHIVADA' " +
            "ELSE '' END FROM closure_periods cp WHERE cp.species_id = s.id)"

        val SELECT = "SELECT s.*, $VEDA_STATUS AS veda_status FROM species s"

        fun selectParams(now: String): List<Any?> = listOf(now, now, now, now)
    }
}

private fun ResultSet.toSpecies(): Species {
    val status = SpeciesStatus.valueOf(getString("status"))
    val veda = getString("veda_status").orEmpty()
    return Species(
        id = getLong("id"),
        commonName = getString("common_name"),
        scientificName = getString("scientific_name"),
        scientificNameNormalized = getString("scientific_name_norm"),
        conservationCategory = getString("conservation_category"),
        family = getString("family"),
        notes = getString("notes"),
        status = status,
        version = getInt("version"),
        createdBy = getString("created_by"),
        createdAt = getString("created_at"),
        updatedBy = getString("updated_by"),
        updatedAt = getString("updated_at"),
        archivedBy = getString("archived_by"),
        archivedAt = getString("archived_at"),
        archiveReason = getString("archive_reason"),
        vedaStatus = when {
            status == SpeciesStatus.ARCHIVADA -> SpeciesRules.ARCHIVED
            veda.isEmpty() -> SpeciesRules.SIN_VEDA
            else -> veda
        },
    )
}

private fun SQLException.isDuplicateSpeciesName(): Boolean = isDuplicateKey()

internal fun Connection.firstInactiveCatalogSpecies(ids: List<Long>): Long? {
    if (ids.isEmpty()) return null
    val placeholders = ids.joinToString(",") { "?" }
    val locked = query("SELECT id, status FROM species WHERE id IN ($placeholders) ORDER BY id FOR UPDATE", ids) {
        it.getLong("id") to it.getString("status")
    }.toMap()
    return ids.firstOrNull { locked[it] != SpeciesStatus.ACTIVA.name }
}
