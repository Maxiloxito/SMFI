package cl.smfi.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.migration.Migration
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.sqlite.db.SupportSQLiteDatabase
import android.content.Context
import cl.smfi.data.crypto.KeystoreCipher

@Entity(
    tableName = "local_session",
    indices = [Index("userId", unique = true)]
)
data class LocalSessionEntity(
    @PrimaryKey val id: Int = SINGLE_SESSION,
    val tokenEncrypted: String,
    val userId: Long,
    val username: String,
    val fullName: String,
    val role: String,
    val deviceId: String,
    val createdAt: String,
    val expiresAt: String,
    val absoluteExpiresAt: String,
    val lastRenewedAt: String,
    val rememberMe: Boolean,
    val locked: Boolean = false,
) {
    companion object {
        const val SINGLE_SESSION = 1
    }
}

@Entity(tableName = "local_serna_pass")
data class LocalSernaPassEntity(
    @PrimaryKey val userId: Long,
    val codeHashEncrypted: String,
    val enabled: Boolean,
    val failedAttempts: Int = 0,
    val lockedUntil: String? = null,
    val reuseBlockedUntil: String? = null,
    val updatedAt: String,
)

@Entity(tableName = "pending_revocation")
data class PendingRevocationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tokenEncrypted: String,
    val deviceId: String,
    val createdAt: String,
)


@Entity(
    tableName = "inspection_draft",
    indices = [Index("documentId"), Index("userId"), Index("status")]
)
data class InspectionDraftEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val documentId: String,
    val operationId: String,
    val userId: Long,
    val deviceId: String,
    val folio: String,
    val folioStatus: String,
    val documentType: String,
    val status: String,
    val version: Int = 1,
    val serverVersion: Int? = null,
    val payloadJson: String,
    val payloadChecksum: String,
    val createdAt: String,
    val updatedAt: String,
    val lastSyncAttemptAt: String? = null,
    val lastSyncError: String? = null,
    val syncRetries: Int = 0,
)

@Entity(
    tableName = "inspection_evidence_local",
    indices = [Index("draftId"), Index("evidenceId")],
    foreignKeys = [ForeignKey(entity = InspectionDraftEntity::class, parentColumns = ["id"], childColumns = ["draftId"], onDelete = ForeignKey.CASCADE)]
)
data class InspectionEvidenceLocalEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val draftId: Long,
    val evidenceId: String,
    val serverEvidenceId: Long? = null,
    val fileName: String,
    val contentType: String,
    val sizeBytes: Int,
    val sha256: String,
    val capturedAt: String,
    val contentUri: String,
    val status: String,
    val chunkIndex: Int = 0,
    val totalChunks: Int = 1,
    val uploadedChunks: String = "",
    val createdAt: String,
    val updatedAt: String,
    val reason: String? = null,
)

@Entity(
    tableName = "sync_queue",
    indices = [Index("userId"), Index("status"), Index("documentId"), Index("operationId")]
)
data class SyncQueueEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val operationId: String,
    val documentId: String,
    val userId: Long,
    val deviceId: String,
    val entityType: String,
    val action: String,
    val baseVersion: Int? = null,
    val payloadJson: String,
    val payloadChecksum: String,
    val status: String,
    val serverVersion: Int? = null,
    val serverFolio: String? = null,
    val serverFolioStatus: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val createdAt: String,
    val updatedAt: String,
    val retries: Int = 0,
    val lastAttemptAt: String? = null,
    val serverEntityId: Long? = null,
    val origin: String? = null,
)

@Entity(
    tableName = "audit_log",
    indices = [Index("userId"), Index("timestamp"), Index("eventType")]
)
data class AuditLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val eventId: String,
    val userId: Long,
    val deviceId: String,
    val eventType: String,
    val entityType: String,
    val entityId: String?,
    val detailsJson: String?,
    val timestamp: String,
    val synced: Boolean = false,
    val syncedAt: String? = null,
)

@Entity(tableName = "catalog_species", indices = [Index("scientificNameNormalized"), Index("status")])
data class CatalogSpeciesEntity(
    @PrimaryKey val id: Long,
    val commonName: String,
    val scientificName: String,
    val scientificNameNormalized: String,
    val conservationCategory: String,
    val family: String?,
    val notes: String?,
    val status: String,
    val vedaStatus: String,
    val version: Int,
    val catalogVersion: Int,
    val createdAt: String,
    val updatedAt: String?,
    val archivedAt: String?,
    val encryptedValues: String? = null,
)

@Entity(tableName = "catalog_vedas", indices = [Index("speciesId"), Index("startsAt"), Index("endsAt")])
data class CatalogVedaEntity(
    @PrimaryKey val id: Long,
    val speciesId: Long,
    val commonName: String?,
    val scientificName: String?,
    val startsAt: String,
    val endsAt: String,
    val areas: String,
    val observations: String?,
    val status: String,
    val version: Int,
    val catalogVersion: Int,
    val createdAt: String,
    val updatedAt: String?,
    val archivedAt: String?,
    val pending: String? = null,
    val encryptedValues: String? = null,
)

@Entity(tableName = "catalog_territorial")
data class CatalogTerritorialEntity(
    @PrimaryKey val code: String,
    val name: String,
    val level: String,
    @androidx.room.ColumnInfo(defaultValue = "'UNIDADES_TERRITORIALES'") val source: String = "UNIDADES_TERRITORIALES",
    val parentCode: String? = null,
    val encryptedValues: String? = null,
)

@Entity(tableName = "catalog_metadata")
data class CatalogMetadataEntity(
    @PrimaryKey val name: String,
    val version: Int,
    val updatedAt: String,
    val ttlDays: Int = 30,
    val downloadedAt: String? = null,
)

@Dao
interface LocalSessionDao {
    @Query("SELECT * FROM local_session WHERE id = ${LocalSessionEntity.SINGLE_SESSION}")
    suspend fun current(): LocalSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: LocalSessionEntity)

    @Query("UPDATE local_session SET locked = :locked WHERE id = ${LocalSessionEntity.SINGLE_SESSION}")
    suspend fun setLocked(locked: Boolean)

    @Query("DELETE FROM local_session")
    suspend fun clear()
}

@Dao
interface LocalSernaPassDao {
    @Query("SELECT * FROM local_serna_pass WHERE userId = :userId")
    suspend fun find(userId: Long): LocalSernaPassEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: LocalSernaPassEntity)

    @Query("UPDATE local_serna_pass SET enabled = :enabled, failedAttempts = 0, lockedUntil = NULL, reuseBlockedUntil = :reuseBlockedUntil, updatedAt = :now WHERE userId = :userId")
    suspend fun setEnabled(userId: Long, enabled: Boolean, reuseBlockedUntil: String?, now: String)

    @Query("DELETE FROM local_serna_pass WHERE userId = :userId")
    suspend fun delete(userId: Long)
}

@Dao
interface PendingRevocationDao {
    @Query("SELECT * FROM pending_revocation ORDER BY id")
    suspend fun all(): List<PendingRevocationEntity>

    @Query("SELECT COUNT(*) FROM pending_revocation")
    suspend fun count(): Int

    @Insert
    suspend fun insert(record: PendingRevocationEntity)

    @Query("DELETE FROM pending_revocation WHERE id = :id")
    suspend fun delete(id: Long)
}


@Dao
interface InspectionDraftDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(draft: InspectionDraftEntity): Long

    @Query("UPDATE inspection_draft SET payloadJson = :payloadJson, payloadChecksum = :payloadChecksum, updatedAt = :updatedAt, status = :status WHERE id = :id")
    suspend fun updatePayload(id: Long, payloadJson: String, payloadChecksum: String, updatedAt: String, status: String): Int

    @Query("UPDATE inspection_draft SET status = :status, updatedAt = :updatedAt, lastSyncAttemptAt = :attemptAt, lastSyncError = :error, syncRetries = syncRetries + 1 WHERE id = :id")
    suspend fun markSyncAttempt(id: Long, status: String, updatedAt: String, attemptAt: String, error: String?): Int

    @Query("UPDATE inspection_draft SET status = :status, updatedAt = :updatedAt, version = :version, serverVersion = :serverVersion, folio = :folio, folioStatus = :folioStatus, lastSyncError = NULL, syncRetries = 0 WHERE id = :id")
    suspend fun markSynced(id: Long, status: String, updatedAt: String, version: Int, serverVersion: Int?, folio: String?, folioStatus: String?): Int

    @Query("UPDATE inspection_draft SET status = :status, updatedAt = :updatedAt, version = :version, serverVersion = :version, folio = :folio, folioStatus = 'DEFINITIVO' WHERE id = :id")
    suspend fun applyFolio(id: Long, status: String, updatedAt: String, version: Int, folio: String): Int

    @Query("UPDATE inspection_draft SET status = :status, updatedAt = :updatedAt, lastSyncError = :error, syncRetries = syncRetries + 1 WHERE id = :id")
    suspend fun markError(id: Long, status: String, updatedAt: String, error: String): Int

    @Query("UPDATE inspection_draft SET version = :version, serverVersion = :serverVersion, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateVersion(id: Long, version: Int, serverVersion: Int?, updatedAt: String): Int

    @Query("SELECT * FROM inspection_draft WHERE id = :id")
    suspend fun findById(id: Long): InspectionDraftEntity?

    @Query("SELECT * FROM inspection_draft WHERE documentId = :documentId AND userId = :userId")
    suspend fun findByDocumentId(documentId: String, userId: Long): InspectionDraftEntity?

    @Query("SELECT * FROM inspection_draft WHERE operationId = :operationId AND userId = :userId")
    suspend fun findByOperationId(operationId: String, userId: Long): InspectionDraftEntity?

    @Query("SELECT * FROM inspection_draft WHERE userId = :userId ORDER BY updatedAt DESC")
    suspend fun findAllByUser(userId: Long): List<InspectionDraftEntity>

    @Query("SELECT * FROM inspection_draft WHERE userId = :userId AND status IN (:statuses) ORDER BY updatedAt DESC")
    suspend fun findByStatuses(userId: Long, statuses: List<String>): List<InspectionDraftEntity>

    @Query("SELECT * FROM inspection_draft WHERE userId = :userId AND status = 'ERROR_SINCRONIZACION' ORDER BY updatedAt DESC")
    suspend fun findErrors(userId: Long): List<InspectionDraftEntity>

    @Query("DELETE FROM inspection_draft WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM inspection_draft WHERE userId = :userId")
    suspend fun clearUserData(userId: Long): Int

    @Query("SELECT DISTINCT d.* FROM inspection_draft d JOIN inspection_evidence_local e ON d.id = e.draftId WHERE d.userId = :userId AND d.serverVersion IS NOT NULL AND e.status IN ('PENDIENTE', 'ERROR_REINTENTABLE') ORDER BY d.updatedAt DESC")
    suspend fun getDraftsWithPendingEvidence(userId: Long): List<InspectionDraftEntity>

    @Query("SELECT documentId FROM inspection_draft WHERE userId = :userId AND deviceId = :deviceId AND serverVersion IS NOT NULL AND folioStatus = 'PROVISIONAL' AND status != 'ANULADO'")
    suspend fun findConfirmedProvisionalDocuments(userId: Long, deviceId: String): List<String>

    @Query("UPDATE inspection_draft SET operationId = :operationId WHERE id = :id")
    suspend fun updateOperationId(id: Long, operationId: String): Int
}

@Dao
interface InspectionEvidenceLocalDao {
    @Query("SELECT COUNT(*) FROM inspection_evidence_local e JOIN inspection_draft d ON d.id = e.draftId WHERE d.userId = :userId AND d.deviceId = :deviceId AND d.serverVersion IS NOT NULL AND e.status NOT IN ('SUBIDO', 'SUPERADO')")
    suspend fun countPending(userId: Long, deviceId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(evidence: InspectionEvidenceLocalEntity): Long

    @Query("SELECT * FROM inspection_evidence_local WHERE draftId = :draftId ORDER BY createdAt")
    suspend fun findByDraftId(draftId: Long): List<InspectionEvidenceLocalEntity>

    @Query("""
        SELECT e.* FROM inspection_evidence_local e JOIN inspection_draft d ON d.id = e.draftId
        WHERE d.userId = :userId AND d.documentType NOT IN ('CITACION', 'TRANSCRIPCION') AND e.contentType IN ('image/jpeg', 'image/png')
        ORDER BY julianday(e.capturedAt) DESC, e.id DESC
    """)
    suspend fun findGalleryByUser(userId: Long): List<InspectionEvidenceLocalEntity>

    @Query("SELECT * FROM inspection_evidence_local WHERE id = :id")
    suspend fun findById(id: Long): InspectionEvidenceLocalEntity?

    @Query("SELECT * FROM inspection_evidence_local WHERE evidenceId = :evidenceId AND draftId = :draftId")
    suspend fun findByEvidenceId(evidenceId: String, draftId: Long): InspectionEvidenceLocalEntity?

    @Query("""
        UPDATE inspection_evidence_local SET status = 'ERROR_REINTENTABLE', uploadedChunks = '', updatedAt = :updatedAt
        WHERE status = 'ERROR' AND uploadedChunks LIKE 'Illegal input:%EvidenceChunkResponse%'
        AND draftId IN (SELECT id FROM inspection_draft WHERE userId = :userId AND deviceId = :deviceId)
    """)
    suspend fun recoverUnreadableReceipts(userId: Long, deviceId: String, updatedAt: String)

    @Query("UPDATE inspection_evidence_local SET status = :status, serverEvidenceId = :serverId, uploadedChunks = :chunks, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateStatus(id: Long, status: String, serverId: Long?, chunks: String, updatedAt: String): Int

    @Query("UPDATE inspection_evidence_local SET status = :status, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateStatus(id: Long, status: String, updatedAt: String): Int

    @Query("UPDATE inspection_evidence_local SET chunkIndex = :idx, totalChunks = :total, uploadedChunks = :chunks, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateChunks(id: Long, idx: Int, total: Int, chunks: String, updatedAt: String): Int

    @Query("DELETE FROM inspection_evidence_local WHERE id = :id")
    suspend fun delete(id: Long): Int

    @Query("DELETE FROM inspection_evidence_local WHERE draftId = :draftId")
    suspend fun deleteByDraftId(draftId: Long): Int

    @Query("DELETE FROM inspection_evidence_local WHERE draftId IN (SELECT id FROM inspection_draft WHERE userId = :userId)")
    suspend fun clearUserData(userId: Long): Int
}

data class PendingQueueRow(val entityType: String, val documentId: String, val status: String)

@Dao
interface SyncQueueDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: SyncQueueEntity): Long

    @Query("SELECT * FROM sync_queue WHERE id = :id")
    suspend fun findById(id: Long): SyncQueueEntity?

    @Query("SELECT * FROM sync_queue WHERE operationId = :operationId AND userId = :userId")
    suspend fun findByOperationId(operationId: String, userId: Long): SyncQueueEntity?

    @Query("SELECT * FROM sync_queue WHERE userId = :userId AND status = 'PENDIENTE' ORDER BY createdAt")
    suspend fun findPending(userId: Long): List<SyncQueueEntity>

    @Query("SELECT * FROM sync_queue WHERE userId = :userId AND status IN ('PENDIENTE', 'EN_SINCRONIZACION', 'ERROR') ORDER BY createdAt, id")
    suspend fun findRetryable(userId: Long): List<SyncQueueEntity>

    @Query("SELECT * FROM sync_queue WHERE userId = :userId AND deviceId = :deviceId AND documentId = :documentId ORDER BY id")
    suspend fun findByDocument(userId: Long, deviceId: String, documentId: String): List<SyncQueueEntity>

    @Query("SELECT DISTINCT documentId FROM sync_queue WHERE userId = :userId AND deviceId = :deviceId AND status NOT IN ('SINCRONIZADO', 'SUPERADO')")
    suspend fun outstandingDocuments(userId: Long, deviceId: String): List<String>

    @Query("SELECT entityType, documentId, status FROM sync_queue WHERE userId = :userId AND deviceId = :deviceId AND status NOT IN ('SINCRONIZADO', 'SUPERADO')")
    suspend fun outstandingByType(userId: Long, deviceId: String): List<PendingQueueRow>

    @Query("SELECT DISTINCT documentId FROM sync_queue WHERE userId = :userId AND deviceId = :deviceId AND entityType NOT IN ('ESPECIES', 'VEDAS') AND status IN ('CONFLICTO', 'RECHAZADO')")
    suspend fun findFailedDocuments(userId: Long, deviceId: String): List<String>

    @Query("SELECT * FROM sync_queue WHERE userId = :userId AND deviceId = :deviceId AND entityType IN ('ESPECIES', 'VEDAS') AND status NOT IN ('SINCRONIZADO', 'SUPERADO') ORDER BY id")
    suspend fun pendingCatalogChanges(userId: Long, deviceId: String): List<SyncQueueEntity>

    @Query("UPDATE sync_queue SET status = 'SINCRONIZADO', updatedAt = :now, serverEntityId = :entityId, serverVersion = :version, errorCode = NULL, errorMessage = NULL WHERE id = :id")
    suspend fun markCatalogSynced(id: Long, entityId: Long, version: Int, now: String)

    @Query("UPDATE sync_queue SET status = 'SUPERADO', updatedAt = :updatedAt WHERE id = :id")
    suspend fun markSuperseded(id: Long, updatedAt: String): Int

    @Query("UPDATE sync_queue SET status = 'ERROR', errorCode = NULL, errorMessage = NULL, updatedAt = :updatedAt WHERE id = :id AND status = 'RECHAZADO'")
    suspend fun retryRejected(id: Long, updatedAt: String): Int

    @Query("SELECT * FROM sync_queue WHERE userId = :userId ORDER BY createdAt DESC")
    suspend fun findAllByUser(userId: Long): List<SyncQueueEntity>

    @Query("UPDATE sync_queue SET status = :status, updatedAt = :updatedAt, retries = retries + 1, lastAttemptAt = :attemptAt WHERE id = :id")
    suspend fun markSyncing(id: Long, status: String, updatedAt: String, attemptAt: String): Int

    @Query("UPDATE sync_queue SET status = 'SINCRONIZADO', updatedAt = :updatedAt, serverVersion = :version, serverFolio = :folio, serverFolioStatus = :folioStatus WHERE id = :id")
    suspend fun markSynced(id: Long, updatedAt: String, version: Int, folio: String?, folioStatus: String?): Int

    @Query("UPDATE sync_queue SET status = 'ERROR', updatedAt = :updatedAt, errorCode = :code, errorMessage = :msg, retries = retries + 1, lastAttemptAt = :attemptAt WHERE id = :id")
    suspend fun markError(id: Long, updatedAt: String, code: String, msg: String, attemptAt: String): Int

    @Query("UPDATE sync_queue SET status = 'ERROR', updatedAt = :updatedAt, errorCode = 'SYNC_INTERRUPTED' WHERE id = :id AND status = 'EN_SINCRONIZACION'")
    suspend fun markInterrupted(id: Long, updatedAt: String): Int

    @Query("UPDATE sync_queue SET status = 'CONFLICTO', updatedAt = :updatedAt, serverVersion = :version, errorCode = :code, errorMessage = :msg WHERE id = :id")
    suspend fun markConflict(id: Long, updatedAt: String, version: Int?, code: String?, msg: String?): Int

    @Query("UPDATE sync_queue SET status = 'RECHAZADO', updatedAt = :updatedAt, errorCode = :code, errorMessage = :msg WHERE id = :id")
    suspend fun markRejected(id: Long, updatedAt: String, code: String?, msg: String?): Int

    @Query("DELETE FROM sync_queue WHERE id = :id")
    suspend fun delete(id: Long): Int

    @Query("DELETE FROM sync_queue WHERE userId = :userId")
    suspend fun clearUserData(userId: Long): Int

    @Query("DELETE FROM sync_queue WHERE userId = :userId AND documentId = :documentId")
    suspend fun deleteByDocument(userId: Long, documentId: String): Int

    @Query("SELECT * FROM sync_queue WHERE userId = :userId AND documentId = :documentId AND status = 'EN_SINCRONIZACION' ORDER BY createdAt LIMIT 1")
    suspend fun findSendingByDocument(userId: Long, documentId: String): SyncQueueEntity?

    @Query("SELECT * FROM sync_queue WHERE userId = :userId AND documentId = :documentId AND action = :action AND status IN ('PENDIENTE', 'EN_SINCRONIZACION', 'ERROR', 'CONFLICTO') ORDER BY createdAt LIMIT 1")
    suspend fun findByDocumentAndAction(userId: Long, documentId: String, action: String): SyncQueueEntity?

    @Query("SELECT * FROM sync_queue WHERE userId = :userId AND documentId = :documentId AND action = 'UPDATE' AND status IN ('PENDIENTE', 'ERROR', 'CONFLICTO') ORDER BY createdAt LIMIT 1")
    suspend fun findPendingUpdateByDocument(userId: Long, documentId: String): SyncQueueEntity?

    @Query("SELECT * FROM sync_queue WHERE userId = :userId AND documentId = :documentId AND action = 'CLOSE' AND status IN ('PENDIENTE', 'ERROR', 'CONFLICTO') ORDER BY createdAt LIMIT 1")
    suspend fun findPendingCloseByDocument(userId: Long, documentId: String): SyncQueueEntity?

    @Query("UPDATE sync_queue SET baseVersion = :baseVersion, updatedAt = :updatedAt WHERE id = :id AND baseVersion IS NULL AND status = 'PENDIENTE' AND lastAttemptAt IS NULL")
    suspend fun setBaseVersion(id: Long, baseVersion: Int, updatedAt: String): Int

    @Query("UPDATE sync_queue SET baseVersion = :toVersion, updatedAt = :updatedAt WHERE id = :id AND status = 'PENDIENTE' AND lastAttemptAt IS NULL AND baseVersion = :fromVersion")
    suspend fun rebasePendingOperation(id: Long, fromVersion: Int, toVersion: Int, updatedAt: String): Int

    @Query("UPDATE sync_queue SET payloadJson = :payloadJson, payloadChecksum = :checksum, updatedAt = :updatedAt WHERE id = :id AND status = 'PENDIENTE' AND lastAttemptAt IS NULL")
    suspend fun updatePayload(id: Long, payloadJson: String, checksum: String, updatedAt: String): Int
}

@Dao
interface CatalogSpeciesDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(species: List<CatalogSpeciesEntity>)

    @Query("SELECT * FROM catalog_species")
    suspend fun all(): List<CatalogSpeciesEntity>

    @Query("SELECT * FROM catalog_species WHERE status = 'ACTIVA' ORDER BY commonName")
    suspend fun findActive(): List<CatalogSpeciesEntity>

    @Query("SELECT * FROM catalog_species WHERE id = :id")
    suspend fun findById(id: Long): CatalogSpeciesEntity?

    @Query("SELECT * FROM catalog_species WHERE scientificNameNormalized = :normalized")
    suspend fun findByScientificName(normalized: String): CatalogSpeciesEntity?

    @Query("SELECT * FROM catalog_species WHERE commonName LIKE :query ORDER BY commonName LIMIT 50")
    suspend fun searchByCommonName(query: String): List<CatalogSpeciesEntity>

    @Query("SELECT * FROM catalog_species WHERE scientificNameNormalized LIKE :query ORDER BY scientificName LIMIT 50")
    suspend fun searchByScientificName(query: String): List<CatalogSpeciesEntity>

    @Query("DELETE FROM catalog_species")
    suspend fun clear()
}

@Dao
interface CatalogVedaDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(vedas: List<CatalogVedaEntity>)

    @Query("SELECT * FROM catalog_vedas")
    suspend fun all(): List<CatalogVedaEntity>

    @Query("SELECT * FROM catalog_vedas WHERE speciesId = :speciesId AND status IN ('ACTIVA', 'PROGRAMADA') AND endsAt >= :now ORDER BY startsAt")
    suspend fun findActiveBySpecies(speciesId: Long, now: String): List<CatalogVedaEntity>

    @Query("SELECT * FROM catalog_vedas WHERE speciesId IN (:ids) AND status != 'ARCHIVADA'")
    suspend fun forSpecies(ids: List<Long>): List<CatalogVedaEntity>

    @Query("SELECT * FROM catalog_vedas WHERE id = :id")
    suspend fun findById(id: Long): CatalogVedaEntity?

    @Query("DELETE FROM catalog_vedas")
    suspend fun clear()
}

@Dao
interface CatalogTerritorialDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(areas: List<CatalogTerritorialEntity>)

    @Query("SELECT * FROM catalog_territorial WHERE name = :name")
    suspend fun findByName(name: String): CatalogTerritorialEntity?

    @Query("SELECT * FROM catalog_territorial ORDER BY name")
    suspend fun all(): List<CatalogTerritorialEntity>

    @Query("DELETE FROM catalog_territorial WHERE source = :source")
    suspend fun clearSource(source: String)

    @Query("DELETE FROM catalog_territorial")
    suspend fun clear()
}

@Dao
interface CatalogMetadataDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(meta: CatalogMetadataEntity)

    @Query("SELECT * FROM catalog_metadata WHERE name = :name")
    suspend fun find(name: String): CatalogMetadataEntity?

    @Query("SELECT * FROM catalog_metadata")
    suspend fun all(): List<CatalogMetadataEntity>

    @Query("SELECT * FROM catalog_metadata")
    fun observe(): kotlinx.coroutines.flow.Flow<List<CatalogMetadataEntity>>
}

@Dao
interface AuditLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: AuditLogEntity): Long

    @Query("SELECT * FROM audit_log WHERE userId = :userId ORDER BY timestamp DESC LIMIT :limit")
    suspend fun findByUser(userId: Long, limit: Int = 100): List<AuditLogEntity>

    @Query("SELECT * FROM audit_log WHERE userId = :userId AND synced = 0 ORDER BY timestamp")
    suspend fun findUnsynced(userId: Long): List<AuditLogEntity>

    @Query("UPDATE audit_log SET synced = 1, syncedAt = :syncedAt WHERE id = :id")
    suspend fun markSynced(id: Long, syncedAt: String): Int

    @Query("DELETE FROM audit_log WHERE userId = :userId")
    suspend fun clearUserData(userId: Long): Int

    @Query("DELETE FROM audit_log WHERE userId = :userId AND deviceId = :deviceId AND synced = 1")
    suspend fun clearSynced(userId: Long, deviceId: String): Int

    @Query("SELECT syncedAt FROM audit_log WHERE userId = :userId AND deviceId = :deviceId AND synced = 1 ORDER BY id DESC LIMIT 1")
    suspend fun lastReceipt(userId: Long, deviceId: String): String?
}

@Database(
    entities = [
        LocalSessionEntity::class,
        LocalSernaPassEntity::class,
        PendingRevocationEntity::class,
        InspectionDraftEntity::class,
        InspectionCacheEntity::class,
        InspectionEditEntity::class,
        ReservedFolioEntity::class,
        InspectionEvidenceLocalEntity::class,
        SyncQueueEntity::class,
        AuditLogEntity::class,
        CatalogSpeciesEntity::class,
        CatalogVedaEntity::class,
        CatalogTerritorialEntity::class,
        CatalogMetadataEntity::class,
        CatalogDetailEntity::class,
    ],
    version = 8,
    exportSchema = true,
)
abstract class SmfiDatabase : RoomDatabase() {
    abstract fun sessionDao(): LocalSessionDao
    abstract fun sernaPassDao(): LocalSernaPassDao
    abstract fun pendingRevocationDao(): PendingRevocationDao
    protected abstract fun storedInspectionDraftDao(): InspectionDraftDao
    abstract fun inspectionCacheDao(): InspectionCacheDao
    abstract fun reservedFolioDao(): ReservedFolioDao
    abstract fun inspectionEvidenceLocalDao(): InspectionEvidenceLocalDao
    protected abstract fun storedSyncQueueDao(): SyncQueueDao
    protected abstract fun storedAuditLogDao(): AuditLogDao
    protected abstract fun storedCatalogSpeciesDao(): CatalogSpeciesDao
    protected abstract fun storedCatalogVedaDao(): CatalogVedaDao
    protected abstract fun storedCatalogTerritorialDao(): CatalogTerritorialDao
    abstract fun catalogMetadataDao(): CatalogMetadataDao
    internal abstract fun catalogDetailDao(): CatalogDetailDao

    internal var payloadEncryption: PayloadEncryption? = null
    internal var catalogEncryption: CatalogCacheEncryption? = null
    internal var auditEncryption: AuditQueueEncryption? = null
    private val draftDao by lazy { storedInspectionDraftDao().let { payloadEncryption?.wrap(it) ?: it } }
    private val queueDao by lazy { storedSyncQueueDao().let { payloadEncryption?.wrap(it) ?: it } }
    fun inspectionDraftDao(): InspectionDraftDao = draftDao
    fun syncQueueDao(): SyncQueueDao = queueDao
    private val auditDao by lazy { storedAuditLogDao().let { auditEncryption?.wrap(it) ?: it } }
    fun auditLogDao(): AuditLogDao = auditDao
    private val cachedSpeciesDao by lazy { storedCatalogSpeciesDao().let { catalogEncryption?.wrap(it) ?: it } }
    private val cachedVedaDao by lazy { storedCatalogVedaDao().let { catalogEncryption?.wrap(it) ?: it } }
    private val cachedTerritorialDao by lazy { storedCatalogTerritorialDao().let { catalogEncryption?.wrap(it) ?: it } }
    fun catalogSpeciesDao(): CatalogSpeciesDao = cachedSpeciesDao
    fun catalogVedaDao(): CatalogVedaDao = cachedVedaDao
    fun catalogTerritorialDao(): CatalogTerritorialDao = cachedTerritorialDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_local_session_userId` ON `local_session` (`userId`)")

                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS `inspection_draft` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `documentId` TEXT NOT NULL,
                        `operationId` TEXT NOT NULL,
                        `userId` INTEGER NOT NULL,
                        `deviceId` TEXT NOT NULL,
                        `folio` TEXT NOT NULL,
                        `folioStatus` TEXT NOT NULL,
                        `documentType` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `version` INTEGER NOT NULL,
                        `serverVersion` INTEGER,
                        `payloadJson` TEXT NOT NULL,
                        `payloadChecksum` TEXT NOT NULL,
                        `createdAt` TEXT NOT NULL,
                        `updatedAt` TEXT NOT NULL,
                        `lastSyncAttemptAt` TEXT,
                        `lastSyncError` TEXT,
                        `syncRetries` INTEGER NOT NULL
                    )
                """.trimIndent())
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_inspection_draft_documentId` ON `inspection_draft` (`documentId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_inspection_draft_userId` ON `inspection_draft` (`userId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_inspection_draft_status` ON `inspection_draft` (`status`)")

                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS `inspection_evidence_local` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `draftId` INTEGER NOT NULL,
                        `evidenceId` TEXT NOT NULL,
                        `serverEvidenceId` INTEGER,
                        `fileName` TEXT NOT NULL,
                        `contentType` TEXT NOT NULL,
                        `sizeBytes` INTEGER NOT NULL,
                        `sha256` TEXT NOT NULL,
                        `capturedAt` TEXT NOT NULL,
                        `contentUri` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `chunkIndex` INTEGER NOT NULL,
                        `totalChunks` INTEGER NOT NULL,
                        `uploadedChunks` TEXT NOT NULL,
                        `createdAt` TEXT NOT NULL,
                        `updatedAt` TEXT NOT NULL,
                        FOREIGN KEY(`draftId`) REFERENCES `inspection_draft`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                """.trimIndent())
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_inspection_evidence_local_draftId` ON `inspection_evidence_local` (`draftId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_inspection_evidence_local_evidenceId` ON `inspection_evidence_local` (`evidenceId`)")

                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS `sync_queue` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `operationId` TEXT NOT NULL,
                        `documentId` TEXT NOT NULL,
                        `userId` INTEGER NOT NULL,
                        `deviceId` TEXT NOT NULL,
                        `entityType` TEXT NOT NULL,
                        `action` TEXT NOT NULL,
                        `baseVersion` INTEGER,
                        `payloadJson` TEXT NOT NULL,
                        `payloadChecksum` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `serverVersion` INTEGER,
                        `serverFolio` TEXT,
                        `serverFolioStatus` TEXT,
                        `errorCode` TEXT,
                        `errorMessage` TEXT,
                        `createdAt` TEXT NOT NULL,
                        `updatedAt` TEXT NOT NULL,
                        `retries` INTEGER NOT NULL,
                        `lastAttemptAt` TEXT
                    )
                """.trimIndent())
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_queue_userId` ON `sync_queue` (`userId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_queue_status` ON `sync_queue` (`status`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_queue_documentId` ON `sync_queue` (`documentId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_queue_operationId` ON `sync_queue` (`operationId`)")

                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS `catalog_species` (
                        `id` INTEGER NOT NULL,
                        `commonName` TEXT NOT NULL,
                        `scientificName` TEXT NOT NULL,
                        `scientificNameNormalized` TEXT NOT NULL,
                        `conservationCategory` TEXT NOT NULL,
                        `family` TEXT,
                        `notes` TEXT,
                        `status` TEXT NOT NULL,
                        `vedaStatus` TEXT NOT NULL,
                        `version` INTEGER NOT NULL,
                        `catalogVersion` INTEGER NOT NULL,
                        `createdAt` TEXT NOT NULL,
                        `updatedAt` TEXT,
                        `archivedAt` TEXT,
                        PRIMARY KEY(`id`)
                    )
                """.trimIndent())
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_catalog_species_scientificNameNormalized` ON `catalog_species` (`scientificNameNormalized`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_catalog_species_status` ON `catalog_species` (`status`)")

                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS `catalog_vedas` (
                        `id` INTEGER NOT NULL,
                        `speciesId` INTEGER NOT NULL,
                        `commonName` TEXT,
                        `scientificName` TEXT,
                        `startsAt` TEXT NOT NULL,
                        `endsAt` TEXT NOT NULL,
                        `areas` TEXT NOT NULL,
                        `observations` TEXT,
                        `status` TEXT NOT NULL,
                        `version` INTEGER NOT NULL,
                        `catalogVersion` INTEGER NOT NULL,
                        `createdAt` TEXT NOT NULL,
                        `updatedAt` TEXT,
                        `archivedAt` TEXT,
                        PRIMARY KEY(`id`)
                    )
                """.trimIndent())
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_catalog_vedas_speciesId` ON `catalog_vedas` (`speciesId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_catalog_vedas_startsAt` ON `catalog_vedas` (`startsAt`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_catalog_vedas_endsAt` ON `catalog_vedas` (`endsAt`)")

                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS `catalog_territorial` (
                        `id` INTEGER NOT NULL,
                        `name` TEXT NOT NULL,
                        `level` TEXT NOT NULL,
                        `parentId` INTEGER,
                        PRIMARY KEY(`id`)
                    )
                """.trimIndent())

                database.execSQL("""
                    CREATE TABLE IF NOT EXISTS `catalog_metadata` (
                        `name` TEXT NOT NULL,
                        `version` INTEGER NOT NULL,
                        `updatedAt` TEXT NOT NULL,
                        `ttlDays` INTEGER NOT NULL,
                        PRIMARY KEY(`name`)
                    )
                """.trimIndent())
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_local_session_userId` ON `local_session` (`userId`)")
                database.execSQL(""" 
                    CREATE TABLE IF NOT EXISTS `audit_log` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `eventId` TEXT NOT NULL,
                        `userId` INTEGER NOT NULL,
                        `deviceId` TEXT NOT NULL,
                        `eventType` TEXT NOT NULL,
                        `entityType` TEXT NOT NULL,
                        `entityId` TEXT,
                        `detailsJson` TEXT,
                        `timestamp` TEXT NOT NULL,
                        `synced` INTEGER NOT NULL DEFAULT 0,
                        `syncedAt` TEXT
                    )
                """.trimIndent())
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_audit_log_userId` ON `audit_log` (`userId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_audit_log_timestamp` ON `audit_log` (`timestamp`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_audit_log_eventType` ON `audit_log` (`eventType`)")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("DROP TABLE catalog_territorial")
                database.execSQL(
                    "CREATE TABLE catalog_territorial (code TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, level TEXT NOT NULL)"
                )
                database.execSQL("DELETE FROM catalog_metadata WHERE name = 'UNIDADES_TERRITORIALES'")
                database.execSQL("ALTER TABLE catalog_metadata ADD COLUMN downloadedAt TEXT")
                database.execSQL(
                    "UPDATE inspection_draft SET status = 'CERRADA' WHERE EXISTS (" +
                        "SELECT 1 FROM sync_queue WHERE sync_queue.userId = inspection_draft.userId " +
                        "AND sync_queue.documentId = inspection_draft.documentId AND action = 'CLOSE' AND status = 'SINCRONIZADO')"
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.createInspectionCacheTable()
                database.createReservedFolioTable()
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE inspection_cache ADD COLUMN documentType TEXT NOT NULL DEFAULT 'INSPECCION'")
                database.execSQL("ALTER TABLE inspection_evidence_local ADD COLUMN reason TEXT")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                for (table in listOf("catalog_species", "catalog_vedas", "catalog_territorial")) {
                    database.execSQL("ALTER TABLE $table ADD COLUMN encryptedValues TEXT")
                }
                database.execSQL("ALTER TABLE catalog_vedas ADD COLUMN pending TEXT")
                database.execSQL("ALTER TABLE catalog_territorial ADD COLUMN source TEXT NOT NULL DEFAULT 'UNIDADES_TERRITORIALES'")
                database.execSQL("ALTER TABLE catalog_territorial ADD COLUMN parentCode TEXT")
                database.execSQL("ALTER TABLE sync_queue ADD COLUMN serverEntityId INTEGER")
                database.execSQL("ALTER TABLE sync_queue ADD COLUMN origin TEXT")
                database.execSQL("CREATE TABLE catalog_detail (userId INTEGER NOT NULL, deviceId TEXT NOT NULL, catalog TEXT NOT NULL, recordId INTEGER NOT NULL, value TEXT NOT NULL, PRIMARY KEY (userId, deviceId, catalog, recordId))")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE reserved_folio ADD COLUMN returned INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun build(context: Context): SmfiDatabase {
            val cipher = KeystoreCipher("smfi_inspection_payloads")
            val encryption = PayloadEncryption(cipher::encrypt, cipher::decrypt)
            val catalogs = CatalogCacheEncryption(KeystoreCipher("smfi_catalogs"))
            val audit = AuditQueueEncryption(KeystoreCipher("smfi_audit_queue"))
            return Room.databaseBuilder(context, SmfiDatabase::class.java, "smfi.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
                .addCallback(encryption)
                .addCallback(catalogs)
                .addCallback(audit)
                .build().also {
                    it.payloadEncryption = encryption
                    it.catalogEncryption = catalogs
                    it.auditEncryption = audit
                }
        }
    }
}
