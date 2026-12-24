package cl.smfi

import cl.smfi.auth.AuthContext
import cl.smfi.catalog.SpeciesInput
import cl.smfi.entity.Role
import cl.smfi.error.ApiException
import cl.smfi.error.ErrorCode
import cl.smfi.folio.FolioAssignInput
import cl.smfi.folio.FolioReconcileInput
import cl.smfi.inspection.InspectionInput
import cl.smfi.repository.ReconcileOutcome
import cl.smfi.security.Time
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class InspectionFolioTest {


    @Test
    fun `asigna folios secuenciales por tipo con su prefijo y repite la clave sin consumir otro`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val first = client.postJson("/api/v1/folios/assign", assign("INSPECCION", "clave-1"), token)
        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        assertEquals("INS-000001", first.jsonField("folio"))
        assertEquals("EMITIDO", first.jsonField("status"))
        assertEquals("false", first.jsonField("replay"))
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "FOLIO_ASSIGNED" })

        assertEquals("INS-000002", client.postJson("/api/v1/folios/assign", assign("INSPECCION", "clave-2"), token).jsonField("folio"))
        assertEquals("CDE-000001", client.postJson("/api/v1/folios/assign", assign("CONTROL_DESEMBARQUE", "clave-3"), token).jsonField("folio"))
        assertEquals("INS-000003", client.postJson("/api/v1/folios/assign", assign("INSPECCION", "clave-4"), token).jsonField("folio"))

        val replay = client.postJson("/api/v1/folios/assign", assign("INSPECCION", "clave-1"), token)
        assertEquals("INS-000001", replay.jsonField("folio"), "misma clave → mismo folio")
        assertEquals("true", replay.jsonField("replay"))
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "FOLIO_ASSIGN_REPLAYED" })

        assertEquals(3L, count(env, "SELECT COUNT(*) FROM folios WHERE document_type = 'INSPECCION'"), "una sola fila por folio emitido")
        assertEquals(4L, count(env, "SELECT COUNT(*) FROM folio_idempotency"))
        assertEquals(4L, count(env, "SELECT next_number FROM folio_sequences WHERE document_type = 'INSPECCION'"), "la secuencia no avanzó por el reintento")
        assertTrue(env.app.audit.verifyChain(), "la cadena de auditoría queda íntegra")
    }

    @Test
    fun `rechaza tipo invalido, clave vacia y clave reutilizada con otro tipo`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val badType = client.postJson("/api/v1/folios/assign", assign("BASURA", "k1"), token)
        assertEquals(HttpStatusCode.BadRequest, badType.status)
        assertTrue(badType.bodyAsText().contains(ErrorCode.INVALID_DOCUMENT_TYPE))

        val emptyKey = client.postJson("/api/v1/folios/assign", assign("INSPECCION", ""), token)
        assertEquals(HttpStatusCode.BadRequest, emptyKey.status)
        assertTrue(emptyKey.bodyAsText().contains(ErrorCode.INVALID_IDEMPOTENCY_KEY))

        assertEquals(HttpStatusCode.OK, client.postJson("/api/v1/folios/assign", assign("INSPECCION", "reusada"), token).status)
        val reused = client.postJson("/api/v1/folios/assign", assign("CONTROL_DESEMBARQUE", "reusada"), token)
        assertEquals(HttpStatusCode.Conflict, reused.status, reused.bodyAsText())
        assertTrue(reused.bodyAsText().contains(ErrorCode.IDEMPOTENCY_KEY_REUSED))

        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folios WHERE document_type = 'INSPECCION'"), "la clave reutilizada no emitió otro folio")
    }


    @Test
    fun `reserva un rango con sus folios y valida tamaño y dispositivo`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val reserved = client.postJson("/api/v1/folios/reserve", reserve("INSPECCION", "dev-1", 5), token)
        assertEquals(HttpStatusCode.OK, reserved.status, reserved.bodyAsText())
        assertEquals("INS-000001", reserved.jsonField("from"))
        assertEquals("INS-000005", reserved.jsonField("to"))
        assertEquals("5", reserved.jsonField("count"))
        assertEquals("dev-1", reserved.jsonField("deviceId"))
        assertEquals(5L, count(env, "SELECT COUNT(*) FROM folios WHERE document_type = 'INSPECCION' AND status = 'RESERVADO' AND device_id = 'dev-1'"))
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "FOLIO_RESERVED" })

        val next = client.postJson("/api/v1/folios/reserve", reserve("INSPECCION", "dev-1", 3), token)
        assertEquals("INS-000006", next.jsonField("from"))
        assertEquals("INS-000008", next.jsonField("to"))
        val defaultPool = client.postJson("/api/v1/folios/reserve", reserve("INSPECCION", DEVICE, null), token)
        assertEquals("50", defaultPool.jsonField("count"))
        assertEquals("INS-000009", defaultPool.jsonField("from"))

        assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/v1/folios/reserve", reserve("INSPECCION", DEVICE, 0), token).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/v1/folios/reserve", reserve("INSPECCION", DEVICE, 501), token).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson("/api/v1/folios/reserve", reserve("INSPECCION", "dev-ajeno", 5), token).status)
    }

    @Test
    fun `una inspeccion creada con un folio de la reserva lo marca USADO y baja el pool`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)

        client.postJson("/api/v1/folios/reserve", reserve("INSPECCION", DEVICE, 3), token)
        assertEquals(3L, count(env, "SELECT COUNT(*) FROM folios WHERE status = 'RESERVADO' AND device_id = '$DEVICE'"))

        val created = client.postJson("/api/v1/inspections", inspectionBody(speciesId, folio = "INS-000001"), token)
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        assertEquals("INS-000001", created.jsonField("folio"))
        assertEquals("DEFINITIVO", created.jsonField("folioStatus"))
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folios WHERE folio = 'INS-000001' AND status = 'USADO'"))
        assertEquals(2L, count(env, "SELECT COUNT(*) FROM folios WHERE status = 'RESERVADO' AND device_id = '$DEVICE'"), "el pool baja")
    }

    @Test
    fun `release devuelve solo los RESERVADO del dispositivo y omite usados y ajenos`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)

        client.postJson("/api/v1/folios/reserve", reserve("INSPECCION", DEVICE, 3), token)
        client.postJson("/api/v1/inspections", inspectionBody(speciesId, folio = "INS-000002"), token)
        val otro = tokenFor(env, "fiscal2", Role.FISCALIZADOR, deviceId = "dev-otro")
        client.postJson("/api/v1/folios/reserve", reserve("INSPECCION", "dev-otro", 1), otro)

        val released = client.postJson(
            "/api/v1/folios/release",
            release("INSPECCION", DEVICE, listOf("INS-000001", "INS-000002", "INS-000003", "INS-000004", "INS-999999")),
            token,
        )
        assertEquals(HttpStatusCode.OK, released.status, released.bodyAsText())
        assertTrue(released.bodyAsText().contains("\"released\":[\"INS-000001\",\"INS-000003\"]"), released.bodyAsText())
        assertTrue(released.bodyAsText().contains("\"skipped\":[\"INS-000002\",\"INS-000004\",\"INS-999999\"]"), released.bodyAsText())
        assertEquals(2L, count(env, "SELECT COUNT(*) FROM folios WHERE status = 'DEVUELTO' AND device_id = '$DEVICE'"))
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "FOLIO_RELEASED" })
    }


    @Test
    fun `reconcilia un provisional con CONCILIACION sin cambiar el estado del documento`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val documentId = UUID.randomUUID().toString()
        val provisional = "PROV-$documentId"

        val created = client.postJson("/api/v1/inspections", inspectionBody(speciesId, folio = provisional, documentId = documentId), token)
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        assertEquals("PROVISIONAL", created.jsonField("folioStatus"))
        assertEquals("BORRADOR", created.jsonField("status"))

        val reconciled = client.postJson("/api/v1/folios/reconcile", reconcile("INSPECCION", documentId, DEVICE), token)
        assertEquals(HttpStatusCode.OK, reconciled.status, reconciled.bodyAsText())
        assertEquals("true", reconciled.jsonField("remapped"))
        assertEquals("CONCILIACION", reconciled.jsonField("reason"))
        assertEquals(provisional, reconciled.jsonField("localFolio"))
        assertEquals("INS-000001", reconciled.jsonField("definitiveFolio"))
        assertEquals("false", reconciled.jsonField("replay"))
        assertEquals("2", reconciled.jsonField("serverVersion"))

        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folio_remaps WHERE document_id = '$documentId' AND reason = 'CONCILIACION'"))
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folios WHERE folio = 'INS-000001' AND status = 'USADO' AND document_id = '$documentId'"))

        val detail = client.get("/api/v1/inspections/${created.jsonField("id")}") { bearer(token) }
        assertEquals("DEFINITIVO", detail.jsonField("folioStatus"))
        assertEquals("INS-000001", detail.jsonField("folio"))
        assertEquals("BORRADOR", detail.jsonField("status"), "la conciliación no mueve la máquina de estados")
        assertEquals("2", detail.jsonField("version"))
        assertTrue(detail.bodyAsText().contains("\"action\":\"FOLIO_RECONCILED\""))
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "FOLIO_RECONCILED" })
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "FOLIO_REMAPPED" })

        val again = client.postJson("/api/v1/folios/reconcile", reconcile("INSPECCION", documentId, DEVICE), token)
        assertEquals("true", again.jsonField("replay"))
        assertEquals("INS-000001", again.jsonField("definitiveFolio"))
        assertEquals("2", again.jsonField("serverVersion"))
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folio_remaps WHERE document_id = '$documentId'"))
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspection_history WHERE inspection_id = (SELECT id FROM inspections WHERE document_id = '$documentId') AND action = 'FOLIO_RECONCILED'"))
    }

    @Test
    fun `reconcilia una colision con un folio ya usado con motivo COLISION`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)

        val other = client.postJson("/api/v1/inspections", inspectionBody(speciesId), token)
        assertEquals("INS-000001", other.jsonField("folio"))

        val documentId = UUID.randomUUID().toString()
        client.postJson("/api/v1/inspections", inspectionBody(speciesId, folio = "PROV-$documentId", documentId = documentId), token)

        val reconciled = client.postJson(
            "/api/v1/folios/reconcile",
            reconcile("INSPECCION", documentId, DEVICE, localFolio = "INS-000001"),
            token,
        )
        assertEquals(HttpStatusCode.OK, reconciled.status, reconciled.bodyAsText())
        assertEquals("true", reconciled.jsonField("remapped"))
        assertEquals("COLISION", reconciled.jsonField("reason"))
        assertEquals("INS-000001", reconciled.jsonField("localFolio"))
        assertEquals("INS-000002", reconciled.jsonField("definitiveFolio"), "se emite el siguiente secuencial")
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folio_remaps WHERE document_id = '$documentId' AND reason = 'COLISION'"))
    }

    @Test
    fun `reconcilia confirmando un folio reservado del dispositivo sin remapeo`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val documentId = UUID.randomUUID().toString()

        client.postJson("/api/v1/folios/reserve", reserve("INSPECCION", DEVICE, 2), token)
        client.postJson("/api/v1/inspections", inspectionBody(speciesId, folio = "PROV-$documentId", documentId = documentId), token)

        val reconciled = client.postJson(
            "/api/v1/folios/reconcile",
            reconcile("INSPECCION", documentId, DEVICE, localFolio = "INS-000001"),
            token,
        )
        assertEquals(HttpStatusCode.OK, reconciled.status, reconciled.bodyAsText())
        assertEquals("false", reconciled.jsonField("remapped"))
        assertEquals("INS-000001", reconciled.jsonField("definitiveFolio"))
        assertEquals("false", reconciled.jsonField("replay"))
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM folio_remaps WHERE document_id = '$documentId'"), "confirmar no deja bitácora")
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folios WHERE folio = 'INS-000001' AND status = 'USADO' AND document_id = '$documentId'"))
    }


    @Test
    fun `la bitacora de remapeo solo la consulta el administrador y deja auditoria`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)
        val certificador = tokenFor(env, "cert1", Role.CERTIFICADOR)
        val admin = adminToken()
        val speciesId = species(env)
        val documentId = UUID.randomUUID().toString()
        client.postJson("/api/v1/inspections", inspectionBody(speciesId, folio = "PROV-$documentId", documentId = documentId), fiscal)
        client.postJson("/api/v1/folios/reconcile", reconcile("INSPECCION", documentId, DEVICE), fiscal)

        listOf(fiscal, certificador).forEach { token ->
            val denied = client.get("/api/v1/folios/remaps") { bearer(token) }
            assertEquals(HttpStatusCode.Forbidden, denied.status, "solo el Administrador lee la bitácora")
            assertTrue(denied.bodyAsText().contains(ErrorCode.FORBIDDEN_ROLE))
        }

        val listing = client.get("/api/v1/folios/remaps?documentId=$documentId&documentType=INSPECCION") { bearer(admin) }
        assertEquals(HttpStatusCode.OK, listing.status, listing.bodyAsText())
        assertEquals("1", listing.jsonField("total"))
        val body = listing.bodyAsText()
        assertTrue(body.contains("\"documentId\":\"$documentId\""))
        assertTrue(body.contains("\"reason\":\"CONCILIACION\""))
        assertTrue(body.contains("\"remappedBy\":\"fiscal1\""))
        assertTrue(body.contains("\"deviceId\":\"$DEVICE\""))
        assertTrue(env.app.audit.forUser("admin").any { it.action == "FOLIO_REMAPS_VIEWED" })

        assertEquals("0", client.get("/api/v1/folios/remaps?documentId=no-existe") { bearer(admin) }.jsonField("total"))
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/folios/remaps?pageSize=1000") { bearer(admin) }.status)
    }

    @Test
    fun `solo fiscalizador y administrador operan folios`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val certificador = tokenFor(env, "cert1", Role.CERTIFICADOR)
        val admin = adminToken()

        listOf(
            "/api/v1/folios/assign" to assign("INSPECCION", "k"),
            "/api/v1/folios/reserve" to reserve("INSPECCION", "dev-1", 3),
            "/api/v1/folios/release" to release("INSPECCION", "dev-1", listOf("INS-000001")),
            "/api/v1/folios/reconcile" to reconcile("INSPECCION", "doc-x", "dev-1"),
        ).forEach { (path, payload) ->
            val denied = client.postJson(path, payload, certificador)
            assertEquals(HttpStatusCode.Forbidden, denied.status, "$path debe rechazar al certificador")
        }
        assertEquals(HttpStatusCode.OK, client.postJson("/api/v1/folios/assign", assign("INSPECCION", "k"), admin).status, "el Administrador sí opera")
    }


    @Test
    fun `dos asignaciones simultaneas con la misma clave dejan un folio y una fila`() {
        val env = TestEnvironment()
        val context = fiscalContext(env)
        val input = FolioAssignInput("INSPECCION", "clave-concurrente", DEVICE)

        val outcomes = runConcurrently(
            { env.app.folios.assign(context, input) },
            { env.app.folios.assign(context, input) },
        )

        assertTrue(outcomes.all { it.isSuccess }, "ambas responden con el folio ganador: ${summarize(outcomes)}")
        val folios = outcomes.map { it.getOrThrow().folio }
        assertEquals(1, folios.distinct().size, "mismo folio: $folios")
        assertEquals(1, outcomes.count { it.getOrThrow().replay }, "una emite y la otra repite")
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folios WHERE document_type = 'INSPECCION'"), "una sola fila en folios")
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folio_idempotency"), "una sola fila de idempotencia")
        assertEquals(2L, count(env, "SELECT next_number FROM folio_sequences WHERE document_type = 'INSPECCION'"), "la secuencia avanzó una vez")
    }

    @Test
    fun `dos asignaciones simultaneas con claves distintas dan folios distintos`() {
        val env = TestEnvironment()
        val context = fiscalContext(env)

        val outcomes = runConcurrently(
            { env.app.folios.assign(context, FolioAssignInput("INSPECCION", "clave-a", DEVICE)) },
            { env.app.folios.assign(context, FolioAssignInput("INSPECCION", "clave-b", DEVICE)) },
        )

        assertTrue(outcomes.all { it.isSuccess }, summarize(outcomes))
        val folios = outcomes.map { it.getOrThrow().folio }
        assertEquals(2, folios.distinct().size, "folios distintos: $folios")
        assertEquals(2L, count(env, "SELECT COUNT(*) FROM folios WHERE document_type = 'INSPECCION'"))
        assertEquals(2L, count(env, "SELECT COUNT(*) FROM folio_idempotency"))
    }

    @Test
    fun `dos conciliaciones simultaneas del mismo documento dejan un solo remapeo`() {
        val env = TestEnvironment()
        val context = fiscalContext(env)
        val speciesId = species(env)
        val documentId = UUID.randomUUID().toString()
        env.app.inspections.create(context, inspectionInput(speciesId, folio = "PROV-$documentId", documentId = documentId))

        val outcomes = runConcurrently(
            { env.app.folios.reconcile(context, FolioReconcileInput("INSPECCION", documentId, DEVICE)) },
            { env.app.folios.reconcile(context, FolioReconcileInput("INSPECCION", documentId, DEVICE)) },
        )

        assertTrue(outcomes.all { it.isSuccess }, summarize(outcomes))
        val results = outcomes.map { it.getOrThrow() }
        assertEquals(1, results.count { it.replay }, "una concilia y la otra responde replay")
        assertEquals(1, results.count { it.remapped && !it.replay })
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folio_remaps WHERE document_id = '$documentId'"), "una sola fila en folio_remaps")
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM folios WHERE document_id = '$documentId' AND status = 'USADO'"), "un solo folio nuevo")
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
        outcomes.joinToString { it.fold({ "ok" }, { (it as? ApiException)?.code ?: it.message ?: it.toString() }) }

    private fun count(env: TestEnvironment, sql: String): Long =
        env.dataSource.connection.use { connection ->
            connection.createStatement().executeQuery(sql).use { rs -> check(rs.next()); rs.getLong(1) }
        }

    private suspend fun ApplicationTestBuilder.adminToken(): String =
        client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

    private suspend fun ApplicationTestBuilder.fiscalToken(env: TestEnvironment): String =
        tokenFor(env, "fiscal1", Role.FISCALIZADOR)

    private suspend fun ApplicationTestBuilder.tokenFor(env: TestEnvironment, username: String, role: Role, deviceId: String = "dev-1"): String {
        env.app.users.create(username, "Cuenta $username", env.app.hasher.hash(PASSWORD), role, Time.format(env.now))
        return client.postJson("/api/v1/auth/login", loginBody(username, PASSWORD, deviceId = deviceId)).jsonField("token")!!
    }

    private fun fiscalContext(env: TestEnvironment): AuthContext {
        env.app.users.create("fiscal1", "Cuenta fiscal1", env.app.hasher.hash(PASSWORD), Role.FISCALIZADOR, Time.format(env.now))
        val issued = env.app.auth.login("fiscal1", PASSWORD, DEVICE, "2.0.0", rememberMe = false)
        return env.app.auth.authenticate(issued.token)
    }

    private fun species(env: TestEnvironment): Long {
        val issued = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, DEVICE, "2.0.0", rememberMe = false)
        val context: AuthContext = env.app.auth.authenticate(issued.token)
        return env.app.species.create(context, SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable")).species.id
    }

    private fun assign(documentType: String, key: String, deviceId: String? = DEVICE): String =
        """{"documentType":"$documentType","idempotencyKey":"$key","deviceId":${deviceId?.let { "\"$it\"" } ?: "null"}}"""

    private fun reserve(documentType: String, deviceId: String, size: Int?): String =
        """{"documentType":"$documentType","deviceId":"$deviceId","size":${size ?: "null"}}"""

    private fun release(documentType: String, deviceId: String, folios: List<String>): String =
        """{"documentType":"$documentType","deviceId":"$deviceId","folios":[${folios.joinToString(",") { "\"$it\"" }}]}"""

    private fun reconcile(documentType: String, documentId: String, deviceId: String?, localFolio: String? = null): String =
        """{"documentType":"$documentType","documentId":"$documentId","deviceId":${deviceId?.let { "\"$it\"" } ?: "null"},""" +
            """"localFolio":${localFolio?.let { "\"$it\"" } ?: "null"}}"""

    private fun inspectionInput(speciesId: Long, folio: String = "", documentId: String? = null): InspectionInput = InspectionInput(
        documentId = documentId,
        documentType = "INSPECCION",
        folio = folio,
        comuna = "Iquique",
        rut = "12.345.678-5",
        lugar = "Chanavayita",
        placeType = "CALETA",
        cr = true,
        pr = false,
        adminMeasure = "VEDA",
        unit = "Embarcación Don Pedro",
        tool = "Inspección visual",
        eventDate = "2026-02-10",
        eventTime = "08:30",
        signature = "firma",
        speciesIds = listOf(speciesId),
        inspectors = listOf("fiscal1"),
    )

    private fun inspectionBody(speciesId: Long, folio: String = "", documentId: String? = null): String {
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
            "\"signature\":\"firma\"",
            "\"speciesIds\":[$speciesId]",
            "\"inspectors\":[\"fiscal1\"]",
        )
        documentId?.let { fields.add(1, "\"documentId\":\"$it\"") }
        return "{" + fields.joinToString(",") + "}"
    }

    private fun HttpRequestBuilder.bearer(token: String) {
        header(HttpHeaders.Authorization, "Bearer $token")
    }

    private companion object {
        const val PASSWORD = "ClaveFiscalSegura2026"
        const val DEVICE = "dev-1"
    }
}
