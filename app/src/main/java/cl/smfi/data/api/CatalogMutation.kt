package cl.smfi.data.api

import kotlinx.serialization.Serializable

@Serializable
data class CatalogMutationRequest(
    val operationId: String,
    val deviceId: String,
    val entityType: String,
    val action: String,
    val entityId: Long? = null,
    val baseVersion: Int? = null,
    val payload: String,
    val checksum: String,
    val origin: String,
)

@Serializable
data class CatalogMutationReceipt(
    val operationId: String,
    val entityId: Long,
    val version: Int,
    val catalogVersion: Int,
    val replay: Boolean,
)
