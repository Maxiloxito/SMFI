package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.smfi.data.crypto.KeystoreCipher
import cl.smfi.data.db.CatalogCacheEncryption
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.db.SmfiDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class CatalogEncryptionTest {
    @Test
    fun `cifra cache anterior y admite busqueda local despues de reabrir`() = runBlocking<Unit> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "catalog-${java.util.UUID.randomUUID()}.db"
        var db = Room.databaseBuilder(context, SmfiDatabase::class.java, name).build()
        val species = CatalogSpeciesEntity(2, "Pejerrey", "Odontesthes regia", "odontesthes regia", "Vulnerable",
            null, "Nota de terreno", "ACTIVA", "Sin veda", 1, 1, "2026-11-26T08:00:00Z", null, null)
        try {
            db.catalogSpeciesDao().upsertAll(listOf(species))
            db.close()
            val cipher = KeystoreCipher(lazy { SecretKeySpec(ByteArray(32) { 42 }, "AES") })
            val encryption = CatalogCacheEncryption(cipher)
            db = Room.databaseBuilder(context, SmfiDatabase::class.java, name).addCallback(encryption).build()
                .also { it.catalogEncryption = encryption }
            assertEquals(species, db.catalogSpeciesDao().findById(2))
            assertEquals(listOf(species), db.catalogSpeciesDao().searchByCommonName("%reY%"))
            db.openHelper.readableDatabase.query("SELECT commonName, notes, encryptedValues FROM catalog_species").use {
                check(it.moveToFirst())
                assertEquals("", it.getString(0))
                assertEquals(null, it.getString(1))
                assertFalse(it.getString(2).contains("Pejerrey"))
            }
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
