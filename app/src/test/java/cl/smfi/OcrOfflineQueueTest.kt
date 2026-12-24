package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.smfi.data.api.ApiClient
import cl.smfi.data.api.FIELD_OCR
import cl.smfi.data.api.RealFolioApi
import cl.smfi.data.api.RealInspectionApi
import cl.smfi.data.db.LocalSessionEntity
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.repository.FieldPhoto
import cl.smfi.data.repository.FieldReportRepository
import cl.smfi.data.repository.FolioRepository
import cl.smfi.data.repository.InspectionRepository
import cl.smfi.data.repository.LocalSession
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class OcrOfflineQueueTest {
    @Test fun reviewAndImagesAreStagedTogether() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "ocr-${UUID.randomUUID().toString().take(8)}.db"
        val api = ApiClient()
        val instant = Instant.parse("2026-11-26T12:00:00Z")
        val at = instant.toString()
        val expiry = instant.plusSeconds(3600).toString()
        val session = LocalSession("token", 17, "fiscal", "Fiscal", "FISCALIZADOR", "A", at, expiry, expiry, at, false, false)
        val id = UUID.randomUUID().toString()
        val page = UUID.randomUUID().toString()
        val payload = buildJsonObject {
            put("reviewed", true)
            put("pages", buildJsonArray {
                add(buildJsonObject {
                    put("id", page)
                    put("rawText", "Texto crudo")
                    put("correctedText", "Texto corregido")
                })
            })
        }
        fun open() = Room.databaseBuilder(context, SmfiDatabase::class.java, name).build()
        val db = open()
        try {
            db.sessionDao().upsert(LocalSessionEntity(tokenEncrypted = "token", userId = session.userId, username = session.username,
                fullName = session.fullName, role = session.role, deviceId = session.deviceId, createdAt = at, expiresAt = expiry,
                absoluteExpiresAt = expiry, lastRenewedAt = at, rememberMe = false))
            val inspections = InspectionRepository(db, RealInspectionApi(api), api, clock = { instant })
            val fields = FieldReportRepository(db, api, null, FolioRepository(db, RealFolioApi(api), inspections), inspections, clock = { instant })
            val photos = listOf("original", "processed").map { FieldPhoto("$page-$it.jpg", 10, "a".repeat(64), "file://$it.sealed") }
            val invalid = runCatching { fields.queueTranscription(session, id, JsonObject(payload + ("reviewed" to JsonPrimitive(false))), photos) }
            assertTrue(invalid.isFailure)
            assertTrue(db.syncQueueDao().findByDocument(session.userId, "A", id).isEmpty())
            assertNull(db.inspectionDraftDao().findByDocumentId(id, session.userId))
            fields.queueTranscription(session, id, payload, photos)
            assertTrue(fields.visible(18, "A", FIELD_OCR).isEmpty())
            val queued = db.syncQueueDao().findByDocument(session.userId, "A", id)
            assertEquals(listOf("CREATE", "CLOSE"), queued.map { it.action })
            assertEquals(listOf(0, null), queued.map { it.baseVersion })
            assertEquals(payload, Json.decodeFromString<JsonObject>(queued.first().payloadJson))
            db.close()
            val reopened = open()
            try {
                val restored = reopened.syncQueueDao().findByDocument(session.userId, "A", id)
                assertEquals(queued, restored)
                val draft = checkNotNull(reopened.inspectionDraftDao().findByDocumentId(id, session.userId))
                assertEquals(photos.map { it.fileName }.toSet(), reopened.inspectionEvidenceLocalDao().findByDraftId(draft.id).map { it.fileName }.toSet())
                assertTrue(reopened.syncQueueDao().findByDocument(session.userId, "B", id).isEmpty())
            } finally {
                reopened.close()
            }
        } finally {
            db.close()
            api.close()
            context.deleteDatabase(name)
        }
    }
}
