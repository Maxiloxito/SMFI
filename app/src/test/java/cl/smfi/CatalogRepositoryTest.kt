package cl.smfi

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.smfi.data.api.CatalogApi
import cl.smfi.data.api.CatalogDownloadResponse
import cl.smfi.data.db.CatalogTerritorialEntity
import cl.smfi.data.db.CatalogVedaEntity
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.repository.CatalogRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class CatalogRepositoryTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `alerta de inspeccion usa especie lugar y vigencia en hora de Chile`() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SmfiDatabase::class.java)
            .build()
        try {
            val repository = CatalogRepository(database, object : CatalogApi {
                override suspend fun listCatalogs(token: String) = error("La consulta es local")
                override suspend fun downloadCatalog(token: String, name: String, since: String?) = error("La consulta es local")
            })
            database.catalogTerritorialDao().upsertAll(listOf(
                CatalogTerritorialEntity("CL-TA", "Tarapacá", "REGION"),
                CatalogTerritorialEntity("SMFI-L001", "Chanavayita", "LUGAR", "PUERTOS", "CL-TA"),
            ))
            val regional = CatalogVedaEntity(
                id = 1, speciesId = 4, commonName = "Especie de prueba", scientificName = null,
                startsAt = "2026-11-25T12:30:00Z", endsAt = "2026-11-25T12:31:00Z",
                areas = """[{"code":"CL-TA","name":"Tarapacá","level":"REGION"}]""", observations = null,
                status = "PROGRAMADA", version = 1, catalogVersion = 1, createdAt = "2026-11-24T00:00:00Z",
                updatedAt = null, archivedAt = null,
            )
            database.catalogVedaDao().upsertAll(listOf(
                regional,
                regional.copy(id = 2, areas = """[{"code":"CL-AN"}]"""),
                regional.copy(id = 3, speciesId = 5),
                regional.copy(id = 4, status = "ARCHIVADA"),
                regional.copy(id = 5, areas = """[{"code":"SMFI-L001"}]"""),
                regional.copy(id = 6, startsAt = "2026-11-25T12:31:00Z"),
            ))

            assertEquals(setOf(1L, 5L), repository.inspectionVedas("25/11/2026", "9:30:00", "Chanavayita", listOf(4)).map { it.id }.toSet())
            assertEquals(emptyList<CatalogVedaEntity>(), repository.inspectionVedas("2026-11-25", "09:32", "Chanavayita", listOf(4)))
            assertEquals(emptyList<CatalogVedaEntity>(), repository.inspectionVedas("2026-11-25", "09:30", "Lugar sin catálogo", listOf(4)))
        } finally {
            database.close()
        }
    }

    @Test
    fun `descarga territorial usa el contrato de Ktor y reemplaza solo en descarga completa`() = runBlocking {
        var areas = """{"code":"REG-01","name":"Tarapacá","level":"REGION"}"""
        var full = true
        val api = object : CatalogApi {
            override suspend fun listCatalogs(token: String) = error("No se usa para esta descarga")

            override suspend fun downloadCatalog(token: String, name: String, since: String?): CatalogDownloadResponse =
                json.decodeFromString(
                    """{"name":"$name","version":1,"updatedAt":"2026-11-25T12:00:00.000Z","full":$full,"areas":[$areas]}"""
                )
        }
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SmfiDatabase::class.java)
            .build()
        try {
                val repository = CatalogRepository(database, api)

                repository.refreshTerritorialCatalog("token")
                assertEquals("REGION", repository.getTerritorialByName("Tarapacá")?.level)

                full = false
                areas = """{"code":"REG-02","name":"Antofagasta","level":"REGION"}"""
                repository.refreshTerritorialCatalog("token", "2026-11-25T12:00:00.000Z")
                assertEquals("REGION", repository.getTerritorialByName("Tarapacá")?.level)
                assertEquals("REGION", repository.getTerritorialByName("Antofagasta")?.level)

                full = true
                areas = """{"code":"REG-02","name":"Región de Antofagasta","level":"REGION"}"""
                repository.refreshTerritorialCatalog("token")
                assertNull(repository.getTerritorialByName("Tarapacá"))
                assertNull(repository.getTerritorialByName("Antofagasta"))
                assertEquals("REGION", repository.getTerritorialByName("Región de Antofagasta")?.level)
        } finally {
            database.close()
        }
    }

    @Test
    fun `veda con áreas conserva nombres y comentario del contrato de Ktor`() = runBlocking {
        val api = object : CatalogApi {
            override suspend fun listCatalogs(token: String) = error("No se usa para esta descarga")

            override suspend fun downloadCatalog(token: String, name: String, since: String?): CatalogDownloadResponse =
                json.decodeFromString(
                    """
                    {
                      "name":"VEDAS","version":2,"updatedAt":"2026-11-25T12:00:00.000Z","full":true,
                      "bans":[{
                        "id":9,"speciesId":4,"speciesCommonName":"Especie de prueba","speciesScientificName":"Genus species",
                        "startsAt":"2026-11-25T00:00:00.000Z","endsAt":"2026-11-30T00:00:00.000Z",
                        "comment":"Veda de prueba","status":"ACTIVA","version":2,"archived":false,
                        "createdBy":"admin","createdAt":"2026-11-25T12:00:00.000Z",
                        "areas":[{"code":"REG-01","name":"Tarapacá","level":"REGION"}]
                      }]
                    }
                    """.trimIndent()
                )
        }
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SmfiDatabase::class.java)
            .build()
        try {
                val repository = CatalogRepository(database, api)
                repository.refreshVedasCatalog("token")
                val veda = repository.getVedaById(9)
                assertEquals("Especie de prueba", veda?.commonName)
                assertEquals("Genus species", veda?.scientificName)
                assertEquals("Veda de prueba", veda?.observations)
                assertEquals("""[{"code":"REG-01","name":"Tarapacá","level":"REGION"}]""", veda?.areas)
        } finally {
            database.close()
        }
    }
}
