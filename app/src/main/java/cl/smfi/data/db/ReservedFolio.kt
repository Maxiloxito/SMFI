package cl.smfi.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "reserved_folio", primaryKeys = ["userId", "deviceId", "documentType", "number"])
data class ReservedFolioEntity(
    val userId: Long,
    val deviceId: String,
    val documentType: String,
    val number: Long,
    val documentId: String? = null,
    @ColumnInfo(defaultValue = "0") val returned: Boolean = false,
)

@Dao
interface ReservedFolioDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(items: List<ReservedFolioEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun returnIssued(item: ReservedFolioEntity): Long

    @Query("SELECT COUNT(*) FROM reserved_folio WHERE userId = :userId AND deviceId = :deviceId AND documentType = :type AND documentId IS NULL")
    fun observeBalance(userId: Long, deviceId: String, type: String): Flow<Int>

    @Query("SELECT COUNT(*) FROM reserved_folio WHERE userId = :userId AND deviceId = :deviceId AND documentType = :type AND documentId IS NULL")
    suspend fun balance(userId: Long, deviceId: String, type: String): Int

    @Query("SELECT MIN(number) FROM reserved_folio WHERE userId = :userId AND deviceId = :deviceId AND documentType = :type AND documentId IS NULL")
    suspend fun nextNumber(userId: Long, deviceId: String, type: String): Long?

    @Query("SELECT MIN(number) FROM reserved_folio WHERE userId = :userId AND deviceId = :deviceId AND documentType = :type AND documentId IS NULL AND returned = 1")
    suspend fun nextReturned(userId: Long, deviceId: String, type: String): Long?

    @Query("UPDATE reserved_folio SET documentId = :documentId WHERE userId = :userId AND deviceId = :deviceId AND documentType = :type AND number = :number AND documentId IS NULL")
    suspend fun take(userId: Long, deviceId: String, type: String, number: Long, documentId: String): Int

    @Query("UPDATE reserved_folio SET documentId = NULL WHERE userId = :userId AND deviceId = :deviceId AND documentType = :type AND documentId = :documentId")
    suspend fun returnUnused(userId: Long, deviceId: String, type: String, documentId: String): Int
}

internal fun SupportSQLiteDatabase.createReservedFolioTable() {
    execSQL(
        """CREATE TABLE IF NOT EXISTS `reserved_folio` (
            `userId` INTEGER NOT NULL, `deviceId` TEXT NOT NULL, `documentType` TEXT NOT NULL,
            `number` INTEGER NOT NULL, `documentId` TEXT,
            PRIMARY KEY (`userId`, `deviceId`, `documentType`, `number`))""",
    )
}
