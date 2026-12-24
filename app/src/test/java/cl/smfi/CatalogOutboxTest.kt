package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.smfi.data.api.CatalogApi
import cl.smfi.data.api.CatalogDownloadResponse
import cl.smfi.data.api.CatalogMutationReceipt
import cl.smfi.data.api.CatalogMutationRequest
import cl.smfi.data.crypto.KeystoreCipher
import cl.smfi.data.db.CatalogCacheEncryption
import cl.smfi.data.db.LocalSessionEntity
import cl.smfi.data.db.PayloadEncryption
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.repository.CatalogRepository
import cl.smfi.data.repository.LocalSession
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Instant
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class CatalogOutboxTest {
    @Test
    fun `recupera recibo del mismo UPDATE tras reabrir Room y cambiar de cuenta`() = runBlocking<Unit> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "catalog-outbox-${UUID.randomUUID()}.db"
        val cipher = KeystoreCipher(lazy { SecretKeySpec(ByteArray(32) { 42 }, "AES") })
        val encryption = PayloadEncryption(cipher::encrypt, cipher::decrypt)
        val catalogEncryption = CatalogCacheEncryption(cipher)
        fun open() = Room.databaseBuilder(context, SmfiDatabase::class.java, name)
            .addCallback(encryption).addCallback(catalogEncryption).build()
            .also { it.payloadEncryption = encryption; it.catalogEncryption = catalogEncryption }
        val now = Instant.parse("2026-11-26T12:00:00Z")
        val time = now.toString()
        val expiry = now.plusSeconds(3600).toString()
        fun session(id: Long) = LocalSession("token", id, "admin$id", "Admin", "ADMINISTRADOR",
            "device", time, expiry, expiry, time, true, false)
        fun stored(id: Long) = LocalSessionEntity(tokenEncrypted = "token", userId = id, username = "admin$id", fullName = "Admin",
            role = "ADMINISTRADOR", deviceId = "device", createdAt = time, expiresAt = expiry, absoluteExpiresAt = expiry,
            lastRenewedAt = time, rememberMe = true)
        val payload = Json.decodeFromString<JsonObject>("""{"commonName":"Pejerrey","scientificName":"Odontesthes regia","confirm":true}""")
        val client = LostReceiptCatalog(time)
        var db = open()
        try {
            db.sessionDao().upsert(stored(1))
            val first = CatalogRepository(db, client) { now }
            val queued = first.enqueue(session(1), "ESPECIES", "UPDATE", 9, 3, payload, online = false)
            assertTrue(queued.canCancel)
            assertTrue(first.getActiveSpecies().isEmpty())
            db.openHelper.readableDatabase.query("SELECT payloadJson FROM sync_queue").use {
                check(it.moveToFirst())
                assertFalse(it.getString(0).contains("Pejerrey"))
            }
            first.retryChanges(session(1))
            assertEquals("ERROR", first.pendingChanges(session(1)).single().status)
            assertFalse(first.pendingChanges(session(1)).single().canCancel)
            db.sessionDao().upsert(stored(2))
            assertTrue(first.pendingChanges(session(2)).isEmpty())
            first.retryChanges(session(2))
            assertEquals(1, client.sent.size)
            db.close()

            db = open()
            db.sessionDao().upsert(stored(1))
            val reopened = CatalogRepository(db, client) { now }
            reopened.retryChanges(session(1))
            assertTrue(reopened.pendingChanges(session(1)).isEmpty())
            assertEquals(2, client.sent.size)
            assertEquals(client.sent[0], client.sent[1])
            assertEquals(3, client.sent[1].baseVersion)
            val confirmed = db.syncQueueDao().findByOperationId(queued.operationId, 1)
            assertEquals(9L, confirmed?.serverEntityId)
            assertEquals(4, confirmed?.serverVersion)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    private class LostReceiptCatalog(private val timestamp: String) : CatalogApi {
        val sent = mutableListOf<CatalogMutationRequest>()

        override suspend fun listCatalogs(token: String) = error("No se usa")
        override suspend fun downloadCatalog(token: String, name: String, since: String?) =
            CatalogDownloadResponse(name, 6, timestamp, full = since == null)

        override suspend fun mutate(token: String, request: CatalogMutationRequest): CatalogMutationReceipt {
            sent += request
            if (sent.size == 1) throw IOException("Respuesta perdida")
            return CatalogMutationReceipt(request.operationId, 9, 4, 6, replay = true)
        }
    }
}
