package cl.smfi.catalog

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.entity.ClosurePeriod
import cl.smfi.entity.Role
import cl.smfi.entity.Species
import cl.smfi.entity.TerritorialArea
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.notFound
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.CatalogRepository
import cl.smfi.repository.ClosureRepository
import cl.smfi.repository.SpeciesRepository
import cl.smfi.security.Time
import java.time.Instant

data class CatalogStamp(val name: String, val version: Int, val updatedAt: String)

data class CatalogContent(
    val name: String,
    val version: Int,
    val updatedAt: String,
    val full: Boolean,
    val species: List<Species> = emptyList(),
    val bans: List<ClosurePeriod> = emptyList(),
    val areas: List<TerritorialArea> = emptyList(),
)

data class CatalogList(
    val catalogs: List<CatalogStamp>,
    val conservationCategories: List<String>,
    val families: List<String>,
)

class CatalogService(
    private val catalogs: CatalogRepository,
    private val species: SpeciesRepository,
    private val closures: ClosureRepository,
    private val audit: AuditRepository,
    private val clock: () -> Instant = Instant::now,
) {
    private fun iso(): String = Time.format(clock())

    fun list(context: AuthContext): CatalogList {
        context.requireRole(Role.ADMINISTRADOR, Role.FISCALIZADOR, Role.CERTIFICADOR)
        val stamps = catalogs.stamps().map { CatalogStamp(it.module, it.version, it.updatedAt) }
        return CatalogList(stamps, SpeciesRules.categories, SpeciesRules.families)
    }

    fun download(context: AuthContext, catalog: String, since: String?, force: Boolean = false, sinceVersion: Int? = null): CatalogContent {
        context.requireRole(Role.ADMINISTRADOR, Role.FISCALIZADOR, Role.CERTIFICADOR)
        if (force) context.requireRole(Role.ADMINISTRADOR)
        val name = catalog.trim().uppercase()
        if (name !in PUBLIC_CATALOGS) {
            throw notFound(
                ErrorCode.CATALOG_NOT_FOUND,
                "El catálogo indicado no existe. Use uno de: ${PUBLIC_CATALOGS.joinToString(", ")}.",
            )
        }
        val cursor = since?.trim()?.takeIf { it.isNotEmpty() }?.let {
            ClosureRules.toUtc(it) ?: throw badRequest(
                ErrorCode.VALIDATION_ERROR,
                "El parámetro since no es una fecha ISO-8601 válida.",
                mapOf("since" to it),
            )
        }
        val timestamp = iso()
        val stamp = catalogs.stamp(name)
        val sinceValue = cursor.takeUnless {
            force || stamp != null && sinceVersion != null &&
                (sinceVersion > stamp.version || sinceVersion < stamp.version && cursor != null && stamp.updatedAt <= cursor)
        }
        val content = when (name) {
            ESPECIES -> CatalogContent(
                name = name,
                version = stamp?.version ?: 0,
                updatedAt = stamp?.updatedAt.orEmpty(),
                full = sinceValue == null,
                species = species.changedSince(sinceValue, timestamp),
            )
            VEDAS -> CatalogContent(
                name = name,
                version = stamp?.version ?: 0,
                updatedAt = stamp?.updatedAt.orEmpty(),
                full = sinceValue == null,
                bans = closures.changedSince(sinceValue, timestamp),
            )
            else -> {
                val needsSnapshot = sinceValue == null || stamp == null || sinceValue < stamp.updatedAt
                CatalogContent(
                    name = name,
                    version = stamp?.version ?: 0,
                    updatedAt = stamp?.updatedAt.orEmpty(),
                    full = needsSnapshot,
                    areas = if (!needsSnapshot) emptyList() else if (name == PUERTOS) catalogs.locations() else catalogs.territorialAreas(),
                )
            }
        }
        audit.append(
            context.user.username, context.user.role.name, "CATALOG_DOWNLOADED", module = "CATALOGOS",
            objectRef = ("catálogo $name versión ${content.version} " +
                if (content.full) "completo" else "incremental desde $sinceValue").take(100),
            deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = timestamp,
        )
        return content
    }

    companion object {
        const val ESPECIES = "ESPECIES"
        const val VEDAS = "VEDAS"
        const val UNIDADES = "UNIDADES_TERRITORIALES"
        const val PUERTOS = "PUERTOS"
        val PUBLIC_CATALOGS = listOf(ESPECIES, VEDAS, UNIDADES, PUERTOS)
    }
}
