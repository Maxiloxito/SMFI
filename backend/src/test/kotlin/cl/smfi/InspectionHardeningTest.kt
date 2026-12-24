package cl.smfi

import cl.smfi.auth.AuthContext
import cl.smfi.catalog.SpeciesInput
import cl.smfi.entity.Role
import cl.smfi.folio.FolioReconcileInput
import cl.smfi.folio.FolioReserveInput
import cl.smfi.inspection.InspectionInput
import cl.smfi.security.Time
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID

class InspectionHardeningTest {

    @Test
    fun `el put sin firma conserva la firma vigente del informe`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = create(env, token, speciesId, signature = "firma-capturada")
        addEvidence(env, token, id)
        val closed = client.postJson("/api/v1/inspections/$id/finalize", "{}", token)
        assertEquals(HttpStatusCode.OK, closed.status, closed.bodyAsText())
        assertEquals("SINCRONIZADO", closed.jsonField("status"))

        val edited = client.putJson("/api/v1/inspections/$id", editBody(speciesId, 3, signature = null, observations = "corregido"), token)
        assertEquals(HttpStatusCode.OK, edited.status, edited.bodyAsText())
        assertEquals("firma-capturada", edited.jsonField("signature"), "la firma es evidencia capturada, no un campo que se borre por omisión")
        assertEquals("corregido", edited.jsonField("observations"))
    }

    @Test
    fun `reconciliar con otro tipo de documento no toca la numeracion ajena`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val documentId = UUID.randomUUID().toString()
        create(env, token, speciesId, folio = "PROV-$documentId", documentId = documentId)

        val wrongType = client.postJson("/api/v1/folios/reconcile", reconcileBody("COMETIDO", documentId, "dev-1"), token)
        assertEquals(HttpStatusCode.NotFound, wrongType.status, wrongType.bodyAsText())
        assertTrue(wrongType.bodyAsText().contains("INSPECTION_NOT_FOUND"))
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM folio_remaps WHERE document_id = '$documentId'"))
        assertEquals(1L, count(env, "SELECT next_number FROM folio_sequences WHERE document_type = 'COMETIDO'"), "no se consume numeración de otro tipo")
    }

    @Test
    fun `no concilia un documento anulado`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken(env)
        val token = fiscalToken(env)
        val speciesId = species(env)
        val documentId = UUID.randomUUID().toString()
        val id = create(env, token, speciesId, folio = "PROV-$documentId", documentId = documentId)

        val archived = client.postJson("/api/v1/inspections/$id/archive", """{"reason":"anulada","confirm":true}""", admin)
        assertEquals(HttpStatusCode.OK, archived.status, archived.bodyAsText())

        val reconciled = client.postJson("/api/v1/folios/reconcile", reconcileBody("INSPECCION", documentId, "dev-1"), token)
        assertEquals(HttpStatusCode.Conflict, reconciled.status, reconciled.bodyAsText())
        assertTrue(reconciled.bodyAsText().contains("INSPECTION_ARCHIVED"))
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM folio_remaps WHERE document_id = '$documentId'"))
    }

    @Test
    fun `los filtros y la paginacion invalidos responden 400 y nunca 500`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken(env)

        listOf("speciesId=abc", "page=abc", "pageSize=abc").forEach { query ->
            val response = client.get("/api/v1/inspections?$query") { bearer(admin) }
            assertEquals(HttpStatusCode.BadRequest, response.status, "$query debe rechazarse: ${response.bodyAsText()}")
            assertTrue(response.bodyAsText().contains("VALIDATION_ERROR"))
        }

        val hugePage = client.get("/api/v1/inspections?page=2147483647&pageSize=100") { bearer(admin) }
        assertNotEquals(HttpStatusCode.InternalServerError, hugePage.status, "el offset no puede desbordar: ${hugePage.bodyAsText()}")

        val remaps = client.get("/api/v1/folios/remaps?page=abc") { bearer(admin) }
        assertEquals(HttpStatusCode.BadRequest, remaps.status, remaps.bodyAsText())
    }

    @Test
    fun `la devolucion de folios usa el dispositivo de la sesion`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val first = fiscalToken(env, "fiscal1", "dev-1")
        val second = fiscalToken(env, "fiscal2", "dev-2")

        val reserved = client.postJson("/api/v1/folios/reserve", reserveBody("INSPECCION", "dev-1", 2), first)
        assertEquals(HttpStatusCode.OK, reserved.status, reserved.bodyAsText())
        val folio = reserved.jsonField("from")!!

        val foreign = client.postJson("/api/v1/folios/release", releaseBody("INSPECCION", "dev-1", listOf(folio)), second)
        assertEquals(HttpStatusCode.BadRequest, foreign.status, "otro equipo no puede liberar folios ajenos: ${foreign.bodyAsText()}")
        assertTrue(foreign.bodyAsText().contains("\"field\":\"deviceId\""))

        val own = client.postJson("/api/v1/folios/release", releaseBody("INSPECCION", null, listOf(folio)), second)
        assertEquals(HttpStatusCode.OK, own.status, own.bodyAsText())
        assertTrue(own.bodyAsText().contains("\"released\":[]"), "el folio de otro dispositivo queda omitido: ${own.bodyAsText()}")
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folios WHERE folio = '$folio' AND status = 'RESERVADO'"))
    }

    @Test
    fun `la foto debe traer bytes de imagen reales`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = create(env, token, speciesId)

        val fakePng = client.postJson(
            "/api/v1/inspections/$id/evidence",
            photoBody("falsa.png", "image/png", "no-soy-una-imagen".toByteArray()),
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, fakePng.status, fakePng.bodyAsText())
        assertTrue(fakePng.bodyAsText().contains("EVIDENCE_INVALID_TYPE"))

        val realPng = client.postJson(
            "/api/v1/inspections/$id/evidence",
            photoBody("real.png", "image/png", pngBytes()),
            token,
        )
        assertEquals(HttpStatusCode.Created, realPng.status, realPng.bodyAsText())

        val huge = client.postJson(
            "/api/v1/inspections/$id/evidence",
            """{"fileName":"g.jpg","contentType":"image/jpeg","contentBase64":"${"A".repeat(700001)}"}""",
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, huge.status)
        assertTrue(huge.bodyAsText().contains("EVIDENCE_TOO_LARGE"))
    }

    @Test
    fun `los presentes deben ser fiscalizadores`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        env.app.users.create("cert1", "Certificador Uno", env.app.hasher.hash(PASSWORD), Role.CERTIFICADOR, Time.format(env.now))

        val rejected = client.postJson("/api/v1/inspections", createBody(speciesId, inspectors = listOf("cert1")), token)
        assertEquals(HttpStatusCode.BadRequest, rejected.status, rejected.bodyAsText())
        assertTrue(rejected.bodyAsText().contains("\"field\":\"inspectors\""))
    }

    @Test
    fun `reconciliar confirma un folio emitido del propio dispositivo sin remapear`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val assigned = client.postJson("/api/v1/folios/assign", assignBody("INSPECCION", "clave-1"), token)
        val folio = assigned.jsonField("folio")!!
        val documentId = UUID.randomUUID().toString()
        create(env, token, speciesId, folio = "PROV-$documentId", documentId = documentId)

        val reconciled = client.postJson(
            "/api/v1/folios/reconcile",
            reconcileBody("INSPECCION", documentId, "dev-1", localFolio = folio),
            token,
        )
        assertEquals(HttpStatusCode.OK, reconciled.status, reconciled.bodyAsText())
        assertEquals("false", reconciled.jsonField("remapped"), "el folio emitido del propio dispositivo se confirma")
        assertEquals(folio, reconciled.jsonField("definitiveFolio"))
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM folio_remaps WHERE document_id = '$documentId'"))
    }

    @Test
    fun `la revision del administrador sube la version y bloquea la edicion obsoleta`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken(env)
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = create(env, token, speciesId)

        val critical = client.putJson(
            "/api/v1/inspections/$id",
            editBody(speciesId, 1, adminMeasure = "AOL", reason = "cambio de medida"),
            token,
        )
        assertEquals(HttpStatusCode.OK, critical.status, critical.bodyAsText())
        assertEquals("true", critical.jsonField("reviewPending"))

        val reviewed = client.postJson("/api/v1/inspections/$id/review", "{}", admin)
        assertEquals(HttpStatusCode.OK, reviewed.status, reviewed.bodyAsText())
        assertEquals("false", reviewed.jsonField("reviewPending"))
        assertEquals("3", reviewed.jsonField("version"), "la revisión es un evento versionado (B1)")

        val stale = client.putJson("/api/v1/inspections/$id", editBody(speciesId, 2, observations = "tarde"), token)
        assertEquals(HttpStatusCode.Conflict, stale.status, stale.bodyAsText())
        assertTrue(stale.bodyAsText().contains("STALE_VERSION"))

        val again = client.postJson("/api/v1/inspections/$id/review", "{}", admin)
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertTrue(again.bodyAsText().contains("REVIEW_NOT_PENDING"))
    }

    @Test
    fun `la misma clave de idempotencia en dos dispositivos da folios distintos`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val first = fiscalToken(env, "fiscal1", "dev-1")
        val second = fiscalToken(env, "fiscal2", "dev-2")

        val one = client.postJson("/api/v1/folios/assign", assignBody("INSPECCION", "clave-compartida", "dev-1"), first)
        val two = client.postJson("/api/v1/folios/assign", assignBody("INSPECCION", "clave-compartida", "dev-2"), second)
        assertEquals("false", one.jsonField("replay"))
        assertEquals("false", two.jsonField("replay"), "la clave se acota al dispositivo (B5): ${two.bodyAsText()}")
        assertNotEquals(one.jsonField("folio"), two.jsonField("folio"))
    }

    @Test
    fun `la devolucion de folios tiene tope y la descarga de evidencia deja auditoria`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = create(env, token, speciesId)

        val tooMany = client.postJson(
            "/api/v1/folios/release",
            releaseBody("INSPECCION", "dev-1", (1..501).map { "INS-%06d".format(it) }),
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, tooMany.status, tooMany.bodyAsText())

        val added = client.postJson("/api/v1/inspections/$id/evidence", photoBody(), token)
        val evidenceId = added.jsonField("id")!!
        val download = client.get("/api/v1/inspections/$id/evidence/$evidenceId") { bearer(token) }
        assertEquals(HttpStatusCode.OK, download.status)
        assertTrue(
            env.app.audit.forUser("fiscal1").any { it.action == "INSPECTION_EVIDENCE_VIEWED" },
            "la descarga de evidencia queda auditada (B6)",
        )
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `una firma en blanco no cuenta como firmada`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)

        val blankDraft = create(env, token, speciesId, signature = "   ")
        addEvidence(env, token, blankDraft)
        val noSignature = client.postJson("/api/v1/inspections/$blankDraft/finalize", "{}", token)
        assertEquals(HttpStatusCode.BadRequest, noSignature.status, noSignature.bodyAsText())
        assertTrue(noSignature.bodyAsText().contains("\"missing\":\"signature\""))

        val id = create(env, token, speciesId, signature = "firma-capturada")
        addEvidence(env, token, id)
        assertEquals(HttpStatusCode.OK, client.postJson("/api/v1/inspections/$id/finalize", "{}", token).status)
        val blank = client.putJson("/api/v1/inspections/$id", editBody(speciesId, 3, signature = "   ", observations = "x"), token)
        assertEquals(HttpStatusCode.OK, blank.status, blank.bodyAsText())
        assertEquals("firma-capturada", blank.jsonField("signature"), "una firma en blanco no puede reemplazar la capturada")
    }

    @Test
    fun `no se revisa un documento anulado`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken(env)
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = create(env, token, speciesId)

        val critical = client.putJson(
            "/api/v1/inspections/$id",
            editBody(speciesId, 1, adminMeasure = "AOL", reason = "cambio de medida"),
            token,
        )
        assertEquals(HttpStatusCode.OK, critical.status, critical.bodyAsText())
        assertEquals("true", critical.jsonField("reviewPending"))

        assertEquals(HttpStatusCode.OK, client.postJson("/api/v1/inspections/$id/archive", """{"reason":"anulada","confirm":true}""", admin).status)
        val reviewed = client.postJson("/api/v1/inspections/$id/review", "{}", admin)
        assertEquals(HttpStatusCode.Conflict, reviewed.status, reviewed.bodyAsText())
        assertTrue(reviewed.bodyAsText().contains("INSPECTION_ARCHIVED"))
    }

    @Test
    fun `dos conciliaciones simultaneas del mismo folio reservado no lo comparten`() {
        val env = TestEnvironment()
        val context = fiscalContext(env)
        val speciesId = species(env)
        val reservation = env.app.folios.reserve(context, FolioReserveInput("INSPECCION", "dev-1", 1))
        val folio = reservation.from
        val firstDocument = UUID.randomUUID().toString()
        val secondDocument = UUID.randomUUID().toString()
        createDirect(env, context, speciesId, "PROV-$firstDocument", firstDocument)
        createDirect(env, context, speciesId, "PROV-$secondDocument", secondDocument)

        val outcomes = runConcurrently(
            { env.app.folios.reconcile(context, FolioReconcileInput("INSPECCION", firstDocument, "dev-1", folio)) },
            { env.app.folios.reconcile(context, FolioReconcileInput("INSPECCION", secondDocument, "dev-1", folio)) },
        )

        assertEquals(1, outcomes.count { it.getOrNull()?.remapped == false }, "solo un documento se queda con el folio: ${summarize(outcomes)}")
        assertEquals(1, outcomes.count { it.getOrNull()?.remapped == true }, "el otro recibe folio nuevo: ${summarize(outcomes)}")
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE folio = '$folio'"), "un folio, un documento (RQ-18)")
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folio_remaps WHERE document_id = '$secondDocument' OR document_id = '$firstDocument'"))
    }

    @Test
    fun `los filtros de texto escapan los comodines del like`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        create(env, token, speciesId)

        val wildcard = client.get("/api/v1/inspections?q=%25") { bearer(token) }
        assertEquals(HttpStatusCode.OK, wildcard.status, wildcard.bodyAsText())
        assertEquals("0", wildcard.jsonField("total"), "el comodín no debe coincidir con todo: ${wildcard.bodyAsText()}")

        val normal = client.get("/api/v1/inspections?q=Chanavayita") { bearer(token) }
        assertEquals("1", normal.jsonField("total"))
    }

    @Test
    fun `un cuerpo mal formado responde 400 y no 500`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val malformed = client.postJson("/api/v1/inspections", "{esto-no-es-json", token)
        assertEquals(HttpStatusCode.BadRequest, malformed.status, malformed.bodyAsText())
        assertTrue(malformed.bodyAsText().contains("VALIDATION_ERROR"))

        val wrongType = client.postJson("/api/v1/inspections", """{"comuna":42}""", token)
        assertEquals(HttpStatusCode.BadRequest, wrongType.status, wrongType.bodyAsText())
    }

    @Test
    fun `valida largos y formatos de los campos de entrada`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)

        val badDocument = client.postJson("/api/v1/inspections", createBody(speciesId, documentId = "no-es-un-uuid"), token)
        assertEquals(HttpStatusCode.BadRequest, badDocument.status, badDocument.bodyAsText())
        assertTrue(badDocument.bodyAsText().contains("\"field\":\"documentId\""))

        val tooManySpecies = client.postJson("/api/v1/inspections", createBody(speciesId, speciesIds = (1L..51L).toList()), token)
        assertEquals(HttpStatusCode.BadRequest, tooManySpecies.status, tooManySpecies.bodyAsText())
        assertTrue(tooManySpecies.bodyAsText().contains("\"field\":\"speciesIds\""))

        val badKey = client.postJson("/api/v1/folios/assign", assignBody("INSPECCION", "k".repeat(65)), token)
        assertEquals(HttpStatusCode.BadRequest, badKey.status, badKey.bodyAsText())
        assertTrue(badKey.bodyAsText().contains("\"field\":\"idempotencyKey\""))

        val documentId = UUID.randomUUID().toString()
        create(env, token, speciesId, folio = "PROV-$documentId", documentId = documentId)
        val badLocalFolio = client.postJson(
            "/api/v1/folios/reconcile",
            reconcileBody("INSPECCION", documentId, "dev-1", localFolio = "F".repeat(49)),
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, badLocalFolio.status, badLocalFolio.bodyAsText())
        assertTrue(badLocalFolio.bodyAsText().contains("\"field\":\"localFolio\""))

        val id = create(env, token, speciesId)
        val badCapturedAt = client.postJson(
            "/api/v1/inspections/$id/evidence",
            """{"fileName":"f.jpg","contentType":"image/jpeg","contentBase64":"${Base64.getEncoder().encodeToString(jpegBytes())}","capturedAt":"ayer"}""",
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, badCapturedAt.status, badCapturedAt.bodyAsText())
        assertTrue(badCapturedAt.bodyAsText().contains("\"field\":\"capturedAt\""))

        val longReason = client.putJson(
            "/api/v1/inspections/$id",
            editBody(speciesId, 1, adminMeasure = "AOL", reason = "x".repeat(501)),
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, longReason.status, longReason.bodyAsText())
        assertTrue(longReason.bodyAsText().contains("\"field\":\"reason\""))
    }

    @Test
    fun `el login exige un identificador de dispositivo válido`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken(env)

        val empty = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD, deviceId = ""))
        assertEquals(HttpStatusCode.BadRequest, empty.status, empty.bodyAsText())
        assertTrue(empty.bodyAsText().contains("\"field\":\"deviceId\""))

        val tooLong = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD, deviceId = "d".repeat(65)))
        assertEquals(HttpStatusCode.BadRequest, tooLong.status, tooLong.bodyAsText())

        assertEquals(HttpStatusCode.OK, client.get("/api/v1/inspections") { bearer(admin) }.status)
    }


    private fun fiscalContext(env: TestEnvironment): AuthContext {
        env.app.users.create("fiscal1", "Cuenta fiscal1", env.app.hasher.hash(PASSWORD), Role.FISCALIZADOR, Time.format(env.now))
        return env.app.auth.authenticate(env.app.auth.login("fiscal1", PASSWORD, "dev-1", "2.0.0", rememberMe = false).token)
    }

    private fun createDirect(env: TestEnvironment, context: AuthContext, speciesId: Long, folio: String, documentId: String) {
        env.app.inspections.create(
            context,
            InspectionInput(
                documentId = documentId, folio = folio, comuna = "Iquique", rut = "12.345.678-5", lugar = "Chanavayita",
                placeType = "CALETA", adminMeasure = "VEDA", unit = "Embarcación Don Pedro", tool = "Inspección visual",
                eventDate = "2026-02-10", eventTime = "08:30", signature = "firma",
                speciesIds = listOf(speciesId), inspectors = listOf("fiscal1"),
            ),
        )
    }

    private fun <T> runConcurrently(vararg tasks: () -> T): List<Result<T>> {
        val start = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(tasks.size)
        try {
            val futures = tasks.map { task -> pool.submit(java.util.concurrent.Callable { start.await(); runCatching { task() } }) }
            start.countDown()
            return futures.map { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun summarize(outcomes: List<Result<*>>): String =
        outcomes.joinToString { it.fold({ "ok" }, { it.message ?: it.toString() }) }

    private suspend fun ApplicationTestBuilder.adminToken(env: TestEnvironment): String =
        client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD, deviceId = "dev-1")).jsonField("token")!!

    private suspend fun ApplicationTestBuilder.fiscalToken(env: TestEnvironment, username: String = "fiscal1", deviceId: String = "dev-1"): String {
        if (env.app.users.findByUsername(username) == null) {
            env.app.users.create(username, "Cuenta $username", env.app.hasher.hash(PASSWORD), Role.FISCALIZADOR, Time.format(env.now))
        }
        return client.postJson("/api/v1/auth/login", loginBody(username, PASSWORD, deviceId = deviceId)).jsonField("token")!!
    }

    private fun species(env: TestEnvironment): Long {
        val issued = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", rememberMe = false)
        val context: AuthContext = env.app.auth.authenticate(issued.token)
        return env.app.species.create(context, SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable")).species.id
    }

    private suspend fun ApplicationTestBuilder.create(
        env: TestEnvironment,
        token: String,
        speciesId: Long,
        folio: String = "",
        documentId: String? = null,
        signature: String? = "firma",
    ): String {
        val response = client.postJson("/api/v1/inspections", createBody(speciesId, folio, documentId, signature), token)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.jsonField("id")!!
    }

    private suspend fun ApplicationTestBuilder.addEvidence(env: TestEnvironment, token: String, id: String) {
        val response = client.postJson("/api/v1/inspections/$id/evidence", photoBody(), token)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
    }

    private fun createBody(
        speciesId: Long,
        folio: String = "",
        documentId: String? = null,
        signature: String? = "firma",
        inspectors: List<String> = listOf("fiscal1"),
        speciesIds: List<Long>? = null,
    ): String {
        val fields = mutableListOf(
            "\"documentType\":\"INSPECCION\"",
            "\"folio\":\"$folio\"",
            "\"comuna\":\"Iquique\"",
            "\"rut\":\"12.345.678-5\"",
            "\"lugar\":\"Chanavayita\"",
            "\"placeType\":\"CALETA\"",
            "\"cr\":true",
            "\"pr\":false",
            "\"adminMeasure\":\"VEDA\"",
            "\"unit\":\"Embarcación Don Pedro\"",
            "\"tool\":\"Inspección visual\"",
            "\"eventDate\":\"2026-02-10\"",
            "\"eventTime\":\"08:30\"",
            "\"observations\":null",
            "\"signature\":${signature?.let { "\"$it\"" } ?: "null"}",
            "\"speciesIds\":[${(speciesIds ?: listOf(speciesId)).joinToString(",")}]",
            "\"inspectors\":[${inspectors.joinToString(",") { "\"$it\"" }}]",
        )
        documentId?.let { fields.add(1, "\"documentId\":\"$it\"") }
        return "{" + fields.joinToString(",") + "}"
    }

    private fun editBody(
        speciesId: Long,
        expectedVersion: Int,
        signature: String? = "firma",
        observations: String? = null,
        adminMeasure: String = "VEDA",
        reason: String? = null,
    ): String {
        val fields = mutableListOf(
            "\"documentType\":\"INSPECCION\"",
            "\"folio\":\"\"",
            "\"comuna\":\"Iquique\"",
            "\"rut\":\"12.345.678-5\"",
            "\"lugar\":\"Chanavayita\"",
            "\"placeType\":\"CALETA\"",
            "\"cr\":true",
            "\"pr\":false",
            "\"adminMeasure\":\"$adminMeasure\"",
            "\"unit\":\"Embarcación Don Pedro\"",
            "\"tool\":\"Inspección visual\"",
            "\"eventDate\":\"2026-02-10\"",
            "\"eventTime\":\"08:30\"",
            "\"observations\":${observations?.let { "\"$it\"" } ?: "null"}",
            "\"signature\":${signature?.let { "\"$it\"" } ?: "null"}",
            "\"speciesIds\":[$speciesId]",
            "\"inspectors\":[\"fiscal1\"]",
            "\"expectedVersion\":$expectedVersion",
            "\"reason\":${reason?.let { "\"$it\"" } ?: "null"}",
        )
        return "{" + fields.joinToString(",") + "}"
    }

    private fun assignBody(documentType: String, key: String, deviceId: String? = null): String =
        """{"documentType":"$documentType","idempotencyKey":"$key","deviceId":${deviceId?.let { "\"$it\"" } ?: "null"}}"""

    private fun reserveBody(documentType: String, deviceId: String, size: Int? = null): String =
        """{"documentType":"$documentType","deviceId":"$deviceId","size":${size ?: "null"}}"""

    private fun releaseBody(documentType: String, deviceId: String?, folios: List<String>): String =
        """{"documentType":"$documentType","deviceId":${deviceId?.let { "\"$it\"" } ?: "null"},""" +
            """"folios":[${folios.joinToString(",") { "\"$it\"" }}]}"""

    private fun reconcileBody(documentType: String, documentId: String, deviceId: String?, localFolio: String? = null): String =
        """{"documentType":"$documentType","documentId":"$documentId",""" +
            """"deviceId":${deviceId?.let { "\"$it\"" } ?: "null"},"localFolio":${localFolio?.let { "\"$it\"" } ?: "null"}}"""

    private fun photoBody(
        fileName: String = "foto.jpg",
        contentType: String = "image/jpeg",
        content: ByteArray = jpegBytes(),
    ): String = "{" + listOf(
        "\"fileName\":\"$fileName\"",
        "\"contentType\":\"$contentType\"",
        "\"contentBase64\":\"${Base64.getEncoder().encodeToString(content)}\"",
    ).joinToString(",") + "}"

    private fun jpegBytes(text: String = "foto-de-prueba"): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + text.toByteArray()

    private fun pngBytes(text: String = "foto-de-prueba"): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + text.toByteArray()

    private fun count(env: TestEnvironment, sql: String): Long =
        env.dataSource.connection.use { connection ->
            connection.createStatement().executeQuery(sql).use { rs -> check(rs.next()); rs.getLong(1) }
        }

    private fun HttpRequestBuilder.bearer(token: String) {
        header(HttpHeaders.Authorization, "Bearer $token")
    }

    private companion object {
        const val PASSWORD = "ClaveFiscalSegura2026"
    }
}
