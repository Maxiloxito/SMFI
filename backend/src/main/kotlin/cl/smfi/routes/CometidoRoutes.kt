package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.cometido.CometidoService
import cl.smfi.cometido.CometidoRules
import cl.smfi.entity.CometidoDetail
import cl.smfi.entity.CometidoSummary
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.delete
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
data class CometidoPage(
    val data: List<CometidoSummary>,
    val total: Long,
    val limit: Int,
    val offset: Int,
)

@Serializable
data class CometidoDetailPage(val data: List<CometidoDetail>, val total: Long, val limit: Int, val offset: Int)

@Serializable
data class CometidoSignatureRequest(
    val signature: String,
    val timestamp: String,
)

@Serializable
data class CometidoRefusalRequest(
    val timestamp: String,
)

@Serializable
data class CometidoEvidenceRequest(
    val fileName: String,
    val contentType: String,
    val sizeBytes: Int,
    val sha256: String,
    val capturedAt: String,
    val bytesBase64: String,
)

@Serializable
data class CometidoEvidenceResponse(
    val id: Long,
    val fileName: String?,
    val contentType: String?,
    val sizeBytes: Int,
    val sha256: String?,
    val capturedAt: String?,
    val addedBy: String?,
    val addedAt: String?,
)

@Serializable
data class CometidoCloseRequest(
    val timestamp: String,
)

@Serializable
data class CometidoActionResponse(
    val id: Long,
    val documentId: String,
    val folio: String,
    val status: String,
    val version: Int,
    val signatureResponsible: String?,
    val signatureVobo: String?,
    val signatureRefusal: Boolean,
    val updatedAt: String?,
)

@Serializable
data class CometidoCreateRequest(
    val cometidoType: String,
    val eventDate: String,
    val startTime: String,
    val endTime: String,
    val viaticType: String? = null,
    val overtimeType: String? = null,
    val overtimeQty: Int? = null,
    val observations: String? = null,
    val participants: List<CometidoParticipantRequest> = emptyList(),
    val vehicles: List<CometidoVehicleRequest> = emptyList(),
    val activities: String? = null,
    val folio: String? = null,
    val reason: String? = null,
    val signatureResponsible: String? = null,
    val signatureVobo: String? = null,
    val signatureRefusal: Boolean = false,
    val signatureCapturedAt: String? = null,
)

@Serializable
data class CometidoParticipantRequest(
    val programInstitution: String,
    val rut: String? = null,
    val fullName: String? = null,
)

@Serializable
data class CometidoVehicleRequest(
    val plate: String,
    val kmStart: Long,
    val kmEnd: Long,
    val observations: String? = null,
)

@Serializable
data class CometidoCreateResponse(
    val id: Long,
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val status: String,
    val version: Int,
)

fun Route.cometidoRoutes(auth: AuthService, service: CometidoService) {
    route("/api/cometidos") {
        post {
            val caller = call.authContext(auth)
            val body = call.receive<CometidoCreateRequest>()

            if (!CometidoRules.isValidCometidoType(body.cometidoType)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Tipo de cometido inválido"))
                return@post
            }
            if (!CometidoRules.isValidViaticType(body.viaticType)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Tipo de viático inválido"))
                return@post
            }
            if (!CometidoRules.isValidOvertimeType(body.overtimeType)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Tipo de horas extras inválido"))
                return@post
            }
            if (body.overtimeQty != null && body.overtimeQty !in 1..CometidoRules.MAX_OVERTIME_QTY) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Horas extras fuera de rango (1..${CometidoRules.MAX_OVERTIME_QTY})"))
                return@post
            }
            if (!CometidoRules.validarObservaciones(body.observations)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Observaciones exceden 2000 caracteres"))
                return@post
            }
            if (body.participants.size > CometidoRules.MAX_PARTICIPANTS) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Demasiados participantes (máx ${CometidoRules.MAX_PARTICIPANTS})"))
                return@post
            }
            if (body.vehicles.size > CometidoRules.MAX_VEHICLES) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Demasiados vehículos (máx ${CometidoRules.MAX_VEHICLES})"))
                return@post
            }

            val participants = body.participants.map { p ->
                CometidoService.CreateParticipant(
                    programInstitution = p.programInstitution,
                    rut = p.rut,
                    fullName = p.fullName,
                )
            }
            val vehicles = body.vehicles.map { v ->
                CometidoService.CreateVehicle(
                    plate = v.plate,
                    kmStart = v.kmStart,
                    kmEnd = v.kmEnd,
                    observations = v.observations,
                )
            }

            val report = try {
                service.createDraft(
                    caller = caller,
                    cometidoType = body.cometidoType,
                    eventDate = body.eventDate,
                    startTime = body.startTime,
                    endTime = body.endTime,
                    viaticType = body.viaticType,
                    overtimeType = body.overtimeType,
                    overtimeQty = body.overtimeQty,
                    observations = body.observations,
                    participants = participants,
                    vehicles = vehicles,
                    activities = body.activities,
                )
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to e.message))
                return@post
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to e.message))
                return@post
            }

            call.respond(HttpStatusCode.Created, CometidoCreateResponse(
                id = report.id,
                documentId = report.documentId,
                folio = report.folio,
                folioStatus = report.folioStatus,
                status = report.status,
                version = report.version,
            ))
        }

        get {
            val caller = call.authContext(auth)
            val status = call.request.queryParameters["status"]
            val fromDate = call.request.queryParameters["fromDate"]
            val toDate = call.request.queryParameters["toDate"]
            val createdBy = call.request.queryParameters["createdBy"]
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0

            val summaries = service.listSummaries(
                caller = caller,
                status = status,
                fromDate = fromDate,
                toDate = toDate,
                createdBy = createdBy,
                limit = limit.coerceIn(1..200),
                offset = offset.coerceAtLeast(0),
            )
            val total = service.countSummaries(
                caller = caller,
                status = status,
                fromDate = fromDate,
                toDate = toDate,
                createdBy = createdBy,
            )
            if (call.request.queryParameters["includeSnapshot"].equals("true", ignoreCase = true)) {
                call.respond(CometidoDetailPage(service.snapshots(summaries), total, limit.coerceIn(1..200), offset.coerceAtLeast(0)))
                return@get
            }
            call.respond(HttpStatusCode.OK, CometidoPage(
                data = summaries,
                total = total,
                limit = limit.coerceIn(1..200),
                offset = offset.coerceAtLeast(0),
            ))
        }

        get("/{id}") {
            val caller = call.authContext(auth)
            val id = call.parameters["id"]?.toLongOrNull() ?: 0
            val detail = service.findById(caller, id)
                ?: run { call.respond(HttpStatusCode.NotFound, mapOf("error" to "Cometido no encontrado")); return@get }
            call.respond(HttpStatusCode.OK, detail)
        }

        get("/folio/{folio}") {
            val caller = call.authContext(auth)
            val folio = call.parameters["folio"] ?: run { call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Folio requerido")); return@get }
            val detail = service.findByFolio(caller, folio)
                ?: run { call.respond(HttpStatusCode.NotFound, mapOf("error" to "Cometido no encontrado")); return@get }
            call.respond(HttpStatusCode.OK, detail)
        }

        get("/document/{documentId}") {
            val caller = call.authContext(auth)
            val documentId = call.parameters["documentId"] ?: run { call.respond(HttpStatusCode.BadRequest, mapOf("error" to "DocumentId requerido")); return@get }
            val detail = service.findByDocumentId(caller, documentId)
                ?: run { call.respond(HttpStatusCode.NotFound, mapOf("error" to "Cometido no encontrado")); return@get }
            call.respond(HttpStatusCode.OK, detail)
        }

        put("/{id}/signature-responsible") {
            val caller = call.authContext(auth)
            val id = call.parameters["id"]?.toLongOrNull() ?: 0
            val body = call.receive<CometidoSignatureRequest>()

            val timestamp = CometidoRules.normalizarMarcaTiempo(body.timestamp)
                ?: run { call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Marca de tiempo inválida")); return@put }
            if (body.signature.trim().isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Firma requerida"))
                return@put
            }

            val report = try {
                service.addSignatureResponsible(caller, id, body.signature.trim(), timestamp)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to e.message))
                return@put
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to e.message))
                return@put
            } catch (e: SecurityException) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to e.message))
                return@put
            }

            call.respond(HttpStatusCode.OK, CometidoActionResponse(
                id = report.id,
                documentId = report.documentId,
                folio = report.folio,
                status = report.status,
                version = report.version,
                signatureResponsible = report.signatureResponsible,
                signatureVobo = report.signatureVobo,
                signatureRefusal = report.signatureRefusal,
                updatedAt = report.updatedAt,
            ))
        }

        put("/{id}/signature-vobo") {
            val caller = call.authContext(auth)
            val id = call.parameters["id"]?.toLongOrNull() ?: 0
            val body = call.receive<CometidoSignatureRequest>()

            val timestamp = CometidoRules.normalizarMarcaTiempo(body.timestamp)
                ?: run { call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Marca de tiempo inválida")); return@put }
            if (body.signature.trim().isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Firma V°B° requerida"))
                return@put
            }

            val report = try {
                service.addSignatureVobo(caller, id, body.signature.trim(), timestamp)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to e.message))
                return@put
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to e.message))
                return@put
            } catch (e: SecurityException) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to e.message))
                return@put
            }

            call.respond(HttpStatusCode.OK, CometidoActionResponse(
                id = report.id,
                documentId = report.documentId,
                folio = report.folio,
                status = report.status,
                version = report.version,
                signatureResponsible = report.signatureResponsible,
                signatureVobo = report.signatureVobo,
                signatureRefusal = report.signatureRefusal,
                updatedAt = report.updatedAt,
            ))
        }

        put("/{id}/signature-refusal") {
            val caller = call.authContext(auth)
            val id = call.parameters["id"]?.toLongOrNull() ?: 0
            val body = call.receive<CometidoRefusalRequest>()

            val timestamp = CometidoRules.normalizarMarcaTiempo(body.timestamp)
                ?: run { call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Marca de tiempo inválida")); return@put }

            val report = try {
                service.addSignatureRefusal(caller, id, timestamp)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to e.message))
                return@put
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to e.message))
                return@put
            } catch (e: SecurityException) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to e.message))
                return@put
            }

            call.respond(HttpStatusCode.OK, CometidoActionResponse(
                id = report.id,
                documentId = report.documentId,
                folio = report.folio,
                status = report.status,
                version = report.version,
                signatureResponsible = report.signatureResponsible,
                signatureVobo = report.signatureVobo,
                signatureRefusal = report.signatureRefusal,
                updatedAt = report.updatedAt,
            ))
        }

        post("/{id}/evidence") {
            val caller = call.authContext(auth)
            val id = call.parameters["id"]?.toLongOrNull() ?: 0
            val body = call.receive<CometidoEvidenceRequest>()

            if (!CometidoRules.allowedEvidenceTypes.contains(body.contentType)) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Tipo de archivo no permitido (solo JPEG/PNG)"))
                return@post
            }
            if (body.sizeBytes > CometidoRules.MAX_EVIDENCE_BYTES) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Archivo excede 500 KB"))
                return@post
            }
            if (body.bytesBase64.length > CometidoRules.MAX_EVIDENCE_BASE64_CHARS) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Archivo excede 500 KB (base64)"))
                return@post
            }
            val timestamp = CometidoRules.normalizarMarcaTiempo(body.capturedAt)
                ?: run { call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Fecha de captura inválida")); return@post }

            val evidence = try {
                service.addEvidence(caller, id, body, timestamp)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to e.message))
                return@post
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to e.message))
                return@post
            } catch (e: SecurityException) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to e.message))
                return@post
            }

            call.respond(HttpStatusCode.Created, CometidoEvidenceResponse(
                id = evidence.id,
                fileName = evidence.fileName,
                contentType = evidence.contentType,
                sizeBytes = evidence.sizeBytes,
                sha256 = evidence.sha256,
                capturedAt = evidence.capturedAt,
                addedBy = evidence.addedBy,
                addedAt = evidence.addedAt,
            ))
        }

        delete("/{id}/evidence/{evidenceId}") {
            val caller = call.authContext(auth)
            val id = call.parameters["id"]?.toLongOrNull() ?: 0
            val evidenceId = call.parameters["evidenceId"]?.toLongOrNull() ?: 0

            try {
                service.removeEvidence(caller, id, evidenceId)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to e.message))
                return@delete
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to e.message))
                return@delete
            } catch (e: SecurityException) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to e.message))
                return@delete
            }

            call.respond(HttpStatusCode.NoContent)
        }

        put("/{id}/close") {
            val caller = call.authContext(auth)
            val id = call.parameters["id"]?.toLongOrNull() ?: 0
            val body = call.receive<CometidoCloseRequest>()

            val timestamp = CometidoRules.normalizarMarcaTiempo(body.timestamp)
                ?: run { call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Marca de tiempo inválida")); return@put }

            val report = try {
                service.closeReport(caller, id, timestamp)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to e.message))
                return@put
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to e.message))
                return@put
            } catch (e: SecurityException) {
                call.respond(HttpStatusCode.Forbidden, mapOf("error" to e.message))
                return@put
            }

            call.respond(HttpStatusCode.OK, CometidoActionResponse(
                id = report.id,
                documentId = report.documentId,
                folio = report.folio,
                status = report.status,
                version = report.version,
                signatureResponsible = report.signatureResponsible,
                signatureVobo = report.signatureVobo,
                signatureRefusal = report.signatureRefusal,
                updatedAt = report.updatedAt,
            ))
        }
    }
}
