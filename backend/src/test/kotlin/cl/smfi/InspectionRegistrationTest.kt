package cl.smfi

import cl.smfi.auth.AuthContext
import cl.smfi.catalog.SpeciesInput
import cl.smfi.entity.Role
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class InspectionRegistrationTest {

    @Test
    fun `guarda la ubicacion normalizada y rechaza coordenadas invalidas`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        fun located(latitude: String, longitude: String) =
            body(speciesId = speciesId).dropLast(1) + ",\"latitude\":\"$latitude\",\"longitude\":\"$longitude\"}"

        val created = client.postJson("/api/v1/inspections", located("-20.2141", "-70.1524"), token)
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        assertEquals("-20.214100", created.jsonField("latitude"))
        assertEquals("-70.152400", created.jsonField("longitude"))

        listOf("95" to "-70.1", "-20.2" to "", "norte" to "-70.1").forEach { (latitude, longitude) ->
            val rejected = client.postJson("/api/v1/inspections", located(latitude, longitude), token)
            assertEquals(HttpStatusCode.BadRequest, rejected.status, "debe rechazar $latitude, $longitude")
            assertTrue(rejected.bodyAsText().contains("latitude"))
        }
    }

    @Test
    fun `crea el borrador con folio secuencial, historial y auditoria`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)

        val first = client.postJson("/api/v1/inspections", body(speciesId = speciesId), token)
        assertEquals(HttpStatusCode.Created, first.status, first.bodyAsText())
        assertEquals("INS-000001", first.jsonField("folio"), "el folio se emite en la misma transacción")
        assertEquals("DEFINITIVO", first.jsonField("folioStatus"))
        assertEquals("BORRADOR", first.jsonField("status"))
        assertEquals("1", first.jsonField("version"))
        assertEquals("12345678-5", first.jsonField("rut"), "el RUT se normaliza sin puntos")
        assertTrue(first.bodyAsText().contains("\"action\":\"CREATED\""))
        assertTrue(first.bodyAsText().contains("Merluccius gayi"), "el detalle trae la especie del área")

        val second = client.postJson("/api/v1/inspections", body(speciesId = speciesId), token)
        assertEquals("INS-000002", second.jsonField("folio"), "la secuencia avanza por tipo")

        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "INSPECTION_DRAFT_SAVED" })
        assertTrue(env.app.audit.verifyChain(), "la cadena de auditoría queda íntegra")

        val metadata = client.get("/api/v1/inspections/metadata") { bearer(token) }
        assertEquals(HttpStatusCode.OK, metadata.status)
        val lists = metadata.bodyAsText()
        assertTrue(lists.contains("Chanavayita") && lists.contains("HUARA") && lists.contains("INS"))
    }

    @Test
    fun `valida el rut chileno con digito verificador`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)

        val wrongDigit = client.postJson("/api/v1/inspections", body(speciesId = speciesId, rut = "12.345.678-4"), token)
        assertEquals(HttpStatusCode.BadRequest, wrongDigit.status)
        assertTrue(wrongDigit.bodyAsText().contains("INVALID_RUT"))

        val malformed = client.postJson("/api/v1/inspections", body(speciesId = speciesId, rut = "12345678"), token)
        assertEquals(HttpStatusCode.BadRequest, malformed.status)

        val withK = client.postJson("/api/v1/inspections", body(speciesId = speciesId, rut = "8.888.888-K"), token)
        assertEquals(HttpStatusCode.Created, withK.status, withK.bodyAsText())
        assertEquals("8888888-K", withK.jsonField("rut"))

        val other = client.postJson("/api/v1/inspections", body(speciesId = speciesId, rut = "5.555.555-9"), token)
        assertEquals(HttpStatusCode.Created, other.status, other.bodyAsText())
    }

    @Test
    fun `rechaza campos obligatorios, listas cerradas y fechas invalidas`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)

        val cases = listOf(
            body(speciesId = speciesId, comuna = "Valparaiso") to "comuna",
            body(speciesId = speciesId, lugar = "Caleta Inventada") to "lugar",
            body(speciesId = speciesId, placeType = "BUQUE") to "placeType",
            body(speciesId = speciesId, adminMeasure = "CUOTA") to "adminMeasure",
            body(speciesId = speciesId, unit = "  ") to "unit",
            body(speciesId = speciesId, tool = "") to "tool",
            body(speciesId = speciesId, eventDate = "31/02/2026") to "eventDate",
            body(speciesId = speciesId, eventTime = "25:00") to "eventTime",
            body(speciesId = speciesId, observations = "x".repeat(2001)) to "observations",
            body(speciesId = speciesId, speciesIds = emptyList()) to "speciesIds",
            body(speciesId = speciesId, inspectors = emptyList()) to "inspectors",
        )
        cases.forEach { (payload, field) ->
            val response = client.postJson("/api/v1/inspections", payload, token)
            assertEquals(HttpStatusCode.BadRequest, response.status, "el campo $field debe rechazarse: ${response.bodyAsText()}")
            assertTrue(response.bodyAsText().contains("\"field\":\"$field\""), "el detalle nombra el campo $field")
        }

        val accepted = client.postJson(
            "/api/v1/inspections",
            body(speciesId = speciesId, eventDate = "05/03/2026", placeType = "caleta"),
            token,
        )
        assertEquals(HttpStatusCode.Created, accepted.status, accepted.bodyAsText())
        assertEquals("2026-03-05", accepted.jsonField("eventDate"))
        assertEquals("CALETA", accepted.jsonField("placeType"))
    }

    @Test
    fun `rechaza especie archivada y fiscalizador inexistente`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()
        val token = fiscalToken(env)
        val speciesId = species(env)

        val unknown = client.postJson("/api/v1/inspections", body(speciesId = speciesId, inspectors = listOf("nadie")), token)
        assertEquals(HttpStatusCode.BadRequest, unknown.status)
        assertTrue(unknown.bodyAsText().contains("no existe"))

        client.postJson("/api/v1/species/$speciesId/archive", """{"reason":"duplicada","confirm":true}""", admin)
        val archived = client.postJson("/api/v1/inspections", body(speciesId = speciesId), token)
        assertEquals(HttpStatusCode.BadRequest, archived.status, archived.bodyAsText())
        assertTrue(archived.bodyAsText().contains("archivada"))
    }

    @Test
    fun `solo el fiscalizador registra y cierra inspecciones`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = tokenFor(env, "admin2", Role.ADMINISTRADOR)
        val speciesId = species(env)
        val certificador = tokenFor(env, "cert1", Role.CERTIFICADOR)
        val fiscal = fiscalToken(env)

        listOf(certificador, admin).forEach { token ->
            val denied = client.postJson("/api/v1/inspections", body(speciesId = speciesId), token)
            assertEquals(HttpStatusCode.Forbidden, denied.status, denied.bodyAsText())
            assertTrue(denied.bodyAsText().contains("FORBIDDEN_ROLE"))
        }

        val created = client.postJson("/api/v1/inspections", body(speciesId = speciesId), fiscal)
        val id = created.jsonField("id")!!
        val deniedEvidence = client.postJson("/api/v1/inspections/$id/evidence", photoBody(), certificador)
        assertEquals(HttpStatusCode.Forbidden, deniedEvidence.status)
        val deniedClose = client.postJson("/api/v1/inspections/$id/finalize", "{}", certificador)
        assertEquals(HttpStatusCode.Forbidden, deniedClose.status)
    }


    @Test
    fun `cierra el informe con evidencia y firma`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)

        val withoutSignature = client.postJson("/api/v1/inspections", body(speciesId = speciesId, signature = null), token)
        val unsignedId = withoutSignature.jsonField("id")!!
        client.postJson("/api/v1/inspections/$unsignedId/evidence", photoBody(), token)
        val noSignature = client.postJson("/api/v1/inspections/$unsignedId/finalize", "{}", token)
        assertEquals(HttpStatusCode.BadRequest, noSignature.status)
        assertTrue(noSignature.bodyAsText().contains("\"missing\":\"signature\""))

        val created = client.postJson("/api/v1/inspections", body(speciesId = speciesId), token)
        val id = created.jsonField("id")!!
        val noEvidence = client.postJson("/api/v1/inspections/$id/finalize", "{}", token)
        assertEquals(HttpStatusCode.BadRequest, noEvidence.status)
        assertTrue(noEvidence.bodyAsText().contains("\"missing\":\"evidence\""))

        val evidence = client.postJson("/api/v1/inspections/$id/evidence", photoBody(), token)
        assertEquals(HttpStatusCode.Created, evidence.status, evidence.bodyAsText())

        val closed = client.postJson("/api/v1/inspections/$id/finalize", "{}", token)
        assertEquals(HttpStatusCode.OK, closed.status, closed.bodyAsText())
        assertEquals("SINCRONIZADO", closed.jsonField("status"))
        assertEquals("3", closed.jsonField("version"), "alta v1, evidencia v2, cierre v3")
        assertTrue(closed.bodyAsText().contains("\"action\":\"EVIDENCE_ADDED\""))
        assertTrue(closed.bodyAsText().contains("\"action\":\"FINALIZED\""))
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "INSPECTION_FINALIZED" })

        val again = client.postJson("/api/v1/inspections/$id/finalize", "{}", token)
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertTrue(again.bodyAsText().contains("INSPECTION_NOT_EDITABLE"))

        val evidenceAfterClose = client.postJson("/api/v1/inspections/$id/evidence", photoBody(), token)
        assertEquals(HttpStatusCode.Conflict, evidenceAfterClose.status, "un informe cerrado no admite evidencias nuevas")
    }


    @Test
    fun `limita a cinco fotos y valida tamaño y tipo`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = client.postJson("/api/v1/inspections", body(speciesId = speciesId), token).jsonField("id")!!

        repeat(5) { index ->
            val response = client.postJson("/api/v1/inspections/$id/evidence", photoBody(fileName = "foto$index.jpg"), token)
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        }
        val sixth = client.postJson("/api/v1/inspections/$id/evidence", photoBody(fileName = "foto6.jpg"), token)
        assertEquals(HttpStatusCode.Conflict, sixth.status)
        assertTrue(sixth.bodyAsText().contains("EVIDENCE_LIMIT"))

        val tooLarge = client.postJson(
            "/api/v1/inspections/$id/evidence",
            photoBody(fileName = "grande.jpg", content = ByteArray(512001) { 7 }),
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, tooLarge.status)
        assertTrue(tooLarge.bodyAsText().contains("EVIDENCE_TOO_LARGE"), tooLarge.bodyAsText())

        val wrongType = client.postJson(
            "/api/v1/inspections/$id/evidence",
            photoBody(fileName = "notas.txt", contentType = "text/plain"),
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, wrongType.status)
        assertTrue(wrongType.bodyAsText().contains("EVIDENCE_INVALID_TYPE"))

        val notBase64 = client.postJson(
            "/api/v1/inspections/$id/evidence",
            """{"fileName":"f.jpg","contentType":"image/jpeg","contentBase64":"%%no-es-base64%%"}""",
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, notBase64.status)
    }

    @Test
    fun `descarga la evidencia con sus bytes y su sha256`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = client.postJson("/api/v1/inspections", body(speciesId = speciesId), token).jsonField("id")!!
        val content = jpegBytes("contenido-de-prueba-de-la-foto")
        val added = client.postJson("/api/v1/inspections/$id/evidence", photoBody(content = content), token)
        val evidenceId = added.jsonField("id")!!
        assertEquals(Tokens.sha256(content), added.jsonField("sha256"))

        val download = client.get("/api/v1/inspections/$id/evidence/$evidenceId") { bearer(token) }
        assertEquals(HttpStatusCode.OK, download.status)
        assertEquals(Tokens.sha256(content), download.headers["X-Content-SHA256"], "el sello de integridad viaja en la cabecera")
        assertTrue(content.contentEquals(download.bodyAsBytes()), "los bytes descargados son los mismos")

        val missing = client.get("/api/v1/inspections/$id/evidence/9999") { bearer(token) }
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertTrue(missing.bodyAsText().contains("EVIDENCE_NOT_FOUND"))
    }


    @Test
    fun `rechaza el documento repetido y resuelve folios emitidos o provisionales`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val documentId = UUID.randomUUID().toString()

        val first = client.postJson("/api/v1/inspections", body(speciesId = speciesId, documentId = documentId), token)
        assertEquals(HttpStatusCode.Created, first.status, first.bodyAsText())
        val repeated = client.postJson("/api/v1/inspections", body(speciesId = speciesId, documentId = documentId), token)
        assertEquals(HttpStatusCode.Conflict, repeated.status)
        assertTrue(repeated.bodyAsText().contains("INSPECTION_DUPLICATE"))
        assertTrue(repeated.bodyAsText().contains(first.jsonField("id")!!), "el 409 informa el documento existente")

        insertFolio(env, "INS-000500")
        val claimed = client.postJson("/api/v1/inspections", body(speciesId = speciesId, folio = "INS-000500"), token)
        assertEquals(HttpStatusCode.Created, claimed.status, claimed.bodyAsText())
        assertEquals("INS-000500", claimed.jsonField("folio"))
        assertEquals("DEFINITIVO", claimed.jsonField("folioStatus"))

        val taken = client.postJson("/api/v1/inspections", body(speciesId = speciesId, folio = "INS-000500"), token)
        assertEquals(HttpStatusCode.Conflict, taken.status)
        assertTrue(taken.bodyAsText().contains("FOLIO_TAKEN"))

        val unknown = client.postJson("/api/v1/inspections", body(speciesId = speciesId, folio = "INS-000999"), token)
        assertEquals(HttpStatusCode.BadRequest, unknown.status)
        assertTrue(unknown.bodyAsText().contains("INVALID_FOLIO"))

        val provisionalFolio = "PROV-${UUID.randomUUID()}"
        val provisional = client.postJson("/api/v1/inspections", body(speciesId = speciesId, folio = provisionalFolio), token)
        assertEquals(HttpStatusCode.Created, provisional.status, provisional.bodyAsText())
        assertEquals("PROVISIONAL", provisional.jsonField("folioStatus"), "queda pendiente de conciliación (RQ-18)")

        val malformed = client.postJson("/api/v1/inspections", body(speciesId = speciesId, folio = "PROV-no-es-uuid"), token)
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        assertTrue(malformed.bodyAsText().contains("INVALID_FOLIO"))

        val otherType = client.postJson("/api/v1/inspections", body(speciesId = speciesId, documentType = "COMETIDO"), token)
        assertEquals(HttpStatusCode.BadRequest, otherType.status)
        assertTrue(otherType.bodyAsText().contains("INVALID_DOCUMENT_TYPE"))
    }

    @Test
    fun `el detalle inexistente responde 404 y la cadena de auditoria sigue integra`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = client.postJson("/api/v1/inspections", body(speciesId = speciesId), token).jsonField("id")!!

        val missing = client.get("/api/v1/inspections/$id/evidence/1") { bearer(token) }
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertFalse(env.app.audit.forUser("fiscal1").isEmpty())
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `dos altas simultaneas del mismo documento dejan una sola inspeccion`() {
        val env = TestEnvironment()
        val issued = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", rememberMe = false)
        val admin: AuthContext = env.app.auth.authenticate(issued.token)
        val speciesId = env.app.species.create(admin, SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable")).species.id
        env.app.users.create("fiscal1", "Cuenta fiscal1", env.app.hasher.hash(PASSWORD), Role.FISCALIZADOR, Time.format(env.now))
        val fiscal = env.app.auth.authenticate(
            env.app.auth.login("fiscal1", PASSWORD, "dev-1", "2.0.0", rememberMe = false).token,
        )
        val documentId = UUID.randomUUID().toString()
        val input = cl.smfi.inspection.InspectionInput(
            documentId = documentId, comuna = "Iquique", rut = "12.345.678-5", lugar = "Chanavayita",
            placeType = "CALETA", adminMeasure = "VEDA", unit = "Embarcación Don Pedro", tool = "Inspección visual",
            eventDate = "2026-02-10", eventTime = "08:30", speciesIds = listOf(speciesId), inspectors = listOf("fiscal1"),
        )

        val outcomes = runConcurrently(
            { env.app.inspections.create(fiscal, input) },
            { env.app.inspections.create(fiscal, input) },
        )

        assertEquals(1, outcomes.count { it.isSuccess }, "solo una alta puede ganar: ${summarize(outcomes)}")
        val error = outcomes.single { it.isFailure }.exceptionOrNull() as cl.smfi.error.ApiException
        assertEquals(HttpStatusCode.Conflict, error.status, "la perdedora responde 409 y no 500")
        assertEquals(cl.smfi.error.ErrorCode.INSPECTION_DUPLICATE, error.code)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE document_id = '$documentId'"))
    }


    private fun <T> runConcurrently(vararg tasks: () -> T): List<Result<T>> {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(tasks.size)
        try {
            val futures = tasks.map { task -> pool.submit(Callable { start.await(); runCatching { task() } }) }
            start.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun summarize(outcomes: List<Result<*>>): String =
        outcomes.joinToString { it.fold({ "ok" }, { (it as? cl.smfi.error.ApiException)?.code ?: it.message ?: it.toString() }) }

    private fun count(env: TestEnvironment, sql: String): Long =
        env.dataSource.connection.use { connection ->
            connection.createStatement().executeQuery(sql).use { rs -> check(rs.next()); rs.getLong(1) }
        }

    private suspend fun ApplicationTestBuilder.adminToken(): String =
        client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

    private suspend fun ApplicationTestBuilder.fiscalToken(env: TestEnvironment): String =
        tokenFor(env, "fiscal1", Role.FISCALIZADOR)

    private suspend fun ApplicationTestBuilder.tokenFor(env: TestEnvironment, username: String, role: Role): String {
        env.app.users.create(username, "Cuenta $username", env.app.hasher.hash(PASSWORD), role, Time.format(env.now))
        return client.postJson("/api/v1/auth/login", loginBody(username, PASSWORD)).jsonField("token")!!
    }

    private fun species(env: TestEnvironment): Long {
        val issued = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", rememberMe = false)
        val context: AuthContext = env.app.auth.authenticate(issued.token)
        return env.app.species.create(context, SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable")).species.id
    }

    private fun insertFolio(env: TestEnvironment, folio: String) {
        env.dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO folios (document_type, folio, status, device_id, assigned_at) VALUES ('INSPECCION', ?, 'EMITIDO', '', ?)",
            ).use { statement ->
                statement.setString(1, folio)
                statement.setString(2, Time.format(env.now))
                statement.executeUpdate()
            }
        }
    }

    private fun body(
        speciesId: Long,
        documentId: String? = null,
        documentType: String = "INSPECCION",
        folio: String = "",
        comuna: String = "Iquique",
        rut: String = "12.345.678-5",
        lugar: String = "Chanavayita",
        placeType: String = "CALETA",
        adminMeasure: String = "VEDA",
        unit: String = "Embarcación Don Pedro",
        tool: String = "Inspección visual",
        eventDate: String = "2026-02-10",
        eventTime: String = "08:30",
        observations: String? = null,
        signature: String? = "firma-digital-base64",
        speciesIds: List<Long>? = listOf(speciesId),
        inspectors: List<String> = listOf("fiscal1"),
    ): String {
        val fields = mutableListOf(
            "\"documentType\":\"$documentType\"",
            "\"folio\":\"$folio\"",
            "\"comuna\":\"$comuna\"",
            "\"rut\":\"$rut\"",
            "\"lugar\":\"$lugar\"",
            "\"placeType\":\"$placeType\"",
            "\"cr\":true",
            "\"pr\":false",
            "\"adminMeasure\":\"$adminMeasure\"",
            "\"unit\":\"$unit\"",
            "\"tool\":\"$tool\"",
            "\"eventDate\":\"$eventDate\"",
            "\"eventTime\":\"$eventTime\"",
            "\"observations\":${observations?.let { "\"$it\"" } ?: "null"}",
            "\"signature\":${signature?.let { "\"$it\"" } ?: "null"}",
            "\"speciesIds\":[${(speciesIds ?: emptyList()).joinToString(",")}]",
            "\"inspectors\":[${inspectors.joinToString(",") { "\"$it\"" }}]",
        )
        documentId?.let { fields.add(1, "\"documentId\":\"$it\"") }
        return "{" + fields.joinToString(",") + "}"
    }

    private fun jpegBytes(text: String = "foto-de-prueba"): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + text.toByteArray()

    private fun photoBody(
        fileName: String = "foto.jpg",
        contentType: String = "image/jpeg",
        content: ByteArray = jpegBytes(),
    ): String = "{" + listOf(
        "\"fileName\":\"$fileName\"",
        "\"contentType\":\"$contentType\"",
        "\"contentBase64\":\"${Base64.getEncoder().encodeToString(content)}\"",
    ).joinToString(",") + "}"

    private fun HttpRequestBuilder.bearer(token: String) {
        header(HttpHeaders.Authorization, "Bearer $token")
    }

    private companion object {
        const val PASSWORD = "ClaveFiscalSegura2026"
    }
}
