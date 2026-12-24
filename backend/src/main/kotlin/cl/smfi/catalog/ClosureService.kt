package cl.smfi.catalog

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.entity.ClosureHistory
import cl.smfi.entity.ClosurePeriod
import cl.smfi.entity.Role
import cl.smfi.entity.SpeciesStatus
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.conflict
import cl.smfi.error.notFound
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.ClosureQuery
import cl.smfi.repository.ClosureRepository
import cl.smfi.repository.SpeciesRepository
import cl.smfi.security.Time
import java.sql.Connection
import java.time.Instant

data class ClosureInput(
    val speciesId: Long,
    val startsAt: String,
    val endsAt: String,
    val areaCodes: List<String> = emptyList(),
    val comment: String? = null,
)

data class ClosurePage(val items: List<ClosurePeriod>, val total: Long, val page: Int, val pageSize: Int, val catalogVersion: Int)

data class ClosureDetail(val closure: ClosurePeriod, val history: List<ClosureHistory>, val catalogVersion: Int)

class ClosureService private constructor(
    private val closures: ClosureRepository,
    private val species: SpeciesRepository,
    private val audit: AuditRepository,
    private val clock: () -> Instant,
    private val mutation: CatalogWrite?,
) {
    constructor(closures: ClosureRepository, species: SpeciesRepository, audit: AuditRepository, clock: () -> Instant = Instant::now) :
        this(closures, species, audit, clock, null)

    internal fun on(connection: Connection, origin: String) =
        ClosureService(closures.on(connection), species.on(connection), audit, clock, CatalogWrite(connection, origin))

    private fun now(): Instant = clock()
    private fun iso(): String = Time.format(now())


    fun create(context: AuthContext, input: ClosureInput, confirm: Boolean): ClosureDetail {
        context.requireRole(Role.ADMINISTRADOR)
        if (!confirm) throw badRequest(ErrorCode.CONFIRMATION_REQUIRED, "Debe confirmar explícitamente la operación.")
        requireActiveSpecies(input.speciesId)
        val data = validate(input)
        val timestamp = iso()
        val result = closures.create(
            speciesId = data.speciesId,
            status = ClosureRules.effectiveStatus(false, data.startsAt, data.endsAt, now()),
            startsAt = data.startsAt,
            endsAt = data.endsAt,
            comment = data.comment,
            areaCodes = data.areaCodes,
            user = context.user.username,
            timestamp = timestamp,
        )
        if (result.speciesArchived) {
            throw conflict(ErrorCode.SPECIES_ARCHIVED, "La especie está archivada: no admite nuevas vedas.")
        }
        if (result.conflicts.isNotEmpty()) {
            audit.recordCatalogWrite(mutation, context, "BAN_CREATE_BLOCKED",
                "especie ${data.speciesId} solape con veda ${result.conflicts.first().id}", timestamp, "FAILURE")
            throw overlap(result.conflicts)
        }
        val stored = checkNotNull(closures.findById(result.id, timestamp))
        val detail = detailOf(stored)
        audit.recordCatalogWrite(mutation, context, "BAN_CREATED",
            "veda ${result.id} catálogo v${detail.catalogVersion} especie=${stored.speciesScientificName} " +
                "vigencia=${stored.startsAt}→${stored.endsAt} áreas=${stored.areas.joinToString(",") { it.code }}",
            stored.createdAt)
        return detail
    }


    fun search(context: AuthContext, query: ClosureQuery): ClosurePage {
        context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)

        val hasFilter = query.speciesId != null || !query.speciesText.isNullOrBlank() || query.from != null ||
            query.to != null || query.areaCodes.isNotEmpty() || !query.status.isNullOrBlank()
        if (!hasFilter && !query.allActive) {
            throw badRequest(
                ErrorCode.REQUIRED_FILTER,
                "Ingrese al menos un filtro o marque \"Mostrar todas las activas\".",
            )
        }
        val status = when {
            query.allActive && query.status.isNullOrBlank() -> "ACTIVA"
            else -> query.status?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }?.also {
                if (it !in ClosureRules.statuses) {
                    throw badRequest(
                        ErrorCode.VALIDATION_ERROR,
                        "Estado inválido: use Activa, Programada, Expirada o Archivada.",
                        mapOf("status" to it),
                    )
                }
            }
        }
        val normalized = query.copy(
            from = query.from?.let { ClosureRules.toUtc(it) ?: throw invalidDate("from") },
            to = query.to?.let { ClosureRules.toUtc(it) ?: throw invalidDate("to") },
            areaCodes = query.areaCodes.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct(),
            status = status,
            sort = query.sort.trim().also {
                if (it !in ClosureRules.sortableColumns) {
                    throw badRequest(
                        ErrorCode.VALIDATION_ERROR,
                        "Columna de orden inválida. Use una de: ${ClosureRules.sortableColumns.joinToString(", ")}.",
                        mapOf("sort" to it),
                    )
                }
            },
            direction = query.direction.trim().lowercase().also {
                if (it !in setOf("asc", "desc")) {
                    throw badRequest(ErrorCode.VALIDATION_ERROR, "El orden debe ser asc o desc.", mapOf("direction" to it))
                }
            },
            page = query.page.coerceAtLeast(1),
            pageSize = query.pageSize.coerceIn(1, 100),
        )
        val (items, total) = closures.search(normalized, iso())
        val filters = buildList {
            normalized.speciesId?.let { add("especie=$it") }
            normalized.speciesText?.takeIf { it.isNotBlank() }?.let { add("texto=$it") }
            normalized.from?.let { add("desde=$it") }
            normalized.to?.let { add("hasta=$it") }
            if (normalized.areaCodes.isNotEmpty()) add("áreas=${normalized.areaCodes.joinToString(",")}")
            normalized.status?.let { add("estado=$it") }
        }
        audit.append(
            context.user.username, context.user.role.name, "BANS_SEARCHED", module = MODULE,
            objectRef = ("filtros[${filters.ifEmpty { listOf("todas las activas") }.joinToString("; ")}] " +
                "resultados=$total orden=${normalized.sort} ${normalized.direction}").take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = iso(),
        )
        return ClosurePage(items, total, normalized.page, normalized.pageSize, closures.catalogVersion(ClosureRules.CATALOG))
    }

    fun detail(context: AuthContext, id: Long): ClosureDetail {
        context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val found = closures.findById(id, iso()) ?: throw notFound(ErrorCode.BAN_NOT_FOUND, "La veda no existe.")
        audit.append(
            context.user.username, context.user.role.name, "BAN_VIEWED", module = MODULE,
            objectRef = "veda $id", deviceId = context.session.deviceId,
            appVersion = context.session.appVersion, timestamp = iso(),
        )
        return detailOf(found)
    }


    fun update(context: AuthContext, id: Long, input: ClosureInput, confirm: Boolean, baseVersion: Int? = null): ClosureDetail {
        context.requireRole(Role.ADMINISTRADOR)
        val timestamp = iso()
        val before = closures.findById(id, timestamp) ?: throw notFound(ErrorCode.BAN_NOT_FOUND, "La veda no existe.")
        requireCatalogBase(before.version, baseVersion)
        if (before.archived) {
            throw conflict(ErrorCode.BAN_ARCHIVED, "La veda está archivada: su detalle es de solo lectura.")
        }
        if (!confirm) throw badRequest(ErrorCode.CONFIRMATION_REQUIRED, "Debe confirmar explícitamente los cambios.")
        if (input.speciesId != 0L && input.speciesId != before.speciesId) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La especie de una veda no se puede cambiar.")
        }
        val data = validate(input.copy(speciesId = before.speciesId))
        val base = before.pending?.let {
            before.copy(startsAt = it.startsAt, endsAt = it.endsAt, comment = it.comment, areas = it.areas)
        } ?: before
        val changes = diff(base, data)
        if (changes.isEmpty()) throw badRequest(ErrorCode.VALIDATION_ERROR, "No hay cambios que guardar en la veda.")

        val scheduled = Time.parse(data.startsAt).isAfter(now())
        val result = if (scheduled) {
            closures.schedule(
                id = id,
                speciesId = before.speciesId,
                startsAt = data.startsAt,
                endsAt = data.endsAt,
                comment = data.comment,
                areaCodes = data.areaCodes,
                expectedVersion = before.version,
                user = context.user.username,
                timestamp = timestamp,
                changes = changes.joinToString("; "),
                previousSnapshot = snapshot(base),
            )
        } else {
            closures.update(
                id = id,
                speciesId = before.speciesId,
                status = ClosureRules.effectiveStatus(false, data.startsAt, data.endsAt, now()),
                startsAt = data.startsAt,
                endsAt = data.endsAt,
                comment = data.comment,
                areaCodes = data.areaCodes,
                expectedVersion = before.version,
                user = context.user.username,
                timestamp = timestamp,
                changes = changes.joinToString("; "),
                previousSnapshot = snapshot(base),
            )
        }
        if (result.stale) {
            throw conflict(
                ErrorCode.STALE_VERSION,
                "La veda fue modificada por otra operación: vuelva a consultarla e intente de nuevo.",
            )
        }
        if (result.conflicts.isNotEmpty()) {
            audit.recordCatalogWrite(mutation, context, "BAN_UPDATE_BLOCKED",
                "veda $id solape con veda ${result.conflicts.first().id}", timestamp, "FAILURE")
            throw overlap(result.conflicts)
        }
        val stored = checkNotNull(closures.findById(id, timestamp))
        val detail = detailOf(stored)
        audit.recordCatalogWrite(mutation, context, if (scheduled) "BAN_UPDATE_SCHEDULED" else "BAN_UPDATED",
            "veda $id v${before.version}→v${stored.version} catálogo v${detail.catalogVersion}" +
                if (scheduled) " programada=${stored.pending?.startsAt}" else "", timestamp)
        return detail
    }


    fun archive(context: AuthContext, id: Long, reason: String, confirm: Boolean, baseVersion: Int? = null): ClosureDetail {
        context.requireRole(Role.ADMINISTRADOR)
        val timestamp = iso()
        val before = closures.findById(id, timestamp) ?: throw notFound(ErrorCode.BAN_NOT_FOUND, "La veda no existe.")
        requireCatalogBase(before.version, baseVersion)
        if (before.archived) {
            throw conflict(ErrorCode.BAN_ARCHIVED, "La veda ya está archivada.")
        }
        if (reason.isBlank()) throw badRequest(ErrorCode.VALIDATION_ERROR, "El motivo de desactivación es obligatorio.")
        if (reason.trim().length > 500) throw badRequest(ErrorCode.VALIDATION_ERROR, "El motivo de desactivación no puede superar 500 caracteres.")
        if (!confirm) throw badRequest(ErrorCode.CONFIRMATION_REQUIRED, "Debe confirmar explícitamente la operación.")

        val changed = closures.archive(
            id = id,
            speciesId = before.speciesId,
            expectedVersion = before.version,
            reason = reason.trim(),
            user = context.user.username,
            timestamp = timestamp,
            previousSnapshot = snapshot(before),
        )
        if (!changed) throw conflict(ErrorCode.STALE_VERSION, "La veda fue modificada por otra operación: vuelva a consultarla.")
        val detail = detailOf(checkNotNull(closures.findById(id, timestamp)))
        audit.recordCatalogWrite(mutation, context, "BAN_ARCHIVED",
            "veda $id catálogo v${detail.catalogVersion} estadoPrevio=${before.status} motivo=${reason.trim()}", timestamp)
        return detail
    }


    private fun detailOf(closure: ClosurePeriod): ClosureDetail =
        ClosureDetail(closure, closures.history(closure.id), closures.catalogVersion(ClosureRules.CATALOG))

    private fun requireActiveSpecies(speciesId: Long) {
        val found = species.findById(speciesId, iso()) ?: throw notFound(ErrorCode.SPECIES_NOT_FOUND, "La especie indicada no existe.")
        if (found.status == SpeciesStatus.ARCHIVADA) {
            throw conflict(ErrorCode.SPECIES_ARCHIVED, "La especie está archivada: no admite nuevas vedas.")
        }
    }

    private fun validate(input: ClosureInput): ClosureInput {
        val startsAt = ClosureRules.toUtc(input.startsAt) ?: throw invalidDate("startsAt")
        val endsAt = ClosureRules.toUtc(input.endsAt) ?: throw invalidDate("endsAt")
        if (Time.parse(endsAt).isBefore(Time.parse(startsAt))) {
            throw badRequest(
                ErrorCode.VALIDATION_ERROR,
                "La fecha de fin debe ser mayor o igual a la de inicio.",
                mapOf("startsAt" to startsAt, "endsAt" to endsAt),
            )
        }
        val codes = input.areaCodes.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
        if (codes.isEmpty()) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "Debe indicar al menos un área geográfica afectada.")
        }
        val resolved = closures.areas(codes)
        val missing = codes - resolved.map { it.code }.toSet()
        if (missing.isNotEmpty()) {
            throw badRequest(
                ErrorCode.INVALID_AREA,
                "El área no existe en el maestro territorial: ${missing.joinToString(", ")}.",
                mapOf(
                    "invalid" to missing.joinToString(", "),
                    "sugerencias" to closures.allAreas().take(20).joinToString(", ") { it.code },
                ),
            )
        }
        val comment = input.comment?.trim()?.takeIf { it.isNotEmpty() }
        if (comment != null && comment.length > 500) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "El comentario no puede superar 500 caracteres.")
        }
        return ClosureInput(input.speciesId, startsAt, endsAt, codes, comment)
    }

    private fun invalidDate(field: String): cl.smfi.error.ApiException = badRequest(
        ErrorCode.VALIDATION_ERROR,
        "La fecha indicada no es válida: use formato ISO-8601 (por ejemplo 2026-03-01T00:00:00Z o 2026-03-01).",
        mapOf("field" to field),
    )

    private fun overlap(conflicts: List<cl.smfi.entity.ClosureConflict>): cl.smfi.error.ApiException {
        val first = conflicts.first()
        return conflict(
            ErrorCode.BAN_OVERLAP,
            "Ya existe una veda que se solapa para la misma especie y área: veda ${first.id} (${first.status} " +
                "${first.startsAt} → ${first.endsAt}, áreas ${first.areas}).",
            mapOf(
                "conflictId" to first.id,
                "conflictStatus" to first.status,
                "conflictRange" to "${first.startsAt} → ${first.endsAt}",
                "conflictAreas" to first.areas,
                "conflictCount" to conflicts.size,
            ),
        )
    }

    private fun diff(before: ClosurePeriod, after: ClosureInput): List<String> = buildList {
        if (before.startsAt != after.startsAt) add("inicio: ${before.startsAt} → ${after.startsAt}")
        if (before.endsAt != after.endsAt) add("fin: ${before.endsAt} → ${after.endsAt}")
        if (before.comment != after.comment) add("comentario: ${before.comment ?: "—"} → ${after.comment ?: "—"}")
        val beforeAreas = before.areas.map { it.code }.sorted()
        val afterAreas = after.areaCodes.sorted()
        if (beforeAreas != afterAreas) {
            add("áreas: ${beforeAreas.joinToString(",")} → ${afterAreas.joinToString(",")}")
        }
    }

    private fun snapshot(closure: ClosurePeriod): String =
        "especie=${closure.speciesScientificName}; inicio=${closure.startsAt}; fin=${closure.endsAt}; " +
            "áreas=${closure.areas.joinToString(",") { it.code }}; comentario=${closure.comment ?: ""}; " +
            "versión=${closure.version}; estado=${closure.status.name}"

    private companion object {
        const val MODULE = "CATALOGOS"
    }
}
