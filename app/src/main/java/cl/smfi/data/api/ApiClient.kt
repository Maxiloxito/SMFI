package cl.smfi.data.api

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.JsonConvertException
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import java.io.IOException

class ApiClient(
    private val customBaseUrl: String = ApiConfig.BASE_URL,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private val client = HttpClient(OkHttp) {
        expectSuccess = false
        install(ContentNegotiation) {
            json(json)
        }
        install(DefaultRequest) {
            url(customBaseUrl)
            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
        }
    }

    val httpClient: HttpClient get() = client

    suspend inline fun <reified T : Any> authorizedGet(path: String, token: String): T =
        httpClient.get(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }.body()

    suspend inline fun <reified T : Any, reified Request : Any> authorizedPost(path: String, token: String, body: Request): T =
        httpClient.post(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(body)
        }.body()

    suspend inline fun <reified T : Any, reified Request : Any> authorizedPut(path: String, token: String, body: Request): T =
        httpClient.put(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(body)
        }.body()

    suspend fun authorizedDelete(path: String, token: String): HttpResponse =
        client.delete(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }

    suspend fun authorizedGetRaw(path: String, token: String): HttpResponse =
        client.get(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }

    suspend fun close() = client.close()
}

class RealInspectionApi(private val client: ApiClient) : InspectionApi {
    override suspend fun getMetadata(token: String): InspectionMetadataResponse =
        client.authorizedGet("/api/v1/inspections/metadata", token)

    override suspend fun createInspection(token: String, request: InspectionRequest): InspectionResponse =
        client.authorizedPost("/api/v1/inspections", token, request)

    override suspend fun addEvidence(token: String, inspectionId: Long, request: InspectionEvidenceRequest): InspectionEvidenceResponse =
        client.authorizedPost("/api/v1/inspections/$inspectionId/evidence", token, request)

    override suspend fun getEvidenceBytes(token: String, inspectionId: Long, evidenceId: Long): HttpResponse =
        client.authorizedGetRaw("/api/v1/inspections/$inspectionId/evidence/$evidenceId", token)

    override suspend fun finalizeInspection(token: String, inspectionId: Long): InspectionResponse =
        client.authorizedPost("/api/v1/inspections/$inspectionId/finalize", token, emptyMap<String, String>())

    override suspend fun searchInspections(
        token: String,
        documentType: String?,
        status: String?,
        from: String?,
        to: String?,
        lugar: String?,
        unit: String?,
        speciesId: Long?,
        q: String?,
        sort: String,
        direction: String,
        page: Int,
        pageSize: Int,
    ): InspectionListResponse = client.authorizedGet(
        "/api/v1/inspections?${buildQueryParams(
            "documentType" to documentType,
            "status" to status,
            "from" to from,
            "to" to to,
            "lugar" to lugar,
            "unit" to unit,
            "speciesId" to speciesId?.toString(),
            "q" to q,
            "sort" to sort,
            "direction" to direction,
            "page" to page.toString(),
            "pageSize" to pageSize.toString(),
            "includeSnapshot" to "true",
        )}",
        token,
    )

    override suspend fun getInspection(token: String, inspectionId: Long): InspectionResponse =
        client.authorizedGet("/api/v1/inspections/$inspectionId", token)

    override suspend fun getInspectionByDocument(token: String, documentId: String): InspectionResponse =
        client.authorizedGet("/api/v1/inspections/by-document/${documentId.encodeURLPathPart()}", token)

    override suspend fun updateInspection(token: String, inspectionId: Long, request: InspectionRequest): InspectionResponse =
        client.authorizedPut("/api/v1/inspections/$inspectionId", token, request)

    override suspend fun reviewInspection(token: String, inspectionId: Long): InspectionResponse =
        client.authorizedPost("/api/v1/inspections/$inspectionId/review", token, emptyMap<String, String>())

    override suspend fun archiveInspection(token: String, inspectionId: Long, request: ArchiveInspectionRequest): InspectionResponse =
        client.authorizedPost("/api/v1/inspections/$inspectionId/archive", token, request)
}

class RealCatalogApi(private val client: ApiClient) : CatalogApi {
    override suspend fun listCatalogs(token: String): CatalogListResponse =
        client.authorizedGet("/api/v1/catalogs", token)

    override suspend fun downloadCatalog(token: String, name: String, since: String?): CatalogDownloadResponse =
        downloadCatalog(token, name, since, force = false, sinceVersion = null)

    override suspend fun downloadCatalog(token: String, name: String, since: String?, force: Boolean, sinceVersion: Int?): CatalogDownloadResponse =
        client.authorizedGet("/api/v1/catalogs/$name?${buildQueryParams(
            "since" to since, "force" to "true".takeIf { force }, "sinceVersion" to sinceVersion?.toString(),
        )}", token)

    override suspend fun mutate(token: String, request: CatalogMutationRequest): CatalogMutationReceipt {
        val response = client.httpClient.post("/api/v1/catalogs/mutations") {
            bearerAuth(token)
            setBody(request)
        }
        if (response.status.isSuccess()) return response.body()
        val error = try {
            response.body<ErrorResponse>()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val code = if (response.status.value >= 500 || response.status.value in setOf(401, 408, 429)) "HTTP_${response.status.value}"
            else error?.code ?: "HTTP_${response.status.value}"
        throw ApiFailure(code, error?.message ?: "El servidor no confirmó el cambio de catálogo.", error?.details.orEmpty())
    }
}

class RealSyncApi(private val client: ApiClient) : SyncApi {
    override suspend fun submitBatch(token: String, request: SyncBatchRequest): SyncBatchResponse {
        val response = client.httpClient.post("/api/v1/sync/batch") {
            bearerAuth(token)
            setBody(request)
        }
        if (response.status.isSuccess()) return response.body()
        val error = try {
            response.body<ErrorResponse>()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        throw ApiFailure(error?.code ?: "HTTP_${response.status.value}",
            error?.message ?: "El servidor rechazó el lote (${response.status.value}).", error?.details.orEmpty())
    }

    override suspend fun reconcileFolio(token: String, request: FolioReconcileRequest): FolioReconcileResponse =
        client.authorizedPost("/api/v1/folios/reconcile", token, request)

    override suspend fun uploadEvidenceChunk(token: String, request: EvidenceChunkRequest): EvidenceChunkResponse {
        val response = client.httpClient.post("/api/v1/sync/evidence/chunk") {
            bearerAuth(token)
            setBody(request)
        }
        if (response.status.value in 500..599) throw IOException("HTTP_${response.status.value}")
        check(response.status.isSuccess()) { "HTTP_${response.status.value}" }
        return try {
            response.body()
        } catch (e: JsonConvertException) {
            throw IOException("No se pudo leer el recibo de la foto", e)
        }
    }

    override suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String): EvidenceStatusResponse =
        client.authorizedGet("/api/v1/sync/evidence/$documentId/$evidenceId", token)

    override suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String, entityType: String): EvidenceStatusResponse =
        client.authorizedGet("/api/v1/sync/evidence/$documentId/$evidenceId?entityType=${entityType.encodeURLParameter()}", token)
}

class RealAuditApi(private val client: ApiClient) : AuditApi {
    override suspend fun query(
        token: String,
        from: String?,
        to: String?,
        userId: String?,
        action: String?,
        module: String?,
        result: String?,
        objectRef: String?,
        ascending: Boolean,
        page: Int,
        snapshot: Long?,
    ): AuditPageResponse = client.httpClient.get("/api/v1/audit") {
        header(HttpHeaders.Authorization, "Bearer $token")
        parameter("from", from)
        parameter("to", to)
        parameter("user", userId)
        parameter("action", action)
        parameter("module", module)
        parameter("result", result)
        parameter("objectRef", objectRef)
        parameter("sort", if (ascending) "asc" else "desc")
        parameter("page", page)
        parameter("snapshot", snapshot)
    }.auditBody()

    override suspend fun getEvent(token: String, eventId: Long): AuditEventResponse =
        client.authorizedGetRaw("/api/v1/audit/$eventId", token).auditBody()

    override suspend fun submitOfflineEvents(token: String, deviceId: String, appVersion: String, events: List<OfflineAuditEvent>): OfflineAuditEventsResponse {
        val response = client.httpClient.post("/api/v1/audit/events") {
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(OfflineAuditEventsRequest(deviceId = deviceId, appVersion = appVersion, events = events))
        }
        if (!response.status.isSuccess()) {
            val error = try {
                response.body<ErrorDto>()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            throw ApiFailure(error?.code ?: "HTTP_${response.status.value}", error?.message ?: "No se pudo enviar la auditoría.", error?.details.orEmpty())
        }
        return response.body()
    }

    private suspend inline fun <reified T : Any> HttpResponse.auditBody(): T {
        if (!status.isSuccess()) throw ApiFailure("HTTP_${status.value}", "No se pudo consultar la auditoría (HTTP ${status.value}).")
        return body()
    }
}

private fun buildQueryParams(vararg pairs: Pair<String, String?>): String =
    pairs.filter { it.second != null }.map { "${it.first}=${it.second}" }.joinToString("&")
