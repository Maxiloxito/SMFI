package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.smfi.data.crypto.KeystoreCipher
import cl.smfi.data.db.AuditLogEntity
import cl.smfi.data.db.AuditQueueEncryption
import cl.smfi.data.db.SmfiDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class AuditQueueEncryptionTest {
    @Test
    fun encryptsLegacyQueueWithoutChangingEventId() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "audit-${UUID.randomUUID().toString().take(8)}.db"
        val encryption = AuditQueueEncryption(KeystoreCipher(lazy { KeyGenerator.getInstance("AES").generateKey() }))
        val event = AuditLogEntity(eventId = UUID.randomUUID().toString(), userId = 4L, deviceId = "equipo",
            eventType = "AUDIT_SEARCHED", entityType = "AUDITORIA", entityId = "INS-523",
            detailsJson = """{"filters":{"objectRef":"INS-523"}}""", timestamp = "2026-11-26T10:00:00Z")
        fun open(secure: Boolean): SmfiDatabase {
            val builder = Room.databaseBuilder(context, SmfiDatabase::class.java, name)
            if (secure) builder.addCallback(encryption)
            return builder.build().also { if (secure) it.auditEncryption = encryption }
        }
        try {
            val legacy = open(false)
            val id = legacy.auditLogDao().insert(event)
            legacy.close()
            val newEvent = event.copy(eventId = UUID.randomUUID().toString(), timestamp = "2026-11-26T12:00:00Z")
            val db = open(true)
            try {
                db.auditLogDao().insert(newEvent)
                val rows = db.auditLogDao().findUnsynced(4L)
                assertEquals(event.copy(id = id), rows.first())
                assertEquals(newEvent.eventId, rows.last().eventId)
                assertTrue(db.auditLogDao().findUnsynced(5L).isEmpty())
                db.openHelper.readableDatabase.query("SELECT eventType, entityType, entityId, detailsJson, timestamp FROM audit_log").use {
                    assertEquals(2, it.count)
                    while (it.moveToNext()) {
                        assertEquals("", it.getString(0))
                        assertEquals("", it.getString(1))
                        assertTrue(it.isNull(2))
                        assertFalse(it.getString(3).contains("INS-523"))
                        assertEquals("", it.getString(4))
                    }
                }
                db.auditLogDao().markSynced(id, "2026-11-26T13:00:00Z")
                db.auditLogDao().clearSynced(4L, "equipo")
            } finally {
                db.close()
            }
            val reopened = open(true)
            try {
                assertEquals(newEvent.eventId, reopened.auditLogDao().findUnsynced(4L).single().eventId)
            } finally {
                reopened.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
