package cl.smfi

import cl.smfi.auth.AuthContext
import cl.smfi.catalog.ClosureInput
import cl.smfi.catalog.SpeciesInput
import cl.smfi.entity.ClosureStatus
import cl.smfi.error.ApiException
import cl.smfi.error.ErrorCode
import cl.smfi.repository.ClosureRepository
import cl.smfi.security.Time
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CatalogConcurrencyTest {


    @Test
    fun `dos altas simultaneas de la misma especie dan un exito y un duplicado`() {
        val env = TestEnvironment()
        val context = adminContext(env)
        val input = SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable")

        val outcomes = runConcurrently(
            { env.app.species.create(context, input) },
            { env.app.species.create(context, input) },
        )

        assertEquals(1, outcomes.count { it.isSuccess }, "solo una alta puede ganar: ${summarize(outcomes)}")
        val error = outcomes.single { it.isFailure }.exceptionOrNull() as ApiException
        assertEquals(HttpStatusCode.Conflict, error.status)
        assertEquals(ErrorCode.SPECIES_DUPLICATE, error.code)
        assertTrue(error.details.containsKey("existingId"), "el 409 lleva existingId")
        assertTrue(error.details.containsKey("existingScientificName"), "el 409 lleva existingScientificName")
        assertEquals("Merluccius gayi", error.details["existingScientificName"])

        assertEquals(1L, count(env, "SELECT COUNT(*) FROM species"), "la tabla queda con una sola fila")
    }


    @Test
    fun `dos actualizaciones simultaneas de la misma veda dan una ok y una obsoleta`() {
        val env = TestEnvironment()
        val context = adminContext(env)
        val repo = ClosureRepository(env.dataSource)
        val speciesId = env.app.species.create(context, SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable")).species.id
        val closureId = env.app.closures.create(
            context,
            ClosureInput(speciesId, "2026-03-01T00:00:00Z", "2026-06-30T00:00:00Z", listOf("CL-TA")),
            confirm = true,
        ).closure.id
        val timestamp = Time.format(env.now)

        val outcomes = runConcurrently(
            {
                repo.update(
                    closureId, speciesId, ClosureStatus.PROGRAMADA, "2026-04-01T00:00:00Z", "2026-07-31T00:00:00Z",
                    "uno", listOf("CL-TA"), expectedVersion = 1, user = "admin", timestamp = timestamp,
                    changes = "inicio: primero", previousSnapshot = "snapshot-1",
                )
            },
            {
                repo.update(
                    closureId, speciesId, ClosureStatus.PROGRAMADA, "2026-05-01T00:00:00Z", "2026-08-31T00:00:00Z",
                    "dos", listOf("CL-TA"), expectedVersion = 1, user = "admin", timestamp = timestamp,
                    changes = "inicio: segundo", previousSnapshot = "snapshot-2",
                )
            },
        )

        assertEquals(1, outcomes.count { it.getOrNull()?.stale == false }, "una actualización gana: ${summarize(outcomes)}")
        assertEquals(1, outcomes.count { it.getOrNull()?.stale == true }, "la otra queda obsoleta (409 STALE_VERSION)")
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM closure_periods WHERE id = $closureId AND version = 2"))
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM closure_history WHERE closure_id = $closureId AND version = 2"))
    }


    @Test
    fun `archivar la especie y crear la veda a la vez deja el catalogo coherente`() {
        val env = TestEnvironment()
        val context = adminContext(env)
        val speciesId = env.app.species.create(context, SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable")).species.id
        val banInput = ClosureInput(speciesId, "2026-01-01T00:00:00Z", "2026-12-31T23:59:59Z", listOf("CL-TA"))

        val outcomes = runConcurrently(
            { env.app.species.archive(context, speciesId, "duplicada", confirm = true) },
            { env.app.closures.create(context, banInput, confirm = true) },
        )

        assertEquals(1, outcomes.count { it.isSuccess }, "exactamente una operación gana: ${summarize(outcomes)}")
        val error = outcomes.single { it.isFailure }.exceptionOrNull() as ApiException
        assertEquals(HttpStatusCode.Conflict, error.status)
        assertTrue(
            error.code in setOf(ErrorCode.ARCHIVE_BLOCKED, ErrorCode.SPECIES_ARCHIVED),
            "el 409 explica quién bloqueó: ${error.code}",
        )

        val archivedWithActiveBan = count(
            env,
            "SELECT COUNT(*) FROM species s JOIN closure_periods cp ON cp.species_id = s.id " +
                "WHERE s.status = 'ARCHIVADA' AND cp.archived = FALSE AND cp.ends_at >= '${Time.format(env.now)}'",
        )
        assertEquals(0L, archivedWithActiveBan)
    }


    @Test
    fun `el filtro por veda activa y el bloqueo de archivado comparten el estado vigente`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()

        val speciesId = createSpecies(admin)
        val created = client.postJson(
            "/api/v1/bans",
            banBody(speciesId, "2026-02-01T00:00:00Z", "2026-06-30T00:00:00Z", listOf("CL-TA"), confirm = true),
            admin,
        )
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        assertTrue(created.bodyAsText().contains("\"status\":\"PROGRAMADA\""), "al crearse todavía no empezaba")

        env.advance(Duration.ofDays(59))
        val token = adminToken()

        val filter = client.get("/api/v1/species?vedaStatus=Activa") { adminHeader(token) }
        assertEquals("1", filter.jsonField("total"), "RQ-26 deriva el estado vigente de las fechas")
        assertTrue(filter.bodyAsText().contains("Merluccius gayi"))

        val detail = client.get("/api/v1/species/$speciesId") { adminHeader(token) }
        assertTrue(detail.bodyAsText().contains("\"vedaStatus\":\"ACTIVA\""), "el detalle informa el estado vigente")

        val blocked = client.postJson("/api/v1/species/$speciesId/archive", """{"reason":"x","confirm":true}""", token)
        assertEquals(HttpStatusCode.Conflict, blocked.status, blocked.bodyAsText())
        assertTrue(blocked.bodyAsText().contains("ARCHIVE_BLOCKED"), "la veda vigente bloquea el archivado")
    }


    @Test
    fun `la descarga incremental normaliza el sello con desplazamiento horario`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token)

        val before = client.get("/api/v1/catalogs/ESPECIES?since=2026-01-01T15:00:00%2B05:00") { adminHeader(token) }
        assertEquals("false", before.jsonField("full"))
        assertTrue(before.bodyAsText().contains("\"id\":$speciesId"), "un sello anterior al cambio viaja en el incremental")

        val equal = client.get("/api/v1/catalogs/ESPECIES?since=2026-01-01T12:00:00.000Z") { adminHeader(token) }
        assertTrue(!equal.bodyAsText().contains("\"id\":$speciesId"), "sin cambios posteriores no se reenvía")
    }

    @Test
    fun `las marcas de ancho fijo se ordenan cronologicamente`() {
        val zero = Time.format(Instant.parse("2026-01-01T12:00:00Z"))
        val five = Time.format(Instant.parse("2026-01-01T12:00:00.005Z"))
        val fifty = Time.format(Instant.parse("2026-01-01T12:00:00.050Z"))
        val nine = Time.format(Instant.parse("2026-01-01T12:00:00.900Z"))
        assertEquals("2026-01-01T12:00:00.000Z", zero, "la fracción cero se rellena a tres dígitos")
        assertTrue(zero < five && five < fifty && fifty < nine, "el orden lexicográfico coincide con el cronológico")
        assertTrue(
            Time.format(Instant.parse("2026-01-01T12:00:00.900Z")) < Time.format(Instant.parse("2026-01-01T12:00:01.000Z")),
        )
    }


    private fun <T> runConcurrently(vararg tasks: () -> T): List<Result<T>> {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(tasks.size)
        try {
            val futures = tasks.map { task ->
                pool.submit(Callable { start.await(); runCatching { task() } })
            }
            start.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun summarize(outcomes: List<Result<*>>): String =
        outcomes.joinToString { it.fold({ "ok" }, { (it as? ApiException)?.code ?: it.message ?: it.toString() }) }

    private fun adminContext(env: TestEnvironment): AuthContext {
        val issued = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", rememberMe = false)
        return env.app.auth.authenticate(issued.token)
    }

    private fun count(env: TestEnvironment, sql: String): Long =
        env.dataSource.connection.use { connection ->
            connection.createStatement().executeQuery(sql).use { rs ->
                check(rs.next())
                rs.getLong(1)
            }
        }

    private suspend fun ApplicationTestBuilder.adminToken(): String =
        client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

    private suspend fun ApplicationTestBuilder.createSpecies(token: String): Long {
        val response = client.postJson(
            "/api/v1/species",
            """{"commonName":"Merluza común","scientificName":"Merluccius gayi","conservationCategory":"Vulnerable"}""",
            token,
        )
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.jsonField("id")!!.toLong()
    }

    private fun banBody(
        speciesId: Long,
        startsAt: String,
        endsAt: String,
        areas: List<String>,
        confirm: Boolean,
    ): String = buildString {
        append("""{"speciesId":$speciesId""")
        append(""","startsAt":"$startsAt"""")
        append(""","endsAt":"$endsAt"""")
        append(""","areaCodes":[""").append(areas.joinToString(",") { "\"$it\"" }).append("]")
        append(""","comment":null""")
        append(""","confirm":$confirm}""")
    }

    private fun io.ktor.client.request.HttpRequestBuilder.adminHeader(token: String) {
        header(HttpHeaders.Authorization, "Bearer $token")
    }
}
