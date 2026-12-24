package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import cl.smfi.data.db.SmfiDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class RoomActualMigrationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "room-${UUID.randomUUID().toString().take(8)}.db"

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
    }

    private fun createV1Schema(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, 'c333b0add534a1af6565e153d1c089f5')")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS local_session (" +
                "id INTEGER PRIMARY KEY NOT NULL, tokenEncrypted TEXT NOT NULL, userId INTEGER NOT NULL, username TEXT NOT NULL, " +
                "fullName TEXT NOT NULL, role TEXT NOT NULL, deviceId TEXT NOT NULL, createdAt TEXT NOT NULL, expiresAt TEXT NOT NULL, " +
                "absoluteExpiresAt TEXT NOT NULL, lastRenewedAt TEXT NOT NULL, rememberMe INTEGER NOT NULL, locked INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS local_serna_pass (" +
                "userId INTEGER PRIMARY KEY NOT NULL, codeHashEncrypted TEXT NOT NULL, enabled INTEGER NOT NULL, failedAttempts INTEGER NOT NULL, " +
                "lockedUntil TEXT, reuseBlockedUntil TEXT, updatedAt TEXT NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS pending_revocation (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, tokenEncrypted TEXT NOT NULL, deviceId TEXT NOT NULL, createdAt TEXT NOT NULL)"
        )
        db.execSQL(
            "INSERT INTO local_session (id, tokenEncrypted, userId, username, fullName, role, deviceId, createdAt, expiresAt, absoluteExpiresAt, lastRenewedAt, rememberMe, locked) " +
                "VALUES (1, 'enc', 1, 'fiscalizador1', 'Juan Pérez', 'FISCALIZADOR', 'device-123', '2026-11-24T10:00:00.000Z', '2026-11-25T10:00:00.000Z', '2026-12-01T10:00:00.000Z', '2026-11-24T10:00:00.000Z', 1, 0)"
        )
    }

    private fun createRawVersion(name: String, version: Int) {
        val callback = object : SupportSQLiteOpenHelper.Callback(version) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                createV1Schema(db)
                if (version >= 2) SmfiDatabase.MIGRATION_1_2.migrate(db)
                if (version >= 3) SmfiDatabase.MIGRATION_2_3.migrate(db)
                if (version >= 3) {
                    db.execSQL("INSERT INTO catalog_territorial (id, name, level) VALUES (1, 'Tarapacá', 'REGION')")
                    db.execSQL(
                        "INSERT INTO catalog_metadata (name, version, updatedAt, ttlDays) " +
                            "VALUES ('UNIDADES_TERRITORIALES', 1, '2026-11-25T00:00:00Z', 30)"
                    )
                    db.execSQL(
                        "INSERT INTO sync_queue (operationId, documentId, userId, deviceId, entityType, action, baseVersion, payloadJson, payloadChecksum, status, createdAt, updatedAt, retries) " +
                            "VALUES ('op-1', 'doc-1', 1, 'device-123', 'INSPECCION', 'CREATE', 0, '{}', 'sha', 'PENDIENTE', '2026-11-24T10:00:00.000Z', '2026-11-24T10:00:00.000Z', 0)"
                    )
                }
                if (version >= 4) {
                    SmfiDatabase.MIGRATION_3_4.migrate(db)
                    db.execSQL(
                        "INSERT INTO inspection_draft (documentId, operationId, userId, deviceId, folio, folioStatus, documentType, status, version, payloadJson, payloadChecksum, createdAt, updatedAt, syncRetries) " +
                            "VALUES ('doc-1', 'op-1', 1, 'device-123', 'PROV-doc-1', 'PROVISIONAL', 'INSPECCION', 'LISTO_PARA_SINCRONIZAR', 1, '{}', 'sha', '2026-11-24T10:00:00Z', '2026-11-24T10:00:00Z', 0)"
                    )
                    db.execSQL(
                        "INSERT INTO audit_log (eventId, userId, deviceId, eventType, entityType, entityId, timestamp, synced) " +
                            "VALUES ('aud-1', 1, 'device-123', 'INSPECTION_VIEWED', 'INSPECCION', 'doc-1', '2026-11-24T10:00:00Z', 0)"
                    )
                }
                if (version >= 5) {
                    SmfiDatabase.MIGRATION_4_5.migrate(db)
                    db.execSQL("INSERT INTO inspection_cache (userId, documentId, version, detail, snapshot) VALUES (1, 'doc-1', 4, 1, 'snapshot')")
                    db.execSQL("INSERT INTO reserved_folio (userId, deviceId, documentType, number) VALUES (1, 'device-123', 'INSPECCION', 5)")
                    db.execSQL(
                        "INSERT INTO inspection_evidence_local (draftId, evidenceId, fileName, contentType, sizeBytes, sha256, " +
                            "capturedAt, contentUri, status, chunkIndex, totalChunks, uploadedChunks, createdAt, updatedAt) " +
                            "VALUES (1, 'photo-1', 'foto.jpg', 'image/jpeg', 5, 'sha', '2026-11-24T10:00:00Z', " +
                            "'file:///photo.jpg', 'PENDIENTE', 0, 1, '', '2026-11-24T10:00:00Z', '2026-11-24T10:00:00Z')"
                    )
                }
                if (version >= 6) {
                    SmfiDatabase.MIGRATION_5_6.migrate(db)
                    db.execSQL("INSERT INTO catalog_territorial (code,name,level) VALUES ('CL-TA','Tarapacá','REGION')")
                }
            }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                error("La preparación del esquema no migra una base previa")
        }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(callback).build()
        )
        helper.writableDatabase
        helper.close()
    }

    private fun countRows(db: SupportSQLiteDatabase, sql: String): Int {
        db.query(sql).use { cursor -> return if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
    }

    @Test
    fun `migracion real 1 a 8 conserva sesion`() {
        createRawVersion(dbName, version = 1)
        val db = Room.databaseBuilder(context, SmfiDatabase::class.java, dbName)
            .addMigrations(SmfiDatabase.MIGRATION_1_2, SmfiDatabase.MIGRATION_2_3, SmfiDatabase.MIGRATION_3_4,
                SmfiDatabase.MIGRATION_4_5, SmfiDatabase.MIGRATION_5_6, SmfiDatabase.MIGRATION_6_7, SmfiDatabase.MIGRATION_7_8)
            .allowMainThreadQueries()
            .build()
        try {
            val raw = db.openHelper.writableDatabase
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM local_session WHERE userId = 1"))
            assertEquals(0, countRows(raw, "PRAGMA foreign_key_list('inspection_draft')"))
            assertEquals(0, countRows(raw, "PRAGMA foreign_key_list('sync_queue')"))
            assertEquals(0, countRows(raw, "PRAGMA foreign_key_list('audit_log')"))
            assertEquals(0, countRows(raw, "PRAGMA foreign_key_list('inspection_evidence_local')"))
            raw.execSQL("DELETE FROM local_session")
            raw.execSQL(
                "INSERT INTO inspection_draft (documentId, operationId, userId, deviceId, folio, folioStatus, documentType, status, version, payloadJson, payloadChecksum, createdAt, updatedAt, syncRetries) " +
                    "VALUES ('doc-1', 'op-1', 1, 'device-123', 'PROV-doc-1', 'PROVISIONAL', 'INSPECCION', 'BORRADOR', 1, '{}', 'sha', '2026-11-24T10:00:00.000Z', '2026-11-24T10:00:00.000Z', 0)"
            )
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM inspection_draft WHERE documentId = 'doc-1'"))
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'audit_log'"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `migracion real 2 a 8 crea audit_log sin tocar datos`() {
        createRawVersion(dbName, version = 2)
        val db = Room.databaseBuilder(context, SmfiDatabase::class.java, dbName)
            .addMigrations(SmfiDatabase.MIGRATION_2_3, SmfiDatabase.MIGRATION_3_4, SmfiDatabase.MIGRATION_4_5,
                SmfiDatabase.MIGRATION_5_6, SmfiDatabase.MIGRATION_6_7, SmfiDatabase.MIGRATION_7_8)
            .allowMainThreadQueries()
            .build()
        try {
            val raw = db.openHelper.writableDatabase
            raw.execSQL(
                "INSERT INTO sync_queue (operationId, documentId, userId, deviceId, entityType, action, baseVersion, payloadJson, payloadChecksum, status, createdAt, updatedAt, retries) " +
                    "VALUES ('op-1', 'doc-1', 1, 'device-123', 'INSPECCION', 'CREATE', 0, '{}', 'sha', 'PENDIENTE', '2026-11-24T10:00:00.000Z', '2026-11-24T10:00:00.000Z', 0)"
            )
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM sync_queue WHERE operationId = 'op-1'"))
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM local_session WHERE userId = 1"))
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'audit_log'"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `Room 3 a 8 conserva la cola`() {
        createRawVersion(dbName, version = 3)
        val db = Room.databaseBuilder(context, SmfiDatabase::class.java, dbName)
            .addMigrations(SmfiDatabase.MIGRATION_3_4, SmfiDatabase.MIGRATION_4_5, SmfiDatabase.MIGRATION_5_6, SmfiDatabase.MIGRATION_6_7, SmfiDatabase.MIGRATION_7_8)
            .build()
        try {
            val raw = db.openHelper.writableDatabase
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM sync_queue WHERE operationId = 'op-1'"))
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM local_session WHERE userId = 1"))
            assertEquals(0, countRows(raw, "SELECT COUNT(*) FROM catalog_territorial"))
            assertEquals(0, countRows(raw, "SELECT COUNT(*) FROM catalog_metadata WHERE name = 'UNIDADES_TERRITORIALES'"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `Room 4 a 8 conserva borrador cola y auditoria`() {
        createRawVersion(dbName, version = 4)
        val db = Room.databaseBuilder(context, SmfiDatabase::class.java, dbName)
            .addMigrations(SmfiDatabase.MIGRATION_4_5, SmfiDatabase.MIGRATION_5_6, SmfiDatabase.MIGRATION_6_7, SmfiDatabase.MIGRATION_7_8)
            .build()
        try {
                val raw = db.openHelper.writableDatabase
                assertEquals(8, raw.version)
                assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM inspection_draft WHERE documentId = 'doc-1' AND payloadChecksum = 'sha'"))
                assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM sync_queue WHERE operationId = 'op-1' AND baseVersion = 0 AND payloadChecksum = 'sha'"))
                assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM audit_log WHERE eventId = 'aud-1' AND synced = 0"))
                for (table in listOf("inspection_cache", "inspection_edit", "reserved_folio")) {
                    assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = '$table'"))
                }
        } finally { db.close() }
    }

    @Test
    fun `Room 6 a 8 conserva catalogo cache folio foto y recibo pendiente`() {
        createRawVersion(dbName, version = 6)
        val db = Room.databaseBuilder(context, SmfiDatabase::class.java, dbName)
            .addMigrations(SmfiDatabase.MIGRATION_6_7, SmfiDatabase.MIGRATION_7_8).build()
        try {
            val raw = db.openHelper.writableDatabase
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM inspection_cache WHERE snapshot = 'snapshot' AND documentType = 'INSPECCION'"))
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM reserved_folio WHERE number = 5 AND returned = 0"))
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM sync_queue WHERE operationId = 'op-1' AND baseVersion = 0"))
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM inspection_evidence_local WHERE evidenceId = 'photo-1' AND reason IS NULL"))
            assertEquals(1, countRows(raw, "SELECT COUNT(*) FROM catalog_territorial WHERE code = 'CL-TA' AND source = 'UNIDADES_TERRITORIALES'"))
        } finally {
            db.close()
        }
    }
}
