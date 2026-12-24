package cl.smfi.data.db

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import cl.smfi.data.crypto.KeystoreCipher
import java.time.Instant
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal class AuditQueueEncryption(private val cipher: KeystoreCipher) : RoomDatabase.Callback() {
    @Serializable
    private data class Payload(
        val action: String,
        val module: String,
        val objectRef: String?,
        val details: String?,
        val timestamp: String,
        val digest: String? = null,
    )

    private fun AuditLogEntity.scope() = "audit/$userId/$deviceId/$eventId"

    private fun seal(event: AuditLogEntity): AuditLogEntity {
        val payload = Payload(event.eventType, event.entityType, event.entityId, event.detailsJson, event.timestamp)
        val encrypted = cipher.encrypt(Json.encodeToString(Payload.serializer(), payload.copy(digest = digest(event.scope(), payload))), event.scope())
        return event.copy(eventType = "", entityType = "", entityId = null, detailsJson = PREFIX + encrypted, timestamp = "")
    }

    private fun open(event: AuditLogEntity): AuditLogEntity {
        val stored = checkNotNull(event.detailsJson)
        check(stored.startsWith(PREFIX)) { "El evento local no está cifrado." }
        val payload = Json.decodeFromString(Payload.serializer(), cipher.decrypt(stored.removePrefix(PREFIX), event.scope()))
        check(payload.digest == null || payload.digest == digest(event.scope(), payload.copy(digest = null))) { "El sello del evento local es inválido." }
        return event.copy(eventType = payload.action, entityType = payload.module, entityId = payload.objectRef,
            detailsJson = payload.details, timestamp = payload.timestamp)
    }

    private fun digest(scope: String, payload: Payload): String = MessageDigest.getInstance("SHA-256")
        .digest((scope + "\n" + Json.encodeToString(Payload.serializer(), payload)).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    override fun onOpen(db: SupportSQLiteDatabase) {
        db.query("PRAGMA secure_delete = ON").use { it.moveToFirst() }
        var lastId = 0L
        db.beginTransaction()
        try {
            while (true) {
                val sealed = db.query(
                    "SELECT id, eventId, userId, deviceId, eventType, entityType, entityId, detailsJson, timestamp " +
                        "FROM audit_log WHERE id > ? AND (detailsJson IS NULL OR detailsJson NOT LIKE ?) ORDER BY id LIMIT 100",
                    arrayOf<Any>(lastId, "$PREFIX%"),
                ).use { rows ->
                    buildList {
                        while (rows.moveToNext()) {
                            lastId = rows.getLong(0)
                            add(seal(AuditLogEntity(lastId, rows.getString(1), rows.getLong(2), rows.getString(3),
                                rows.getString(4), rows.getString(5), rows.getString(6), rows.getString(7), rows.getString(8))))
                        }
                    }
                }
                if (sealed.isEmpty()) break
                for (event in sealed) {
                    db.execSQL(
                        "UPDATE audit_log SET eventType = '', entityType = '', entityId = NULL, timestamp = '', detailsJson = ? WHERE id = ?",
                        arrayOf<Any?>(event.detailsJson, event.id),
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (lastId > 0) db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
    }

    fun wrap(dao: AuditLogDao): AuditLogDao = object : AuditLogDao by dao {
        override suspend fun insert(log: AuditLogEntity) = dao.insert(seal(log))

        override suspend fun findByUser(userId: Long, limit: Int) =
            dao.findByUser(userId, Int.MAX_VALUE).map(::open).sortedWith(chronological.reversed()).take(limit)

        override suspend fun findUnsynced(userId: Long) =
            dao.findUnsynced(userId).map(::open).sortedWith(chronological)
    }

    private companion object {
        const val PREFIX = "smfi-audit-v1:"
        val chronological = compareBy<AuditLogEntity> { runCatching { Instant.parse(it.timestamp) }.getOrDefault(Instant.MIN) }
            .thenBy { it.id }
    }
}
