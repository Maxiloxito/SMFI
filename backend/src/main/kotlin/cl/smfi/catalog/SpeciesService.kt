package cl.smfi.catalog

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.entity.Role
import cl.smfi.entity.Species
import cl.smfi.entity.SpeciesHistory
import cl.smfi.entity.SpeciesStatus
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.conflict
import cl.smfi.error.notFound
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.SpeciesQuery
import cl.smfi.repository.SpeciesRepository
import cl.smfi.security.Time
import java.sql.Connection
import java.time.Instant

data class SpeciesInput(
    val commonName: String,
    val scientificName: String,
    val conservationCategory: String,
    val family: String? = null,
    val notes: String? = null,
)

data class SpeciesPage(val items: List<Species>, val total: Long, val page: Int, val pageSize: Int, val catalogVersion: Int)

data class SpeciesDetail(val species: Species, val history: List<SpeciesHistory>, val catalogVersion: Int)

class SpeciesService private constructor(
    private val species: SpeciesRepository,
    private val audit: AuditRepository,
    private val clock: () -> Instant,
    private val mutation: CatalogWrite?,
) {
    constructor(species: SpeciesRepository, audit: AuditRepository, clock: () -> Instant = Instant::now) :
        this(species, audit, clock, null)

    internal fun on(connection: Connection, origin: String) =
        SpeciesService(species.on(connection), audit, clock, CatalogWrite(connection, origin))

    private fun now(): String = Time.format(clock())


    fun create(context: AuthContext, input: SpeciesInput): SpeciesDetail {
        context.requireRole(Role.ADMINISTRADOR)
        val data = validate(input)
        val timestamp = now()
        species.findByNormalizedName(SpeciesRules.normalize(data.scientificName), timestamp)?.let {
            throw conflict(
                ErrorCode.SPECIES_DUPLICATE,
                "Ya existe una especie con ese nombre científico: ${it.scientificName} (nombre común: ${it.commonName}).",
                mapOf("existingId" to it.id, "existingScientificName" to it.scientificName),
            )
        }
        val created = Species(
            commonName = data.commonName,
            scientificName = data.scientificName,
            scientificNameNormalized = SpeciesRules.normalize(data.scientificName),
            conservationCategory = data.conservationCategory,
            family = data.family,
            notes = data.notes,
            createdBy = context.user.username,
            createdAt = timestamp,
        )
        val write = species.create(
            created,
            history = SpeciesHistory(
                speciesId = 0, version = created.version, action = "CREATED", changedBy = context.user.username,
                changedAt = timestamp, changes = "alta: ${diffLine(SpeciesRules.ACTIVE, created)}".take(2000),
                previousSnapshot = "",
            ),
            user = context.user.username,
            timestamp = timestamp,
        )
        val stored = checkNotNull(species.findById(write.id, timestamp))
        audit.recordCatalogWrite(
            mutation, context, "SPECIES_CREATED",
            "especie ${write.id} catálogo v${write.catalogVersion} ${stored.scientificName}", timestamp,
        )
        return SpeciesDetail(stored, species.history(write.id), write.catalogVersion)
    }


    fun search(context: AuthContext, query: SpeciesQuery): SpeciesPage {
        context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val normalized = query.copy(
            vedaStatus = query.vedaStatus?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }?.also {
                if (it !in SpeciesRules.vedaStatuses) {
                    throw badRequest(
                        ErrorCode.VALIDATION_ERROR,
                        "Estado de veda inválido: use Activa, Programada, Expirada o Archivada.",
                        mapOf("vedaStatus" to it),
                    )
                }
            },
            sort = query.sort.trim().also {
                if (it !in SORTABLE_COLUMNS) {
                    throw badRequest(
                        ErrorCode.VALIDATION_ERROR,
                        "Columna de orden inválida. Use una de: ${SORTABLE_COLUMNS.joinToString(", ")}.",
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
        val timestamp = now()
        val (items, total) = species.search(normalized, timestamp)
        val filters = buildList {
            normalized.commonName?.takeIf { it.isNotBlank() }?.let { add("nombreComun=$it") }
            normalized.scientificName?.takeIf { it.isNotBlank() }?.let { add("nombreCientifico=$it") }
            normalized.family?.takeIf { it.isNotBlank() }?.let { add("familia=$it") }
            normalized.category?.takeIf { it.isNotBlank() }?.let { add("categoria=$it") }
            normalized.vedaStatus?.let { add("veda=$it") }
            if (normalized.includeArchived) add("incluyeArchivadas")
        }
        audit.append(
            context.user.username, context.user.role.name, "SPECIES_SEARCHED", module = MODULE,
            objectRef = ("filtros[${filters.ifEmpty { listOf("ninguno") }.joinToString("; ")}] resultados=$total " +
                "orden=${normalized.sort} ${normalized.direction}").take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
        )
        return SpeciesPage(items, total, normalized.page, normalized.pageSize, species.catalogVersion(CATALOG))
    }

    fun detail(context: AuthContext, id: Long): SpeciesDetail {
        context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        val found = species.findById(id, now()) ?: throw notFound(ErrorCode.SPECIES_NOT_FOUND, "La especie no existe.")
        audit.append(
            context.user.username, context.user.role.name, "SPECIES_VIEWED", module = MODULE,
            objectRef = "especie $id", deviceId = context.session.deviceId,
            appVersion = context.session.appVersion, timestamp = now(),
        )
        return SpeciesDetail(found, species.history(id), species.catalogVersion(CATALOG))
    }


    fun update(context: AuthContext, id: Long, input: SpeciesInput, confirm: Boolean, baseVersion: Int? = null): SpeciesDetail {
        context.requireRole(Role.ADMINISTRADOR)
        val timestamp = now()
        val before = species.findById(id, timestamp) ?: throw notFound(ErrorCode.SPECIES_NOT_FOUND, "La especie no existe.")
        requireCatalogBase(before.version, baseVersion)
        if (before.status == SpeciesStatus.ARCHIVADA) {
            throw conflict(ErrorCode.SPECIES_ARCHIVED, "La especie está archivada: su ficha es de solo lectura.")
        }
        requireConfirmation(confirm, "Debe confirmar explícitamente los cambios.")
        val data = validate(input)
        val normalized = SpeciesRules.normalize(data.scientificName)
        species.findByNormalizedName(normalized, timestamp)?.let { duplicate ->
            if (duplicate.id != id) {
                throw conflict(
                    ErrorCode.SPECIES_DUPLICATE,
                    "El nombre científico ya lo usa otra especie: ${duplicate.scientificName} (nombre común: ${duplicate.commonName}).",
                    mapOf("conflictId" to duplicate.id, "conflictScientificName" to duplicate.scientificName),
                )
            }
        }
        val changes = diff(before, data)
        if (changes.isEmpty()) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "No hay cambios que guardar en la especie.")
        }
        val updated = before.copy(
            commonName = data.commonName,
            scientificName = data.scientificName,
            scientificNameNormalized = normalized,
            conservationCategory = data.conservationCategory,
            family = data.family,
            notes = data.notes,
            version = before.version + 1,
            updatedBy = context.user.username,
            updatedAt = timestamp,
        )
        val write = species.update(
            updated,
            expectedVersion = before.version,
            history = SpeciesHistory(
                speciesId = id, version = updated.version, action = "UPDATED", changedBy = context.user.username,
                changedAt = timestamp, changes = changes.joinToString("; ").take(2000),
                previousSnapshot = snapshot(before).take(4000),
            ),
            user = context.user.username,
            timestamp = timestamp,
        ) ?: throw conflict(
            ErrorCode.STALE_VERSION,
            "La especie fue modificada por otra operación: vuelva a consultarla e intente de nuevo.",
        )
        val stored = checkNotNull(species.findById(id, timestamp))
        audit.recordCatalogWrite(
            mutation, context, "SPECIES_UPDATED",
            "especie $id v${before.version}→v${updated.version} catálogo v${write.catalogVersion}", timestamp,
        )
        return SpeciesDetail(stored, species.history(id), write.catalogVersion)
    }


    fun archive(context: AuthContext, id: Long, reason: String, confirm: Boolean, baseVersion: Int? = null): SpeciesDetail {
        context.requireRole(Role.ADMINISTRADOR)
        val timestamp = now()
        val before = species.findById(id, timestamp) ?: throw notFound(ErrorCode.SPECIES_NOT_FOUND, "La especie no existe.")
        requireCatalogBase(before.version, baseVersion)
        if (before.status == SpeciesStatus.ARCHIVADA) {
            throw conflict(ErrorCode.SPECIES_ARCHIVED, "La especie ya está archivada.")
        }
        if (reason.isBlank()) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "El motivo de archivado es obligatorio.")
        }
        if (reason.trim().length > 500) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "El motivo de archivado no puede superar 500 caracteres.")
        }
        requireConfirmation(confirm, "Debe confirmar explícitamente el archivado.")
        val archived = before.copy(
            status = SpeciesStatus.ARCHIVADA,
            version = before.version + 1,
            archivedBy = context.user.username,
            archivedAt = timestamp,
            archiveReason = reason.trim(),
            updatedBy = context.user.username,
            updatedAt = timestamp,
        )
        val outcome = species.archive(
            archived,
            expectedVersion = before.version,
            history = SpeciesHistory(
                speciesId = id, version = archived.version, action = "ARCHIVED", changedBy = context.user.username,
                changedAt = timestamp, changes = "archivada: motivo=${reason.trim()}".take(2000),
                previousSnapshot = snapshot(before).take(4000),
            ),
            now = timestamp,
            user = context.user.username,
            timestamp = timestamp,
        )
        if (outcome.dependencies.isNotEmpty()) {
            val detail = outcome.dependencies.joinToString("; ") { it.reference }
            audit.recordCatalogWrite(mutation, context, "SPECIES_ARCHIVE_BLOCKED", "especie $id", timestamp, "FAILURE")
            throw conflict(
                ErrorCode.ARCHIVE_BLOCKED,
                "No se puede archivar la especie: tiene ${outcome.dependencies.size} dependencia(s) activa(s).",
                mapOf("count" to outcome.dependencies.size, "dependencies" to detail),
            )
        }
        if (outcome.write == null) {
            throw conflict(
                ErrorCode.STALE_VERSION,
                "La especie fue modificada por otra operación: vuelva a consultarla e intente de nuevo.",
            )
        }
        val stored = checkNotNull(species.findById(id, timestamp))
        audit.recordCatalogWrite(mutation, context, "SPECIES_ARCHIVED",
            "especie $id catálogo v${outcome.write.catalogVersion} motivo=${reason.trim()}", timestamp)
        return SpeciesDetail(stored, species.history(id), outcome.write.catalogVersion)
    }


    private fun requireConfirmation(confirm: Boolean, message: String) {
        if (!confirm) throw badRequest(ErrorCode.CONFIRMATION_REQUIRED, message)
    }

    private fun validate(input: SpeciesInput): SpeciesInput {
        val commonName = SpeciesRules.canonical(input.commonName)
        if (commonName.isEmpty()) throw badRequest(ErrorCode.VALIDATION_ERROR, "El nombre común es obligatorio.")
        if (commonName.length > 120) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "El nombre común no puede superar 120 caracteres.")
        }
        val scientificName = SpeciesRules.canonical(input.scientificName)
        SpeciesRules.binomialError(scientificName)?.let {
            throw badRequest(ErrorCode.INVALID_BINOMIAL, it, mapOf("scientificName" to scientificName))
        }
        if (scientificName.length > 160) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "El nombre científico no puede superar 160 caracteres.")
        }
        val category = SpeciesRules.category(input.conservationCategory)
            ?: throw badRequest(
                ErrorCode.VALIDATION_ERROR,
                "La categoría de conservación debe pertenecer a la lista predefinida.",
                mapOf("categories" to SpeciesRules.categories.joinToString("; ")),
            )
        val family = input.family?.trim()?.takeIf { it.isNotEmpty() }?.let {
            SpeciesRules.family(it) ?: throw badRequest(
                ErrorCode.VALIDATION_ERROR,
                "La familia debe pertenecer a la lista predefinida.",
                mapOf("families" to SpeciesRules.families.joinToString("; ")),
            )
        }
        val notes = input.notes?.trim()?.takeIf { it.isNotEmpty() }
        if (notes != null && notes.length > 1000) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "Las observaciones no pueden superar 1000 caracteres.")
        }
        return SpeciesInput(commonName, scientificName, category, family, notes)
    }

    private fun diff(before: Species, after: SpeciesInput): List<String> = buildList {
        if (before.commonName != after.commonName) add("nombreComún: ${before.commonName} → ${after.commonName}")
        if (before.scientificName != after.scientificName) add("nombreCientífico: ${before.scientificName} → ${after.scientificName}")
        if (before.conservationCategory != after.conservationCategory) {
            add("categoría: ${before.conservationCategory} → ${after.conservationCategory}")
        }
        if (before.family != after.family) add("familia: ${before.family ?: "—"} → ${after.family ?: "—"}")
        if (before.notes != after.notes) add("observaciones: ${before.notes ?: "—"} → ${after.notes ?: "—"}")
    }

    private fun diffLine(action: String, species: Species): String =
        "$action nombreComún=${species.commonName}; nombreCientífico=${species.scientificName}; " +
            "categoría=${species.conservationCategory}; familia=${species.family ?: "—"}; observaciones=${species.notes ?: "—"}"

    private fun snapshot(species: Species): String =
        "nombreComún=${species.commonName}; nombreCientífico=${species.scientificName}; " +
            "categoría=${species.conservationCategory}; familia=${species.family ?: ""}; " +
            "observaciones=${species.notes ?: ""}; versión=${species.version}; estado=${species.status.name}"

    private companion object {
        const val MODULE = "CATALOGOS"

        const val CATALOG = "ESPECIES"

        val SORTABLE_COLUMNS = listOf("commonName", "scientificName", "family", "conservationCategory", "vedaStatus", "version", "createdAt")
    }
}
