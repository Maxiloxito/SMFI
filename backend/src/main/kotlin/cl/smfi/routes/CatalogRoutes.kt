package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.catalog.CatalogContent
import cl.smfi.catalog.CatalogList
import cl.smfi.catalog.CatalogService
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
data class CatalogStampResponse(val name: String, val version: Int, val updatedAt: String)

@Serializable
data class CatalogListResponse(
    val catalogs: List<CatalogStampResponse>,
    val conservationCategories: List<String>,
    val families: List<String>,
)

@Serializable
data class CatalogDownloadResponse(
    val name: String,
    val version: Int,
    val updatedAt: String,
    val full: Boolean,
    val species: List<SpeciesResponse> = emptyList(),
    val bans: List<ClosureResponse> = emptyList(),
    val areas: List<ClosureAreaResponse> = emptyList(),
)

fun Route.catalogRoutes(auth: AuthService, service: CatalogService) {
    route("/api/v1/catalogs") {

        get {
            val context = call.authContext(auth)
            call.respond(HttpStatusCode.OK, service.list(context).toResponse())
        }

        get("/{name}") {
            val context = call.authContext(auth)
            val name = call.parameters["name"].orEmpty()
            val since = call.request.queryParameters["since"]
            val force = call.request.queryParameters["force"] == "true"
            val sinceVersion = call.request.queryParameters["sinceVersion"]?.toIntOrNull()
            call.respond(HttpStatusCode.OK, service.download(context, name, since, force, sinceVersion).toResponse())
        }
    }
}

private fun CatalogList.toResponse(): CatalogListResponse =
    CatalogListResponse(catalogs.map { CatalogStampResponse(it.name, it.version, it.updatedAt) }, conservationCategories, families)

private fun CatalogContent.toResponse(): CatalogDownloadResponse = CatalogDownloadResponse(
    name = name,
    version = version,
    updatedAt = updatedAt,
    full = full,
    species = species.map { it.toResponse() },
    bans = bans.map { it.toResponse() },
    areas = areas.map { it.toResponse() },
)
