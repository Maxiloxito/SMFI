package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.folio.FolioAssignInput
import cl.smfi.folio.FolioAssignResult
import cl.smfi.folio.FolioReconcileInput
import cl.smfi.folio.FolioReconcileResult
import cl.smfi.folio.FolioReleaseInput
import cl.smfi.folio.FolioRemapPage
import cl.smfi.folio.FolioReserveInput
import cl.smfi.folio.FolioService
import cl.smfi.repository.FolioRelease
import cl.smfi.repository.FolioRemapEntry
import cl.smfi.repository.FolioReservation
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
data class FolioAssignRequest(val documentType: String = "", val idempotencyKey: String = "", val deviceId: String? = null)

@Serializable
data class FolioAssignResponse(val documentType: String, val folio: String, val status: String, val replay: Boolean)

@Serializable
data class FolioReserveRequest(val documentType: String = "", val deviceId: String? = null, val size: Int? = null)

@Serializable
data class FolioReserveResponse(
    val reservationId: Long,
    val documentType: String,
    val deviceId: String,
    val from: String,
    val to: String,
    val count: Int,
)

@Serializable
data class FolioReleaseRequest(val documentType: String = "", val deviceId: String? = null, val folios: List<String> = emptyList())

@Serializable
data class FolioReleaseResponse(val released: List<String>, val skipped: List<String>)

@Serializable
data class FolioReconcileRequest(
    val documentType: String = "",
    val documentId: String = "",
    val deviceId: String? = null,
    val localFolio: String? = null,
)

@Serializable
data class FolioReconcileResponse(
    val documentId: String,
    val documentType: String,
    val localFolio: String? = null,
    val definitiveFolio: String,
    val remapped: Boolean,
    val reason: String? = null,
    val replay: Boolean,
    val serverVersion: Int? = null,
)

@Serializable
data class FolioRemapResponse(
    val id: Long,
    val documentType: String,
    val documentId: String,
    val localFolio: String? = null,
    val definitiveFolio: String? = null,
    val reason: String? = null,
    val remappedBy: String? = null,
    val deviceId: String? = null,
    val remappedAt: String? = null,
)

@Serializable
data class FolioRemapListResponse(
    val items: List<FolioRemapResponse>,
    val total: Long,
    val page: Int,
    val pageSize: Int,
)

fun Route.folioRoutes(auth: AuthService, service: FolioService) {
    route("/api/v1/folios") {

        post("/assign") {
            val context = call.authContext(auth)
            val body = call.receive<FolioAssignRequest>()
            val result = service.assign(context, FolioAssignInput(body.documentType, body.idempotencyKey, body.deviceId))
            call.respond(HttpStatusCode.OK, result.toResponse())
        }

        post("/reserve") {
            val context = call.authContext(auth)
            val body = call.receive<FolioReserveRequest>()
            val result = service.reserve(context, FolioReserveInput(body.documentType, body.deviceId, body.size))
            call.respond(HttpStatusCode.OK, result.toResponse())
        }

        post("/release") {
            val context = call.authContext(auth)
            val body = call.receive<FolioReleaseRequest>()
            val result = service.release(context, FolioReleaseInput(body.documentType, body.deviceId, body.folios))
            call.respond(HttpStatusCode.OK, result.toResponse())
        }

        post("/reconcile") {
            val context = call.authContext(auth)
            val body = call.receive<FolioReconcileRequest>()
            val result = service.reconcile(
                context, FolioReconcileInput(body.documentType, body.documentId, body.deviceId, body.localFolio),
            )
            call.respond(HttpStatusCode.OK, result.toResponse())
        }

        get("/remaps") {
            val context = call.authContext(auth)
            val params = call.request.queryParameters
            val result = service.remaps(
                context,
                documentId = params["documentId"],
                documentType = params["documentType"],
                page = params.queryInt("page", 1),
                pageSize = params.queryInt("pageSize", 20),
            )
            call.respond(HttpStatusCode.OK, result.toResponse())
        }
    }
}

private fun FolioAssignResult.toResponse(): FolioAssignResponse = FolioAssignResponse(documentType, folio, status, replay)

private fun FolioReservation.toResponse(): FolioReserveResponse =
    FolioReserveResponse(reservationId, documentType, deviceId, from, to, count)

private fun FolioRelease.toResponse(): FolioReleaseResponse = FolioReleaseResponse(released, skipped)

private fun FolioReconcileResult.toResponse(): FolioReconcileResponse =
    FolioReconcileResponse(documentId, documentType, localFolio, definitiveFolio, remapped, reason, replay, serverVersion)

private fun FolioRemapPage.toResponse(): FolioRemapListResponse =
    FolioRemapListResponse(items.map { it.toResponse() }, total, page, pageSize)

private fun FolioRemapEntry.toResponse(): FolioRemapResponse =
    FolioRemapResponse(id, documentType, documentId, localFolio, definitiveFolio, reason, remappedBy, deviceId, remappedAt)
