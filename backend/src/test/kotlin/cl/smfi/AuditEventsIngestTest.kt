package cl.smfi

import cl.smfi.entity.Role
import cl.smfi.security.Time
import cl.smfi.sync.AuditClientEvent
import cl.smfi.sync.AuditEventsContract
import cl.smfi.sync.AuditEventsRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class AuditEventsIngestTest {

    @Test
    fun `las consultas y exportaciones del cliente se registran con acceso solo administrativo`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val details = """{"filters":{"user":"admin"},"count":3,"source":"OFFLINE","format":"CSV"}"""
        val search = event(UUID.randomUUID().toString(), "CLIENT_AUDIT_SEARCHED", "AUDITORIA", occurredAt = at(env, -20))
        val export = event(UUID.randomUUID().toString(), "CLIENT_AUDIT_EXPORTED", "AUDITORIA", occurredAt = at(env, -10))
            .copy(detailsJson = details)
        val body = events("dev-1", "2.0.0", listOf(search, export))
        val forbidden = client.postJson(AuditEventsContract.PATH, body, fiscalToken(env))
        assertEquals(HttpStatusCode.Forbidden, forbidden.status)
        assertEquals("0", forbidden.jsonField("details.index"))
        val admin = adminToken(env)
        val response = client.postJson(AuditEventsContract.PATH, body, admin)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val page = client.get("/api/v1/audit?user=admin&action=CLIENT_AUDIT_EXPORTED") { header(HttpHeaders.Authorization, "Bearer $admin") }
        val row = itemsOf(page.bodyAsText()).single().jsonObject
        assertEquals(export.eventId, row.getValue("clientEventId").jsonPrimitive.content)
        assertEquals(details, row.getValue("detailsJson").jsonPrimitive.content)
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `la auditoria biometrica conserva cuenta dispositivo y resultado`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)
        val body = events("dev-1", "2.0.0", listOf(
            event(UUID.randomUUID().toString(), "BIOMETRIC_UNLOCK", "AUTENTICACION", result = "SUCCESS", occurredAt = at(env, -60)),
            event(UUID.randomUUID().toString(), "BIOMETRIC_UNLOCK", "AUTENTICACION", result = "FAILURE", occurredAt = at(env, -30)),
        ))
        val response = client.postJson(AuditEventsContract.PATH, body, fiscal)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        env.dataSource.connection.use { connection ->
            connection.createStatement().executeQuery(
                "SELECT user_id, device_id, result FROM audit_events WHERE action = 'BIOMETRIC_UNLOCK' ORDER BY id",
            ).use { rows ->
                assertTrue(rows.next())
                assertEquals("dev-1", rows.getString("device_id"))
                assertEquals("SUCCESS", rows.getString("result"))
                assertEquals("fiscal1", rows.getString("user_id"))
                assertTrue(rows.next())
                assertEquals("fiscal1", rows.getString("user_id"))
                assertEquals("dev-1", rows.getString("device_id"))
                assertEquals("FAILURE", rows.getString("result"))
                assertFalse(rows.next())
            }
        }
    }


    @Test
    fun `la auditoria de exportacion conserva alcance cantidad y fuente`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)
        val details = """{"type":"COMETIDO","format":"PDF","count":2,"source":"OFFLINE","result":"SUCCESS"}"""
        val export = event(
            UUID.randomUUID().toString(), "DOCUMENTS_EXPORTED", "EXPORTACIONES",
            objectRef = "COMETIDO", occurredAt = at(env, -30),
        ).copy(detailsJson = details)
        val response = client.postJson(AuditEventsContract.PATH, events("dev-1", "2.0.0", listOf(export)), fiscal)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())

        val audit = env.app.audit.forUser("fiscal1").single { it.action == "DOCUMENTS_EXPORTED" }
        assertEquals("EXPORTACIONES", audit.module)
        assertEquals("COMETIDO", audit.objectRef)
        assertEquals(details, audit.detailsJson)
    }

    @Test
    fun `un lote valido se aplica y los eventos aparecen en la consulta con origen OFFLINE`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)

        val body = events(
            "dev-1", "2.0.0",
            listOf(
                event("11111111-1111-4111-8111-111111111111", "INSPECTION_CREATED", "INSPECCIONES", "INS-1", occurredAt = at(env, -120)),
                event("22222222-2222-4222-8222-222222222222", "INSPECTION_UPDATED", "INSPECCIONES", "INS-2", occurredAt = at(env, -60)),
            ),
        )
        val response = client.postJson(AuditEventsContract.PATH, body, fiscal)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val results = resultsOf(response.bodyAsText())
        assertEquals(2, results.size)
        assertTrue(results.all { it.jsonObject.getValue("status").jsonPrimitive.content == "APPLIED" })
        assertTrue(results.all { it.jsonObject.getValue("auditEventId").jsonPrimitive.content.toLong() > 0 })
        assertEquals("11111111-1111-4111-8111-111111111111", results.first().jsonObject.getValue("eventId").jsonPrimitive.content)

        val admin = adminToken(env)
        val page = client.get("/api/v1/audit?module=INSPECCIONES") { header(HttpHeaders.Authorization, "Bearer $admin") }
        assertEquals(HttpStatusCode.OK, page.status)
        val items = itemsOf(page.bodyAsText())
        assertEquals(2, items.size)
        assertTrue(items.all { it.jsonObject.getValue("origin").jsonPrimitive.content == "OFFLINE" })
        assertTrue(items.all { it.jsonObject.getValue("hash").jsonPrimitive.content.isNotEmpty() })
        val first = items.first { it.jsonObject.getValue("objectRef").jsonPrimitive.content == "INS-1" }
        assertEquals("INSPECTION_CREATED", first.jsonObject.getValue("action").jsonPrimitive.content)
        assertEquals("INSPECCIONES", first.jsonObject.getValue("module").jsonPrimitive.content)

        val byRef = client.get("/api/v1/audit?objectRef=INS-1") { header(HttpHeaders.Authorization, "Bearer $admin") }
        assertEquals(HttpStatusCode.OK, byRef.status)
        val referenced = itemsOf(byRef.bodyAsText())
        assertEquals(1, referenced.size)
        assertEquals("INS-1", referenced.single().jsonObject.getValue("objectRef").jsonPrimitive.content)

        val id = first.jsonObject.getValue("id").jsonPrimitive.content
        val detail = client.get("/api/v1/audit/$id") { header(HttpHeaders.Authorization, "Bearer $admin") }
        assertEquals(HttpStatusCode.OK, detail.status)
        val detailJson = Json.parseToJsonElement(detail.bodyAsText()).jsonObject
        assertEquals(first.jsonObject.getValue("hash").jsonPrimitive.content, detailJson.getValue("hash").jsonPrimitive.content)
        assertTrue(detailJson.containsKey("prevHash"))
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `reenviar el mismo lote consolida sin agregar eventos nuevos a la cadena`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)

        val body = events(
            "dev-1", null,
            listOf(
                event("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "INSPECTION_CREATED", "INSPECCIONES", "INS-A", occurredAt = at(env, -120)),
                event("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", "INSPECTION_CREATED", "INSPECCIONES", "INS-B", occurredAt = at(env, -60)),
            ),
        )
        val first = client.postJson(AuditEventsContract.PATH, body, fiscal)
        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        val applied = resultsOf(first.bodyAsText()).map { it.jsonObject.getValue("auditEventId").jsonPrimitive.content }
        assertTrue(applied.all { it.toLong() > 0 })
        val before = count(env, "SELECT COUNT(*) FROM audit_events WHERE module = 'INSPECCIONES'")

        val second = client.postJson(AuditEventsContract.PATH, body, fiscal)
        assertEquals(HttpStatusCode.OK, second.status, second.bodyAsText())
        val results = resultsOf(second.bodyAsText())
        assertEquals(listOf("CONSOLIDATED", "CONSOLIDATED"), results.map { it.jsonObject.getValue("status").jsonPrimitive.content })
        assertEquals(applied, results.map { it.jsonObject.getValue("auditEventId").jsonPrimitive.content })

        assertEquals(before, count(env, "SELECT COUNT(*) FROM audit_events WHERE module = 'INSPECCIONES'"), "el reenvío no agrega eventos del lote")
        assertEquals(2L, count(env, "SELECT COUNT(*) FROM audit_client_events"))
        assertTrue(env.app.audit.verifyChain())

        val admin = adminToken(env)
        val detail = client.get("/api/v1/audit/${applied.first()}") { header(HttpHeaders.Authorization, "Bearer $admin") }
        assertEquals(HttpStatusCode.OK, detail.status)
        val detailJson = Json.parseToJsonElement(detail.bodyAsText()).jsonObject
        assertEquals("OFFLINE", detailJson.getValue("origin").jsonPrimitive.content)
        assertEquals("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", detailJson.getValue("clientEventId").jsonPrimitive.content)
        assertEquals("true", detailJson.getValue("consolidated").jsonPrimitive.content)
        assertTrue(detailJson.getValue("hash").jsonPrimitive.content.isNotEmpty())
        assertTrue(detailJson.containsKey("prevHash"))
    }


    @Test
    fun `las decisiones offline registran los detalles completos y sellados`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)
        val original = event(
            "77777777-7777-4777-8777-777777777777", "INSPECTION_CONFLICT_RESOLVED", "INSPECCIONES", "INS-7",
            occurredAt = at(env, -60),
        )
        val request = Json.parseToJsonElement(events("dev-1", null, listOf(original))).jsonObject
        val record = request.getValue("events").jsonArray.single().jsonObject
        fun requestWithDetails(details: String) = JsonObject(
            request + ("events" to JsonArray(listOf(JsonObject(record + ("detailsJson" to JsonPrimitive(details)))))),
        ).toString()

        assertEquals(HttpStatusCode.BadRequest, client.postJson(AuditEventsContract.PATH, requestWithDetails("[]"), fiscal).status)
        assertEquals(HttpStatusCode.BadRequest, client.postJson(AuditEventsContract.PATH, requestWithDetails("x".repeat(2001)), fiscal).status)
        val details = """{"decision":"local","baseVersion":5,"changes":"${"x".repeat(120)}"}"""
        val cert = roleToken(env, "certx", "ClaveCertSegura1010", Role.CERTIFICADOR)
        assertEquals(HttpStatusCode.Forbidden, client.postJson(AuditEventsContract.PATH, requestWithDetails(details), cert).status)

        val response = client.postJson(AuditEventsContract.PATH, requestWithDetails(details), fiscal)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val id = resultsOf(response.bodyAsText()).single().jsonObject.getValue("auditEventId").jsonPrimitive.content
        val admin = adminToken(env)
        val detail = client.get("/api/v1/audit/$id") { header(HttpHeaders.Authorization, "Bearer $admin") }
        assertEquals(details, Json.parseToJsonElement(detail.bodyAsText()).jsonObject.getValue("detailsJson").jsonPrimitive.content)
        assertTrue(env.app.audit.verifyChain())

        env.dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE audit_events SET details_json = '{}' WHERE id = ?").use { statement ->
                statement.setLong(1, id.toLong())
                statement.executeUpdate()
            }
        }
        assertFalse(env.app.audit.verifyChain())
    }

    @Test
    fun `un evento invalido responde 400 con el campo y el indice`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)
        val good = event("33333333-3333-4333-8333-333333333333", "INSPECTION_CREATED", "INSPECCIONES", "INS-OK", occurredAt = at(env, -60))

        val cases = listOf(
            good.copy(action = "") to "action",
            good.copy(result = "PENDING") to "result",
            good.copy(occurredAt = at(env, 600)) to "occurredAt",
            good.copy(eventId = "no-es-un-uuid") to "eventId",
            good.copy(module = "x".repeat(51)) to "module",
            good.copy(objectRef = "x".repeat(101)) to "objectRef",
        )
        for ((bad, field) in cases) {
            val response = client.postJson(AuditEventsContract.PATH, events("dev-1", null, listOf(good, bad)), fiscal)
            assertEquals(HttpStatusCode.BadRequest, response.status, "esperaba 400 para $field")
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("VALIDATION_ERROR", json.getValue("code").jsonPrimitive.content)
            val details = json.getValue("details").jsonObject
            assertEquals(field, details.getValue("field").jsonPrimitive.content)
            assertEquals("1", details.getValue("index").jsonPrimitive.content)
        }

        val tooMany = events("dev-1", null, (0..100).map { event(UUID.randomUUID().toString(), "A", "M", occurredAt = at(env, -60)) })
        assertEquals(HttpStatusCode.BadRequest, client.postJson(AuditEventsContract.PATH, tooMany, fiscal).status)

        val empty = events("dev-1", null, emptyList())
        assertEquals(HttpStatusCode.BadRequest, client.postJson(AuditEventsContract.PATH, empty, fiscal).status)

        assertEquals(0L, count(env, "SELECT COUNT(*) FROM audit_events WHERE module = 'INSPECCIONES'"))
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `un dispositivo distinto al de la sesion responde 403`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)
        val single = listOf(event("44444444-4444-4444-8444-444444444444", "INSPECTION_CREATED", "INSPECCIONES", occurredAt = at(env, -60)))

        val foreign = client.postJson(AuditEventsContract.PATH, events("otro-dev", null, single), fiscal)
        assertEquals(HttpStatusCode.Forbidden, foreign.status)
        assertEquals("SYNC_DEVICE_MISMATCH", Json.parseToJsonElement(foreign.bodyAsText()).jsonObject.getValue("code").jsonPrimitive.content)

        val blank = client.postJson(AuditEventsContract.PATH, events("", null, single), fiscal)
        assertEquals(HttpStatusCode.Forbidden, blank.status)
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `los tres roles pueden ingestar y sin token responde 401`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = roleToken(env, "fiscalX", "ClaveFiscalSegura10", Role.FISCALIZADOR)
        val cert = roleToken(env, "certX", "ClaveCertSegura1010", Role.CERTIFICADOR)
        val admin = adminToken(env)

        for (token in listOf(fiscal, cert, admin)) {
            val body = events("dev-1", null, listOf(event(UUID.randomUUID().toString(), "INSPECTION_CREATED", "INSPECCIONES", occurredAt = at(env, -60))))
            val response = client.postJson(AuditEventsContract.PATH, body, token)
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        }
        val body = events("dev-1", null, listOf(event(UUID.randomUUID().toString(), "INSPECTION_CREATED", "INSPECCIONES", occurredAt = at(env, -60))))
        assertEquals(HttpStatusCode.Unauthorized, client.postJson(AuditEventsContract.PATH, body, null).status)
    }


    @Test
    fun `el orden temporal del lote se respeta en la cadena`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)

        val later = event("55555555-5555-4555-8555-555555555555", "INSPECTION_CLOSED", "INSPECCIONES", "INS-LATE", occurredAt = at(env, -10))
        val earlier = event("66666666-6666-4666-8666-666666666666", "INSPECTION_CREATED", "INSPECCIONES", "INS-EARLY", occurredAt = at(env, -300))
        val response = client.postJson(AuditEventsContract.PATH, events("dev-1", null, listOf(later, earlier)), fiscal)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())

        assertEquals(
            listOf(later.eventId, earlier.eventId),
            resultsOf(response.bodyAsText()).map { it.jsonObject.getValue("eventId").jsonPrimitive.content },
        )

        val admin = adminToken(env)
        val page = client.get("/api/v1/audit?module=INSPECCIONES&sort=asc") { header(HttpHeaders.Authorization, "Bearer $admin") }
        assertEquals(HttpStatusCode.OK, page.status)
        assertEquals(
            listOf("INS-EARLY", "INS-LATE"),
            itemsOf(page.bodyAsText()).map { it.jsonObject.getValue("objectRef").jsonPrimitive.content },
        )
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `dos peticiones simultaneas del mismo lote dejan una fila por evento`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val fiscal = fiscalToken(env)

        val ids = (0 until 5).map { UUID.randomUUID().toString() }
        val body = events(
            "dev-1", null,
            ids.mapIndexed { index, id -> event(id, "INSPECTION_CREATED", "INSPECCIONES", "INS-$index", occurredAt = at(env, -60L - index)) },
        )
        coroutineScope {
            val a = async { client.postJson(AuditEventsContract.PATH, body, fiscal) }
            val b = async { client.postJson(AuditEventsContract.PATH, body, fiscal) }
            assertEquals(HttpStatusCode.OK, a.await().status)
            assertEquals(HttpStatusCode.OK, b.await().status)
        }
        assertEquals(5L, count(env, "SELECT COUNT(*) FROM audit_client_events"))
        assertEquals(5L, count(env, "SELECT COUNT(*) FROM audit_events WHERE module = 'INSPECCIONES'"))
        assertTrue(env.app.audit.verifyChain())
    }


    private suspend fun ApplicationTestBuilder.fiscalToken(env: TestEnvironment): String =
        roleToken(env, "fiscal1", "PruebaFiscal2026", Role.FISCALIZADOR)

    private suspend fun ApplicationTestBuilder.roleToken(env: TestEnvironment, username: String, password: String, role: Role): String {
        env.app.users.create(username, "Prueba $username", env.app.hasher.hash(password), role, Time.format(env.now))
        return client.postJson("/api/v1/auth/login", loginBody(username, password, deviceId = "dev-1")).jsonField("token")!!
    }

    private suspend fun ApplicationTestBuilder.adminToken(env: TestEnvironment): String =
        client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

    private fun event(
        eventId: String,
        action: String,
        module: String,
        objectRef: String? = null,
        result: String? = null,
        occurredAt: String,
    ): AuditClientEvent = AuditClientEvent(eventId, action, module, objectRef, result, occurredAt)

    private fun events(deviceId: String, appVersion: String?, list: List<AuditClientEvent>): String =
        Json.encodeToString(AuditEventsRequest(deviceId, appVersion, list))

    private fun at(env: TestEnvironment, offsetSeconds: Long): String = Time.format(env.now.plusSeconds(offsetSeconds))

    private fun resultsOf(text: String) =
        Json.parseToJsonElement(text).jsonObject.getValue("results").jsonArray

    private fun itemsOf(text: String) =
        Json.parseToJsonElement(text).jsonObject.getValue("items").jsonArray

    private fun count(env: TestEnvironment, sql: String): Long =
        env.dataSource.connection.use { connection ->
            connection.createStatement().executeQuery(sql).use { rows -> check(rows.next()); rows.getLong(1) }
        }
}
