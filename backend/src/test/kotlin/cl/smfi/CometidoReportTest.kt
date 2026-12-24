package cl.smfi

import cl.smfi.cometido.CometidoRules
import cl.smfi.entity.CometidoDetail
import cl.smfi.entity.Role
import cl.smfi.error.ErrorCode
import cl.smfi.routes.CometidoPage
import cl.smfi.security.Time
import io.ktor.client.request.get
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.client.statement.bodyAsText
import io.ktor.client.request.header
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class CometidoReportTest {


    @Test
    fun `crea el borrador con folio CMT, historial y auditoria`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val response = client.postJson("/api/cometidos", createBody(), token)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        assertEquals("BORRADOR", response.jsonField("status"))
        assertEquals("1", response.jsonField("version"))
        assertNotNull(response.jsonField("folio"))
        assertTrue(response.jsonField("folio")!!.startsWith("CMT-"), "el folio usa prefijo CMT: ${response.jsonField("folio")}")
        assertEquals("DEFINITIVO", response.jsonField("folioStatus"))

        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "COMETIDO_CREAR_BORRADOR" })
        assertTrue(env.app.audit.verifyChain(), "la cadena de auditoría queda íntegra")
    }

    @Test
    fun `la secuencia de folios CMT avanza por tipo`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val first = client.postJson("/api/cometidos", createBody(), token)
        assertEquals(HttpStatusCode.Created, first.status)
        val folio1 = first.jsonField("folio")!!

        val second = client.postJson("/api/cometidos", createBody(), token)
        assertEquals(HttpStatusCode.Created, second.status)
        val folio2 = second.jsonField("folio")!!

        assertTrue(folio2 > folio1, "la secuencia avanza: $folio1 -> $folio2")
    }

    @Test
    fun `valida tipo de cometido, viatico y horas extras en listas cerradas`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val invalidType = client.postJson("/api/cometidos", createBody(cometidoType = "INVALIDO"), token)
        assertEquals(HttpStatusCode.BadRequest, invalidType.status, invalidType.bodyAsText())
        assertTrue(invalidType.bodyAsText().contains("inválido"))

        val invalidViatic = client.postJson("/api/cometidos", createBody(viaticType = "INVALIDO"), token)
        assertEquals(HttpStatusCode.BadRequest, invalidViatic.status, invalidViatic.bodyAsText())
        assertTrue(invalidViatic.bodyAsText().contains("inválido"))

        val invalidOvertime = client.postJson("/api/cometidos", createBody(overtimeType = "INVALIDO"), token)
        assertEquals(HttpStatusCode.BadRequest, invalidOvertime.status, invalidOvertime.bodyAsText())
        assertTrue(invalidOvertime.bodyAsText().contains("inválido"))

        val invalidQty = client.postJson("/api/cometidos", createBody(overtimeQty = 25), token)
        assertEquals(HttpStatusCode.BadRequest, invalidQty.status, invalidQty.bodyAsText())
        assertTrue(invalidQty.bodyAsText().contains("fuera de rango"))
    }

    @Test
    fun `rechaza horarios invalidos y kilometraje invalido`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val badHorario = client.postJson("/api/cometidos", createBody(startTime = "10:00", endTime = "09:00"), token)
        assertEquals(HttpStatusCode.BadRequest, badHorario.status, badHorario.bodyAsText())
        assertTrue(badHorario.bodyAsText().contains("posterior"))

        val equalHorario = client.postJson("/api/cometidos", createBody(startTime = "10:00", endTime = "10:00"), token)
        assertEquals(HttpStatusCode.BadRequest, equalHorario.status, equalHorario.bodyAsText())

        val badKm = client.postJson("/api/cometidos", createBody(vehicles = listOf(vehicle(plate = "AA1111", kmStart = 1000, kmEnd = 500))), token)
        assertEquals(HttpStatusCode.BadRequest, badKm.status, badKm.bodyAsText())
        assertTrue(badKm.bodyAsText().contains("Kilometraje"))

        val equalKm = client.postJson("/api/cometidos", createBody(vehicles = listOf(vehicle(plate = "BB2222", kmStart = 1000, kmEnd = 1000))), token)
        assertEquals(HttpStatusCode.Created, equalKm.status, equalKm.bodyAsText())
    }

    @Test
    fun `valida fecha y normaliza ddMMyyyy`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val badDate = client.postJson("/api/cometidos", createBody(eventDate = "31/02/2026"), token)
        assertEquals(HttpStatusCode.BadRequest, badDate.status)

        val accepted = client.postJson("/api/cometidos", createBody(eventDate = "05/03/2026"), token)
        assertEquals(HttpStatusCode.Created, accepted.status, accepted.bodyAsText())
        val detail = client.get("/api/cometidos/${accepted.jsonField("id")}") { bearer(token) }
        assertEquals(HttpStatusCode.OK, detail.status)
        val cometido = Json.decodeFromString<CometidoDetail>(detail.bodyAsText()).cometido
        assertEquals("2026-03-05", cometido.eventDate)
    }

    @Test
    fun `limita participantes y vehículos`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val manyParticipants = (1..CometidoRules.MAX_PARTICIPANTS + 1).map { participant("Inst $it") }
        val tooManyP = client.postJson("/api/cometidos", createBody(participants = manyParticipants), token)
        assertEquals(HttpStatusCode.BadRequest, tooManyP.status)
        assertTrue(tooManyP.bodyAsText().contains("Demasiados"))

        val manyVehicles = (1..CometidoRules.MAX_VEHICLES + 1).map { vehicle(plate = "AA${it.toString().padStart(4, '0')}") }
        val tooManyV = client.postJson("/api/cometidos", createBody(vehicles = manyVehicles), token)
        assertEquals(HttpStatusCode.BadRequest, tooManyV.status)
        assertTrue(tooManyV.bodyAsText().contains("Demasiados"))
    }

    @Test
    fun `normaliza RUT y patente`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val withRut = client.postJson("/api/cometidos", createBody(participants = listOf(participant(programInstitution = "PESCA", rut = "12.345.678-5", fullName = "Juan"))), token)
        assertEquals(HttpStatusCode.Created, withRut.status, withRut.bodyAsText())
        val detail = client.get("/api/cometidos/${withRut.jsonField("id")}") { bearer(token) }
        assertEquals(HttpStatusCode.OK, detail.status)
        val participant = Json.decodeFromString<CometidoDetail>(detail.bodyAsText()).participants.single()
        assertEquals("12345678-5", participant.rut)

        val badRut = client.postJson("/api/cometidos", createBody(participants = listOf(participant(programInstitution = "PESCA", rut = "12.345.678-4"))), token)
        assertEquals(HttpStatusCode.BadRequest, badRut.status)
        assertTrue(badRut.bodyAsText().contains("RUT inválido"))

        val withPlate = client.postJson("/api/cometidos", createBody(vehicles = listOf(vehicle(plate = " aa 11 11 "))), token)
        assertEquals(HttpStatusCode.Created, withPlate.status, withPlate.bodyAsText())
        val detail2 = client.get("/api/cometidos/${withPlate.jsonField("id")}") { bearer(token) }
        assertEquals(HttpStatusCode.OK, detail2.status)
        val vehicle = Json.decodeFromString<CometidoDetail>(detail2.bodyAsText()).vehicles.single()
        assertEquals("AA1111", vehicle.plate)
    }

    @Test
    fun `solo fiscalizador y administrador crean cometido`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()
        val token = fiscalToken(env)
        val certificador = tokenFor(env, "cert1", Role.CERTIFICADOR)

        val adminCreated = client.postJson("/api/cometidos", createBody(), admin)
        assertEquals(HttpStatusCode.Created, adminCreated.status, adminCreated.bodyAsText())

        val fiscalCreated = client.postJson("/api/cometidos", createBody(), token)
        assertEquals(HttpStatusCode.Created, fiscalCreated.status, fiscalCreated.bodyAsText())

        val denied = client.postJson("/api/cometidos", createBody(), certificador)
        assertEquals(HttpStatusCode.Forbidden, denied.status, denied.bodyAsText())
        assertEquals(ErrorCode.FORBIDDEN_ROLE, denied.jsonField("code"))
    }


    @Test
    fun `consulta por id devuelve detalle con hijos`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val created = client.postJson("/api/cometidos", createBody(), token)
        val id = created.jsonField("id")!!

        val detail = client.get("/api/cometidos/$id") { bearer(token) }
        assertEquals(HttpStatusCode.OK, detail.status, detail.bodyAsText())
        val result = Json.decodeFromString<CometidoDetail>(detail.bodyAsText())
        assertEquals(id.toLong(), result.cometido.id)
        assertEquals(created.jsonField("folio"), result.cometido.folio)
        assertEquals(1, result.participants.size)
        assertEquals(1, result.vehicles.size)
        assertTrue(result.evidence.isEmpty())
        assertEquals(1, result.history.size)
    }

    @Test
    fun `consulta por folio devuelve detalle`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val created = client.postJson("/api/cometidos", createBody(), token)
        val folio = created.jsonField("folio")!!

        val detail = client.get("/api/cometidos/folio/$folio") { bearer(token) }
        assertEquals(HttpStatusCode.OK, detail.status, detail.bodyAsText())
        assertEquals(folio, detail.jsonField("cometido.folio"))
    }

    @Test
    fun `consulta por documentId devuelve detalle`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val created = client.postJson("/api/cometidos", createBody(), token)
        val documentId = created.jsonField("documentId")!!

        val detail = client.get("/api/cometidos/document/$documentId") { bearer(token) }
        assertEquals(HttpStatusCode.OK, detail.status, detail.bodyAsText())
        assertEquals(documentId, detail.jsonField("cometido.documentId"))
    }

    @Test
    fun `fiscalizador solo ve sus propios cometidos`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token1 = fiscalToken(env)
        val token2 = tokenFor(env, "fiscal2", Role.FISCALIZADOR)

        val created = client.postJson("/api/cometidos", createBody(), token1)
        val id = created.jsonField("id")!!

        val own = client.get("/api/cometidos/$id") { bearer(token1) }
        assertEquals(HttpStatusCode.OK, own.status)

        val other = client.get("/api/cometidos/$id") { bearer(token2) }
        assertEquals(HttpStatusCode.Forbidden, other.status, other.bodyAsText())
        assertEquals("COMETIDO_FORBIDDEN", other.jsonField("code"))
    }

    @Test
    fun `administrador ve todos los cometidos`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()

        val created = client.postJson("/api/cometidos", createBody(), token)
        val id = created.jsonField("id")!!

        val detail = client.get("/api/cometidos/$id") { bearer(admin) }
        assertEquals(HttpStatusCode.OK, detail.status)
    }

    @Test
    fun `listado con filtros y paginacion`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        repeat(3) { client.postJson("/api/cometidos", createBody(eventDate = "2026-01-${(10 + it).toString().padStart(2, '0')}"), token) }

        val all = client.get("/api/cometidos?limit=50&offset=0") { bearer(token) }
        assertEquals(HttpStatusCode.OK, all.status)
        val fullPage = Json.decodeFromString<CometidoPage>(all.bodyAsText())
        assertEquals(3L, fullPage.total)
        assertEquals(3, fullPage.data.size)

        val filtered = client.get("/api/cometidos?fromDate=2026-01-11&toDate=2026-01-11&limit=50&offset=0") { bearer(token) }
        assertEquals(HttpStatusCode.OK, filtered.status)
        val filteredPage = Json.decodeFromString<CometidoPage>(filtered.bodyAsText())
        assertEquals(1L, filteredPage.total)
        assertEquals("2026-01-11", filteredPage.data.single().eventDate)

        val page1 = client.get("/api/cometidos?limit=2&offset=0") { bearer(token) }
        assertEquals(HttpStatusCode.OK, page1.status)
        assertEquals(2, Json.decodeFromString<CometidoPage>(page1.bodyAsText()).data.size)
        val page2 = client.get("/api/cometidos?limit=2&offset=2") { bearer(token) }
        assertEquals(HttpStatusCode.OK, page2.status)
        assertEquals(1, Json.decodeFromString<CometidoPage>(page2.bodyAsText()).data.size)
    }

    @Test
    fun `cometido inexistente responde 404`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)

        val missing = client.get("/api/cometidos/999999") { bearer(token) }
        assertEquals(HttpStatusCode.NotFound, missing.status)

        val missingFolio = client.get("/api/cometidos/folio/CMT-999999") { bearer(token) }
        assertEquals(HttpStatusCode.NotFound, missingFolio.status)

        val missingDoc = client.get("/api/cometidos/document/${UUID.randomUUID()}") { bearer(token) }
        assertEquals(HttpStatusCode.NotFound, missingDoc.status)
    }

    @Test
    fun `dos altas simultaneas guardan dos folios CMT distintos`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val body = createBody()

        val responses = coroutineScope {
            List(2) { async { client.postJson("/api/cometidos", body, token) } }.awaitAll()
        }

        responses.forEach { assertEquals(HttpStatusCode.Created, it.status, it.bodyAsText()) }
        assertEquals(setOf("CMT-000001", "CMT-000002"), responses.map { it.jsonField("folio") }.toSet())
        assertEquals(2L, count(env, "SELECT COUNT(*) FROM cometido_reports"))
    }


    private fun createBody(
        cometidoType: String = "FISCALIZACION_EXTRACTIVA",
        eventDate: String = "2026-01-15",
        startTime: String = "08:00",
        endTime: String = "14:00",
        viaticType: String? = "UN_DIA",
        overtimeType: String? = "PORC_25",
        overtimeQty: Int? = 2,
        observations: String? = "Observaciones de prueba",
        participants: List<ParticipantReq> = listOf(participant()),
        vehicles: List<VehicleReq> = listOf(vehicle()),
    ): String {
        val fields = listOf(
            "\"cometidoType\":\"$cometidoType\"",
            "\"eventDate\":\"$eventDate\"",
            "\"startTime\":\"$startTime\"",
            "\"endTime\":\"$endTime\"",
            "\"viaticType\":\"$viaticType\"",
            "\"overtimeType\":\"$overtimeType\"",
            "\"overtimeQty\":$overtimeQty",
            "\"observations\":\"$observations\"",
            "\"participants\":[${participants.joinToString(",") { it.toJson() }}]",
            "\"vehicles\":[${vehicles.joinToString(",") { it.toJson() }}]",
        )
        return "{" + fields.joinToString(",") + "}"
    }

    private data class ParticipantReq(val programInstitution: String, val rut: String? = null, val fullName: String? = null) {
        fun toJson(): String = "{" + listOf(
            "\"programInstitution\":\"$programInstitution\"",
            rut?.let { "\"rut\":\"$it\"" },
            fullName?.let { "\"fullName\":\"$it\"" },
        ).filterNotNull().joinToString(",") + "}"
    }

    private data class VehicleReq(val plate: String, val kmStart: Long, val kmEnd: Long, val observations: String? = null) {
        fun toJson(): String = "{" + listOf(
            "\"plate\":\"$plate\"",
            "\"kmStart\":$kmStart",
            "\"kmEnd\":$kmEnd",
            observations?.let { "\"observations\":\"$it\"" },
        ).filterNotNull().joinToString(",") + "}"
    }

    private fun participant(
        programInstitution: String = "PROGRAMA FISCALIZACION",
        rut: String? = "12.345.678-5",
        fullName: String? = "Juan Pérez",
    ) = ParticipantReq(programInstitution, rut, fullName)

    private fun vehicle(
        plate: String = "AA1111",
        kmStart: Long = 1000,
        kmEnd: Long = 1150,
        observations: String? = null,
    ) = VehicleReq(plate, kmStart, kmEnd, observations)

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

    private fun HttpRequestBuilder.bearer(token: String) {
        header(HttpHeaders.Authorization, "Bearer $token")
    }

    private companion object {
        const val PASSWORD = "ClaveFiscalSegura2026"
    }
}