package cl.smfi

import cl.smfi.entity.Role
import cl.smfi.security.Time
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SpeciesCatalogTest {

    @Test
    fun `rechaza nombres cientificos que no son binomiales`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()

        listOf(
            "Merluccius",
            "Merluccius gayi peruanus",
            "merluccius gayi",
            "Merluccius Gayi",
            "Merluccius gayi2",
            "Merluccius gayí Gayi",
            "Merluccius_gayi",
        ).forEach { scientific ->
            val response = client.postJson("/api/v1/species", speciesBody("Merluza", scientific), token)
            assertEquals(HttpStatusCode.BadRequest, response.status, "debe rechazar '$scientific'")
            assertTrue(response.bodyAsText().contains("INVALID_BINOMIAL"), "código esperado para '$scientific'")
        }

        val missingCommonName = client.postJson(
            "/api/v1/species",
            speciesBody("   ", "Merluccius gayi"),
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, missingCommonName.status)
        assertTrue(missingCommonName.bodyAsText().contains("nombre común es obligatorio"))

        val unknownCategory = client.postJson(
            "/api/v1/species",
            speciesBody("Merluza", "Merluccius gayi", category = "Vigilada"),
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, unknownCategory.status)

        val valid = client.postJson("/api/v1/species", speciesBody("Merluza común", "Merluccius gayi"), token)
        assertEquals(HttpStatusCode.Created, valid.status)
        assertTrue(valid.bodyAsText().contains("\"scientificName\":\"Merluccius gayi\""))
    }

    @Test
    fun `deduplica por nombre cientifico normalizado sin acentos ni espacios extra`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()

        assertEquals(
            HttpStatusCode.Created,
            client.postJson("/api/v1/species", speciesBody("Merluza común", "Merluccius gayi"), token).status,
        )

        listOf("Merluccius  gáyi", "  Merluccius   gayi  ", "Merluccius gayí").forEach { variant ->
            val duplicate = client.postJson("/api/v1/species", speciesBody("Otra merluza", variant), token)
            assertEquals(HttpStatusCode.Conflict, duplicate.status, "debe deduplicar '$variant'")
            assertTrue(duplicate.bodyAsText().contains("SPECIES_DUPLICATE"))
            assertTrue(duplicate.bodyAsText().contains("Merluccius gayi"))
        }
    }

    @Test
    fun `busca con filtros orden y paginacion`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()

        createSpecies(token, "Merluza común", "Merluccius gayi", "Vulnerable", "Merlucciidae")
        createSpecies(token, "Merluza de cola", "Macruronus magellanicus", "Preocupación Menor", "Merlucciidae")
        createSpecies(token, "Sardina común", "Strangomera bentincki", "Preocupación Menor", "Clupeidae")
        createSpecies(token, "Anchoveta", "Engraulis ringens", "Preocupación Menor", "Engraulidae")

        val byFamily = client.get("/api/v1/species?family=Merlucciidae&sort=commonName&direction=asc") { adminHeader(token) }
        assertEquals(HttpStatusCode.OK, byFamily.status)
        assertEquals("2", byFamily.jsonField("total"))
        assertTrue(byFamily.bodyAsText().contains("Merluza de cola"))

        val paged = client.get("/api/v1/species?pageSize=1&page=2&sort=commonName&direction=asc") { adminHeader(token) }
        val pagedBody = paged.bodyAsText()
        assertEquals("4", paged.jsonField("total"))
        assertEquals("2", paged.jsonField("page"))
        assertTrue(pagedBody.contains("\"items\":[{"), "una sola especie por página")
        assertTrue(pagedBody.contains("Merluza común"), "la segunda página sigue el orden alfabético")

        val byCategory = client.get("/api/v1/species?category=Preocupaci%C3%B3n%20Menor") { adminHeader(token) }
        assertEquals("3", byCategory.jsonField("total"))

        val byScientific = client.get("/api/v1/species?scientificName=macruronus") { adminHeader(token) }
        assertEquals("1", byScientific.jsonField("total"))

        val invalidSort = client.get("/api/v1/species?sort=password") { adminHeader(token) }
        assertEquals(HttpStatusCode.BadRequest, invalidSort.status)

        val audit = env.app.audit.forUser("admin").first { it.action == "SPECIES_SEARCHED" }
        assertTrue(audit.module == "CATALOGOS")
        assertTrue(audit.objectRef!!.contains("resultados="))
        assertTrue(audit.objectRef!!.contains("orden=commonName asc"))
    }

    @Test
    fun `el detalle incluye observaciones version e historial sellado`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()

        val created = createSpecies(token, "Merluza común", "Merluccius gayi", "Vulnerable", "Merlucciidae", "Muestra de prueba")
        val id = created.jsonField("id")!!

        val detail = client.get("/api/v1/species/$id") { adminHeader(token) }
        assertEquals(HttpStatusCode.OK, detail.status)
        assertTrue(detail.bodyAsText().contains("Muestra de prueba"))
        assertTrue(detail.bodyAsText().contains("\"version\":1"))
        assertTrue(detail.bodyAsText().contains("\"action\":\"CREATED\""))
        assertTrue(detail.bodyAsText().contains("\"changedBy\":\"admin\""))

        val missing = client.get("/api/v1/species/9999") { adminHeader(token) }
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertTrue(missing.bodyAsText().contains("SPECIES_NOT_FOUND"))
    }

    @Test
    fun `actualiza con diff por campo snapshot y version incrementada`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()

        val id = createSpecies(token, "Merluza común", "Merluccius gayi", "Vulnerable", "Merlucciidae").jsonField("id")!!

        val update = client.put("/api/v1/species/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(speciesBody("Merluza del sur", "Merluccius gayi", "En Peligro", "Merlucciidae", "Actualizada", confirm = true))
        }
        assertEquals(HttpStatusCode.OK, update.status)
        val body = update.bodyAsText()
        assertEquals("2", update.jsonField("version"))
        assertTrue(body.contains("nombreComún: Merluza común → Merluza del sur"))
        assertTrue(body.contains("categoría: Vulnerable → En Peligro"))
        assertTrue(body.contains("previousSnapshot"))

        val history = body.substringAfter("\"history\"")
        assertTrue(history.contains("Vulnerable"), "el snapshot previo conserva la categoría anterior")
        assertTrue(env.app.audit.forUser("admin").any { it.action == "SPECIES_UPDATED" })

        val withoutConfirm = client.put("/api/v1/species/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(speciesBody("Merluza del sur", "Merluccius gayi", "En Peligro", "Merlucciidae", "Otra vez"))
        }
        assertEquals(HttpStatusCode.BadRequest, withoutConfirm.status)
        assertTrue(withoutConfirm.bodyAsText().contains("CONFIRMATION_REQUIRED"))
    }

    @Test
    fun `la actualizacion rechaza el nombre cientifico de otra especie`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()

        val first = createSpecies(token, "Merluza común", "Merluccius gayi", "Vulnerable", "Merlucciidae").jsonField("id")!!
        val second = createSpecies(token, "Merluza de cola", "Macruronus magellanicus", "Vulnerable", "Merlucciidae").jsonField("id")!!

        val collision = client.put("/api/v1/species/$second") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(speciesBody("Merluza de cola", "Merluccius gáyi", "Vulnerable", "Merlucciidae", confirm = true))
        }
        assertEquals(HttpStatusCode.Conflict, collision.status)
        assertTrue(collision.bodyAsText().contains("SPECIES_DUPLICATE"))
        assertTrue(collision.bodyAsText().contains("\"conflictId\":\"$first\""))

        val sameName = client.put("/api/v1/species/$first") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(speciesBody("Merluza común", "Merluccius gayi", "Vulnerable", "Merlucciidae", "Sin cambios de nombre", confirm = true))
        }
        assertEquals(HttpStatusCode.OK, sameName.status)
        assertEquals("2", sameName.jsonField("version"))
    }

    @Test
    fun `bloquea el archivado con detalle cuando hay una veda activa`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()

        val id = createSpecies(token, "Merluza común", "Merluccius gayi", "Vulnerable", "Merlucciidae").jsonField("id")!!
        env.dataSource.connection.use { connection ->
            connection.createStatement().execute(
                "INSERT INTO closure_periods (species_id, status, starts_at, ends_at, created_at) " +
                    "VALUES ($id, 'ACTIVA', '2026-01-01T00:00:00.000Z', '2026-06-30T00:00:00.000Z', '2026-01-01T00:00:00.000Z')",
            )
        }

        val blocked = client.postJson("/api/v1/species/$id/archive", """{"reason":"duplicada","confirm":true}""", token)
        assertEquals(HttpStatusCode.Conflict, blocked.status)
        val body = blocked.bodyAsText()
        assertTrue(body.contains("ARCHIVE_BLOCKED"))
        assertTrue(body.contains("veda"), "el detalle lista la dependencia")
        assertTrue(body.contains("ACTIVA"))

        val stillActive = client.get("/api/v1/species/$id") { adminHeader(token) }
        assertTrue(stillActive.bodyAsText().contains("\"status\":\"ACTIVA\""))
        assertTrue(env.app.audit.forUser("admin").any { it.action == "SPECIES_ARCHIVE_BLOCKED" })
    }

    @Test
    fun `archiva con motivo confirmacion y la excluye de catalogos activos`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()

        val id = createSpecies(token, "Merluza común", "Merluccius gayi", "Vulnerable", "Merlucciidae").jsonField("id")!!
        createSpecies(token, "Sardina común", "Strangomera bentincki", "Preocupación Menor", "Clupeidae")

        val noReason = client.postJson("/api/v1/species/$id/archive", """{"reason":"","confirm":true}""", token)
        assertEquals(HttpStatusCode.BadRequest, noReason.status)

        val noConfirm = client.postJson("/api/v1/species/$id/archive", """{"reason":"fuera de uso","confirm":false}""", token)
        assertEquals(HttpStatusCode.BadRequest, noConfirm.status)
        assertTrue(noConfirm.bodyAsText().contains("CONFIRMATION_REQUIRED"))

        val archived = client.postJson("/api/v1/species/$id/archive", """{"reason":"especie fuera de uso","confirm":true}""", token)
        assertEquals(HttpStatusCode.OK, archived.status)
        assertTrue(archived.bodyAsText().contains("\"status\":\"ARCHIVADA\""))
        assertTrue(archived.bodyAsText().contains("\"archiveReason\":\"especie fuera de uso\""))
        assertEquals("2", archived.jsonField("version"))

        val activeList = client.get("/api/v1/species") { adminHeader(token) }
        assertEquals("1", activeList.jsonField("total"), "la archivada sale del catálogo activo")
        assertTrue(!activeList.bodyAsText().contains("Merluccius gayi"))

        val archivedList = client.get("/api/v1/species?vedaStatus=Archivada") { adminHeader(token) }
        assertEquals("1", archivedList.jsonField("total"))
        assertTrue(archivedList.bodyAsText().contains("Merluccius gayi"))

        val again = client.postJson("/api/v1/species/$id/archive", """{"reason":"otra vez","confirm":true}""", token)
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertTrue(again.bodyAsText().contains("SPECIES_ARCHIVED"))

        val editArchived = client.put("/api/v1/species/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(speciesBody("Merluza común", "Merluccius gayi", "Vulnerable", confirm = true))
        }
        assertEquals(HttpStatusCode.Conflict, editArchived.status)

        assertTrue(env.app.audit.forUser("admin").any { it.action == "SPECIES_ARCHIVED" })
    }

    @Test
    fun `el fiscalizador consulta pero no crea edita ni archiva`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()
        val id = createSpecies(admin, "Merluza común", "Merluccius gayi", "Vulnerable", "Merlucciidae").jsonField("id")!!

        env.app.users.create("fiscal9", "Fiscal Nueve", env.app.hasher.hash("ClaveFiscal2026"), Role.FISCALIZADOR, Time.format(env.now))
        val fiscal = client.postJson("/api/v1/auth/login", loginBody("fiscal9", "ClaveFiscal2026")).jsonField("token")!!

        assertEquals(HttpStatusCode.OK, client.get("/api/v1/species") { adminHeader(fiscal) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/species/$id") { adminHeader(fiscal) }.status)

        val created = client.postJson("/api/v1/species", speciesBody("Sardina común", "Strangomera bentincki"), fiscal)
        assertEquals(HttpStatusCode.Forbidden, created.status)
        assertTrue(created.bodyAsText().contains("FORBIDDEN_ROLE"))

        val updated = client.put("/api/v1/species/$id") {
            adminHeader(fiscal)
            contentType(ContentType.Application.Json)
            setBody(speciesBody("Merluza común", "Merluccius gayi", "En Peligro", confirm = true))
        }
        assertEquals(HttpStatusCode.Forbidden, updated.status)

        val archived = client.postJson("/api/v1/species/$id/archive", """{"reason":"x","confirm":true}""", fiscal)
        assertEquals(HttpStatusCode.Forbidden, archived.status)

        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/species").status)
    }

    @Test
    fun `rechaza un nombre cientifico que supera la columna`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()

        val binomial170 = "Aa " + "b".repeat(167)
        assertEquals(170, binomial170.length)
        val response = client.postJson("/api/v1/species", speciesBody("Nombre largo", binomial170), token)
        assertEquals(HttpStatusCode.BadRequest, response.status, "se rechaza con 400, no 500 (H10): ${response.bodyAsText()}")
        assertTrue(response.bodyAsText().contains("VALIDATION_ERROR"))
        assertTrue(response.bodyAsText().contains("160"))
    }

    @Test
    fun `rechaza un motivo de archivado que supera la columna`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val id = createSpecies(token, "Merluza común", "Merluccius gayi", "Vulnerable", "Merlucciidae").jsonField("id")!!

        val longReason = "x".repeat(600)
        val response = client.postJson("/api/v1/species/$id/archive", """{"reason":"$longReason","confirm":true}""", token)
        assertEquals(HttpStatusCode.BadRequest, response.status, "un motivo de 600 caracteres se rechaza como 400, no 500 (H10)")
        assertTrue(response.bodyAsText().contains("VALIDATION_ERROR"))
        assertTrue(response.bodyAsText().contains("500"))
    }


    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.adminToken(): String =
        client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.createSpecies(
        token: String,
        commonName: String,
        scientificName: String,
        category: String = "Vulnerable",
        family: String? = null,
        notes: String? = null,
    ): HttpResponse {
        val response = client.postJson("/api/v1/species", speciesBody(commonName, scientificName, category, family, notes), token)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response
    }

    private fun speciesBody(
        commonName: String,
        scientificName: String,
        category: String = "Vulnerable",
        family: String? = null,
        notes: String? = null,
        confirm: Boolean = false,
    ): String = buildString {
        append("""{"commonName":""").append(json(commonName))
        append(""","scientificName":""").append(json(scientificName))
        append(""","conservationCategory":""").append(json(category))
        append(""","family":""").append(family?.let { json(it) } ?: "null")
        append(""","notes":""").append(notes?.let { json(it) } ?: "null")
        append(""","confirm":$confirm}""")
    }

    private fun json(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun io.ktor.client.request.HttpRequestBuilder.adminHeader(token: String) {
        header(HttpHeaders.Authorization, "Bearer $token")
    }
}