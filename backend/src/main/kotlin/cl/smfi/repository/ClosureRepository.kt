package cl.smfi.repository

import cl.smfi.entity.ClosureConflict
import cl.smfi.entity.ClosureHistory
import cl.smfi.entity.ClosurePeriod
import cl.smfi.entity.ClosureStatus
import cl.smfi.entity.PendingClosure
import cl.smfi.entity.SpeciesStatus
import cl.smfi.entity.TerritorialArea
import java.sql.Connection
import java.sql.ResultSet
import javax.sql.DataSource

data class ClosureQuery(
    val speciesId: Long? = null,
    val speciesText: String? = null,
    val from: String? = null,
    val to: String? = null,
    val areaCodes: List<String> = emptyList(),
    val status: String? = null,
    val allActive: Boolean = false,
    val sort: String = "startsAt",
    val direction: String = "asc",
    val page: Int = 1,
    val pageSize: Int = 20,
)

data class ClosureCreateResult(val id: Long, val conflicts: List<ClosureConflict>, val speciesArchived: Boolean)

data class ClosureUpdateResult(val conflicts: List<ClosureConflict>, val stale: Boolean)

class ClosureRepository private constructor(private val dataSource: DataSource, private val transaction: Connection?) {
    constructor(dataSource: DataSource) : this(dataSource, null)

    internal fun on(connection: Connection) = ClosureRepository(dataSource, connection)

    fun areas(codes: List<String>): List<TerritorialArea> {
        if (codes.isEmpty()) return emptyList()
        return dataSource.queryOn(transaction, 
            "SELECT code, name, level FROM territorial_units WHERE active = TRUE AND level NOT IN ($OPERATIONAL_LEVELS_SQL) " +
                "AND UPPER(code) IN (${placeholders(codes)}) ORDER BY code",
            codes.map { it.uppercase() },
        ) { it.toArea() }
    }

    fun allAreas(): List<TerritorialArea> =
        dataSource.queryOn(transaction,
            "SELECT code, name, level FROM territorial_units WHERE active = TRUE AND level NOT IN ($OPERATIONAL_LEVELS_SQL) ORDER BY level, name",
        ) { it.toArea() }

    fun findById(id: Long, now: String): ClosurePeriod? =
        attachAreas(dataSource.queryOn(transaction, "$SELECT WHERE cp.id = ?", selectParams(now) + id) { it.toPeriod() })
            .firstOrNull()

    fun history(closureId: Long): List<ClosureHistory> =
        dataSource.queryOn(transaction, "SELECT * FROM closure_history WHERE closure_id = ? ORDER BY version, id", listOf(closureId)) { it.toHistory() }

    fun create(
        speciesId: Long,
        status: ClosureStatus,
        startsAt: String,
        endsAt: String,
        comment: String?,
        areaCodes: List<String>,
        user: String,
        timestamp: String,
    ): ClosureCreateResult = dataSource.writeOn(transaction) { connection ->
        if (connection.lockSpecies(speciesId)) {
            return@writeOn ClosureCreateResult(0L, emptyList(), speciesArchived = true)
        }
        val conflicts = connection.overlaps(speciesId, startsAt, endsAt, areaCodes, excludeId = null, now = timestamp)
        if (conflicts.isNotEmpty()) return@writeOn ClosureCreateResult(0L, conflicts, speciesArchived = false)

        val id = connection.insertReturningId(
            "INSERT INTO closure_periods (species_id, status, starts_at, ends_at, comment, version, archived, " +
                "created_by, created_at) VALUES (?, ?, ?, ?, ?, 1, FALSE, ?, ?)",
            listOf(speciesId, status.name, startsAt, endsAt, comment, user, timestamp),
        )
        connection.replaceAreas(id, areaCodes, AREAS_TABLE)
        connection.insertReturningId(
            "INSERT INTO closure_history (closure_id, version, action, changed_by, changed_at, changes, previous_snapshot) " +
                "VALUES (?, 1, 'CREATED', ?, ?, ?, '')",
            listOf(id, user, timestamp, "alta: especie=$speciesId; vigencia=$startsAt → $endsAt; áreas=${areaCodes.joinToString(", ")}".take(2000)),
        )
        connection.bumpCatalogVersion(CATALOG, user, timestamp)
        ClosureCreateResult(id, emptyList(), speciesArchived = false)
    }

    fun update(
        id: Long,
        speciesId: Long,
        status: ClosureStatus,
        startsAt: String,
        endsAt: String,
        comment: String?,
        areaCodes: List<String>,
        expectedVersion: Int,
        user: String,
        timestamp: String,
        changes: String,
        previousSnapshot: String,
    ): ClosureUpdateResult = dataSource.writeOn(transaction) { connection ->
        connection.lockSpecies(speciesId)
        val current = connection.effectiveVersion(id)
        if (current == null || current != expectedVersion) {
            return@writeOn ClosureUpdateResult(emptyList(), stale = true)
        }
        val conflicts = connection.overlaps(speciesId, startsAt, endsAt, areaCodes, excludeId = id, now = timestamp)
        if (conflicts.isNotEmpty()) return@writeOn ClosureUpdateResult(conflicts, stale = false)

        val version = expectedVersion + 1
        connection.update(
            "UPDATE closure_periods SET status = ?, starts_at = ?, ends_at = ?, comment = ?, version = ?, " +
                "updated_by = ?, updated_at = ? WHERE id = ?",
            listOf(status.name, startsAt, endsAt, comment, version, user, timestamp, id),
        )
        connection.replaceAreas(id, areaCodes, AREAS_TABLE)
        connection.deletePending(id)
        connection.insertReturningId(
            "INSERT INTO closure_history (closure_id, version, action, changed_by, changed_at, changes, previous_snapshot) " +
                "VALUES (?, ?, 'UPDATED', ?, ?, ?, ?)",
            listOf(id, version, user, timestamp, changes.take(2000), previousSnapshot.take(4000)),
        )
        connection.bumpCatalogVersion(CATALOG, user, timestamp)
        ClosureUpdateResult(emptyList(), stale = false)
    }

    fun schedule(
        id: Long,
        speciesId: Long,
        startsAt: String,
        endsAt: String,
        comment: String?,
        areaCodes: List<String>,
        expectedVersion: Int,
        user: String,
        timestamp: String,
        changes: String,
        previousSnapshot: String,
    ): ClosureUpdateResult = dataSource.writeOn(transaction) { connection ->
        connection.lockSpecies(speciesId)
        val current = connection.effectiveVersion(id)
        if (current == null || current != expectedVersion) {
            return@writeOn ClosureUpdateResult(emptyList(), stale = true)
        }
        val conflicts = connection.overlaps(speciesId, startsAt, endsAt, areaCodes, excludeId = id, now = timestamp)
        if (conflicts.isNotEmpty()) return@writeOn ClosureUpdateResult(conflicts, stale = false)

        val version = expectedVersion + 1
        connection.promotePendingIfDue(id, user, timestamp)
        connection.upsertPending(id, startsAt, endsAt, comment, version, user, timestamp)
        connection.replaceAreas(id, areaCodes, PENDING_AREAS_TABLE)
        connection.insertReturningId(
            "INSERT INTO closure_history (closure_id, version, action, changed_by, changed_at, changes, previous_snapshot) " +
                "VALUES (?, ?, 'SCHEDULED', ?, ?, ?, ?)",
            listOf(id, version, user, timestamp, changes.take(2000), previousSnapshot.take(4000)),
        )
        connection.bumpCatalogVersion(CATALOG, user, timestamp)
        ClosureUpdateResult(emptyList(), stale = false)
    }

    fun archive(
        id: Long, speciesId: Long, expectedVersion: Int, reason: String, user: String, timestamp: String,
        previousSnapshot: String,
    ): Boolean = dataSource.writeOn(transaction) { connection ->
            connection.lockSpecies(speciesId)
            if (connection.effectiveVersion(id) != expectedVersion) return@writeOn false
            val version = expectedVersion + 1
            connection.update(
                "UPDATE closure_periods SET status = 'ARCHIVADA', archived = TRUE, version = ?, archived_by = ?, " +
                    "archived_at = ?, archive_reason = ?, updated_by = ?, updated_at = ? WHERE id = ?",
                listOf(version, user, timestamp, reason, user, timestamp, id),
            )
            connection.deletePending(id)
            connection.insertReturningId(
                "INSERT INTO closure_history (closure_id, version, action, changed_by, changed_at, changes, previous_snapshot) " +
                    "VALUES (?, ?, 'ARCHIVED', ?, ?, ?, ?)",
                listOf(id, version, user, timestamp, "archivada: motivo=$reason".take(2000), previousSnapshot.take(4000)),
            )
            connection.bumpCatalogVersion(CATALOG, user, timestamp)
            true
        }

    fun search(query: ClosureQuery, now: String): Pair<List<ClosurePeriod>, Long> {
        val conditions = mutableListOf<String>()
        val params = mutableListOf<Any?>()
        query.speciesId?.let { conditions += "cp.species_id = ?"; params += it }
        query.speciesText?.let {
            conditions += "(LOWER(s.common_name) LIKE ? OR s.scientific_name_norm LIKE ?)"
            val text = "%${it.trim().lowercase()}%"
            params += text
            params += "%${cl.smfi.catalog.SpeciesRules.normalize(it)}%"
        }
        query.from?.let { conditions += "$EFF_ENDS >= ?"; params += now; params += it }
        query.to?.let { conditions += "$EFF_STARTS <= ?"; params += now; params += it }
        query.status?.let {
            conditions += "($STATUS_CASE) = ?"
            params.addAll(statusCaseParams(now))
            params += it
        }
        if (query.areaCodes.isNotEmpty()) {
            val list = placeholders(query.areaCodes)
            val codes = query.areaCodes.map { it.uppercase() }
            conditions += "(EXISTS (SELECT 1 FROM closure_period_areas a WHERE a.closure_id = cp.id AND UPPER(a.area_code) IN ($list) " +
                "AND NOT ($PENDING_IN_FORCE)) " +
                "OR EXISTS (SELECT 1 FROM closure_pending_areas pa WHERE pa.closure_id = cp.id AND UPPER(pa.area_code) IN ($list)))"
            params.addAll(codes)
            params += now
            params.addAll(codes)
        }
        val where = if (conditions.isEmpty()) "" else " WHERE " + conditions.joinToString(" AND ")

        val total = dataSource.queryOn(transaction, 
            "SELECT COUNT(*) AS total FROM closure_periods cp JOIN species s ON s.id = cp.species_id " +
                "LEFT JOIN closure_pending p ON p.closure_id = cp.id$where",
            params,
        ) { it.getLong("total") }.first()
        val items = dataSource.queryOn(transaction, 
            "$SELECT$where ORDER BY ${columnFor(query.sort)} ${query.direction.uppercase()}, cp.id LIMIT ? OFFSET ?",
            selectParams(now) + params + listOf(query.pageSize, (query.page - 1) * query.pageSize),
        ) { it.toPeriod() }
        return attachAreas(items) to total
    }

    fun changedSince(since: String?, now: String): List<ClosurePeriod> {
        val where = if (since == null) "" else
            " WHERE cp.created_at > ? OR cp.updated_at > ? OR cp.archived_at > ? OR p.created_at > ? " +
                "OR (p.starts_at > ? AND p.starts_at <= ?)"
        val params = if (since == null) emptyList() else listOf<Any?>(since, since, since, since, since, now)
        val items = dataSource.queryOn(transaction, "$SELECT$where ORDER BY cp.id", selectParams(now) + params) { it.toPeriod() }
        return attachAreas(items)
    }

    fun catalogVersion(module: String): Int =
        dataSource.queryOn(transaction, "SELECT version FROM catalog_versions WHERE module = ?", listOf(module)) { it.getInt(1) }
            .firstOrNull() ?: 0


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

    private fun Connection.effectiveVersion(id: Long): Int? =
        query(
            "SELECT CASE WHEN p.closure_id IS NOT NULL AND p.version > cp.version THEN p.version ELSE cp.version END AS eff_version " +
                "FROM closure_periods cp LEFT JOIN closure_pending p ON p.closure_id = cp.id WHERE cp.id = ?",
            listOf(id),
        ) { it.getInt("eff_version") }.firstOrNull()

    private fun Connection.lockSpecies(speciesId: Long): Boolean {
        val status = query("SELECT status FROM species WHERE id = ? FOR UPDATE", listOf(speciesId)) { it.getString("status") }
            .firstOrNull() ?: error("La especie $speciesId no existe")
        return status == SpeciesStatus.ARCHIVADA.name
    }

    private fun Connection.overlaps(
        speciesId: Long,
        startsAt: String,
        endsAt: String,
        areaCodes: List<String>,
        excludeId: Long?,
        now: String,
    ): List<ClosureConflict> {
        val wanted = areaCodes.map { it.uppercase() }.toSet()
        val exclusion = if (excludeId != null) "AND cp.id <> ?" else ""
        val params = buildList<Any?> {
            add(speciesId)
            if (excludeId != null) add(excludeId)
            add(endsAt); add(startsAt)
            add(endsAt); add(startsAt)
        }
        val rows = query(
            "SELECT cp.id, cp.starts_at AS base_starts, cp.ends_at AS base_ends, " +
                "p.starts_at AS pending_starts, p.ends_at AS pending_ends " +
                "FROM closure_periods cp LEFT JOIN closure_pending p ON p.closure_id = cp.id " +
                "WHERE cp.species_id = ? AND cp.archived = FALSE $exclusion " +
                "AND ((cp.starts_at <= ? AND cp.ends_at >= ?) OR (p.starts_at <= ? AND p.ends_at >= ?)) " +
                "ORDER BY cp.starts_at, cp.id",
            params,
        ) { OverlapRow(it.getLong("id"), it.getString("base_starts"), it.getString("base_ends"), it.getString("pending_starts"), it.getString("pending_ends")) }
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it.id }
        val rowAreas = codesByClosure("closure_period_areas", ids)
        val pendingAreas = codesByClosure("closure_pending_areas", ids)
        return rows.mapNotNull { row ->
            val rowCounts = row.pendingStarts == null || row.pendingStarts > now
            val baseOverlaps = rowCounts && row.baseStarts != null && row.baseEnds != null &&
                row.baseStarts <= endsAt && row.baseEnds >= startsAt &&
                rowAreas[row.id].orEmpty().any { it in wanted }
            val pendingOverlaps = row.pendingStarts != null && row.pendingEnds != null &&
                row.pendingStarts <= endsAt && row.pendingEnds >= startsAt &&
                pendingAreas[row.id].orEmpty().any { it in wanted }
            if (!baseOverlaps && !pendingOverlaps) return@mapNotNull null
            val usePending = pendingOverlaps
            val windowStart = if (usePending) row.pendingStarts!! else row.baseStarts!!
            val windowEnd = if (usePending) row.pendingEnds!! else row.baseEnds!!
            val areas = (if (usePending) pendingAreas[row.id] else rowAreas[row.id]).orEmpty()
            val status = when {
                windowStart > now -> ClosureStatus.PROGRAMADA.name
                windowEnd < now -> ClosureStatus.EXPIRADA.name
                else -> ClosureStatus.ACTIVA.name
            }
            ClosureConflict(row.id, status, windowStart, windowEnd, areas.sorted().joinToString(", "))
        }
    }

    private fun Connection.codesByClosure(table: String, ids: List<Long>): Map<Long, List<String>> =
        query(
            "SELECT closure_id, UPPER(area_code) AS area_code FROM $table WHERE closure_id IN (${placeholders(ids)})",
            ids,
        ) { it.getLong("closure_id") to it.getString("area_code") }
            .groupBy({ it.first }, { it.second })

    private fun Connection.replaceAreas(closureId: Long, areaCodes: List<String>, table: String) {
        update("DELETE FROM $table WHERE closure_id = ?", listOf(closureId))
        for ((code, name) in resolveAreas(areaCodes)) {
            update(
                "INSERT INTO $table (closure_id, area_code, area_name) VALUES (?, ?, ?)",
                listOf(closureId, code, name),
            )
        }
    }

    private fun Connection.upsertPending(closureId: Long, startsAt: String, endsAt: String, comment: String?, version: Int, user: String, timestamp: String) {
        val changed = update(
            "UPDATE closure_pending SET starts_at = ?, ends_at = ?, comment = ?, version = ?, created_by = ?, created_at = ? WHERE closure_id = ?",
            listOf(startsAt, endsAt, comment, version, user, timestamp, closureId),
        )
        if (changed == 0) {
            update(
                "INSERT INTO closure_pending (closure_id, starts_at, ends_at, comment, version, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                listOf(closureId, startsAt, endsAt, comment, version, user, timestamp),
            )
        }
    }

    private fun Connection.promotePendingIfDue(closureId: Long, user: String, now: String) {
        val due = query(
            "SELECT starts_at, ends_at, comment, version FROM closure_pending WHERE closure_id = ? AND starts_at <= ?",
            listOf(closureId, now),
        ) { listOf<Any?>(it.getString("starts_at"), it.getString("ends_at"), it.getString("comment"), it.getInt("version")) }
            .firstOrNull() ?: return
        val status = if ((due[1] as String) < now) ClosureStatus.EXPIRADA.name else ClosureStatus.ACTIVA.name
        update(
            "UPDATE closure_periods SET starts_at = ?, ends_at = ?, comment = ?, version = ?, status = ?, " +
                "updated_by = ?, updated_at = ? WHERE id = ?",
            listOf(due[0], due[1], due[2], due[3], status, user, now, closureId),
        )
        update("DELETE FROM closure_period_areas WHERE closure_id = ?", listOf(closureId))
        update(
            "INSERT INTO closure_period_areas (closure_id, area_code, area_name) " +
                "SELECT closure_id, area_code, area_name FROM closure_pending_areas WHERE closure_id = ?",
            listOf(closureId),
        )
    }

    private fun Connection.deletePending(closureId: Long) {
        update("DELETE FROM closure_pending_areas WHERE closure_id = ?", listOf(closureId))
        update("DELETE FROM closure_pending WHERE closure_id = ?", listOf(closureId))
    }

    private fun Connection.resolveAreas(areaCodes: List<String>): List<Pair<String, String>> =
        query(
            "SELECT code, name FROM territorial_units WHERE active = TRUE AND level NOT IN ($OPERATIONAL_LEVELS_SQL) " +
                "AND UPPER(code) IN (${placeholders(areaCodes)})",
            areaCodes.map { it.uppercase() },
        ) { it.getString("code") to it.getString("name") }

    private fun attachAreas(items: List<ClosurePeriod>): List<ClosurePeriod> {
        if (items.isEmpty()) return emptyList()
        val normal = groupAreas("closure_period_areas", items.map { it.id })
        val programmed = items.filter { it.pending != null }.map { it.id }
        val pending = if (programmed.isEmpty()) emptyMap() else groupAreas("closure_pending_areas", programmed)
        return items.map { item ->
            val next = item.pending?.copy(areas = pending[item.id].orEmpty())
            item.copy(areas = if (next?.inForce == true) next.areas else normal[item.id].orEmpty(), pending = next)
        }
    }

    private fun groupAreas(table: String, ids: List<Long>): Map<Long, List<TerritorialArea>> =
        dataSource.queryOn(transaction, 
            "SELECT a.closure_id, a.area_code, a.area_name, t.level FROM $table a " +
                "LEFT JOIN territorial_units t ON t.code = a.area_code " +
                "WHERE a.closure_id IN (${placeholders(ids)}) ORDER BY a.area_code",
            ids,
        ) { it.getLong("closure_id") to TerritorialArea(it.getString("area_code"), it.getString("area_name"), it.getString("level") ?: "AREA") }
            .groupBy({ it.first }, { it.second })

    private fun columnFor(sort: String): String = SORTABLE[sort] ?: "cp.starts_at"

    private companion object {
        const val CATALOG = "VEDAS"

        const val AREAS_TABLE = "closure_period_areas"
        const val PENDING_AREAS_TABLE = "closure_pending_areas"

        val SORTABLE = mapOf(
            "species" to "s.common_name",
            "startsAt" to "eff_starts",
            "endsAt" to "eff_ends",
            "status" to "derived_status",
        )

        const val PENDING_IN_FORCE = "(p.closure_id IS NOT NULL AND p.starts_at <= ?)"

        const val EFF_STARTS = "CASE WHEN $PENDING_IN_FORCE THEN p.starts_at ELSE cp.starts_at END"
        const val EFF_ENDS = "CASE WHEN $PENDING_IN_FORCE THEN p.ends_at ELSE cp.ends_at END"
        const val EFF_COMMENT = "CASE WHEN $PENDING_IN_FORCE THEN p.comment ELSE cp.comment END"

        const val EFF_VERSION = "CASE WHEN p.closure_id IS NOT NULL AND p.version > cp.version THEN p.version ELSE cp.version END"

        const val STATUS_CASE = "CASE WHEN cp.archived = TRUE THEN 'ARCHIVADA' " +
            "WHEN ($EFF_STARTS) IS NULL OR ($EFF_ENDS) IS NULL THEN cp.status " +
            "WHEN $EFF_STARTS > ? THEN 'PROGRAMADA' WHEN $EFF_ENDS < ? THEN 'EXPIRADA' ELSE 'ACTIVA' END"

        val SELECT = "SELECT cp.*, s.common_name, s.scientific_name, $STATUS_CASE AS derived_status, " +
            "$EFF_STARTS AS eff_starts, $EFF_ENDS AS eff_ends, $EFF_COMMENT AS eff_comment, $EFF_VERSION AS eff_version, " +
            "CASE WHEN $PENDING_IN_FORCE THEN TRUE ELSE FALSE END AS pending_active, " +
            "p.starts_at AS pending_starts_at, p.ends_at AS pending_ends_at, p.comment AS pending_comment, p.version AS pending_version " +
            "FROM closure_periods cp JOIN species s ON s.id = cp.species_id LEFT JOIN closure_pending p ON p.closure_id = cp.id"

        fun selectParams(now: String): List<Any?> = List(10) { now }

        fun statusCaseParams(now: String): List<Any?> = List(6) { now }

        fun placeholders(values: List<*>): String = values.joinToString(", ") { "?" }
    }
}

private data class OverlapRow(
    val id: Long,
    val baseStarts: String?,
    val baseEnds: String?,
    val pendingStarts: String?,
    val pendingEnds: String?,
)

private fun ResultSet.toArea(): TerritorialArea =
    TerritorialArea(getString("code"), getString("name"), getString("level"))

private fun ResultSet.toPeriod(): ClosurePeriod = ClosurePeriod(
    id = getLong("id"),
    speciesId = getLong("species_id"),
    speciesCommonName = getString("common_name"),
    speciesScientificName = getString("scientific_name"),
    status = ClosureStatus.valueOf(getString("derived_status")),
    startsAt = getString("eff_starts").orEmpty(),
    endsAt = getString("eff_ends").orEmpty(),
    comment = getString("eff_comment"),
    version = getInt("eff_version"),
    archived = getBoolean("archived"),
    createdBy = getString("created_by").orEmpty(),
    createdAt = getString("created_at"),
    updatedBy = getString("updated_by"),
    updatedAt = getString("updated_at"),
    archivedBy = getString("archived_by"),
    archivedAt = getString("archived_at"),
    archiveReason = getString("archive_reason"),
    pending = getString("pending_starts_at")?.let {
        PendingClosure(
            startsAt = it,
            endsAt = getString("pending_ends_at").orEmpty(),
            comment = getString("pending_comment"),
            version = getInt("pending_version"),
            inForce = getBoolean("pending_active"),
        )
    },
)

private fun ResultSet.toHistory(): ClosureHistory = ClosureHistory(
    id = getLong("id"),
    closureId = getLong("closure_id"),
    version = getInt("version"),
    action = getString("action"),
    changedBy = getString("changed_by"),
    changedAt = getString("changed_at"),
    changes = getString("changes"),
    previousSnapshot = getString("previous_snapshot"),
)
