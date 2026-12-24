package cl.smfi

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import cl.smfi.data.db.InspectionDraftEntity
import cl.smfi.data.db.InspectionEvidenceLocalEntity
import cl.smfi.data.db.LocalSessionEntity
import cl.smfi.data.api.AuditApi
import cl.smfi.data.api.ApiFailure
import cl.smfi.data.api.OfflineAuditEvent
import cl.smfi.data.api.OfflineAuditEventResult
import cl.smfi.data.api.OfflineAuditEventStatus
import cl.smfi.data.api.OfflineAuditEventsResponse
import cl.smfi.data.api.SyncApi
import cl.smfi.data.api.SyncAction
import cl.smfi.data.api.SyncBatchRequest
import cl.smfi.data.api.SyncBatchResponse
import cl.smfi.data.api.SyncOperationResult
import cl.smfi.data.api.SyncStatus
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.db.SyncQueueEntity
import cl.smfi.data.repository.InspectionRepository
import cl.smfi.data.repository.SyncRepository
import cl.smfi.data.api.EvidenceChunkRequest
import cl.smfi.data.api.EvidenceChunkResponse
import cl.smfi.data.api.EvidenceStatusResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.ByteArrayInputStream
import org.robolectric.Shadows.shadowOf
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class InspectionRepositoryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true }

    private fun createTestDb(): SmfiDatabase {
        return Room.inMemoryDatabaseBuilder(context, SmfiDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    private fun createRepository(db: SmfiDatabase): InspectionRepository {
        return InspectionRepository(
            database = db,
            api = createMockApi(),
            apiClient = createMockApiClient(),
            json = json,
            clock = { Instant.parse("2026-11-24T10:00:00Z") }
        )
    }

    private fun createMockApi(): cl.smfi.data.api.InspectionApi {
        return object : cl.smfi.data.api.InspectionApi {
            override suspend fun getMetadata(token: String) = throw UnsupportedOperationException()
            override suspend fun createInspection(token: String, request: cl.smfi.data.api.InspectionRequest) = throw UnsupportedOperationException()
            override suspend fun addEvidence(token: String, inspectionId: Long, request: cl.smfi.data.api.InspectionEvidenceRequest) = throw UnsupportedOperationException()
            override suspend fun getEvidenceBytes(token: String, inspectionId: Long, evidenceId: Long) = throw UnsupportedOperationException()
            override suspend fun finalizeInspection(token: String, inspectionId: Long) = throw UnsupportedOperationException()
            override suspend fun searchInspections(token: String, documentType: String?, status: String?, from: String?, to: String?, lugar: String?, unit: String?, speciesId: Long?, q: String?, sort: String, direction: String, page: Int, pageSize: Int) = throw UnsupportedOperationException()
            override suspend fun getInspection(token: String, inspectionId: Long) = throw UnsupportedOperationException()
            override suspend fun updateInspection(token: String, inspectionId: Long, request: cl.smfi.data.api.InspectionRequest) = throw UnsupportedOperationException()
            override suspend fun reviewInspection(token: String, inspectionId: Long) = throw UnsupportedOperationException()
            override suspend fun archiveInspection(token: String, inspectionId: Long, request: cl.smfi.data.api.ArchiveInspectionRequest) = throw UnsupportedOperationException()
        }
    }

    private fun createMockApiClient(): cl.smfi.data.api.ApiClient {
        return cl.smfi.data.api.ApiClient("http://localhost:8080", json)
    }

    private fun createSession(db: SmfiDatabase, userId: Long = 1L) = runBlocking {
        val sessionDao = db.sessionDao()
        val now = Instant.parse("2026-11-24T10:00:00Z").toString()
        val session = LocalSessionEntity(
            tokenEncrypted = "encrypted-token",
            userId = userId,
            username = "fiscalizador1",
            fullName = "Juan Pérez",
            role = "FISCALIZADOR",
            deviceId = "device-123",
            createdAt = now,
            expiresAt = Instant.parse("2026-11-25T10:00:00Z").toString(),
            absoluteExpiresAt = Instant.parse("2026-12-01T10:00:00Z").toString(),
            lastRenewedAt = now,
            rememberMe = true
        )
        sessionDao.upsert(session)
    }

    private fun createValidRequest(documentId: String): cl.smfi.data.api.InspectionRequest {
        return cl.smfi.data.api.InspectionRequest(
            documentId = documentId,
            documentType = "INSPECCION",
            folio = "PROV-$documentId",
            comuna = "Iquique",
            rut = "11.111.111-1",
            lugar = "PUERTO",
            placeType = "MUELLE",
            cr = false,
            pr = false,
            adminMeasure = "SIN MEDIDA",
            unit = "UNIDAD MARITIMA",
            tool = "VISUAL",
            eventDate = "2026-11-24",
            eventTime = "10:00",
            observations = "Test observation",
            signature = null,
            cometidoNumber = null,
            speciesIds = listOf(1L),
            inspectors = listOf("Inspector 1"),
            expectedVersion = null
        )
    }

    @Test
    fun `galeria ordena las fotos por captura y solo devuelve las del usuario`() = runBlocking {
        val db = createTestDb()
        try {
            val repo = createRepository(db)
            val firstId = UUID.randomUUID().toString()
            val secondId = UUID.randomUUID().toString()
            val first = repo.saveDraftAndEnqueue(1L, "device-123", firstId, createValidRequest(firstId), "CREATE", 0)
            val second = repo.saveDraftAndEnqueue(2L, "device-123", secondId, createValidRequest(secondId), "CREATE", 0)

            suspend fun capture(draftId: Long, name: String, capturedAt: String) {
                repo.addLocalEvidence(draftId, UUID.randomUUID().toString(), name, "image/jpeg", 12, "sha",
                    capturedAt, "file:///tmp/$name")
            }

            capture(first.id, "reciente.jpg", "2026-11-25T13:00:00.5Z")
            capture(second.id, "privada.jpg", "2026-11-25T14:00:00Z")
            capture(first.id, "anterior.jpg", "2026-11-25T13:00:00Z")

            assertEquals(listOf("reciente.jpg", "anterior.jpg"), repo.getGalleryEvidence(1L).map { it.fileName })
            assertEquals(listOf("privada.jpg"), repo.getGalleryEvidence(2L).map { it.fileName })
            assertTrue(repo.getGalleryEvidence(3L).isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun `saveDraftAndEnqueue CREATE para borrador nuevo en transaccion atomica`() = runBlocking {
        val db = createTestDb()
        val repo = createRepository(db)

        try {
            createSession(db)
            val documentId = UUID.randomUUID().toString()
            val request = createValidRequest(documentId)

            val draft = repo.saveDraftAndEnqueue(
                userId = 1L,
                deviceId = "device-123",
                documentId = documentId,
                request = request,
                action = "CREATE",
                baseVersion = 0
            )

            assertNotNull(draft.id)
            assertEquals(documentId, draft.documentId)
            assertEquals("BORRADOR", draft.status)
            assertEquals("PROVISIONAL", draft.folioStatus)
            assertTrue(draft.folio.startsWith("PROV-"))

            val ops = db.syncQueueDao().findAllByUser(1L)
            assertEquals("Debe haber 1 operación en cola", 1, ops.size)
            val op = ops[0]
            assertEquals("CREATE", op.action)
            assertEquals(documentId, op.documentId)
            assertEquals(0, op.baseVersion)
            assertEquals("PENDIENTE", op.status)
            assertEquals(draft.operationId, op.operationId)

            assertEquals(op.payloadChecksum, op.payloadJson.sha256())
        } finally {
            db.close()
        }
    }

    @Test
    fun `saveDraftAndEnqueue UPDATE para borrador ya sincronizado`() = runBlocking {
        val db = createTestDb()
        val repo = createRepository(db)

        try {
            createSession(db)
            val documentId = UUID.randomUUID().toString()
            val request = createValidRequest(documentId)

            val draft1 = repo.saveDraftAndEnqueue(
                userId = 1L,
                deviceId = "device-123",
                documentId = documentId,
                request = request,
                action = "CREATE",
                baseVersion = 0
            )

            db.inspectionDraftDao().updateVersion(draft1.id, 1, 1, Instant.now().toString())

            val updatedRequest = request.copy(observations = "Updated observation")
            val draft2 = repo.saveDraftAndEnqueue(
                userId = 1L,
                deviceId = "device-123",
                documentId = documentId,
                request = updatedRequest,
                action = "UPDATE",
                baseVersion = 1
            )

            assertEquals(draft1.id, draft2.id)
            assertEquals("LISTO_PARA_SINCRONIZAR", draft2.status)
            assertEquals(updatedRequest.observations, json.decodeFromString<cl.smfi.data.api.InspectionRequest>(draft2.payloadJson).observations)

            val ops = db.syncQueueDao().findAllByUser(1L)
            assertEquals("Debe haber 2 operaciones: CREATE y UPDATE", 2, ops.size)

            val createOp = ops.find { it.action == "CREATE" }
            val updateOp = ops.find { it.action == "UPDATE" }
            assertNotNull(createOp)
            assertNotNull(updateOp)

            assertEquals(1, updateOp!!.baseVersion)
            assertFalse("UPDATE debe tener operationId distinto", createOp!!.operationId == updateOp.operationId)
            assertEquals(draft2.operationId, updateOp.operationId)
        } finally {
            db.close()
        }
    }

    @Test
    fun `saveDraftAndEnqueue CLOSE para borrador con evidencia y firma`() = runBlocking {
        val db = createTestDb()
        val repo = createRepository(db)

        try {
            createSession(db)
            val documentId = UUID.randomUUID().toString()
            val request = createValidRequest(documentId).copy(
                signature = "signature-data",
                observations = "Closing inspection"
            )

            val draft1 = repo.saveDraftAndEnqueue(
                userId = 1L,
                deviceId = "device-123",
                documentId = documentId,
                request = createValidRequest(documentId),
                action = "CREATE",
                baseVersion = 0
            )
            db.inspectionDraftDao().updateVersion(draft1.id, 1, 1, Instant.now().toString())

            repo.addLocalEvidence(
                draftId = draft1.id,
                evidenceId = UUID.randomUUID().toString(),
                fileName = "foto.jpg",
                contentType = "image/jpeg",
                sizeBytes = 50000,
                sha256 = "evidence-sha256",
                capturedAt = Instant.now().toString(),
                contentUri = "content://media/1"
            )

            val draftClosed = repo.saveDraftAndEnqueue(
                userId = 1L,
                deviceId = "device-123",
                documentId = documentId,
                request = request,
                action = "CLOSE",
                baseVersion = 1
            )

            assertEquals("CERRADA", draftClosed.status)

            val ops = db.syncQueueDao().findAllByUser(1L)
            assertEquals(2, ops.size)

            val closeOp = ops.find { it.action == "CLOSE" }
            assertNotNull(closeOp)
            assertEquals(1, closeOp!!.baseVersion)
            assertEquals("CLOSE", closeOp.action)
        } finally {
            db.close()
        }
    }

    @Test
    fun `idempotencia reusa operationId si hay operacion pendiente misma accion`() = runBlocking {
        val db = createTestDb()
        val repo = createRepository(db)

        try {
            createSession(db)
            val documentId = UUID.randomUUID().toString()
            val request = createValidRequest(documentId)

            val draft1 = repo.saveDraftAndEnqueue(
                userId = 1L,
                deviceId = "device-123",
                documentId = documentId,
                request = request,
                action = "CREATE",
                baseVersion = 0
            )
            val opId1 = draft1.operationId

            val updatedRequest = request.copy(observations = "Retry with updated data")
            val draft2 = repo.saveDraftAndEnqueue(
                userId = 1L,
                deviceId = "device-123",
                documentId = documentId,
                request = updatedRequest,
                action = "CREATE",
                baseVersion = 0
            )

            assertEquals("Debe reusar operationId para misma operación pendiente", opId1, draft2.operationId)

            val ops = db.syncQueueDao().findAllByUser(1L)
            assertEquals("Debe haber solo 1 operación (actualizada in-place)", 1, ops.size)

            val op = ops[0]
            assertEquals(opId1, op.operationId)
            val payload = json.decodeFromString<cl.smfi.data.api.InspectionRequest>(op.payloadJson)
            assertEquals("Retry with updated data", payload.observations)
        } finally {
            db.close()
        }
    }

    @Test
    fun `nuevo operationId para operacion distinta CREATE UPDATE`() = runBlocking {
        val db = createTestDb()
        val repo = createRepository(db)

        try {
            createSession(db)
            val documentId = UUID.randomUUID().toString()
            val request = createValidRequest(documentId)

            val draft1 = repo.saveDraftAndEnqueue(
                userId = 1L,
                deviceId = "device-123",
                documentId = documentId,
                request = request,
                action = "CREATE",
                baseVersion = 0
            )
            val createOpId = draft1.operationId

            db.inspectionDraftDao().updateVersion(draft1.id, 1, 1, Instant.now().toString())

            val draft2 = repo.saveDraftAndEnqueue(
                userId = 1L,
                deviceId = "device-123",
                documentId = documentId,
                request = request.copy(observations = "After sync"),
                action = "UPDATE",
                baseVersion = 1
            )

            assertFalse("UPDATE debe tener operationId distinto", createOpId == draft2.operationId)

            val ops = db.syncQueueDao().findAllByUser(1L)
            assertEquals(2, ops.size)

            val createOp = ops.find { it.action == "CREATE" }
            val updateOp = ops.find { it.action == "UPDATE" }
            assertNotNull(createOp)
            assertNotNull(updateOp)
            assertEquals(createOpId, createOp!!.operationId)
            assertEquals(draft2.operationId, updateOp!!.operationId)
        } finally {
            db.close()
        }
    }

    @Test
    fun `nuevo operationId para CLOSE despues de UPDATE`() = runBlocking {
        val db = createTestDb()
        val repo = createRepository(db)

        try {
            createSession(db)
            val documentId = UUID.randomUUID().toString()
            val request = createValidRequest(documentId).copy(signature = "sig")

            val draft1 = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = request, action = "CREATE", baseVersion = 0
            )
            db.inspectionDraftDao().updateVersion(draft1.id, 1, 1, Instant.now().toString())

            val draft2 = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = request.copy(observations = "Updated"), action = "UPDATE", baseVersion = 1
            )
            val updateOpId = draft2.operationId

            repo.addLocalEvidence(draft2.id, UUID.randomUUID().toString(), "f.jpg", "image/jpeg", 1000, "sha", Instant.now().toString(), "uri")

            val draft3 = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = request, action = "CLOSE", baseVersion = 1
            )

            assertFalse("CLOSE debe tener operationId distinto", updateOpId == draft3.operationId)

            val ops = db.syncQueueDao().findAllByUser(1L)
            assertEquals(3, ops.size)

            val actions = ops.map { it.action }.sorted()
            assertEquals(listOf("CLOSE", "CREATE", "UPDATE"), actions)
        } finally {
            db.close()
        }
    }

    @Test
    fun `reintento tras intento fallido conserva CREATE y crea UPDATE diferido`() = runBlocking {
        val db = createTestDb()
        val repo = createRepository(db)

        try {
            createSession(db)
            val documentId = UUID.randomUUID().toString()
            val request = createValidRequest(documentId)
            val draft1 = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = request, action = "CREATE", baseVersion = 0
            )
            val createOp = db.syncQueueDao().findAllByUser(1L).single()
            val original = createOp.copy()

            db.syncQueueDao().markSyncing(createOp.id, "EN_SINCRONIZACION", Instant.now().toString(), Instant.now().toString())
            val blocked = runCatching {
                repo.saveDraftAndEnqueue(
                    userId = 1L, deviceId = "device-123", documentId = documentId,
                    request = request.copy(observations = "Bloqueada"), action = "CREATE", baseVersion = 0
                )
            }
            assertTrue(blocked.exceptionOrNull() is IllegalStateException)

            db.syncQueueDao().markError(createOp.id, Instant.now().toString(), "NETWORK_ERROR", "respuesta perdida", Instant.now().toString())
            val modifiedRequest = request.copy(observations = "Modified after failed attempt", eventTime = "11:00")
            val draft2 = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = modifiedRequest, action = "CREATE", baseVersion = 0
            )

            val ops = db.syncQueueDao().findAllByUser(1L)
            assertEquals(2, ops.size)
            val preservedCreate = ops.single { it.action == "CREATE" }
            val updateOp = ops.single { it.action == "UPDATE" }
            assertEquals(original.operationId, preservedCreate.operationId)
            assertEquals(original.documentId, preservedCreate.documentId)
            assertEquals(original.payloadJson, preservedCreate.payloadJson)
            assertEquals(original.payloadChecksum, preservedCreate.payloadChecksum)
            assertFalse(original.operationId == updateOp.operationId)
            assertNull(updateOp.baseVersion)
            assertEquals(updateOp.operationId, draft2.operationId)
            assertEquals("Modified after failed attempt", json.decodeFromString<cl.smfi.data.api.InspectionRequest>(updateOp.payloadJson).observations)
        } finally {
            db.close()
        }
    }

    @Test
    fun `closeDraft valida evidencia y firma`() = runBlocking {
        val db = createTestDb()
        val repo = createRepository(db)

        try {
            createSession(db)
            val documentId = UUID.randomUUID().toString()
            val request = createValidRequest(documentId)

            val draft = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = request, action = "CREATE", baseVersion = 0
            )
            db.inspectionDraftDao().updateVersion(draft.id, 1, 1, Instant.now().toString())

            val requestWithSig = request.copy(signature = "sig")
            val draftClosed = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = requestWithSig, action = "CLOSE", baseVersion = 1
            )

            assertEquals("CERRADA", draftClosed.status)

            repo.addLocalEvidence(
                draftClosed.id, UUID.randomUUID().toString(), "f.jpg", "image/jpeg",
                1000, "sha", Instant.now().toString(), "uri"
            )
            val evidences = db.inspectionEvidenceLocalDao().findByDraftId(draftClosed.id)
            assertEquals(1, evidences.size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `marcar listo repetido no duplica UPDATE y reintento exacto conserva operacion`() = runBlocking {
        val db = createTestDb()
        val repo = createRepository(db)
        try {
            createSession(db)
            val documentId = UUID.randomUUID().toString()
            val request = createValidRequest(documentId)
            val draft = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = request, action = "CREATE", baseVersion = 0
            )
            val createOp = db.syncQueueDao().findAllByUser(1L).single()
            db.syncQueueDao().markError(createOp.id, Instant.now().toString(), "NETWORK_ERROR", "sin respuesta", Instant.now().toString())

            assertTrue(repo.markReadyAndEnqueueCreate(draft.id, request.copy(observations = "Primera edicion")))
            val firstUpdate = db.syncQueueDao().findPendingUpdateByDocument(1L, documentId)!!
            assertTrue(repo.markReadyAndEnqueueCreate(draft.id, request.copy(observations = "Edicion final")))
            val secondUpdate = db.syncQueueDao().findPendingUpdateByDocument(1L, documentId)!!
            assertEquals(firstUpdate.operationId, secondUpdate.operationId)
            assertEquals(2, db.syncQueueDao().findAllByUser(1L).size)
            assertEquals("Edicion final", json.decodeFromString<cl.smfi.data.api.InspectionRequest>(secondUpdate.payloadJson).observations)

            db.syncQueueDao().markError(secondUpdate.id, Instant.now().toString(), "NETWORK_ERROR", "sin respuesta", Instant.now().toString())
            val retried = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = request.copy(observations = "Edicion final"), action = "UPDATE"
            )
            assertEquals(secondUpdate.operationId, retried.operationId)
            assertEquals(2, db.syncQueueDao().findAllByUser(1L).size)
            assertEquals(secondUpdate.operationId, db.inspectionDraftDao().findById(draft.id)!!.operationId)
        } finally {
            db.close()
        }
    }

    @Test
    fun `alta aplicada con respuesta perdida reenvia CREATE exacto y conserva edicion`() = runBlocking {
        val dbName = "retry-${UUID.randomUUID()}.db"
        context.deleteDatabase(dbName)
        context.getDatabasePath(dbName).parentFile?.mkdirs()
        var db = Room.databaseBuilder(context, SmfiDatabase::class.java, dbName)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries().build()
        val backend = LostCreateResponseSyncApi()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val documentId = UUID.randomUUID().toString()
        val request = createValidRequest(documentId)
        lateinit var original: SyncQueueEntity

        try {
            createSession(db)
            var repo = createRepository(db)
            val draft = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = request, action = "CREATE", baseVersion = 0
            )
            original = db.syncQueueDao().findAllByUser(1L).single()
            var sync = SyncRepository(db, backend, repo, json, { Instant.parse("2026-11-24T10:00:00Z") }, context)
            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)
            assertEquals(1, backend.inspections.size)
            assertEquals("ERROR", db.syncQueueDao().findById(original.id)!!.status)

            val edited = request.copy(observations = "Edicion posterior a respuesta perdida")
            assertTrue(repo.markReadyAndEnqueueCreate(draft.id, edited))
            val updateBeforeRestart = db.syncQueueDao().findPendingUpdateByDocument(1L, documentId)!!
            assertNull(updateBeforeRestart.baseVersion)
            assertFalse(original.operationId == updateBeforeRestart.operationId)
            val persistedCreate = db.syncQueueDao().findById(original.id)!!
            assertEquals(original.operationId, persistedCreate.operationId)
            assertEquals(original.documentId, persistedCreate.documentId)
            assertEquals(original.payloadJson, persistedCreate.payloadJson)
            assertEquals(original.payloadChecksum, persistedCreate.payloadChecksum)

            db.close()
            db = Room.databaseBuilder(context, SmfiDatabase::class.java, dbName)
                .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE)
                .allowMainThreadQueries().build()
            repo = createRepository(db)
            val afterRestart = db.syncQueueDao().findById(original.id)!!
            assertEquals(original.operationId, afterRestart.operationId)
            assertEquals(original.documentId, afterRestart.documentId)
            assertEquals(original.payloadJson, afterRestart.payloadJson)
            assertEquals(original.payloadChecksum, afterRestart.payloadChecksum)

            sync = SyncRepository(db, backend, repo, json, { Instant.parse("2026-11-24T10:00:00Z") }, context)
            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)

            assertEquals(3, backend.requests.size)
            val firstCreate = backend.requests[0].operations.single()
            val retriedCreate = backend.requests[1].operations.single()
            assertEquals(firstCreate.operationId, retriedCreate.operationId)
            assertEquals(firstCreate.documentId, retriedCreate.documentId)
            assertEquals(firstCreate.payload, retriedCreate.payload)
            assertEquals(firstCreate.checksum, retriedCreate.checksum)
            val updateRequest = backend.requests[2].operations.single()
            assertEquals(SyncAction.UPDATE, updateRequest.action)
            assertEquals(1, updateRequest.baseVersion)
            assertFalse(firstCreate.operationId == updateRequest.operationId)

            assertEquals(1, backend.inspections.size)
            assertEquals(2, backend.inspections.getValue(documentId).version)
            assertEquals("Edicion posterior a respuesta perdida",
                json.decodeFromString<cl.smfi.data.api.InspectionRequest>(backend.inspections.getValue(documentId).payload).observations)
            val localDraft = db.inspectionDraftDao().findById(draft.id)!!
            assertEquals("Edicion posterior a respuesta perdida",
                json.decodeFromString<cl.smfi.data.api.InspectionRequest>(localDraft.payloadJson).observations)
            assertEquals("INS-000001", localDraft.folio)
            assertEquals(2, localDraft.serverVersion)
            assertEquals("SINCRONIZADO", db.syncQueueDao().findById(original.id)!!.status)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    private class LostCreateResponseSyncApi : TestSyncApi {
        data class ServerInspection(val payload: String, val version: Int, val folio: String)

        val requests = mutableListOf<SyncBatchRequest>()
        val inspections = mutableMapOf<String, ServerInspection>()
        private val receipts = mutableMapOf<String, SyncOperationResult>()
        private var loseFirstCreate = true

        override suspend fun submitBatch(token: String, request: SyncBatchRequest): SyncBatchResponse {
            requests += request
            val operation = request.operations.single()
            receipts[operation.operationId]?.let { receipt ->
                return SyncBatchResponse(listOf(receipt.copy(status = SyncStatus.ALREADY_APPLIED)), "2026-11-24T10:00:00Z")
            }
            val result = when (operation.action) {
                SyncAction.CREATE -> {
                    check(!inspections.containsKey(operation.documentId))
                    inspections[operation.documentId] = ServerInspection(operation.payload, 1, "INS-000001")
                    SyncOperationResult(
                        operationId = operation.operationId,
                        status = SyncStatus.APPLIED,
                        serverVersion = 1,
                        documentId = operation.documentId,
                        folio = "INS-000001",
                        folioStatus = "DEFINITIVO",
                    )
                }
                SyncAction.UPDATE -> {
                    val current = inspections.getValue(operation.documentId)
                    check(operation.baseVersion == current.version)
                    inspections[operation.documentId] = current.copy(payload = operation.payload, version = current.version + 1)
                    SyncOperationResult(
                        operationId = operation.operationId,
                        status = SyncStatus.APPLIED,
                        serverVersion = current.version + 1,
                        documentId = operation.documentId,
                        folio = current.folio,
                        folioStatus = "DEFINITIVO",
                    )
                }
                else -> throw UnsupportedOperationException()
            }
            receipts[operation.operationId] = result
            if (operation.action == SyncAction.CREATE && loseFirstCreate) {
                loseFirstCreate = false
                throw IOException("Respuesta perdida despues de aplicar CREATE")
            }
            return SyncBatchResponse(listOf(result), "2026-11-24T10:00:00Z")
        }

        override suspend fun uploadEvidenceChunk(token: String, request: EvidenceChunkRequest): EvidenceChunkResponse =
            throw UnsupportedOperationException()

        override suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String): EvidenceStatusResponse =
            throw UnsupportedOperationException()
    }

    @Test
    fun `un error local al reconciliar el folio deja el alta y su dependencia reintentables`() = runBlocking {
        val db = createTestDb()
        val backend = FullSequenceSyncApi()
        val documentId = UUID.randomUUID().toString()
        val request = createValidRequest(documentId)
        try {
            val repo = createRepository(db)
            val draft = repo.saveDraftAndEnqueue(1L, "device-123", documentId, request, "CREATE", 0)
            val create = repo.getAllSyncOps(1L).single()
            repo.markError(create.id, "NETWORK_ERROR", "Sin respuesta")
            repo.markReadyAndEnqueueCreate(draft.id, request.copy(observations = "Edición conservada"))
            db.openHelper.writableDatabase.execSQL("""
                CREATE TRIGGER reject_folio BEFORE UPDATE OF serverVersion ON inspection_draft
                WHEN NEW.serverVersion IS NOT NULL
                BEGIN SELECT RAISE(ABORT, 'Fallo al guardar folio'); END
            """.trimIndent())
            val sync = SyncRepository(database = db, api = backend, inspectionRepository = repo, context = context)

            sync.syncAll(1L, "device-123", "token", "2.0.0", this)

            assertEquals("ERROR", db.syncQueueDao().findById(create.id)?.status)
            assertNull(db.syncQueueDao().findPendingUpdateByDocument(1L, documentId)?.baseVersion)
            assertNull(repo.findDraftById(draft.id)?.serverVersion)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_folio")

            sync.syncAll(1L, "device-123", "token", "2.0.0", this)

            assertEquals(listOf(SyncAction.CREATE, SyncAction.CREATE, SyncAction.UPDATE),
                backend.requests.map { it.operations.single().action })
            assertEquals(create.operationId, backend.requests[1].operations.single().operationId)
            assertEquals(2, repo.findDraftById(draft.id)?.serverVersion)
            assertEquals("INS-000001", repo.findDraftById(draft.id)?.folio)
        } finally {
            db.close()
        }
    }

    @Test
    fun `el recibo de alta actualiza un folio reservado y su fecha sin cambiar la operacion enviada`() = runBlocking {
        val db = createTestDb()
        val backend = FullSequenceSyncApi()
        val documentId = UUID.randomUUID().toString()
        val request = createValidRequest(documentId).copy(folio = "INS-000020")
        val confirmedAt = Instant.parse("2026-11-24T10:01:00Z")
        try {
            val repo = createRepository(db)
            val draft = repo.createDraft(1, "device-123", request, folio = request.folio, folioStatus = "RESERVADO")
            assertTrue(repo.markReadyAndEnqueueCreate(draft.id, request))
            val queued = repo.getAllSyncOps(1).single()
            val sync = SyncRepository(database = db, api = backend, inspectionRepository = repo, context = context, clock = { confirmedAt })

            sync.syncAll(1L, "device-123", "token", "2.0.0", this)

            val saved = repo.findDraftById(draft.id)!!
            assertEquals(documentId, saved.documentId)
            assertEquals("INS-000001", saved.folio)
            assertEquals("DEFINITIVO", saved.folioStatus)
            assertEquals(confirmedAt.toString(), saved.updatedAt)
            assertEquals(saved.folio, (sync.syncState.value as SyncRepository.SyncState.Completed).updatedFolio)
            val operation = repo.getAllSyncOps(1).single()
            assertEquals(queued.operationId, operation.operationId)
            assertEquals(queued.payloadJson, operation.payloadJson)
            assertEquals(queued.payloadChecksum, operation.payloadChecksum)
            assertEquals(queued.baseVersion, operation.baseVersion)
        } finally {
            db.close()
        }
    }

    @Test
    fun `folio provisional confirmado se recupera sin reenviar CREATE ni cruzar cuentas`() = runBlocking {
        val db = createTestDb()
        val backend = FullSequenceSyncApi()
        val documentId = UUID.randomUUID().toString()
        val provisional = "PROV-$documentId"
        val remapRequests = mutableListOf<cl.smfi.data.api.FolioReconcileRequest>()
        val api = object : SyncApi by backend {
            override suspend fun submitBatch(token: String, request: SyncBatchRequest): SyncBatchResponse {
                val result = backend.submitBatch(token, request)
                return result.copy(results = result.results.map { it.copy(folio = provisional, folioStatus = "PROVISIONAL") })
            }

            override suspend fun reconcileFolio(
                token: String,
                request: cl.smfi.data.api.FolioReconcileRequest,
            ): cl.smfi.data.api.FolioReconcileResponse {
                remapRequests += request
                if (remapRequests.size == 1) throw IOException("Respuesta de conciliación perdida")
                return cl.smfi.data.api.FolioReconcileResponse(documentId, "INS-000001", 2)
            }
        }
        try {
            val repo = createRepository(db)
            val draft = repo.saveDraftAndEnqueue(1L, "device-123", documentId, createValidRequest(documentId), "CREATE", 0)
            val create = repo.getAllSyncOps(1L).single()
            val sync = SyncRepository(database = db, api = api, inspectionRepository = repo, context = context)

            sync.syncAll(1L, "device-123", "token", "2.0.0", this)
            assertEquals(listOf(provisional), remapRequests.map { it.localFolio })
            assertEquals("SINCRONIZADO", db.syncQueueDao().findById(create.id)?.status)
            assertTrue(repo.getRetryableSyncOps(1L).isEmpty())

            sync.syncAll(2L, "device-123", "other-token", "2.0.0", this)
            sync.syncAll(1L, "other-device", "other-token", "2.0.0", this)
            assertEquals(1, remapRequests.size)

            sync.syncAll(1L, "device-123", "token", "2.0.0", this)
            assertEquals(listOf(remapRequests.first(), remapRequests.first()), remapRequests)
            assertEquals(1, backend.requests.size)
            assertEquals(create.payloadJson, db.syncQueueDao().findById(create.id)?.payloadJson)
            val saved = repo.findDraftById(draft.id)!!
            assertEquals("INS-000001", saved.folio)
            assertEquals("SINCRONIZADO", saved.status)
            assertEquals(2, saved.serverVersion)
        } finally {
            db.close()
        }
    }

    @Test
    fun `una foto con todos sus chunks se ensambla al reintentar sin documentos en cola`() = runBlocking {
        val db = createTestDb()
        val documentId = UUID.randomUUID().toString()
        val evidenceId = UUID.randomUUID().toString()
        val uri = Uri.parse("content://media/evidencia-sin-operacion")
        try {
            val repo = createRepository(db)
            val draft = repo.saveDraftAndEnqueue(1L, "device-123", documentId, createValidRequest(documentId), "CREATE", 0)
            val backend = FullSequenceSyncApi()
            val retries = mutableListOf<Int>()
            val api = object : SyncApi by backend {
                override suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String) =
                    EvidenceStatusResponse(documentId, evidenceId, 1, listOf(0), emptyList(), complete = true)

                override suspend fun uploadEvidenceChunk(token: String, request: EvidenceChunkRequest): EvidenceChunkResponse {
                    assertEquals(evidenceId, request.evidenceId)
                    assertEquals(1, request.totalChunks)
                    assertEquals("AQ==", request.contentBase64)
                    retries += request.chunkIndex
                    return EvidenceChunkResponse(documentId, evidenceId, request.chunkIndex, true, true, 1, 1, true,
                        777L, serverVersion = 2)
                }
            }
            val sync = SyncRepository(database = db, api = api, inspectionRepository = repo, context = context)
            sync.syncAll(1L, "device-123", "token", "2.0.0", this)
            assertTrue(repo.getRetryableSyncOps(1L).isEmpty())
            val evidence = repo.addLocalEvidence(draft.id, evidenceId, "foto.jpg", "image/jpeg", 1,
                "hash", Instant.now().toString(), uri.toString())
            db.inspectionEvidenceLocalDao().updateStatus(
                evidence.id, "ERROR", null,
                "Illegal input: Fields are required for type with serial name 'cl.smfi.data.api.EvidenceChunkResponse'",
                Instant.now().toString(),
            )
            shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(byteArrayOf(1)))

            sync.syncAll(1L, "device-123", "token", "2.0.0", this)

            assertEquals("SUBIDO", db.inspectionEvidenceLocalDao().findById(evidence.id)?.status)
            assertEquals(777L, db.inspectionEvidenceLocalDao().findById(evidence.id)?.serverEvidenceId)
            assertEquals(2, repo.findDraftById(draft.id)?.serverVersion)
            assertEquals(listOf(0), retries)
            assertEquals(1, backend.requests.size)
        } finally {
            db.close()
        }
    }

    @Test
    fun recuperaElAcuseDeUnaFotoSinCopiaLocal() = runBlocking {
        val db = createTestDb()
        try {
            val repo = createRepository(db)
            val documentId = UUID.randomUUID().toString()
            val evidenceId = UUID.randomUUID().toString()
            val draft = repo.saveDraftAndEnqueue(1L, "device-123", documentId, createValidRequest(documentId), "CREATE", 0)
            val backend = FullSequenceSyncApi()
            val api = object : SyncApi by backend {
                override suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String, entityType: String) =
                    EvidenceStatusResponse(documentId, evidenceId, 0, emptyList(), emptyList(), complete = true,
                        serverEvidenceId = 777L, serverVersion = 2)

                override suspend fun uploadEvidenceChunk(token: String, request: EvidenceChunkRequest): EvidenceChunkResponse =
                    error("El recibo central permite recuperar la foto sin reenviarla.")
            }
            val sync = SyncRepository(database = db, api = api, inspectionRepository = repo, context = context)
            sync.syncAll(1L, "device-123", "token", "2.0.0", this)
            val photo = repo.addLocalEvidence(draft.id, evidenceId, "foto.jpg", "image/jpeg", 1,
                "a".repeat(64), Instant.now().toString(), "file:///archivo-ya-eliminado.jpg")
            sync.syncAll(1L, "device-123", "token", "2.0.0", this)
            val saved = db.inspectionEvidenceLocalDao().findById(photo.id)
            assertEquals("SUBIDO", saved?.status)
            assertEquals(777L, saved?.serverEvidenceId)
            assertEquals(2, repo.findDraftById(draft.id)?.serverVersion)
        } finally {
            db.close()
        }
    }

    private fun String.sha256(): String {
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(this.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

private interface TestSyncApi : SyncApi {
    override suspend fun reconcileFolio(
        token: String,
        request: cl.smfi.data.api.FolioReconcileRequest,
    ): cl.smfi.data.api.FolioReconcileResponse = error("Conciliación inesperada")
}

private class ConflictOnUpdateSyncApi : TestSyncApi {
    val requests = mutableListOf<SyncBatchRequest>()
    val inspections = mutableMapOf<String, LostCreateResponseSyncApi.ServerInspection>()
    private val receipts = mutableMapOf<String, SyncOperationResult>()

    override suspend fun submitBatch(token: String, request: SyncBatchRequest): SyncBatchResponse {
        requests += request
        val operation = request.operations.single()
        receipts[operation.operationId]?.let { receipt ->
            return SyncBatchResponse(listOf(receipt.copy(status = SyncStatus.ALREADY_APPLIED)), "2026-11-24T10:00:00Z")
        }
        val result = when (operation.action) {
            SyncAction.CREATE -> {
                check(!inspections.containsKey(operation.documentId))
                inspections[operation.documentId] = LostCreateResponseSyncApi.ServerInspection(operation.payload, 1, "INS-000001")
                SyncOperationResult(
                    operationId = operation.operationId,
                    status = SyncStatus.APPLIED,
                    serverVersion = 1,
                    documentId = operation.documentId,
                    folio = "INS-000001",
                    folioStatus = "DEFINITIVO",
                )
            }
            SyncAction.UPDATE -> {
                val current = inspections.getValue(operation.documentId)
                check(operation.baseVersion == current.version)
                SyncOperationResult(
                    operationId = operation.operationId,
                    status = SyncStatus.CONFLICT,
                    serverVersion = current.version + 1,
                    code = "VERSION_CONFLICT",
                    message = "La inspección fue modificada por otro usuario",
                    documentId = operation.documentId,
                    folio = current.folio,
                    folioStatus = "DEFINITIVO",
                )
            }
            else -> throw UnsupportedOperationException()
        }
        receipts[operation.operationId] = result
        return SyncBatchResponse(listOf(result), "2026-11-24T10:00:00Z")
    }

    override suspend fun uploadEvidenceChunk(token: String, request: EvidenceChunkRequest): EvidenceChunkResponse =
        throw UnsupportedOperationException()

    override suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String): EvidenceStatusResponse =
        throw UnsupportedOperationException()
}

private class RejectedCreateSyncApi : TestSyncApi {
    val requests = mutableListOf<SyncBatchRequest>()
    val inspections = mutableMapOf<String, LostCreateResponseSyncApi.ServerInspection>()
    private val receipts = mutableMapOf<String, SyncOperationResult>()

    override suspend fun submitBatch(token: String, request: SyncBatchRequest): SyncBatchResponse {
        requests += request
        val operation = request.operations.single()
        receipts[operation.operationId]?.let { receipt ->
            return SyncBatchResponse(listOf(receipt.copy(status = SyncStatus.ALREADY_APPLIED)), "2026-11-24T10:00:00Z")
        }
        val result = when (operation.action) {
            SyncAction.CREATE -> {
                SyncOperationResult(
                    operationId = operation.operationId,
                    status = SyncStatus.REJECTED,
                    serverVersion = null,
                    code = "VALIDATION_ERROR",
                    message = "Folio duplicado en servidor",
                    documentId = operation.documentId,
                    folio = null,
                    folioStatus = null,
                )
            }
            else -> throw UnsupportedOperationException()
        }
        receipts[operation.operationId] = result
        return SyncBatchResponse(listOf(result), "2026-11-24T10:00:00Z")
    }

    override suspend fun uploadEvidenceChunk(token: String, request: EvidenceChunkRequest): EvidenceChunkResponse =
        throw UnsupportedOperationException()

    override suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String): EvidenceStatusResponse =
        throw UnsupportedOperationException()
}

private class FullSequenceSyncApi : TestSyncApi {
    data class ServerInspection(val payload: String, val version: Int, val folio: String)

    val requests = mutableListOf<SyncBatchRequest>()
    val inspections = mutableMapOf<String, ServerInspection>()
    private val receipts = mutableMapOf<String, SyncOperationResult>()

    override suspend fun submitBatch(token: String, request: SyncBatchRequest): SyncBatchResponse {
        requests += request
        val operation = request.operations.single()
        receipts[operation.operationId]?.let { receipt ->
            return SyncBatchResponse(listOf(receipt.copy(status = SyncStatus.ALREADY_APPLIED)), "2026-11-24T10:00:00Z")
        }
        val result = when (operation.action) {
            SyncAction.CREATE -> {
                check(!inspections.containsKey(operation.documentId))
                inspections[operation.documentId] = ServerInspection(operation.payload, 1, "INS-000001")
                SyncOperationResult(
                    operationId = operation.operationId,
                    status = SyncStatus.APPLIED,
                    serverVersion = 1,
                    documentId = operation.documentId,
                    folio = "INS-000001",
                    folioStatus = "DEFINITIVO",
                )
            }
            SyncAction.UPDATE -> {
                val current = inspections.getValue(operation.documentId)
                check(operation.baseVersion == current.version)
                inspections[operation.documentId] = current.copy(payload = operation.payload, version = current.version + 1)
                SyncOperationResult(
                    operationId = operation.operationId,
                    status = SyncStatus.APPLIED,
                    serverVersion = current.version + 1,
                    documentId = operation.documentId,
                    folio = current.folio,
                    folioStatus = "DEFINITIVO",
                )
            }
            SyncAction.CLOSE -> {
                val current = inspections.getValue(operation.documentId)
                check(operation.baseVersion == current.version)
                inspections[operation.documentId] = current.copy(version = current.version + 1)
                SyncOperationResult(
                    operationId = operation.operationId,
                    status = SyncStatus.APPLIED,
                    serverVersion = current.version + 1,
                    documentId = operation.documentId,
                    folio = current.folio,
                    folioStatus = "DEFINITIVO",
                )
            }
            else -> throw UnsupportedOperationException()
        }
        receipts[operation.operationId] = result
        return SyncBatchResponse(listOf(result), "2026-11-24T10:00:00Z")
    }

    override suspend fun uploadEvidenceChunk(token: String, request: EvidenceChunkRequest): EvidenceChunkResponse =
        throw UnsupportedOperationException()

    override suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String): EvidenceStatusResponse =
        throw UnsupportedOperationException()
}

    @Test
    fun `UPDATE CONFLICT deja queue CONFLICTO con serverVersion fuera de EN_SINCRONIZACION payload local intacto`() = runBlocking {
        val db = createTestDb()
        val backend = ConflictOnUpdateSyncApi()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val documentId = UUID.randomUUID().toString()
        val request = createValidRequest(documentId)
        lateinit var draft: InspectionDraftEntity

        try {
            createSession(db)
            var repo = createRepository(db)
            draft = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = request, action = "CREATE", baseVersion = 0
            )
            db.inspectionDraftDao().updateVersion(draft.id, 1, 1, Instant.now().toString())

            val updatedRequest = request.copy(observations = "Updated observation")
            val draftUpdated = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = updatedRequest, action = "UPDATE", baseVersion = 1
            )
            val updateOp = db.syncQueueDao().findPendingUpdateByDocument(1L, documentId)!!
            val originalPayload = updateOp.payloadJson
            val originalChecksum = updateOp.payloadChecksum

            var sync = SyncRepository(db, backend, repo, json, { Instant.parse("2026-11-24T10:00:00Z") }, context)
            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)

            val conflictedOp = db.syncQueueDao().findById(updateOp.id)!!
            assertEquals("CONFLICTO", conflictedOp.status)
            assertEquals(2, conflictedOp.serverVersion)
            assertEquals("VERSION_CONFLICT", conflictedOp.errorCode)
            assertEquals("La inspección fue modificada por otro usuario", conflictedOp.errorMessage)
            assertNotEquals("EN_SINCRONIZACION", conflictedOp.status)

            assertEquals(originalPayload, conflictedOp.payloadJson)
            assertEquals(originalChecksum, conflictedOp.payloadChecksum)

            val localDraft = db.inspectionDraftDao().findById(draft.id)!!
            assertEquals("CONFLICTO", localDraft.status)
            assertEquals("La inspección fue modificada por otro usuario", localDraft.lastSyncError)
            val localPayload = json.decodeFromString<cl.smfi.data.api.InspectionRequest>(localDraft.payloadJson)
            assertEquals("Updated observation", localPayload.observations)

            backend.requests.clear()
            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)
            assertTrue(backend.requests.isEmpty())

            val failure = sync.failedOperation(1L, "device-123", documentId)!!
            assertEquals(updateOp.operationId, failure.operationId)
            assertNull(sync.failedOperation(2L, "device-123", documentId))
            assertNull(sync.failedOperation(1L, "device-otra", documentId))
            val unavailable = runCatching { sync.correctOperation(1L, "device-123", failure.operationId, localPayload) }
            assertTrue(unavailable.exceptionOrNull() is IllegalArgumentException)
            assertEquals("CONFLICTO", db.syncQueueDao().findById(updateOp.id)?.status)
            val server = request.copy(lugar = "Muelle actualizado", observations = "Edición de oficina")
            val corrected = sync.correctOperation(
                1L, "device-123", failure.operationId, localPayload,
                server = server,
                serverVersion = 3, base = request,
            )
            val previous = db.syncQueueDao().findById(updateOp.id)!!
            val replacement = db.syncQueueDao().findByOperationId(corrected.operationId, 1L)!!
            assertEquals("SUPERADO", previous.status)
            assertEquals(originalPayload, previous.payloadJson)
            assertEquals(originalChecksum, previous.payloadChecksum)
            assertEquals(1, previous.baseVersion)
            assertNotEquals(previous.operationId, replacement.operationId)
            assertEquals(3, replacement.baseVersion)
            assertEquals(server, repo.editBase(1L, documentId, replacement.operationId))
            assertNull(replacement.lastAttemptAt)
            val merged = json.decodeFromString<cl.smfi.data.api.InspectionRequest>(replacement.payloadJson)
            assertEquals("Updated observation", merged.observations)
            assertEquals("Muelle actualizado", merged.lugar)
            assertEquals("INSPECTION_CONFLICT_RESOLVED", db.auditLogDao().findByUser(1L).first { it.entityId == documentId }.eventType)
        } finally {
            db.close()
        }
    }

    @Test
    fun `REJECTED en CREATE deja estado terminal RECHAZADO no reintentable y UPDATE dependiente tambien RECHAZADO`() = runBlocking {
        val db = createTestDb()
        val backend = RejectedCreateSyncApi()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val documentId = UUID.randomUUID().toString()
        val request = createValidRequest(documentId)

        try {
            createSession(db)
            var repo = createRepository(db)
            val draft = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = request, action = "CREATE", baseVersion = 0
            )
            val createOp = db.syncQueueDao().findAllByUser(1L).single { it.action == "CREATE" }
            db.syncQueueDao().markError(createOp.id, Instant.now().toString(), "NETWORK_ERROR", "sin respuesta", Instant.now().toString())

            val updatedRequest = request.copy(observations = "Edicion posterior")
            repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = updatedRequest, action = "CREATE", baseVersion = 0
            )
            val updateOp = db.syncQueueDao().findPendingUpdateByDocument(1L, documentId)!!
            assertNull(updateOp.baseVersion)

            var sync = SyncRepository(db, backend, repo, json, { Instant.parse("2026-11-24T10:00:00Z") }, context)
            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)

            val rejectedCreate = db.syncQueueDao().findById(createOp.id)!!
            assertEquals("RECHAZADO", rejectedCreate.status)
            assertEquals("VALIDATION_ERROR", rejectedCreate.errorCode)
            assertEquals("Folio duplicado en servidor", rejectedCreate.errorMessage)
            assertNotEquals("EN_SINCRONIZACION", rejectedCreate.status)
            assertEquals("Folio duplicado en servidor", repo.findDraftById(draft.id)?.lastSyncError)

            val rejectedUpdate = db.syncQueueDao().findById(updateOp.id)!!
            assertEquals("RECHAZADO", rejectedUpdate.status)
            assertEquals("VALIDATION_ERROR", rejectedUpdate.errorCode)

            val retryable = repo.getRetryableSyncOps(1L)
            assertFalse(retryable.any { it.id == createOp.id })
            assertFalse(retryable.any { it.id == updateOp.id })

            backend.requests.clear()
            sync = SyncRepository(db, backend, repo, json, { Instant.parse("2026-11-24T10:00:00Z") }, context)
            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)
            assertTrue("No debe reenviar operaciones RECHAZADO", backend.requests.isEmpty())

            val corrected = updatedRequest.copy(lugar = "Muelle corregido")
            val draftAfter = sync.correctOperation(1L, "device-123", createOp.operationId, corrected)
            val correction = db.syncQueueDao().findByOperationId(draftAfter.operationId, 1L)!!
            assertEquals("CREATE", correction.action)
            assertEquals(0, correction.baseVersion)
            assertNotEquals(createOp.operationId, correction.operationId)
            assertEquals(corrected.lugar, json.decodeFromString<cl.smfi.data.api.InspectionRequest>(correction.payloadJson).lugar)
            assertEquals(createOp.payloadJson, db.syncQueueDao().findById(createOp.id)?.payloadJson)
            assertEquals("SUPERADO", db.syncQueueDao().findById(updateOp.id)?.status)
        } finally {
            db.close()
        }
    }

    @Test
    fun `reproduce un recibo v4 incierto sin enviar pendientes nuevos antes de corregir rechazo`() = runBlocking {
        val db = createTestDb()
        try {
            val repo = createRepository(db)
            val backend = FullSequenceSyncApi()
            val sync = SyncRepository(db, backend, repo, json, { Instant.parse("2026-11-24T10:00:00Z") }, context)
            val documentId = UUID.randomUUID().toString()
            val request = createValidRequest(documentId)
            val draft = repo.saveDraftAndEnqueue(1L, "device-123", documentId, request, "CREATE", 0)
            sync.syncAll(1L, "device-123", "token", "2.0.0", this)
            val current = checkNotNull(repo.findDraftById(draft.id))
            val edit = request.copy(folio = current.folio, observations = "Cambio sin recibo")
            val payload = json.encodeToString(edit)
            val rejected = repo.enqueueSyncOperation(1L, current.deviceId, documentId, UUID.randomUUID().toString(), "UPDATE", 1, payload)
            val unresolved = repo.enqueueSyncOperation(1L, current.deviceId, documentId, UUID.randomUUID().toString(), "UPDATE", 1, payload)
            val neverSent = repo.enqueueSyncOperation(1L, current.deviceId, documentId, UUID.randomUUID().toString(), "UPDATE", 1, payload)
            repo.markRejected(rejected.id, "VALIDATION_ERROR", "Corrige el envío")
            repo.markError(unresolved.id, "NETWORK_ERROR", "Sin respuesta")
            backend.requests.clear()

            sync.syncAll(1L, "device-123", "token", "2.0.0", this)

            val replay = backend.requests.single().operations.single()
            assertEquals(unresolved.operationId, replay.operationId)
            assertEquals(unresolved.baseVersion, replay.baseVersion)
            assertEquals(unresolved.payloadJson, replay.payload)
            assertEquals(unresolved.payloadChecksum, replay.checksum)
            assertEquals("RECHAZADO", db.syncQueueDao().findById(rejected.id)?.status)
            assertEquals("SINCRONIZADO", db.syncQueueDao().findById(unresolved.id)?.status)
            assertNull(db.syncQueueDao().findById(neverSent.id)?.lastAttemptAt)
        } finally {
            db.close()
        }
    }

    @Test
    fun `secuencia CREATE v1 UPDATE v2 CLOSE v3 orden exacto operationIds distintos baseVersions correctos una sola inspeccion payload final`() = runBlocking {
        val db = createTestDb()
        val backend = FullSequenceSyncApi()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val documentId = UUID.randomUUID().toString()
        val signature = "135,275;248,365;382,166|504,455;702,230"
        val request = createValidRequest(documentId).copy(signature = signature)

        try {
            createSession(db)
            var repo = createRepository(db)

            val draft1 = repo.saveDraftAndEnqueue(
                userId = 1L, deviceId = "device-123", documentId = documentId,
                request = request, action = "CREATE", baseVersion = 0
            )
            val createOp = db.syncQueueDao().findAllByUser(1L).single { it.action == "CREATE" }
            val createOpId = createOp.operationId

            db.syncQueueDao().markError(createOp.id, Instant.now().toString(), "NETWORK_ERROR", "sin respuesta", Instant.now().toString())
            val updatedRequest = request.copy(observations = "Observación actualizada")
            assertTrue(repo.markReadyAndEnqueueCreate(draft1.id, updatedRequest))
            val updateOp = db.syncQueueDao().findPendingUpdateByDocument(1L, documentId)!!
            val updateOpId = updateOp.operationId
            assertNull(updateOp.baseVersion)

            repo.addLocalEvidence(
                draft1.id, UUID.randomUUID().toString(), "foto.jpg", "image/jpeg",
                50000, "sha256-foto", Instant.now().toString(), "content://media/1"
            )
            val closeRequest = updatedRequest.copy(observations = "Cierre final")
            repo.queueClose(1L, draft1.id, closeRequest)
            val closeOp = db.syncQueueDao().findPendingCloseByDocument(1L, documentId)!!
            val closeOpId = closeOp.operationId
            assertNull(closeOp.baseVersion)

            assertFalse(createOpId == updateOpId)
            assertFalse(updateOpId == closeOpId)
            assertFalse(createOpId == closeOpId)

            val evidence = db.inspectionEvidenceLocalDao().findByDraftId(draft1.id).single()
            db.inspectionEvidenceLocalDao().updateStatus(
                evidence.id, "SUBIDO", 777L, "0", Instant.now().toString()
            )
            var sync = SyncRepository(db, backend, repo, json, { Instant.parse("2026-11-24T10:00:00Z") }, context)
            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)

            assertEquals(3, backend.requests.size)
            val reqCreate = backend.requests[0].operations.single()
            val reqUpdate = backend.requests[1].operations.single()
            val reqClose = backend.requests[2].operations.single()

            assertEquals(SyncAction.CREATE, reqCreate.action)
            assertEquals(SyncAction.UPDATE, reqUpdate.action)
            assertEquals(SyncAction.CLOSE, reqClose.action)

            assertEquals(0, reqCreate.baseVersion)
            assertEquals(1, reqUpdate.baseVersion)
            assertEquals(2, reqClose.baseVersion)

            assertEquals(createOpId, reqCreate.operationId)
            assertEquals(updateOpId, reqUpdate.operationId)
            assertEquals(closeOpId, reqClose.operationId)

            assertEquals(1, backend.inspections.size)
            val serverInspection = backend.inspections.getValue(documentId)
            assertEquals(3, serverInspection.version)
            assertEquals("INS-000001", serverInspection.folio)

            val finalPayload = json.decodeFromString<cl.smfi.data.api.InspectionRequest>(serverInspection.payload)
            assertEquals("Cierre final", finalPayload.observations)
            assertEquals(signature, finalPayload.signature)

            val localDraft = db.inspectionDraftDao().findById(draft1.id)!!
            assertEquals("CERRADA", localDraft.status)
            assertEquals(3, localDraft.serverVersion)
            assertEquals("INS-000001", localDraft.folio)
            assertEquals("DEFINITIVO", localDraft.folioStatus)

            val allOps = db.syncQueueDao().findAllByUser(1L)
            assertTrue(allOps.all { it.status == "SINCRONIZADO" })
        } finally {
            db.close()
        }
    }

    @Test
    fun `evidencia mayor a 256 KiB se corta en chunk 1 y reanuda antes de CLOSE`() = runBlocking {
        val db = createTestDb()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val documentId = UUID.randomUUID().toString()
        val evidenceId = UUID.randomUUID().toString()
        val request = createValidRequest(documentId).copy(signature = "firma-final")

        try {
            createSession(db)
            val repo = createRepository(db)

            val draft = repo.createDraft(
                userId = 1L,
                deviceId = "device-123",
                request = request,
                folio = "PROV-$documentId",
            )
            val bytes = ByteArray(300 * 1024) { (it % 251).toByte() }
            val contentUri = Uri.parse("content://media/evidencia-300k")
            shadowOf(context.contentResolver).registerInputStream(contentUri, ByteArrayInputStream(bytes))
            repo.addLocalEvidence(
                draftId = draft.id,
                evidenceId = evidenceId,
                fileName = "foto300k.jpg",
                contentType = "image/jpeg",
                sizeBytes = bytes.size,
                sha256 = "sha256-300k",
                capturedAt = Instant.now().toString(),
                contentUri = contentUri.toString(),
            )
            repo.queueClose(1L, draft.id, request.copy(observations = "Cierre con evidencia"))

            val calls = mutableListOf<String>()
            val uploadedIndices = mutableListOf<Int>()
            val receivedChunksServer = mutableSetOf<Int>()
            var failChunk1 = true

            val backend = object : TestSyncApi {
                override suspend fun submitBatch(token: String, request: SyncBatchRequest): SyncBatchResponse {
                    val operation = request.operations.single()
                    calls.add("DOC:${operation.action}")
                    if (operation.action == SyncAction.CREATE) {
                        assertEquals("Cierre con evidencia", json.decodeFromString<cl.smfi.data.api.InspectionRequest>(operation.payload).observations)
                    } else {
                        assertEquals(2, operation.baseVersion)
                    }
                    val result = SyncOperationResult(
                        operationId = operation.operationId,
                        status = SyncStatus.APPLIED,
                        serverVersion = if (operation.action == SyncAction.CREATE) 1 else 3,
                        documentId = operation.documentId,
                        folio = "F-900",
                        folioStatus = "DEFINITIVO",
                    )
                    return SyncBatchResponse(listOf(result), "2026-11-24T10:00:00Z")
                }

                override suspend fun getEvidenceStatus(
                    token: String,
                    documentId: String,
                    evidenceId: String,
                ): EvidenceStatusResponse {
                    if (receivedChunksServer.isEmpty()) {
                        return EvidenceStatusResponse(documentId, evidenceId, 0, emptyList(), emptyList(), complete = false)
                    }
                    val missing = listOf(0, 1).filter { it !in receivedChunksServer }
                    return EvidenceStatusResponse(
                        documentId = documentId,
                        evidenceId = evidenceId,
                        totalChunks = 2,
                        received = receivedChunksServer.sorted(),
                        missing = missing,
                        complete = receivedChunksServer.size == 2,
                        serverEvidenceId = if (receivedChunksServer.size == 2) 777L else null,
                        serverVersion = if (receivedChunksServer.size == 2) 2 else null,
                    )
                }

                override suspend fun uploadEvidenceChunk(
                    token: String,
                    request: EvidenceChunkRequest,
                ): EvidenceChunkResponse {
                    calls.add("CHUNK:${request.chunkIndex}")
                    uploadedIndices.add(request.chunkIndex)
                    val decoded = android.util.Base64.decode(request.contentBase64, android.util.Base64.NO_WRAP)
                    assertTrue(decoded.size <= SyncRepository.CHUNK_SIZE)
                    assertTrue(request.contentBase64.length + 500 <= SyncRepository.MAX_REQUEST_BYTES)

                    if (request.chunkIndex == 1 && failChunk1) {
                        throw java.io.IOException("Corte de red en chunk 1")
                    }
                    receivedChunksServer.add(request.chunkIndex)
                    val complete = receivedChunksServer.size == 2
                    return EvidenceChunkResponse(
                        documentId = request.documentId,
                        evidenceId = request.evidenceId,
                        chunkIndex = request.chunkIndex,
                        received = true,
                        replay = false,
                        receivedChunks = receivedChunksServer.size,
                        totalChunks = request.totalChunks,
                        complete = complete,
                        serverEvidenceId = if (complete) 777L else null,
                        serverVersion = if (complete) 2 else null,
                    )
                }
            }

            val sync1 = SyncRepository(db, backend, repo, json, { Instant.parse("2026-11-24T10:00:00Z") }, context)
            sync1.syncAll(1L, "device-123", "token-1", "2.0.0", scope)

            val midEvidence = db.inspectionEvidenceLocalDao().findByDraftId(draft.id).single()
            assertEquals("PENDIENTE", midEvidence.status)
            assertEquals("0", midEvidence.uploadedChunks)
            assertNull(midEvidence.serverEvidenceId)
            val closeMid = db.syncQueueDao().findPendingCloseByDocument(1L, documentId)!!
            assertEquals("PENDIENTE", closeMid.status)
            assertEquals(listOf("DOC:CREATE", "CHUNK:0", "CHUNK:1"), calls)

            db.inspectionEvidenceLocalDao().updateStatus(
                midEvidence.id, "ERROR_REINTENTABLE", null, "0", Instant.now().toString()
            )
            failChunk1 = false
            shadowOf(context.contentResolver).registerInputStream(contentUri, ByteArrayInputStream(bytes))
            sync1.syncAll(1L, "device-123", "token-1", "2.0.0", scope)

            val finalEvidence = db.inspectionEvidenceLocalDao().findByDraftId(draft.id).single()
            assertEquals("SUBIDO", finalEvidence.status)
            assertEquals(777L, finalEvidence.serverEvidenceId)
            assertEquals(listOf("DOC:CREATE", "CHUNK:0", "CHUNK:1", "CHUNK:1", "DOC:CLOSE"), calls)
            assertEquals(listOf(0, 1, 1), uploadedIndices)
            assertTrue(db.syncQueueDao().findAllByUser(1L).all { it.status == "SINCRONIZADO" })
            assertEquals(3, repo.findDraftById(draft.id)?.serverVersion)
        } finally {
            db.close()
        }
    }

    @Test
    fun `auditoria offline reintenta eventIds tras respuesta perdida y consolida una vez`() = runBlocking {
        val db = createTestDb()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val auditDao = db.auditLogDao()
        val auditApi = object : AuditApi {
            val calls = mutableListOf<List<String>>()
            val stored = mutableMapOf<String, OfflineAuditEvent>()
            var deviceIdSeen = ""
            var appVersionSeen = ""
            var loseFirstResponse = true
            var confirmedCount = 2
            var expiredEventId: String? = null

            override suspend fun query(token: String, from: String?, to: String?, userId: String?, action: String?, module: String?, result: String?, objectRef: String?, ascending: Boolean, page: Int, snapshot: Long?) = throw UnsupportedOperationException()
            override suspend fun getEvent(token: String, eventId: Long) = throw UnsupportedOperationException()

            override suspend fun submitOfflineEvents(token: String, deviceId: String, appVersion: String, events: List<OfflineAuditEvent>): OfflineAuditEventsResponse {
                deviceIdSeen = deviceId
                appVersionSeen = appVersion
                calls += events.map { it.eventId }
                val expired = events.indexOfFirst { it.eventId == expiredEventId }
                if (expired >= 0) throw ApiFailure("VALIDATION_ERROR", "Evento fuera de retención", mapOf("index" to expired.toString()))
                events.forEach { stored.putIfAbsent(it.eventId, it) }
                if (loseFirstResponse) {
                    loseFirstResponse = false
                    throw IOException("respuesta perdida")
                }
                return OfflineAuditEventsResponse(
                    results = events.take(confirmedCount).map {
                        OfflineAuditEventResult(it.eventId, OfflineAuditEventStatus.CONSOLIDATED, 9000L)
                    },
                    serverTime = "2026-11-24T10:00:00.000Z",
                )
            }
        }

        try {
            createSession(db)
            val firstId = UUID.randomUUID().toString()
            val secondId = UUID.randomUUID().toString()
            listOf(firstId, secondId).forEachIndexed { index, eventId ->
                auditDao.insert(AuditLogEntity(
                    eventId = eventId,
                    userId = 1L,
                    deviceId = "device-123",
                    eventType = if (index == 0) "SYNC_SUCCESS" else "SYNC_ERROR",
                    entityType = "INSPECCION",
                    entityId = UUID.randomUUID().toString(),
                    detailsJson = null,
                    timestamp = "2026-11-24T10:00:0${index}Z",
                ))
            }
            val repo = createRepository(db)
            val sync = SyncRepository(
                db, LostCreateResponseSyncApi(), repo, json,
                { Instant.parse("2026-11-24T10:00:00Z") }, context, auditApi,
            )

            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)
            assertEquals(2, auditApi.stored.size)
            assertEquals(2, auditDao.findUnsynced(1L).size)
            assertEquals(listOf(firstId, secondId), auditApi.calls.first())

            auditApi.confirmedCount = 1
            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)
            assertEquals(2, auditApi.stored.size)
            assertEquals(listOf(secondId), auditDao.findUnsynced(1L).map { it.eventId })
            assertEquals("device-123", auditApi.deviceIdSeen)
            assertEquals("2.0.0", auditApi.appVersionSeen)
            assertEquals("INSPECTION_UPDATED", auditApi.stored.getValue(firstId).action)
            assertEquals("INSPECCIONES", auditApi.stored.getValue(firstId).module)
            assertEquals("FAILURE", auditApi.stored.getValue(secondId).result)

            auditApi.confirmedCount = 2
            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)
            assertTrue(auditDao.findUnsynced(1L).isEmpty())
            assertEquals(listOf(secondId), auditApi.calls[2])

            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)
            assertEquals(3, auditApi.calls.size)

            val expired = UUID.randomUUID().toString()
            val valid = UUID.randomUUID().toString()
            auditApi.expiredEventId = expired
            for ((id, date) in listOf(expired to "2026-10-01T10:00:00Z", valid to "2026-11-24T10:00:11Z")) {
                auditDao.insert(AuditLogEntity(eventId = id, userId = 1L, deviceId = "device-123",
                    eventType = "INSPECTION_VIEWED", entityType = "INSPECCION", entityId = null, detailsJson = null, timestamp = date))
            }
            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)
            assertEquals(listOf(listOf(expired, valid), listOf(valid)), auditApi.calls.takeLast(2))
            assertEquals(listOf(expired), auditDao.findUnsynced(1L).map { it.eventId })
            assertTrue(valid in auditApi.stored)
        } finally {
            db.close()
        }
    }

    @Test
    fun `borrar borrador elimina cola y evidencia sin dejar operaciones huerfanas`() = runBlocking {
        val db = createTestDb()
        try {
            createSession(db)
            val repo = createRepository(db)
            val documentId = UUID.randomUUID().toString()
            val draft = repo.saveDraftAndEnqueue(
                1L, "device-123", documentId, createValidRequest(documentId), "CREATE", 0
            )
            repo.addLocalEvidence(
                draft.id, UUID.randomUUID().toString(), "f.jpg", "image/jpeg",
                1000, "sha", Instant.now().toString(), "content://media/1"
            )
            assertEquals(1, db.syncQueueDao().findAllByUser(1L).size)

            repo.deleteDraft(draft.id)

            assertTrue(db.syncQueueDao().findAllByUser(1L).isEmpty())
            assertTrue(db.inspectionEvidenceLocalDao().findByDraftId(draft.id).isEmpty())
            assertNull(db.inspectionDraftDao().findById(draft.id))
        } finally {
            db.close()
        }
    }

    @Test
    fun `evidencia con error permanente no se reintenta y CLOSE queda retenido`() = runBlocking {
        val db = createTestDb()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            createSession(db)
            val repo = createRepository(db)
            val documentId = UUID.randomUUID().toString()
            val request = createValidRequest(documentId).copy(signature = "firma")
            val draft = repo.saveDraftAndEnqueue(1L, "device-123", documentId, request, "CREATE", 0)
            val createOp = db.syncQueueDao().findAllByUser(1L).single()
            db.syncQueueDao().markSynced(createOp.id, Instant.now().toString(), 1, "INS-1", "DEFINITIVO")
            db.inspectionDraftDao().updateVersion(draft.id, 1, 1, Instant.now().toString())
            repo.addLocalEvidence(
                draft.id, UUID.randomUUID().toString(), "mala.txt", "text/plain",
                10, "sha", Instant.now().toString(), "content://media/invalida"
            )
            val evidence = db.inspectionEvidenceLocalDao().findByDraftId(draft.id).single()
            db.inspectionEvidenceLocalDao().updateStatus(evidence.id, "ERROR", null, "INVALID_CONTENT_TYPE", Instant.now().toString())
            repo.saveDraftAndEnqueue(1L, "device-123", documentId, request, "CLOSE", 1)
            val closeOp = db.syncQueueDao().findPendingCloseByDocument(1L, documentId)!!

            var networkCalls = 0
            val backend = object : TestSyncApi {
                override suspend fun submitBatch(token: String, request: SyncBatchRequest): SyncBatchResponse {
                    networkCalls++
                    throw AssertionError("CLOSE no debe enviarse con evidencia ERROR permanente")
                }
                override suspend fun uploadEvidenceChunk(token: String, request: EvidenceChunkRequest): EvidenceChunkResponse {
                    networkCalls++
                    throw AssertionError("Evidencia ERROR permanente no debe reintentarse")
                }
                override suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String): EvidenceStatusResponse {
                    networkCalls++
                    throw AssertionError("Evidencia ERROR permanente no debe consultar estado")
                }
            }
            val sync = SyncRepository(db, backend, repo, json, { Instant.parse("2026-11-24T10:00:00Z") }, context)
            sync.syncAll(1L, "device-123", "token", "2.0.0", scope)

            assertEquals(0, networkCalls)
            assertEquals("ERROR", db.inspectionEvidenceLocalDao().findById(evidence.id)!!.status)
            assertEquals("PENDIENTE", db.syncQueueDao().findById(closeOp.id)!!.status)
        } finally {
            db.close()
        }
    }
}
