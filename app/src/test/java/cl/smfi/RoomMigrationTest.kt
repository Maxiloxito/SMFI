package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.db.InspectionDraftEntity
import cl.smfi.data.db.InspectionEvidenceLocalEntity
import cl.smfi.data.db.LocalSessionEntity
import cl.smfi.data.db.LocalSernaPassEntity
import cl.smfi.data.db.PendingRevocationEntity
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.db.SyncQueueEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class RoomMigrationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun createTestDb(): SmfiDatabase {
        return Room.inMemoryDatabaseBuilder(context, SmfiDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @Test
    fun `cerrar sesion con pendientes los conserva`() = runBlocking {
        val db = createTestDb()

        try {
            val sessionDao = db.sessionDao()
            val draftDao = db.inspectionDraftDao()
            val evidenceDao = db.inspectionEvidenceLocalDao()
            val syncDao = db.syncQueueDao()

            val now = Instant.now().toString()
            val session = LocalSessionEntity(
                tokenEncrypted = "encrypted-token",
                userId = 1L,
                username = "fiscalizador1",
                fullName = "Juan Pérez",
                role = "FISCALIZADOR",
                deviceId = "device-123",
                createdAt = now,
                expiresAt = Instant.now().plusSeconds(86400).toString(),
                absoluteExpiresAt = Instant.now().plusSeconds(604800).toString(),
                lastRenewedAt = now,
                rememberMe = true
            )
            sessionDao.upsert(session)

            val documentId = UUID.randomUUID().toString()
            val draft = InspectionDraftEntity(
                documentId = documentId,
                operationId = UUID.randomUUID().toString(),
                userId = 1L,
                deviceId = "device-123",
                folio = "PROV-$documentId",
                folioStatus = "PROVISIONAL",
                documentType = "INSPECCION",
                status = "BORRADOR",
                version = 1,
                payloadJson = "{}",
                payloadChecksum = "checksum",
                createdAt = now,
                updatedAt = now
            )
            val draftId = draftDao.insert(draft)

            val evidence = InspectionEvidenceLocalEntity(
                draftId = draftId,
                evidenceId = UUID.randomUUID().toString(),
                fileName = "foto.jpg",
                contentType = "image/jpeg",
                sizeBytes = 50000,
                sha256 = "sha256",
                capturedAt = now,
                contentUri = "content://media/1",
                status = "PENDIENTE",
                chunkIndex = 0,
                totalChunks = 1,
                uploadedChunks = "[]",
                createdAt = now,
                updatedAt = now
            )
            evidenceDao.insert(evidence)

            val syncOp = SyncQueueEntity(
                operationId = UUID.randomUUID().toString(),
                documentId = documentId,
                userId = 1L,
                deviceId = "device-123",
                entityType = "INSPECCION",
                action = "CREATE",
                baseVersion = 1,
                payloadJson = "{}",
                payloadChecksum = "checksum",
                status = "PENDIENTE",
                createdAt = now,
                updatedAt = now,
                retries = 0
            )
            syncDao.insert(syncOp)

            sessionDao.clear()

            val remainingDrafts = draftDao.findAllByUser(1L)
            assertEquals("Borradores deben conservarse tras cerrar sesión", 1, remainingDrafts.size)

            val remainingEvidences = evidenceDao.findByDraftId(draftId)
            assertEquals("Evidencias deben conservarse tras cerrar sesión", 1, remainingEvidences.size)

            val remainingOps = syncDao.findAllByUser(1L)
            assertEquals("Cola sync debe conservarse tras cerrar sesión", 1, remainingOps.size)

            val sessionAfter = sessionDao.current()
            assertNull("Sesión debe estar vacía tras forgetSession", sessionAfter)

        } finally {
            db.close()
        }
    }

    @Test
    fun `mismo usuario recupera sus pendientes al volver a entrar`() = runBlocking {
        val db = createTestDb()

        try {
            val sessionDao = db.sessionDao()
            val draftDao = db.inspectionDraftDao()
            val evidenceDao = db.inspectionEvidenceLocalDao()
            val syncDao = db.syncQueueDao()

            val now = Instant.now().toString()
            val documentId = UUID.randomUUID().toString()

            val session1 = LocalSessionEntity(
                tokenEncrypted = "token-1",
                userId = 1L,
                username = "fiscalizador1",
                fullName = "Juan Pérez",
                role = "FISCALIZADOR",
                deviceId = "device-123",
                createdAt = now,
                expiresAt = Instant.now().plusSeconds(86400).toString(),
                absoluteExpiresAt = Instant.now().plusSeconds(604800).toString(),
                lastRenewedAt = now,
                rememberMe = true
            )
            sessionDao.upsert(session1)

            val draft = InspectionDraftEntity(
                documentId = documentId,
                operationId = UUID.randomUUID().toString(),
                userId = 1L,
                deviceId = "device-123",
                folio = "PROV-$documentId",
                folioStatus = "PROVISIONAL",
                documentType = "INSPECCION",
                status = "LISTO_PARA_SINCRONIZAR",
                version = 1,
                payloadJson = "{}",
                payloadChecksum = "checksum",
                createdAt = now,
                updatedAt = now
            )
            val draftId = draftDao.insert(draft)

            val evidence = InspectionEvidenceLocalEntity(
                draftId = draftId,
                evidenceId = UUID.randomUUID().toString(),
                fileName = "foto.jpg",
                contentType = "image/jpeg",
                sizeBytes = 50000,
                sha256 = "sha256",
                capturedAt = now,
                contentUri = "content://media/1",
                status = "PENDIENTE",
                chunkIndex = 0,
                totalChunks = 1,
                uploadedChunks = "[]",
                createdAt = now,
                updatedAt = now
            )
            evidenceDao.insert(evidence)

            val syncOp = SyncQueueEntity(
                operationId = UUID.randomUUID().toString(),
                documentId = documentId,
                userId = 1L,
                deviceId = "device-123",
                entityType = "INSPECCION",
                action = "CREATE",
                baseVersion = 0,
                payloadJson = "{}",
                payloadChecksum = "checksum",
                status = "PENDIENTE",
                createdAt = now,
                updatedAt = now,
                retries = 0
            )
            syncDao.insert(syncOp)

            sessionDao.clear()

            val session1Again = LocalSessionEntity(
                tokenEncrypted = "token-1-new",
                userId = 1L,
                username = "fiscalizador1",
                fullName = "Juan Pérez",
                role = "FISCALIZADOR",
                deviceId = "device-123",
                createdAt = now,
                expiresAt = Instant.now().plusSeconds(86400).toString(),
                absoluteExpiresAt = Instant.now().plusSeconds(604800).toString(),
                lastRenewedAt = now,
                rememberMe = true
            )
            sessionDao.upsert(session1Again)

            val drafts = draftDao.findAllByUser(1L)
            assertEquals("Usuario 1 debe ver su borrador", 1, drafts.size)
            assertEquals(documentId, drafts[0].documentId)

            val evidences = evidenceDao.findByDraftId(draftId)
            assertEquals("Usuario 1 debe ver su evidencia", 1, evidences.size)

            val ops = syncDao.findAllByUser(1L)
            assertEquals("Usuario 1 debe ver su operación en cola", 1, ops.size)

        } finally {
            db.close()
        }
    }

    @Test
    fun `segunda cuenta no ve ni modifica datos del primer usuario`() = runBlocking {
        val db = createTestDb()

        try {
            val sessionDao = db.sessionDao()
            val draftDao = db.inspectionDraftDao()
            val evidenceDao = db.inspectionEvidenceLocalDao()
            val syncDao = db.syncQueueDao()

            val now = Instant.now().toString()
            val documentId = UUID.randomUUID().toString()

            val session1 = LocalSessionEntity(
                tokenEncrypted = "token-1",
                userId = 1L,
                username = "fiscalizador1",
                fullName = "Juan Pérez",
                role = "FISCALIZADOR",
                deviceId = "device-123",
                createdAt = now,
                expiresAt = Instant.now().plusSeconds(86400).toString(),
                absoluteExpiresAt = Instant.now().plusSeconds(604800).toString(),
                lastRenewedAt = now,
                rememberMe = true
            )
            sessionDao.upsert(session1)

            val draft = InspectionDraftEntity(
                documentId = documentId,
                operationId = UUID.randomUUID().toString(),
                userId = 1L,
                deviceId = "device-123",
                folio = "PROV-$documentId",
                folioStatus = "PROVISIONAL",
                documentType = "INSPECCION",
                status = "BORRADOR",
                version = 1,
                payloadJson = "{}",
                payloadChecksum = "checksum",
                createdAt = now,
                updatedAt = now
            )
            val draftId = draftDao.insert(draft)

            val evidence = InspectionEvidenceLocalEntity(
                draftId = draftId,
                evidenceId = UUID.randomUUID().toString(),
                fileName = "foto.jpg",
                contentType = "image/jpeg",
                sizeBytes = 50000,
                sha256 = "sha256",
                capturedAt = now,
                contentUri = "content://media/1",
                status = "PENDIENTE",
                chunkIndex = 0,
                totalChunks = 1,
                uploadedChunks = "[]",
                createdAt = now,
                updatedAt = now
            )
            evidenceDao.insert(evidence)

            val syncOp = SyncQueueEntity(
                operationId = UUID.randomUUID().toString(),
                documentId = documentId,
                userId = 1L,
                deviceId = "device-123",
                entityType = "INSPECCION",
                action = "CREATE",
                baseVersion = 1,
                payloadJson = "{}",
                payloadChecksum = "checksum",
                status = "PENDIENTE",
                createdAt = now,
                updatedAt = now,
                retries = 0
            )
            syncDao.insert(syncOp)

            sessionDao.clear()

            val session2 = LocalSessionEntity(
                tokenEncrypted = "token-2",
                userId = 2L,
                username = "fiscalizador2",
                fullName = "María González",
                role = "FISCALIZADOR",
                deviceId = "device-123",
                createdAt = now,
                expiresAt = Instant.now().plusSeconds(86400).toString(),
                absoluteExpiresAt = Instant.now().plusSeconds(604800).toString(),
                lastRenewedAt = now,
                rememberMe = true
            )
            sessionDao.upsert(session2)

            val draftsUser2 = draftDao.findAllByUser(2L)
            assertEquals("Usuario 2 no debe ver borradores del usuario 1", 0, draftsUser2.size)
            assertEquals(0, syncDao.findAllByUser(2L).size)
            assertEquals(0, evidenceDao.findGalleryByUser(2L).size)

            val allDrafts = draftDao.findAllByUser(1L)
            assertEquals("La cuenta original conserva el borrador", 1, allDrafts.size)

            val allEvidences = evidenceDao.findByDraftId(draftId)
            assertEquals("La cuenta original conserva la foto", 1, allEvidences.size)

            val allOps = syncDao.findAllByUser(1L)
            assertEquals("La cuenta original conserva la cola", 1, allOps.size)

            val documentId2 = UUID.randomUUID().toString()
            val draft2 = InspectionDraftEntity(
                documentId = documentId2,
                operationId = UUID.randomUUID().toString(),
                userId = 2L,
                deviceId = "device-123",
                folio = "PROV-$documentId2",
                folioStatus = "PROVISIONAL",
                documentType = "INSPECCION",
                status = "BORRADOR",
                version = 1,
                payloadJson = "{}",
                payloadChecksum = "checksum",
                createdAt = now,
                updatedAt = now
            )
            val draftId2 = draftDao.insert(draft2)

            val draftsUser2Own = draftDao.findAllByUser(2L)
            assertEquals("Usuario 2 debe ver solo su borrador", 1, draftsUser2Own.size)
            assertEquals(documentId2, draftsUser2Own[0].documentId)

        } finally {
            db.close()
        }
    }

    @Test
    fun `renovacion token conserva pendientes`() = runBlocking {
        val db = createTestDb()

        try {
            val sessionDao = db.sessionDao()
            val draftDao = db.inspectionDraftDao()
            val evidenceDao = db.inspectionEvidenceLocalDao()
            val syncDao = db.syncQueueDao()

            val now = Instant.now().toString()
            val documentId = UUID.randomUUID().toString()

            val session = LocalSessionEntity(
                tokenEncrypted = "token-old",
                userId = 1L,
                username = "fiscalizador1",
                fullName = "Juan Pérez",
                role = "FISCALIZADOR",
                deviceId = "device-123",
                createdAt = now,
                expiresAt = Instant.now().plusSeconds(3600).toString(),
                absoluteExpiresAt = Instant.now().plusSeconds(604800).toString(),
                lastRenewedAt = now,
                rememberMe = true
            )
            sessionDao.upsert(session)

            val draft = InspectionDraftEntity(
                documentId = documentId,
                operationId = UUID.randomUUID().toString(),
                userId = 1L,
                deviceId = "device-123",
                folio = "PROV-$documentId",
                folioStatus = "PROVISIONAL",
                documentType = "INSPECCION",
                status = "LISTO_PARA_SINCRONIZAR",
                version = 1,
                payloadJson = "{}",
                payloadChecksum = "checksum",
                createdAt = now,
                updatedAt = now
            )
            val draftId = draftDao.insert(draft)

            val evidence = InspectionEvidenceLocalEntity(
                draftId = draftId,
                evidenceId = UUID.randomUUID().toString(),
                fileName = "foto.jpg",
                contentType = "image/jpeg",
                sizeBytes = 50000,
                sha256 = "sha256",
                capturedAt = now,
                contentUri = "content://media/1",
                status = "PENDIENTE",
                chunkIndex = 0,
                totalChunks = 1,
                uploadedChunks = "[]",
                createdAt = now,
                updatedAt = now
            )
            evidenceDao.insert(evidence)

            val syncOp = SyncQueueEntity(
                operationId = UUID.randomUUID().toString(),
                documentId = documentId,
                userId = 1L,
                deviceId = "device-123",
                entityType = "INSPECCION",
                action = "UPDATE",
                baseVersion = 1,
                payloadJson = "{}",
                payloadChecksum = "checksum",
                status = "PENDIENTE",
                createdAt = now,
                updatedAt = now,
                retries = 0
            )
            syncDao.insert(syncOp)

            val renewedSession = LocalSessionEntity(
                tokenEncrypted = "token-new-renewed",
                userId = 1L,
                username = "fiscalizador1",
                fullName = "Juan Pérez",
                role = "FISCALIZADOR",
                deviceId = "device-123",
                createdAt = now,
                expiresAt = Instant.now().plusSeconds(86400).toString(),
                absoluteExpiresAt = Instant.now().plusSeconds(604800).toString(),
                lastRenewedAt = Instant.now().toString(),
                rememberMe = true
            )
            sessionDao.upsert(renewedSession)

            val drafts = draftDao.findAllByUser(1L)
            assertEquals("Borradores conservados tras renovación", 1, drafts.size)

            val evidences = evidenceDao.findByDraftId(draftId)
            assertEquals("Evidencias conservadas tras renovación", 1, evidences.size)

            val ops = syncDao.findAllByUser(1L)
            assertEquals("Cola sync conservada tras renovación", 1, ops.size)

        } finally {
            db.close()
        }
    }

    @Test
    fun `desbloqueo serna pass sin red conserva pendientes`() = runBlocking {
        val db = createTestDb()

        try {
            val sessionDao = db.sessionDao()
            val draftDao = db.inspectionDraftDao()
            val evidenceDao = db.inspectionEvidenceLocalDao()
            val syncDao = db.syncQueueDao()

            val now = Instant.now().toString()
            val documentId = UUID.randomUUID().toString()

            val session = LocalSessionEntity(
                tokenEncrypted = "encrypted-token",
                userId = 1L,
                username = "fiscalizador1",
                fullName = "Juan Pérez",
                role = "FISCALIZADOR",
                deviceId = "device-123",
                createdAt = now,
                expiresAt = Instant.now().plusSeconds(86400).toString(),
                absoluteExpiresAt = Instant.now().plusSeconds(604800).toString(),
                lastRenewedAt = now,
                rememberMe = true,
                locked = true
            )
            sessionDao.upsert(session)

            val draft = InspectionDraftEntity(
                documentId = documentId,
                operationId = UUID.randomUUID().toString(),
                userId = 1L,
                deviceId = "device-123",
                folio = "PROV-$documentId",
                folioStatus = "PROVISIONAL",
                documentType = "INSPECCION",
                status = "BORRADOR",
                version = 1,
                payloadJson = "{}",
                payloadChecksum = "checksum",
                createdAt = now,
                updatedAt = now
            )
            val draftId = draftDao.insert(draft)

            val evidence = InspectionEvidenceLocalEntity(
                draftId = draftId,
                evidenceId = UUID.randomUUID().toString(),
                fileName = "foto.jpg",
                contentType = "image/jpeg",
                sizeBytes = 50000,
                sha256 = "sha256",
                capturedAt = now,
                contentUri = "content://media/1",
                status = "PENDIENTE",
                chunkIndex = 0,
                totalChunks = 1,
                uploadedChunks = "[]",
                createdAt = now,
                updatedAt = now
            )
            evidenceDao.insert(evidence)

            val syncOp = SyncQueueEntity(
                operationId = UUID.randomUUID().toString(),
                documentId = documentId,
                userId = 1L,
                deviceId = "device-123",
                entityType = "INSPECCION",
                action = "CREATE",
                baseVersion = 1,
                payloadJson = "{}",
                payloadChecksum = "checksum",
                status = "PENDIENTE",
                createdAt = now,
                updatedAt = now,
                retries = 0
            )
            syncDao.insert(syncOp)

            val unlockedSession = LocalSessionEntity(
                tokenEncrypted = "encrypted-token",
                userId = 1L,
                username = "fiscalizador1",
                fullName = "Juan Pérez",
                role = "FISCALIZADOR",
                deviceId = "device-123",
                createdAt = now,
                expiresAt = Instant.now().plusSeconds(86400).toString(),
                absoluteExpiresAt = Instant.now().plusSeconds(604800).toString(),
                lastRenewedAt = now,
                rememberMe = true,
                locked = false
            )
            sessionDao.upsert(unlockedSession)

            val drafts = draftDao.findAllByUser(1L)
            assertEquals("Borradores conservados tras desbloqueo Serna Pass", 1, drafts.size)

            val evidences = evidenceDao.findByDraftId(draftId)
            assertEquals("Evidencias conservadas tras desbloqueo Serna Pass", 1, evidences.size)

            val ops = syncDao.findAllByUser(1L)
            assertEquals("Cola sync conservada tras desbloqueo Serna Pass", 1, ops.size)

            val sessionAfter = sessionDao.current()
            assertNotNull(sessionAfter)
            assertFalse("Sesión debe estar desbloqueada", sessionAfter!!.locked)

        } finally {
            db.close()
        }
    }
}
