package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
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
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.UUID

class RoomMigrationTest {

    private lateinit var context: Context
    private lateinit var db: SmfiDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, SmfiDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `cerrarSesionConPendientesLosConserva`() = runBlocking {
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
    }

    @Test
    fun `mismoUsuarioRecuperaSusPendientesAlVolver`() = runBlocking {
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

        val pending = SyncQueueEntity(
            operationId = draft.operationId,
            documentId = draft.documentId,
            userId = draft.userId,
            deviceId = draft.deviceId,
            entityType = draft.documentType,
            action = "CREATE",
            baseVersion = 0,
            payloadJson = draft.payloadJson,
            payloadChecksum = draft.payloadChecksum,
            status = "PENDIENTE",
            createdAt = now,
            updatedAt = now,
            retries = 0,
        )
        syncDao.insert(pending)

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
        assertEquals(pending.operationId, ops.single().operationId)
    }

    @Test
    fun `cambioDeCuentaConservaPendientesDeAnteriorYAInterviene`() = runBlocking {
        val sessionDao = db.sessionDao()
        val draftDao = db.inspectionDraftDao()
        val evidenceDao = db.inspectionEvidenceLocalDao()
        val syncDao = db.syncQueueDao()

        val now = Instant.now().toString()

        val documentIdA = UUID.randomUUID().toString()
        val sessionA = LocalSessionEntity(
            tokenEncrypted = "token-A",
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
        sessionDao.upsert(sessionA)

        val draftA = InspectionDraftEntity(
            documentId = documentIdA,
            operationId = UUID.randomUUID().toString(),
            userId = 1L,
            deviceId = "device-123",
            folio = "PROV-$documentIdA",
            folioStatus = "PROVISIONAL",
            documentType = "INSPECCION",
            status = "BORRADOR",
            version = 1,
            payloadJson = "{}",
            payloadChecksum = "checksum",
            createdAt = now,
            updatedAt = now
        )
        val draftIdA = draftDao.insert(draftA)

        val evidenceA = InspectionEvidenceLocalEntity(
            draftId = draftIdA,
            evidenceId = UUID.randomUUID().toString(),
            fileName = "fotoA.jpg",
            contentType = "image/jpeg",
            sizeBytes = 50000,
            sha256 = "sha256-A",
            capturedAt = now,
            contentUri = "content://media/A",
            status = "PENDIENTE",
            chunkIndex = 0,
            totalChunks = 1,
            uploadedChunks = "[]",
            createdAt = now,
            updatedAt = now
        )
        evidenceDao.insert(evidenceA)

        val syncOpA = SyncQueueEntity(
            operationId = UUID.randomUUID().toString(),
            documentId = documentIdA,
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
        syncDao.insert(syncOpA)

        sessionDao.clear()

        val draftsAfterLogoutA = draftDao.findAllByUser(1L)
        assertEquals("Usuario A debe ver su borrador después de logout", 1, draftsAfterLogoutA.size)
        assertEquals(documentIdA, draftsAfterLogoutA[0].documentId)

        val sessionB = LocalSessionEntity(
            tokenEncrypted = "token-B",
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
        sessionDao.upsert(sessionB)

        val draftsUserB = draftDao.findAllByUser(2L)
        assertEquals("Usuario B no debe ver borradores de A (userId distinto)", 0, draftsUserB.size)

        val draftsAStillExist = draftDao.findAllByUser(1L)
        assertEquals("Los datos de A persisten en BD tras B iniciar sesión", 1, draftsAStillExist.size)
        assertEquals(documentIdA, draftsAStillExist[0].documentId)

        val documentIdB = UUID.randomUUID().toString()
        val draftB = InspectionDraftEntity(
            documentId = documentIdB,
            operationId = UUID.randomUUID().toString(),
            userId = 2L,
            deviceId = "device-123",
            folio = "PROV-$documentIdB",
            folioStatus = "PROVISIONAL",
            documentType = "INSPECCION",
            status = "BORRADOR",
            version = 1,
            payloadJson = "{}",
            payloadChecksum = "checksum",
            createdAt = now,
            updatedAt = now
        )
        draftDao.insert(draftB)

        val draftsUserBOwn = draftDao.findAllByUser(2L)
        assertEquals("Usuario B debe ver solo su borrador", 1, draftsUserBOwn.size)
        assertEquals(documentIdB, draftsUserBOwn[0].documentId)

        sessionDao.clear()

        val sessionAAgain = LocalSessionEntity(
            tokenEncrypted = "token-A-renewed",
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
        sessionDao.upsert(sessionAAgain)

        val draftsRecovered = draftDao.findAllByUser(1L)
        assertEquals("Usuario A debe recuperar su borrador al volver", 1, draftsRecovered.size)
        assertEquals("El borrador recuperado debe ser el original", documentIdA, draftsRecovered[0].documentId)

        val evidencesA = evidenceDao.findByDraftId(draftIdA)
        assertEquals("Evidencia de A debe estar intacta", 1, evidencesA.size)

        val opsA = syncDao.findAllByUser(1L)
        assertEquals("Operación en cola de A debe estar intacta", 1, opsA.size)
    }

    @Test
    fun `renovacionTokenConservaPendientes`() = runBlocking {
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
    }

    @Test
    fun `desbloqueoSernaPassSinRedConservaPendientes`() = runBlocking {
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
        assertEquals("Evidencias conservados tras desbloqueo Serna Pass", 1, evidences.size)

        val ops = syncDao.findAllByUser(1L)
        assertEquals("Cola sync conservada tras desbloqueo Serna Pass", 1, ops.size)

        val sessionAfter = sessionDao.current()
        assertNotNull(sessionAfter)
        assertFalse("Sesión debe estar desbloqueada", sessionAfter!!.locked)
    }
}
