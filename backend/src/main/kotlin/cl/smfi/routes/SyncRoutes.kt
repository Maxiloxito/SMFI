package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.sync.EvidenceChunkRequest
import cl.smfi.sync.SyncBatchRequest
import cl.smfi.sync.SyncContract
import cl.smfi.sync.SyncEvidenceService
import cl.smfi.sync.SyncService
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true }

fun Route.syncRoutes(auth: AuthService, sync: SyncService, evidence: SyncEvidenceService) {
    post(SyncContract.SYNC_PATH) {
        val context = call.authContext(auth)
        val body = call.readJsonBody(SyncContract.MAX_BATCH_BYTES, "El lote supera el máximo de 4 MiB.")
        val request = try {
            json.decodeFromString<SyncBatchRequest>(body)
        } catch (_: SerializationException) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La petición no es válida: revise el cuerpo y los parámetros.")
        }
        call.respond(sync.submit(context, request))
    }
    post(SyncContract.EVIDENCE_CHUNK_PATH) {
        val context = call.authContext(auth)
        val body = call.readJsonBody(SyncContract.MAX_CHUNK_REQUEST_BYTES, "El fragmento supera el máximo de 512 KiB.")
        val request = try {
            json.decodeFromString<EvidenceChunkRequest>(body)
        } catch (_: SerializationException) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La petición no es válida: revise el cuerpo y los parámetros.")
        }
        call.respond(evidence.receiveChunk(context, request))
    }
    get(SyncContract.EVIDENCE_STATUS_PATH) {
        val context = call.authContext(auth)
        call.respond(
            evidence.status(context, call.parameters["documentId"].orEmpty(), call.parameters["evidenceId"].orEmpty(),
                call.request.queryParameters["entityType"]),
        )
    }
}
