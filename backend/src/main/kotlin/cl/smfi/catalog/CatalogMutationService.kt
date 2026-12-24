package cl.smfi.catalog

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.entity.Role
import cl.smfi.error.ApiException
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.conflict
import cl.smfi.error.forbidden
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.inTransaction
import cl.smfi.repository.query
import cl.smfi.repository.update
import cl.smfi.routes.ArchiveClosureRequest
import cl.smfi.routes.ArchiveSpeciesRequest
import cl.smfi.routes.ClosureRequest
import cl.smfi.routes.SpeciesRequest
import cl.smfi.routes.toInput
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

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
    val origin: String = "OFFLINE",
)

@Serializable
data class CatalogMutationReceipt(
    val operationId: String,
    val entityId: Long,
    val version: Int,
    val catalogVersion: Int,
    val replay: Boolean = false,
)

class CatalogMutationService(
    private val dataSource: DataSource,
    private val species: SpeciesService,
    private val closures: ClosureService,
    private val audit: AuditRepository,
    private val clock: () -> Instant = Instant::now,
) {
    fun submit(context: AuthContext, request: CatalogMutationRequest): CatalogMutationReceipt {
        context.requireRole(Role.ADMINISTRADOR)
        val operationId = runCatching { UUID.fromString(request.operationId).toString() }.getOrNull()
            ?.takeIf { it.equals(request.operationId, ignoreCase = true) }
            ?: throw badRequest(ErrorCode.INVALID_IDEMPOTENCY_KEY, "El identificador de operación debe ser un UUID.")
        if (request.deviceId != context.session.deviceId) throw badRequest(
            ErrorCode.VALIDATION_ERROR, "La operación pertenece a otro dispositivo.", mapOf("field" to "deviceId"),
        )
        if (request.entityType !in setOf("ESPECIES", "VEDAS") || request.action !in setOf("CREATE", "UPDATE", "ARCHIVE") ||
            request.origin !in setOf("ONLINE", "OFFLINE")
        ) throw badRequest(ErrorCode.VALIDATION_ERROR, "El tipo, acción u origen de catálogo no es válido.")
        if (request.action == "CREATE") {
            if (request.entityId != null || request.baseVersion != null) throw badRequest(
                ErrorCode.VALIDATION_ERROR, "El alta no admite identificador ni versión base.",
            )
        } else if ((request.entityId ?: 0) <= 0 || (request.baseVersion ?: 0) <= 0) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "Indique el identificador y la versión base del registro.")
        }
        val checksum = Tokens.sha256(request.payload)
        if (checksum != request.checksum.lowercase()) throw badRequest(
            ErrorCode.VALIDATION_ERROR, "El checksum no corresponde a la carga de la operación.", mapOf("field" to "checksum"),
        )
        val fingerprint = Tokens.sha256(listOf(
            request.entityType, request.action, request.entityId, request.baseVersion, checksum, request.origin,
        ).joinToString("/"))
        val key = listOf(context.user.id, Tokens.sha256(request.deviceId), operationId)
        val receipt = try {
            dataSource.inTransaction(Connection.TRANSACTION_READ_COMMITTED) { connection ->
                val activeAdmin = connection.query(
                    "SELECT role, enabled FROM users WHERE id = ? FOR UPDATE", listOf(context.user.id),
                ) { it.getString("role") == Role.ADMINISTRADOR.name && it.getBoolean("enabled") }.singleOrNull() == true
                if (!activeAdmin) throw forbidden(ErrorCode.FORBIDDEN_ROLE, "Se requiere una cuenta de administrador vigente.")
                val replay = connection.query(
                    "SELECT fingerprint, entity_id, entity_version, catalog_version FROM catalog_mutation_receipts " +
                        "WHERE user_id = ? AND device_key = ? AND operation_id = ?", key,
                ) {
                    if (it.getString("fingerprint") != fingerprint) throw conflict(
                        ErrorCode.IDEMPOTENCY_KEY_REUSED, "El identificador ya se usó para otra operación de catálogo.",
                    )
                    CatalogMutationReceipt(operationId, it.getLong("entity_id"), it.getInt("entity_version"),
                        it.getInt("catalog_version"), replay = true)
                }.singleOrNull()
                if (replay != null) return@inTransaction replay

                val applied = apply(connection, context, request, operationId)
                connection.update(
                    "INSERT INTO catalog_mutation_receipts (user_id, device_key, operation_id, fingerprint, entity_id, " +
                        "entity_version, catalog_version) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    key + listOf(fingerprint, applied.entityId, applied.version, applied.catalogVersion),
                )
                applied
            }
        } catch (failure: ApiException) {
            audit.append(context.user.username, context.user.role.name, "CATALOG_MUTATION_REJECTED", module = "CATALOGOS",
                objectRef = "${request.entityType} ${request.action} ${request.entityId ?: "nuevo"} ${failure.code}".take(100),
                result = "FAILURE", origin = request.origin, deviceId = context.session.deviceId,
                appVersion = context.session.appVersion, timestamp = Time.format(clock()))
            throw failure
        }
        audit.flushOutbox()
        return receipt
    }

    private fun apply(
        connection: Connection, context: AuthContext, request: CatalogMutationRequest, operationId: String,
    ): CatalogMutationReceipt {
        val id = request.entityId
        val base = request.baseVersion
        val payload = request.payload
        if (request.entityType == "ESPECIES") {
            val service = species.on(connection, request.origin)
            val detail = when (request.action) {
                "CREATE" -> service.create(context, decode<SpeciesRequest>(payload).toInput())
                "UPDATE" -> decode<SpeciesRequest>(payload).let {
                    service.update(context, checkNotNull(id), it.toInput(), it.confirm, base)
                }
                else -> decode<ArchiveSpeciesRequest>(payload).let {
                    service.archive(context, checkNotNull(id), it.reason, it.confirm, base)
                }
            }
            return CatalogMutationReceipt(operationId, detail.species.id, detail.species.version, detail.catalogVersion)
        }
        val service = closures.on(connection, request.origin)
        val detail = when (request.action) {
            "CREATE" -> decode<ClosureRequest>(payload).let { service.create(context, it.toInput(), it.confirm) }
            "UPDATE" -> decode<ClosureRequest>(payload).let {
                service.update(context, checkNotNull(id), it.toInput(), it.confirm, base)
            }
            else -> decode<ArchiveClosureRequest>(payload).let {
                service.archive(context, checkNotNull(id), it.reason, it.confirm, base)
            }
        }
        return CatalogMutationReceipt(operationId, detail.closure.id, detail.closure.version, detail.catalogVersion)
    }

    private inline fun <reified T> decode(payload: String): T = try {
        json.decodeFromString<T>(payload)
    } catch (_: SerializationException) {
        throw badRequest(ErrorCode.VALIDATION_ERROR, "La carga de catálogo no es válida.")
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
