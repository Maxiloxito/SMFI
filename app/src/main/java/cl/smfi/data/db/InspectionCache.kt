package cl.smfi.data.db

import androidx.room.Dao
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "inspection_cache", primaryKeys = ["userId", "documentId"])
data class InspectionCacheEntity(
    val userId: Long,
    val documentId: String,
    val version: Int,
    val detail: Boolean,
    val snapshot: String,
    @ColumnInfo(defaultValue = "'INSPECCION'") val documentType: String = "INSPECCION",
)

@Dao
interface InspectionCacheDao {
    @Query("SELECT * FROM inspection_cache WHERE userId = :userId AND documentType = :type")
    suspend fun list(userId: Long, type: String = "INSPECCION"): List<InspectionCacheEntity>

    @Query("SELECT * FROM inspection_cache WHERE userId = :userId AND documentId = :documentId AND documentType = :type")
    suspend fun find(userId: Long, documentId: String, type: String = "INSPECCION"): InspectionCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entry: InspectionCacheEntity)

    @Insert
    suspend fun addEdit(entry: InspectionEditEntity)

    @Query("SELECT * FROM inspection_edit WHERE userId = :userId AND documentId = :documentId ORDER BY id DESC")
    suspend fun edits(userId: Long, documentId: String): List<InspectionEditEntity>
}

@Entity(tableName = "inspection_edit", indices = [androidx.room.Index(value = ["userId", "documentId"])])
data class InspectionEditEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val userId: Long,
    val documentId: String,
    val operationId: String,
    val data: String,
)

internal fun SupportSQLiteDatabase.createInspectionCacheTable() {
    execSQL(
        "CREATE TABLE inspection_cache (userId INTEGER NOT NULL, documentId TEXT NOT NULL, " +
            "version INTEGER NOT NULL, detail INTEGER NOT NULL, snapshot TEXT NOT NULL, PRIMARY KEY (userId, documentId))"
    )
    execSQL(
        "CREATE TABLE inspection_edit (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, userId INTEGER NOT NULL, " +
            "documentId TEXT NOT NULL, operationId TEXT NOT NULL, data TEXT NOT NULL)"
    )
    execSQL("CREATE INDEX index_inspection_edit_userId_documentId ON inspection_edit (userId, documentId)")
}
