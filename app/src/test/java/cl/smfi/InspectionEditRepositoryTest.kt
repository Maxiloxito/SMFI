package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.smfi.data.api.ApiClient
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.api.InspectionResponse
import cl.smfi.data.api.InspectionSpeciesResponse
import cl.smfi.data.api.RealInspectionApi
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.repository.InspectionFilters
import cl.smfi.data.repository.InspectionRepository
import cl.smfi.data.repository.toRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class InspectionEditRepositoryTest {
    private val detail = InspectionResponse(
        id = 12, documentId = "490e1973-0fff-4e85-8c58-e38b4d36772b", folio = "INS-000012", folioStatus = "DEFINITIVO",
        documentType = "INSPECCION", status = "BORRADOR", comuna = "IQUIQUE", rut = "12345678-5", lugar = "Pisagua",
        placeType = "CALETA", cr = true, pr = false, adminMeasure = "AOL", unit = "Lancha", tool = "Visual",
        eventDate = "2026-11-20", eventTime = "10:00", observations = "Primera", version = 7, reviewPending = false,
        createdBy = "fisc", createdAt = "2026-11-20T12:00:00Z", species = listOf(InspectionSpeciesResponse(4)),
        inspectors = listOf("fisc"), canSyncEdit = true,
    )

    @Test fun `edicion offline guarda en Room el diff la base y el UPDATE sin cambiar claves`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val client = ApiClient("http://localhost:8080")
        val db = Room.inMemoryDatabaseBuilder(context, SmfiDatabase::class.java).build()
        try {
                val repository = InspectionRepository(db, RealInspectionApi(client), client, clock = { Instant.parse("2026-11-22T12:00:00Z") })
                repository.cache(1, detail)
                val draft = repository.prepareEdit(1, "device", detail)
                val attempt = detail.toRequest().copy(folio = "INS-999999", documentId = "otro", eventDate = "2026-11-21")

                val rejected = runCatching { repository.saveInspectionEdit(1, "device", draft.id, attempt, "fisc") }
                assertTrue(rejected.exceptionOrNull() is IllegalArgumentException)
                assertEquals(draft, repository.findDraftById(draft.id))
                assertTrue(repository.getAllSyncOps(1).isEmpty())
                assertTrue(repository.localHistory(1, detail.documentId, detail).isEmpty())

                val updated = repository.saveInspectionEdit(1, "device", draft.id, attempt.copy(reason = "Corrijo fecha"), "fisc")
                val operation = repository.getAllSyncOps(1).single()
                val payload = Json.decodeFromString<InspectionRequest>(operation.payloadJson)
                assertEquals(updated.operationId, operation.operationId)
                assertEquals("UPDATE", operation.action)
                assertEquals(7, operation.baseVersion)
                assertEquals(detail.documentId, payload.documentId)
                assertEquals(detail.folio, payload.folio)
                assertEquals("Corrijo fecha", payload.reason)
                assertEquals(detail.toRequest(), repository.editBase(1, detail.documentId, operation.operationId))
                val change = repository.localHistory(1, detail.documentId, detail).single().changes.single()
                assertEquals("Fecha del hecho", change.field)
                assertTrue(change.critical)
                assertEquals("2026-11-22T12:00:00Z", repository.inbox(1, "device", InspectionFilters(), null).single().updatedAt)
                assertTrue(repository.inbox(2, "device", InspectionFilters(), null).isEmpty())
        } finally {
            db.close()
            client.close()
        }
    }

    @Test fun `el cierre pendiente conserva la edicion frente a la copia del servidor`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val client = ApiClient("http://localhost:8080")
        val db = Room.inMemoryDatabaseBuilder(context, SmfiDatabase::class.java).build()
        try {
            val repository = InspectionRepository(db, RealInspectionApi(client), client)
            repository.cache(1, detail)
            val draft = repository.prepareEdit(1, "device", detail)
            repository.addLocalEvidence(draft.id, "foto", "foto.jpg", "image/jpeg", 5, "huella",
                detail.createdAt, "content://smfi/foto.jpg")
            val edit = detail.toRequest().copy(observations = "Cierre en terreno", signature = "firma")
            repository.queueClose(1, draft.id, edit, author = "fisc")
            val queue = repository.getAllSyncOps(1).sortedBy { it.id }
            assertEquals(listOf("UPDATE", "CLOSE"), queue.map { it.action })
            assertEquals(detail.version, queue[0].baseVersion)
            assertNull(queue[1].baseVersion)
            assertEquals("Cierre en terreno", repository.inbox(1, "device", InspectionFilters(), null).single().observations)
            assertTrue(runCatching { repository.prepareEdit(1, "device", detail) }.isFailure)
            assertEquals("CERRADA", repository.findDraftById(draft.id)?.status)
        } finally {
            db.close()
            client.close()
        }
    }
}
