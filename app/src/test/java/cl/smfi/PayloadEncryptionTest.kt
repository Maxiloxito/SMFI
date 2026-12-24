package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.smfi.data.db.InspectionDraftEntity
import cl.smfi.data.db.PayloadEncryption
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.db.SyncQueueEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class PayloadEncryptionTest {
    @Test
    fun `protege cargas heredadas y nuevas sin modificar el reintento`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "payload-${UUID.randomUUID()}.db"
        val sealing = PayloadEncryption(
            encrypt = { plain, owner -> Base64.getEncoder().encodeToString("$owner:$plain".encodeToByteArray()) },
            decrypt = { sealed, owner ->
                val encoded = Base64.getDecoder().decode(sealed).decodeToString()
                check(encoded.startsWith("$owner:"))
                encoded.removePrefix("$owner:")
            },
        )
        val payload = """{"observations":"observación local"}"""
        val timestamp = "2026-11-25T10:00:00Z"
        val draft = InspectionDraftEntity(
            documentId = "documento", operationId = "op", userId = 1L, deviceId = "equipo", folio = "INS-1",
            folioStatus = "DEFINITIVO", documentType = "INSPECCION", status = "LISTO_PARA_SINCRONIZAR",
            payloadJson = payload, payloadChecksum = "checksum-fijo", createdAt = timestamp, updatedAt = timestamp,
        )
        val operation = SyncQueueEntity(
            operationId = "op", documentId = "documento", userId = 1L, deviceId = "equipo",
            entityType = "INSPECCION", action = "UPDATE", baseVersion = 3, payloadJson = payload,
            payloadChecksum = "checksum-fijo", status = "ERROR", createdAt = timestamp, updatedAt = timestamp,
            lastAttemptAt = timestamp,
        )

        fun open(encrypted: Boolean): SmfiDatabase {
            val builder = Room.databaseBuilder(context, SmfiDatabase::class.java, databaseName).allowMainThreadQueries()
            if (encrypted) builder.addCallback(sealing)
            return builder.build().also { if (encrypted) it.payloadEncryption = sealing }
        }

        try {
            val original = open(encrypted = false)
            try {
                original.inspectionDraftDao().insert(draft)
                original.syncQueueDao().insert(operation)
            } finally {
                original.close()
            }
            val db = open(encrypted = true)
            try {
                val storedDraft = db.inspectionDraftDao().findByDocumentId("documento", 1L)!!
                assertEquals(payload, storedDraft.payloadJson)
                assertEquals(operation, db.syncQueueDao().findByOperationId("op", 1L)!!.copy(id = 0))
                db.syncQueueDao().insert(operation.copy(operationId = "nueva", status = "PENDIENTE", lastAttemptAt = null))
                val replacement = """{"observations":"corregida"}"""
                db.inspectionDraftDao().updatePayload(storedDraft.id, replacement, "nueva-huella", timestamp, "BORRADOR")
                assertEquals(replacement, db.inspectionDraftDao().findById(storedDraft.id)?.payloadJson)
                assertEquals(payload, db.syncQueueDao().findByOperationId("nueva", 1L)?.payloadJson)
                for (table in listOf("inspection_draft", "sync_queue")) {
                    db.openHelper.readableDatabase.query("SELECT payloadJson FROM $table").use { rows ->
                        assertTrue(rows.moveToFirst())
                        do {
                            assertTrue(rows.getString(0).startsWith("smfi-enc-v1:"))
                            assertFalse(rows.getString(0).contains("observations"))
                        } while (rows.moveToNext())
                    }
                }
            } finally { db.close() }
        } finally {
            context.deleteDatabase(databaseName)
        }
    }
}
