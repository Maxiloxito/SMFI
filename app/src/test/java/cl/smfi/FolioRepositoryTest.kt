package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.smfi.data.api.ApiClient
import cl.smfi.data.api.FolioApi
import cl.smfi.data.api.FolioAssignment
import cl.smfi.data.api.FolioRange
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.api.RealInspectionApi
import cl.smfi.data.repository.FolioRepository
import cl.smfi.data.repository.InspectionRepository
import cl.smfi.data.db.SmfiDatabase
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class FolioRepositoryTest {
    @Test
    fun `reserva atomica por cuenta y dispositivo con devolucion al cancelar`() = runBlocking {
        val api = TestFolios()
        withRepositories(api) { inspections, folios ->
            List(2) { async { folios.replenish(1, "tablet", "token") } }.awaitAll()
            assertEquals(1, api.reservations)
            assertEquals(2, folios.observeBalance(1, "tablet").first())
            assertEquals(0, folios.observeBalance(2, "tablet").first())
            assertEquals(0, folios.observeBalance(1, "otra-tablet").first())

            val drafts = List(3) { async { folios.createDraft(1, "tablet", null) } }.awaitAll()
            assertEquals(setOf("INS-000001", "INS-000002"), drafts.filter { it.folioStatus == "RESERVADO" }.map { it.folio }.toSet())
            assertEquals(1, drafts.count { it.folio == "PROV-${it.documentId}" })
            assertEquals(0, folios.observeBalance(1, "tablet").first())

            val cancelled = drafts.single { it.folio == "INS-000001" }
            inspections.deleteDraft(cancelled.id)
            assertEquals(1, folios.observeBalance(1, "tablet").first())
            assertEquals(cancelled.folio, folios.createDraft(1, "tablet", null).folio)
        }
    }

    @Test
    fun `la asignacion online usa el documento como clave, y una respuesta perdida usa el pool`() = runBlocking {
        val api = TestFolios()
        withRepositories(api) { _, folios ->
            val online = folios.createDraft(1, "tablet", "token")
            assertEquals("INS-000050", online.folio)
            assertEquals("EMITIDO", online.folioStatus)
            assertEquals(listOf(online.documentId), api.keys)

            folios.replenish(1, "tablet", "token")
            api.failAssignment = true
            val fallback = folios.createDraft(1, "tablet", "token")
            assertEquals("INS-000001", fallback.folio)
            assertEquals("RESERVADO", fallback.folioStatus)
            assertEquals(listOf(online.documentId, fallback.documentId), api.keys)
            assertTrue(online.documentId != fallback.documentId)
        }
    }

    @Test
    fun `el folio emitido de una inspeccion cancelada se reutiliza sin pedir otro`() = runBlocking {
        val api = TestFolios()
        withRepositories(api) { inspections, folios ->
            val cancelled = folios.createDraft(1, "tablet", "token")
            inspections.deleteDraft(cancelled.id)
            assertEquals(1, folios.observeBalance(1, "tablet").first())

            val next = folios.createDraft(1, "tablet", "token")
            assertEquals("INS-000050", next.folio)
            assertEquals("RESERVADO", next.folioStatus)
            assertEquals(listOf(cancelled.documentId), api.keys)
            assertEquals(0, folios.observeBalance(1, "tablet").first())
        }
    }

    @Test
    fun `los borradores vacios de una sesion anterior se eliminan y liberan su folio`() = runBlocking {
        val api = TestFolios()
        withRepositories(api) { inspections, folios ->
            val ghost = folios.createDraft(1, "tablet", "token")
            val filled = folios.createDraft(1, "tablet", null)
            inspections.autosaveDraft(filled.id, InspectionRequest(documentId = filled.documentId, folio = filled.folio, rut = "12345678-5"))
            val ready = folios.createDraft(1, "tablet", null)
            val payload = InspectionRequest(documentId = ready.documentId, folio = ready.folio, rut = "12345678-5")
            inspections.markReadyAndEnqueueCreate(ready.id, payload)
            assertEquals(false, inspections.autosaveDraft(ready.id, payload.copy(rut = "")))
            Thread.sleep(20)
            val started = java.time.Instant.now()
            Thread.sleep(20)
            val current = folios.createDraft(1, "tablet", null)

            assertEquals(1, inspections.discardEmptyDrafts(1, "tablet", started))
            assertEquals(null, inspections.findDraftById(ghost.id))
            assertEquals("12345678-5", inspections.findDraftById(filled.id)?.payloadJson?.let {
                kotlinx.serialization.json.Json.decodeFromString<InspectionRequest>(it).rut
            })
            assertEquals("LISTO_PARA_SINCRONIZAR", inspections.findDraftById(ready.id)?.status)
            assertEquals(0, inspections.discardEmptyDrafts(1, "tablet", current.createdAt.let(java.time.Instant::parse)))
            assertEquals(ghost.folio, folios.createDraft(1, "tablet", "token").folio)
        }
    }

    private suspend fun withRepositories(
        api: FolioApi,
        test: suspend (InspectionRepository, FolioRepository) -> Unit,
    ) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val apiClient = ApiClient("http://localhost:8080")
        val database = Room.inMemoryDatabaseBuilder(context, SmfiDatabase::class.java).build()
        try {
            val inspections = InspectionRepository(database, RealInspectionApi(apiClient), apiClient)
            test(inspections, FolioRepository(database, api, inspections, lowBalance = 1))
        } finally {
            database.close()
            apiClient.close()
        }
    }

    private class TestFolios : FolioApi {
        val keys = mutableListOf<String>()
        var failAssignment = false
        var reservations = 0

        override suspend fun assign(token: String, deviceId: String, key: String): FolioAssignment {
            keys += key
            if (failAssignment) throw IOException("Respuesta perdida")
            return FolioAssignment("INSPECCION", "INS-000050", "EMITIDO")
        }

        override suspend fun reserve(token: String, deviceId: String): FolioRange {
            reservations++
            return FolioRange("INSPECCION", deviceId, "INS-000001", "INS-000002", 2)
        }
    }
}
