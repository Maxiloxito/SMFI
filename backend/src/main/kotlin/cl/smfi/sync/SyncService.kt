package cl.smfi.sync

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.cometido.CometidoService
import cl.smfi.entity.Inspection
import cl.smfi.entity.Role
import cl.smfi.error.ApiException
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.forbidden
import cl.smfi.inspection.InspectionService
import cl.smfi.landing.LandingService
import cl.smfi.ocr.OcrService
import cl.smfi.capture.CaptureService
import cl.smfi.citation.CitationService
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.inTransaction
import cl.smfi.repository.isDuplicateKey
import cl.smfi.repository.query
import cl.smfi.repository.update
import cl.smfi.routes.InspectionRequest
import cl.smfi.routes.toInput
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

class SyncService(
    private val dataSource: DataSource,
    private val inspections: InspectionService,
    private val audit: AuditRepository,
    private val clock: () -> Instant,
    private val cometidos: CometidoService,
    private val landings: LandingService,
    private val captures: CaptureService,
    private val citations: CitationService,
    private val ocr: OcrService,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun now(): String = Time.format(clock())

    private data class Applied(
        val fingerprint: String,
        val version: Int,
        val documentId: String?,
        val folio: String?,
        val folioStatus: String?,
    )

    fun submit(context: AuthContext, batch: SyncBatchRequest): SyncBatchResponse {
        if (batch.operations.all { it.entityType == "INSPECCION" }) {
            context.requireRole(Role.FISCALIZADOR)
        } else {
            context.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        }
        if (batch.deviceId.isBlank() || batch.deviceId != context.session.deviceId) {
            throw forbidden("SYNC_DEVICE_MISMATCH", "El dispositivo del lote debe coincidir con el de la sesión.")
        }
        if (batch.operations.size !in 1..SyncContract.MAX_BATCH_SIZE) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "El lote debe tener de 1 a 50 operaciones.")
        }
        val appVersion = batch.appVersion?.trim()?.takeIf { it.isNotEmpty() } ?: context.session.appVersion
        if (appVersion.length > 20) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La versión de la app no puede superar 20 caracteres.")
        }
        val deviceKey = Tokens.sha256(context.session.deviceId)
        audit.flushOutbox()
        val results = batch.operations.map { operation ->
            val result = submitOne(context, deviceKey, operation)
            when (result.status) {
                SyncStatus.CONFLICT -> enqueue(context, appVersion, ACTION_OPERATION_CONFLICT,
                    listOfNotNull(operation.action.name, result.folio, operation.documentId, "conflicto v${result.serverVersion}").joinToString(" "))
                SyncStatus.REJECTED -> enqueue(context, appVersion, ACTION_OPERATION_REJECTED,
                    listOfNotNull(operation.action.name, result.folio, operation.documentId, "rechazo ${result.code.orEmpty()}").joinToString(" "))
                else -> Unit
            }
            result
        }
        enqueue(
            context, appVersion, ACTION_BATCH_APPLIED,
            "applied=${results.count { it.status == SyncStatus.APPLIED }} " +
                "already=${results.count { it.status == SyncStatus.ALREADY_APPLIED }} " +
                "conflict=${results.count { it.status == SyncStatus.CONFLICT }} " +
                "rejected=${results.count { it.status == SyncStatus.REJECTED }}",
        )
        audit.flushOutbox()
        return SyncBatchResponse(results, now())
    }

    private fun enqueue(context: AuthContext, appVersion: String, action: String, objectRef: String) {
        dataSource.inTransaction { connection ->
            audit.enqueue(
                connection,
                userId = context.user.username,
                role = context.user.role.name,
                action = action,
                module = MODULE,
                objectRef = objectRef.take(100),
                origin = ORIGIN_OFFLINE,
                deviceId = context.session.deviceId,
                appVersion = appVersion,
                timestamp = now(),
            )
        }
    }

    private fun submitOne(context: AuthContext, deviceKey: String, operation: SyncOperation): SyncOperationResult {
        val operationId = canonicalUuid(operation.operationId)
        val documentId = canonicalUuid(operation.documentId)
        if (operationId == null || UUID.fromString(operationId).version() != 4 || documentId == null) {
            return rejected(operation, ErrorCode.VALIDATION_ERROR, "Identificador de operación o documento inválido.")
        }
        val fieldDocument = operation.entityType in setOf("COMETIDO", "CONTROL_DESEMBARQUE", "DESEMBARQUE", "CAPTURA", "CITACION", OcrService.TYPE)
        if (operation.entityType != "INSPECCION" && !fieldDocument) {
            return rejected(operation, "SYNC_OPERATION_UNSUPPORTED", "Tipo de documento no compatible.")
        }
        if (!fieldDocument && context.user.role != Role.FISCALIZADOR) {
            return rejected(operation, ErrorCode.FORBIDDEN_ROLE, "La inspección requiere el rol Fiscalizador.")
        }
        if (operation.payload.toByteArray(Charsets.UTF_8).size > 65536 || !Tokens.sha256(operation.payload).equals(operation.checksum, ignoreCase = true)) {
            return rejected(operation, "SYNC_INVALID_PAYLOAD", "Tamaño o hash de la carga inválido.")
        }
        val fingerprint = Tokens.sha256(
            json.encodeToString(operation.copy(operationId = operationId, documentId = documentId, checksum = operation.checksum.lowercase())),
        )
        val key = listOf(context.user.id, deviceKey, operationId)
        applied(key)?.let { return replay(operation, fingerprint, it) }

        if (fieldDocument) return applyFieldDocument(context, operation, documentId, fingerprint, key)
        return when (operation.action) {
            SyncAction.CREATE -> createInspection(context, operation, documentId, fingerprint, key)
            SyncAction.UPDATE -> updateInspection(context, operation, documentId, fingerprint, key)
            SyncAction.CLOSE -> closeInspection(context, operation, documentId, fingerprint, key)
            SyncAction.DELETE -> rejected(operation, "SYNC_OPERATION_UNSUPPORTED", "La eliminación de documentos llegará con su módulo.")
        }
    }

    private fun applyFieldDocument(
        context: AuthContext,
        operation: SyncOperation,
        documentId: String,
        fingerprint: String,
        key: List<Any>,
    ): SyncOperationResult = try {
        val validBase = if (operation.action == SyncAction.CREATE) {
            operation.baseVersion == null || operation.baseVersion == 0
        } else {
            (operation.baseVersion ?: 0) >= 1
        }
        if (!validBase) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La versión base no es válida para esta acción.")
        }
        if (operation.action != SyncAction.CREATE && context.user.role != Role.ADMINISTRADOR && operation.entityType != OcrService.TYPE) {
            requireDocumentOwner(dataSource, context, documentId)
        }
        val saved = dataSource.inTransaction { connection ->
            val result = when (operation.entityType) {
                "COMETIDO" -> cometidos.applyOperation(connection, context, operation, documentId)
                "CAPTURA" -> captures.applyOperation(connection, context, operation, documentId)
                "CITACION" -> citations.applyOperation(connection, context, operation, documentId)
                OcrService.TYPE -> ocr.applyOperation(connection, context, operation, documentId)
                else -> landings.applyOperation(connection, context, operation, documentId)
            }
            record(context, connection, key, fingerprint, result, operation.action.name, operation.entityType)
            result
        }
        SyncOperationResult(
            operation.operationId, SyncStatus.APPLIED, saved.version,
            documentId = saved.documentId, folio = saved.folio, folioStatus = saved.folioStatus,
        )
    } catch (error: FieldDocumentConflict) {
        applied(key)?.let { replay(operation, fingerprint, it) }
            ?: SyncOperationResult(operation.operationId, SyncStatus.CONFLICT, error.version, ErrorCode.STALE_VERSION, error.message)
    } catch (error: ApiException) {
        applied(key)?.let { replay(operation, fingerprint, it) }
            ?: rejected(operation, error.code, error.message.orEmpty())
    } catch (error: IllegalArgumentException) {
        rejected(operation, ErrorCode.VALIDATION_ERROR, error.message.orEmpty())
    } catch (error: IllegalStateException) {
        applied(key)?.let { replay(operation, fingerprint, it) }
            ?: rejected(operation, ErrorCode.VALIDATION_ERROR, error.message.orEmpty())
    } catch (error: SerializationException) {
        rejected(operation, "SYNC_INVALID_PAYLOAD", "Formato de documento inválido.")
    } catch (error: SQLException) {
        if (!error.isDuplicateKey()) throw error
        applied(key)?.let { replay(operation, fingerprint, it) }
            ?: rejected(operation, "DOCUMENT_DUPLICATE", "El documento o su folio ya existe.")
    }


    private fun createInspection(context: AuthContext, operation: SyncOperation, documentId: String, fingerprint: String, key: List<Any>): SyncOperationResult {
        if (operation.baseVersion != null && operation.baseVersion != 0) {
            return rejected(operation, ErrorCode.VALIDATION_ERROR, "La versión base del alta debe estar omitida o ser cero.")
        }
        val payload = decode(operation) ?: return rejected(operation, "SYNC_INVALID_PAYLOAD", "La carga no tiene el formato de una inspección.")
        if (payload.documentId != null && canonicalUuid(payload.documentId) != documentId) {
            return rejected(operation, ErrorCode.VALIDATION_ERROR, "El documento de la carga difiere de la operación.")
        }
        return try {
            var saved: Inspection? = null
            inspections.create(context, payload.copy(documentId = documentId).toInput()) { connection, inspection ->
                saved = inspection
                record(context, connection, key, fingerprint, inspection, "alta")
                val localFolio = payload.folio.trim()
                if (localFolio.isNotEmpty() && localFolio != inspection.folio) {
                    audit.enqueue(
                        connection, userId = context.user.username, role = context.user.role.name,
                        action = "FOLIO_REMAPPED", module = "FOLIOS", origin = ORIGIN_OFFLINE,
                        objectRef = "$documentId folio $localFolio → ${inspection.folio}".take(100),
                        deviceId = context.session.deviceId, appVersion = context.session.appVersion, timestamp = now(),
                    )
                }
            }
            receipt(operation, checkNotNull(saved))
        } catch (error: ApiException) {
            applied(key)?.let { replay(operation, fingerprint, it) }
                ?: rejected(operation, error.code, error.message.orEmpty())
        }
    }


    private fun updateInspection(context: AuthContext, operation: SyncOperation, documentId: String, fingerprint: String, key: List<Any>): SyncOperationResult {
        val baseVersion = operation.baseVersion
        if (baseVersion == null || baseVersion < 1) {
            return rejected(operation, ErrorCode.VALIDATION_ERROR, "La versión base de la actualización es obligatoria y debe ser al menos 1.")
        }
        val payload = decode(operation) ?: return rejected(operation, "SYNC_INVALID_PAYLOAD", "La carga no tiene el formato de una inspección.")
        if (payload.documentId != null && canonicalUuid(payload.documentId) != documentId) {
            return rejected(operation, ErrorCode.VALIDATION_ERROR, "El documento de la carga difiere de la operación.")
        }
        val current = inspections.findByDocumentId(context, documentId)
            ?: return rejected(operation, ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe en el servidor.")
        return try {
            var saved: Inspection? = null
            val folio = payload.folio.trim()
            val remapped = folio != current.folio && folio.isNotEmpty() && dataSource.query(
                "SELECT 1 FROM folio_remaps WHERE document_id = ? AND local_folio = ? AND definitive_folio = ?",
                listOf(documentId, folio, current.folio),
            ) { true }.isNotEmpty()
            val input = if (remapped) payload.copy(folio = current.folio) else payload
            inspections.update(context, current.id, input.toInput(), expectedVersion = baseVersion, reason = payload.reason) { connection, inspection ->
                saved = inspection
                record(context, connection, key, fingerprint, inspection, "edición")
            }
            receipt(operation, checkNotNull(saved))
        } catch (error: ApiException) {
            applied(key)?.let { replay(operation, fingerprint, it) } ?: translate(operation, documentId, error)
        }
    }


    private fun closeInspection(context: AuthContext, operation: SyncOperation, documentId: String, fingerprint: String, key: List<Any>): SyncOperationResult {
        val baseVersion = operation.baseVersion
        if (baseVersion == null || baseVersion < 1) {
            return rejected(operation, ErrorCode.VALIDATION_ERROR, "La versión base del cierre es obligatoria y debe ser al menos 1.")
        }
        val current = inspections.findByDocumentId(context, documentId)
            ?: return rejected(operation, ErrorCode.INSPECTION_NOT_FOUND, "La inspección no existe en el servidor.")
        return try {
            var saved: Inspection? = null
            inspections.finalize(context, current.id, expectedVersion = baseVersion) { connection, inspection ->
                saved = inspection
                record(context, connection, key, fingerprint, inspection, "cierre")
            }
            receipt(operation, checkNotNull(saved))
        } catch (error: ApiException) {
            applied(key)?.let { replay(operation, fingerprint, it) } ?: translate(operation, documentId, error)
        }
    }


    private fun record(
        context: AuthContext,
        connection: Connection,
        key: List<Any>,
        fingerprint: String,
        inspection: Inspection,
        action: String,
    ) = record(context, connection, key, fingerprint, FieldDocumentReceipt(
        inspection.documentId, inspection.folio, inspection.folioStatus, inspection.version,
    ), action)

    private fun record(
        context: AuthContext,
        connection: Connection,
        key: List<Any>,
        fingerprint: String,
        document: FieldDocumentReceipt,
        action: String,
        documentType: String = "INSPECCION",
    ) {
        connection.update(
            "INSERT INTO sync_applied_operations (user_id, device_key, operation_id, request_hash, server_version, " +
                "document_id, folio, folio_status, applied_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            key + listOf(
                fingerprint, document.version, document.documentId, document.folio, document.folioStatus, now(),
            ),
        )
        audit.enqueue(
            connection,
            userId = context.user.username,
            role = context.user.role.name,
            action = ACTION_OPERATION_APPLIED,
            module = MODULE,
            objectRef = "$action ${document.folio} ${document.documentId} v${document.version}".take(100),
            origin = ORIGIN_OFFLINE,
            deviceId = context.session.deviceId,
            appVersion = context.session.appVersion,
            timestamp = now(),
            detailsJson = buildJsonObject {
                put("documentId", document.documentId)
                put("documentType", documentType)
                put("folio", document.folio)
                put("version", document.version)
            }.toString(),
        )
    }

    private fun receipt(operation: SyncOperation, inspection: Inspection) = SyncOperationResult(
        operation.operationId, SyncStatus.APPLIED, inspection.version,
        documentId = inspection.documentId, folio = inspection.folio, folioStatus = inspection.folioStatus,
    )

    private fun translate(operation: SyncOperation, documentId: String, error: ApiException): SyncOperationResult =
        if (error.code == ErrorCode.STALE_VERSION) {
            val serverVersion = dataSource.query(
                "SELECT version FROM inspections WHERE document_id = ?", listOf(documentId),
            ) { it.getInt("version") }.firstOrNull()
            SyncOperationResult(operation.operationId, SyncStatus.CONFLICT, serverVersion, error.code, error.message)
        } else {
            rejected(operation, error.code, error.message.orEmpty())
        }

    private fun decode(operation: SyncOperation): InspectionRequest? = try {
        json.decodeFromString<InspectionRequest>(operation.payload)
    } catch (_: SerializationException) {
        null
    }

    private fun applied(key: List<Any>): Applied? = dataSource.query(
        "SELECT request_hash, server_version, document_id, folio, folio_status FROM sync_applied_operations " +
            "WHERE user_id = ? AND device_key = ? AND operation_id = ?",
        key,
    ) {
        Applied(it.getString("request_hash"), it.getInt("server_version"), it.getString("document_id"), it.getString("folio"), it.getString("folio_status"))
    }.singleOrNull()

    private fun replay(operation: SyncOperation, fingerprint: String, stored: Applied): SyncOperationResult =
        if (stored.fingerprint == fingerprint) {
            SyncOperationResult(
                operation.operationId, SyncStatus.ALREADY_APPLIED, stored.version,
                documentId = stored.documentId, folio = stored.folio, folioStatus = stored.folioStatus,
            )
        } else {
            rejected(operation, ErrorCode.IDEMPOTENCY_KEY_REUSED, "El identificador se usó con una operación distinta.")
        }

    private fun rejected(operation: SyncOperation, code: String, message: String) =
        SyncOperationResult(operation.operationId, SyncStatus.REJECTED, code = code, message = message)

    private fun canonicalUuid(value: String): String? {
        if (value.length != 36) return null
        return try {
            UUID.fromString(value).toString().takeIf { it.equals(value, ignoreCase = true) }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val MODULE = "SINCRONIZACION"
        const val ORIGIN_OFFLINE = "OFFLINE"
        const val ACTION_BATCH_APPLIED = "SYNC_BATCH_APPLIED"
        const val ACTION_OPERATION_APPLIED = "SYNC_OPERATION_APPLIED"
        const val ACTION_OPERATION_CONFLICT = "SYNC_OPERATION_CONFLICT"
        const val ACTION_OPERATION_REJECTED = "SYNC_OPERATION_REJECTED"
    }
}
