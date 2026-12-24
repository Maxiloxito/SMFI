package cl.smfi.data.db

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

internal class PayloadEncryption(
    private val encrypt: (String, String) -> String,
    private val decrypt: (String, String) -> String,
) : RoomDatabase.Callback() {
    private fun draftContext(userId: Long, deviceId: String, documentId: String) =
        "draft/$userId/$deviceId/$documentId"

    private fun queueContext(userId: Long, deviceId: String, documentId: String, operationId: String) =
        "queue/$userId/$deviceId/$documentId/$operationId"

    private fun InspectionDraftEntity.context() = draftContext(userId, deviceId, documentId)
    private fun SyncQueueEntity.context() = queueContext(userId, deviceId, documentId, operationId)

    private fun seal(payload: String, context: String) = PREFIX + encrypt(payload, context)
    private fun open(payload: String, context: String): String {
        check(payload.startsWith(PREFIX)) { "La carga local no está cifrada." }
        return decrypt(payload.removePrefix(PREFIX), context)
    }

    private fun InspectionDraftEntity.decoded() = copy(payloadJson = open(payloadJson, context()))
    private fun SyncQueueEntity.decoded() = copy(payloadJson = open(payloadJson, context()))

    override fun onOpen(db: SupportSQLiteDatabase) {
        db.query("PRAGMA secure_delete = ON").use { it.moveToFirst() }
        db.beginTransaction()
        val migrated = try {
            val drafts = sealLegacyRows(db, "inspection_draft")
            val queue = sealLegacyRows(db, "sync_queue")
            db.setTransactionSuccessful()
            drafts || queue
        } finally {
            db.endTransaction()
        }
        if (migrated) db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
    }

    private fun sealLegacyRows(db: SupportSQLiteDatabase, table: String): Boolean {
        var lastId = 0L
        while (true) {
            val updates = db.query(
                "SELECT id, userId, deviceId, documentId, operationId, payloadJson FROM $table " +
                    "WHERE id > ? AND payloadJson NOT LIKE ? ORDER BY id LIMIT 100",
                arrayOf<Any>(lastId, "$PREFIX%"),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        lastId = cursor.getLong(0)
                        val userId = cursor.getLong(1)
                        val deviceId = cursor.getString(2)
                        val documentId = cursor.getString(3)
                        val context = if (table == "sync_queue") {
                            queueContext(userId, deviceId, documentId, cursor.getString(4))
                        } else draftContext(userId, deviceId, documentId)
                        add(lastId to seal(cursor.getString(5), context))
                    }
                }
            }
            if (updates.isEmpty()) return lastId != 0L
            for ((id, payload) in updates) {
                db.execSQL("UPDATE $table SET payloadJson = ? WHERE id = ?", arrayOf<Any>(payload, id))
            }
        }
    }

    fun wrap(dao: InspectionDraftDao): InspectionDraftDao = object : InspectionDraftDao by dao {
        override suspend fun insert(draft: InspectionDraftEntity) =
            dao.insert(draft.copy(payloadJson = seal(draft.payloadJson, draft.context())))

        override suspend fun updatePayload(id: Long, payloadJson: String, payloadChecksum: String, updatedAt: String, status: String): Int {
            val draft = dao.findById(id) ?: return 0
            return dao.updatePayload(id, seal(payloadJson, draft.context()), payloadChecksum, updatedAt, status)
        }

        override suspend fun findById(id: Long) = dao.findById(id)?.decoded()
        override suspend fun findByDocumentId(documentId: String, userId: Long) = dao.findByDocumentId(documentId, userId)?.decoded()
        override suspend fun findByOperationId(operationId: String, userId: Long) = dao.findByOperationId(operationId, userId)?.decoded()
        override suspend fun findAllByUser(userId: Long) = dao.findAllByUser(userId).map { it.decoded() }
        override suspend fun findByStatuses(userId: Long, statuses: List<String>) = dao.findByStatuses(userId, statuses).map { it.decoded() }
        override suspend fun findErrors(userId: Long) = dao.findErrors(userId).map { it.decoded() }
        override suspend fun getDraftsWithPendingEvidence(userId: Long) = dao.getDraftsWithPendingEvidence(userId).map { it.decoded() }
    }

    fun wrap(dao: SyncQueueDao): SyncQueueDao = object : SyncQueueDao by dao {
        override suspend fun insert(item: SyncQueueEntity) =
            dao.insert(item.copy(payloadJson = seal(item.payloadJson, item.context())))

        override suspend fun updatePayload(id: Long, payloadJson: String, checksum: String, updatedAt: String): Int {
            val item = dao.findById(id) ?: return 0
            return dao.updatePayload(id, seal(payloadJson, item.context()), checksum, updatedAt)
        }

        override suspend fun findById(id: Long) = dao.findById(id)?.decoded()
        override suspend fun findByOperationId(operationId: String, userId: Long) = dao.findByOperationId(operationId, userId)?.decoded()
        override suspend fun findPending(userId: Long) = dao.findPending(userId).map { it.decoded() }
        override suspend fun findRetryable(userId: Long) = dao.findRetryable(userId).map { it.decoded() }
        override suspend fun findByDocument(userId: Long, deviceId: String, documentId: String) =
            dao.findByDocument(userId, deviceId, documentId).map { it.decoded() }
        override suspend fun findAllByUser(userId: Long) = dao.findAllByUser(userId).map { it.decoded() }
        override suspend fun findSendingByDocument(userId: Long, documentId: String) = dao.findSendingByDocument(userId, documentId)?.decoded()
        override suspend fun pendingCatalogChanges(userId: Long, deviceId: String) =
            dao.pendingCatalogChanges(userId, deviceId).map { it.decoded() }
        override suspend fun findByDocumentAndAction(userId: Long, documentId: String, action: String) =
            dao.findByDocumentAndAction(userId, documentId, action)?.decoded()
        override suspend fun findPendingUpdateByDocument(userId: Long, documentId: String) = dao.findPendingUpdateByDocument(userId, documentId)?.decoded()
        override suspend fun findPendingCloseByDocument(userId: Long, documentId: String) = dao.findPendingCloseByDocument(userId, documentId)?.decoded()
    }

    private companion object {
        const val PREFIX = "smfi-enc-v1:"
    }
}
