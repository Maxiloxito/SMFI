package cl.smfi.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import cl.smfi.data.api.field
import cl.smfi.data.crypto.KeystoreCipher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import cl.smfi.data.api.rows
import java.time.Instant

@Entity(tableName = "catalog_detail", primaryKeys = ["userId", "deviceId", "catalog", "recordId"])
internal data class CatalogDetailEntity(val userId: Long, val deviceId: String, val catalog: String, val recordId: Long, val value: String)

@Dao
internal interface CatalogDetailDao {
    @Query("SELECT value FROM catalog_detail WHERE userId = :userId AND deviceId = :deviceId AND catalog = :catalog AND recordId = :recordId")
    suspend fun value(userId: Long, deviceId: String, catalog: String, recordId: Long): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(detail: CatalogDetailEntity)
}

internal fun CatalogVedaEntity.effectiveAt(timestamp: String): CatalogVedaEntity {
    if (status == "ARCHIVADA") return this
    val at = runCatching { Instant.parse(timestamp) }.getOrNull() ?: return this
    val scheduled = pending?.let { runCatching { Json.decodeFromString<JsonObject>(it) }.getOrNull() }
    val pendingStart = scheduled?.field("startsAt")?.let { runCatching { Instant.parse(it) }.getOrNull() }
    val effective = if (scheduled != null && pendingStart != null && at >= pendingStart) {
        copy(
            startsAt = scheduled.field("startsAt"),
            endsAt = scheduled.field("endsAt"),
            observations = (scheduled["comment"] as? JsonPrimitive)?.takeUnless { it == JsonNull }?.content,
            areas = scheduled.rows("areas").takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) } ?: areas,
        )
    } else this
    val start = runCatching { Instant.parse(effective.startsAt) }.getOrNull() ?: return effective
    val end = runCatching { Instant.parse(effective.endsAt) }.getOrNull() ?: return effective
    return effective.copy(status = when {
        at < start -> "PROGRAMADA"
        at > end -> "EXPIRADA"
        else -> "ACTIVA"
    })
}

internal class CatalogCacheEncryption(private val cipher: KeystoreCipher) : RoomDatabase.Callback() {
    private val speciesTable = "catalog_species"
    private val vedaTable = "catalog_vedas"
    private val territoryTable = "catalog_territorial"
    private val speciesFields = linkedMapOf("commonName" to true, "scientificName" to true, "scientificNameNormalized" to true,
        "conservationCategory" to true, "family" to false, "notes" to false, "vedaStatus" to true,
        "createdAt" to true, "updatedAt" to false, "archivedAt" to false)
    private val vedaFields = linkedMapOf("commonName" to false, "scientificName" to false, "startsAt" to true, "endsAt" to true,
        "areas" to true, "observations" to false, "pending" to false, "createdAt" to true, "updatedAt" to false, "archivedAt" to false)
    private val territoryFields = linkedMapOf("name" to true, "level" to true, "parentCode" to false)

    fun encrypt(value: String, context: String) = cipher.encrypt(value, context)
    fun decrypt(value: String, context: String) = cipher.decrypt(value, context)

    private fun seal(table: String, id: String, values: Map<String, String?>) = encrypt(
        JsonObject(values.mapValues { (_, value) -> value?.let(::JsonPrimitive) ?: JsonNull }).toString(), "$table/$id",
    )

    private fun open(table: String, id: String, value: String) =
        Json.decodeFromString<JsonObject>(decrypt(value, "$table/$id"))

    override fun onOpen(db: SupportSQLiteDatabase) {
        db.query("PRAGMA secure_delete = ON").use { it.moveToFirst() }
        db.beginTransaction()
        var changed = false
        try {
            changed = sealLegacy(db, speciesTable, "id", speciesFields) or
                sealLegacy(db, vedaTable, "id", vedaFields) or sealLegacy(db, territoryTable, "code", territoryFields)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (changed) db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
    }

    private fun sealLegacy(db: SupportSQLiteDatabase, table: String, key: String, fields: Map<String, Boolean>): Boolean {
        val unset = fields.entries.joinToString(", ") { (column, required) -> "$column = ${if (required) "''" else "NULL"}" }
        var changed = false
        while (true) {
            val batch = db.query("SELECT $key, ${fields.keys.joinToString()} FROM $table WHERE encryptedValues IS NULL LIMIT 100").use {
                buildList {
                    while (it.moveToNext()) {
                        val id = it.getString(0)
                        val values = fields.keys.mapIndexed { index, column -> column to it.getString(index + 1) }.toMap()
                        add(id to seal(table, id, values))
                    }
                }
            }
            if (batch.isEmpty()) return changed
            for ((id, encrypted) in batch) {
                db.execSQL("UPDATE $table SET $unset, encryptedValues = ? WHERE $key = ?", arrayOf(encrypted, id))
            }
            changed = true
        }
    }

    fun wrap(dao: CatalogSpeciesDao): CatalogSpeciesDao = object : CatalogSpeciesDao by dao {
        override suspend fun upsertAll(species: List<CatalogSpeciesEntity>) = dao.upsertAll(species.map { row ->
            val sealed = seal(speciesTable, row.id.toString(), mapOf(
                "commonName" to row.commonName, "scientificName" to row.scientificName, "scientificNameNormalized" to row.scientificNameNormalized,
                "conservationCategory" to row.conservationCategory, "family" to row.family, "notes" to row.notes, "vedaStatus" to row.vedaStatus,
                "createdAt" to row.createdAt, "updatedAt" to row.updatedAt, "archivedAt" to row.archivedAt,
            ))
            row.copy(commonName = "", scientificName = "", scientificNameNormalized = "", conservationCategory = "",
                family = null, notes = null, vedaStatus = "", createdAt = "", updatedAt = null, archivedAt = null, encryptedValues = sealed)
        })

        private fun CatalogSpeciesEntity.decoded(): CatalogSpeciesEntity {
            val data = open(speciesTable, id.toString(), checkNotNull(encryptedValues))
            return copy(commonName = data.field("commonName"), scientificName = data.field("scientificName"),
                scientificNameNormalized = data.field("scientificNameNormalized"), conservationCategory = data.field("conservationCategory"),
                family = data.optional("family"), notes = data.optional("notes"), vedaStatus = data.field("vedaStatus"),
                createdAt = data.optional("createdAt") ?: createdAt, updatedAt = data.optional("updatedAt") ?: updatedAt,
                archivedAt = data.optional("archivedAt") ?: archivedAt, encryptedValues = null)
        }

        override suspend fun all() = dao.all().map { it.decoded() }
        override suspend fun findActive() = dao.findActive().map { it.decoded() }.sortedBy { it.commonName.lowercase() }
        override suspend fun findById(id: Long) = dao.findById(id)?.decoded()
        override suspend fun findByScientificName(normalized: String) = all().firstOrNull { it.scientificNameNormalized == normalized }
        override suspend fun searchByCommonName(query: String) = all().asSequence()
            .filter { it.commonName.contains(query.trim('%'), ignoreCase = true) }.sortedBy { it.commonName.lowercase() }.take(50).toList()
        override suspend fun searchByScientificName(query: String) = all().asSequence()
            .filter { it.scientificNameNormalized.contains(query.trim('%'), ignoreCase = true) || it.scientificName.contains(query.trim('%'), ignoreCase = true) }
            .sortedBy { it.scientificName.lowercase() }.take(50).toList()
    }

    fun wrap(dao: CatalogVedaDao): CatalogVedaDao = object : CatalogVedaDao by dao {
        override suspend fun upsertAll(vedas: List<CatalogVedaEntity>) = dao.upsertAll(vedas.map { row ->
            val sealed = seal(vedaTable, row.id.toString(), mapOf("commonName" to row.commonName,
                "scientificName" to row.scientificName, "startsAt" to row.startsAt, "endsAt" to row.endsAt, "areas" to row.areas,
                "observations" to row.observations, "pending" to row.pending, "createdAt" to row.createdAt,
                "updatedAt" to row.updatedAt, "archivedAt" to row.archivedAt))
            row.copy(commonName = null, scientificName = null, startsAt = "", endsAt = "", areas = "", observations = null,
                pending = null, createdAt = "", updatedAt = null, archivedAt = null, encryptedValues = sealed)
        })

        private fun CatalogVedaEntity.decoded(): CatalogVedaEntity {
            val data = open(vedaTable, id.toString(), checkNotNull(encryptedValues))
            return copy(commonName = data.optional("commonName"), scientificName = data.optional("scientificName"),
                startsAt = data.optional("startsAt") ?: startsAt, endsAt = data.optional("endsAt") ?: endsAt, areas = data.field("areas"),
                observations = data.optional("observations"), pending = data.optional("pending"),
                createdAt = data.optional("createdAt") ?: createdAt, updatedAt = data.optional("updatedAt") ?: updatedAt,
                archivedAt = data.optional("archivedAt") ?: archivedAt, encryptedValues = null)
        }

        override suspend fun all() = dao.all().map { it.decoded() }
        override suspend fun findActiveBySpecies(speciesId: Long, now: String) = dao.forSpecies(listOf(speciesId))
            .map { it.decoded().effectiveAt(now) }.filter { it.status in setOf("ACTIVA", "PROGRAMADA") }.sortedBy { it.startsAt }
        override suspend fun forSpecies(ids: List<Long>) = dao.forSpecies(ids).map { it.decoded() }
        override suspend fun findById(id: Long) = dao.findById(id)?.decoded()
    }

    fun wrap(dao: CatalogTerritorialDao): CatalogTerritorialDao = object : CatalogTerritorialDao by dao {
        override suspend fun upsertAll(areas: List<CatalogTerritorialEntity>) = dao.upsertAll(areas.map { row ->
            val data = mapOf("name" to row.name, "level" to row.level, "parentCode" to row.parentCode)
            row.copy(name = "", level = "", parentCode = null, encryptedValues = seal(territoryTable, row.code, data))
        })

        override suspend fun all() = dao.all().map { row ->
            val values = open(territoryTable, row.code, checkNotNull(row.encryptedValues))
            row.copy(name = values.field("name"), level = values.optional("level") ?: row.level,
                parentCode = values.optional("parentCode") ?: row.parentCode, encryptedValues = null)
        }.sortedBy { it.name.lowercase() }

        override suspend fun findByName(name: String) = all().firstOrNull { it.name == name }
    }

    private fun JsonObject.optional(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeUnless { it == JsonNull }?.content
}
