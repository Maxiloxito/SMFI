package cl.smfi.data.api

import kotlinx.serialization.Serializable

interface FolioApi {
    suspend fun assign(token: String, deviceId: String, key: String): FolioAssignment
    suspend fun reserve(token: String, deviceId: String): FolioRange
    suspend fun assign(token: String, deviceId: String, key: String, type: String): FolioAssignment =
        assign(token, deviceId, key)
    suspend fun reserve(token: String, deviceId: String, type: String): FolioRange = reserve(token, deviceId)
}

@Serializable
data class FolioAssignment(val documentType: String, val folio: String, val status: String)

@Serializable
data class FolioRange(val documentType: String, val deviceId: String, val from: String, val to: String, val count: Int)

class RealFolioApi(private val client: ApiClient) : FolioApi {
    override suspend fun assign(token: String, deviceId: String, key: String): FolioAssignment =
        assign(token, deviceId, key, "INSPECCION")

    override suspend fun assign(token: String, deviceId: String, key: String, type: String): FolioAssignment =
        client.authorizedPost(
            "/api/v1/folios/assign", token,
            mapOf("documentType" to type, "deviceId" to deviceId, "idempotencyKey" to key),
        )

    override suspend fun reserve(token: String, deviceId: String): FolioRange = reserve(token, deviceId, "INSPECCION")

    override suspend fun reserve(token: String, deviceId: String, type: String): FolioRange =
        client.authorizedPost("/api/v1/folios/reserve", token, mapOf("documentType" to type, "deviceId" to deviceId))
}
