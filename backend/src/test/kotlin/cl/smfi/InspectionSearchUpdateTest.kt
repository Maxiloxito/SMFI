package cl.smfi

import cl.smfi.auth.AuthContext
import cl.smfi.catalog.SpeciesInput
import cl.smfi.entity.Role
import cl.smfi.error.ApiException
import cl.smfi.error.ErrorCode
import cl.smfi.inspection.InspectionInput
import cl.smfi.inspection.InspectionRules
import cl.smfi.security.Time
import io.ktor.client.HttpClient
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
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class InspectionSearchUpdateTest {


    @Test
    fun `filtra por estado, tipo, rango de fechas, lugar, unidad, especie y texto libre`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val otherSpecies = species(env, "Merluza de cola", "Macruronus magellanicus")

        val draft = client.postJson("/api/v1/inspections", body(speciesId, observations = "red ilegal"), token)
        assertEquals(HttpStatusCode.Created, draft.status, draft.bodyAsText())
        val draftFolio = draft.jsonField("folio")!!
        client.postJson(
            "/api/v1/inspections",
            body(otherSpecies, lugar = "Pisagua", unit = "Camión Norte", eventDate = "2026-05-01"),
            token,
        )

        assertEquals("2", client.get("/api/v1/inspections?status=Borrador") { bearer(token) }.jsonField("total"))
        assertEquals("2", client.get("/api/v1/inspections?status=BORRADOR") { bearer(token) }.jsonField("total"))
        val enCurso = client.get("/api/v1/inspections?status=En%20curso") { bearer(token) }
        assertEquals(HttpStatusCode.OK, enCurso.status)
        assertEquals("0", enCurso.jsonField("total"), "una etiqueta sin documentos no es error")

        assertEquals("2", client.get("/api/v1/inspections?documentType=INSPECCION") { bearer(token) }.jsonField("total"))

        assertEquals("1", client.get("/api/v1/inspections?from=2026-03-01") { bearer(token) }.jsonField("total"))
        assertEquals("1", client.get("/api/v1/inspections?to=2026-03-01") { bearer(token) }.jsonField("total"))

        assertEquals("1", client.get("/api/v1/inspections?lugar=chanav") { bearer(token) }.jsonField("total"))
        assertEquals("1", client.get("/api/v1/inspections?unit=pedro") { bearer(token) }.jsonField("total"))

        assertEquals("1", client.get("/api/v1/inspections?speciesId=$otherSpecies") { bearer(token) }.jsonField("total"))

        assertEquals("1", client.get("/api/v1/inspections?q=$draftFolio") { bearer(token) }.jsonField("total"), "q coincide con el folio")
        assertEquals("1", client.get("/api/v1/inspections?q=ilegal") { bearer(token) }.jsonField("total"), "q coincide con observaciones")

        val listing = client.get("/api/v1/inspections?speciesId=$speciesId") { bearer(token) }.bodyAsText()
        assertTrue(listing.contains("\"origin\":\"SERVIDOR\""))
        assertTrue(listing.contains("\"folioStatus\":\"DEFINITIVO\""))
        assertTrue(listing.contains("\"title\":\"Chanavayita — Embarcación Don Pedro\""), listing)

        assertEquals("BORRADOR", InspectionRules.filterStatus("Borrador"))
        assertEquals("EN_CURSO", InspectionRules.filterStatus("En curso"))
        assertEquals("LISTO_PARA_SINCRONIZAR", InspectionRules.filterStatus("Listo para sincronizar"))
        assertEquals("SINCRONIZADO", InspectionRules.filterStatus("Sincronizado"))
        assertEquals("ANULADO", InspectionRules.filterStatus("Anulado–Archivado"))
        assertEquals("ANULADO", InspectionRules.filterStatus("ANULADO"))
    }

    @Test
    fun `busca por ambos identificadores y entrega una copia offline sin registrar un acceso ficticio`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val uuid = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val created = client.postJson(
            "/api/v1/inspections", body(speciesId, folio = "PROV-$uuid", documentId = uuid, observations = "red ilegal"), token,
        )
        val id = created.jsonField("id")!!
        val documentId = created.jsonField("documentId")!!

        listOf(id, documentId.uppercase()).forEach { query ->
            val response = client.get("/api/v1/inspections?q=$query&includeSnapshot=true") { bearer(token) }
            assertEquals(HttpStatusCode.OK, response.status)
            val summary = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("items").jsonArray.single().jsonObject
            val snapshot = summary.getValue("snapshot").jsonObject
            assertEquals(summary["version"], snapshot["version"])
            assertEquals(summary["documentId"], snapshot["documentId"])
            assertEquals("\"red ilegal\"", snapshot["observations"].toString())
            assertEquals(speciesId.toString(), snapshot.getValue("species").jsonArray.single().jsonObject["speciesId"].toString())
            assertTrue(snapshot["history"]?.jsonArray.orEmpty().isEmpty())
            assertTrue(snapshot["evidence"]?.jsonArray.orEmpty().isEmpty())
        }
        assertTrue(env.app.audit.forUser("fiscal1").none { it.action == "INSPECTION_VIEWED" })

        val detail = client.get("/api/v1/inspections/by-document/$documentId") { bearer(token) }
        assertEquals(HttpStatusCode.OK, detail.status)
        assertEquals(documentId, detail.jsonField("documentId"))
        assertEquals("true", detail.jsonField("canSyncEdit"))
        assertTrue(detail.bodyAsText().contains("\"action\":\"CREATED\""))
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "INSPECTION_VIEWED" })
    }

    @Test
    fun `exportacion de inspecciones incluye metadatos de evidencia sin historial ni bytes`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = client.postJson("/api/v1/inspections", body(species(env)), token).jsonField("id")!!
        val added = client.postJson("/api/v1/inspections/$id/evidence", photoBody(), token)
        assertEquals(HttpStatusCode.Created, added.status)

        val response = client.get("/api/v1/inspections?includeSnapshot=true&includeEvidence=true") { bearer(token) }
        assertEquals(HttpStatusCode.OK, response.status)
        val snapshot = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("items")
            .jsonArray.single().jsonObject.getValue("snapshot").jsonObject
        val evidence = snapshot.getValue("evidence").jsonArray.single().jsonObject
        assertEquals("\"foto.jpg\"", evidence["fileName"].toString())
        assertTrue("bytes" !in evidence && "contentBase64" !in evidence)
        assertTrue(snapshot["history"]?.jsonArray.orEmpty().isEmpty())
    }

    @Test
    fun `ordena por ultima modificacion por defecto y acepta orden explicito`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)

        val first = client.postJson("/api/v1/inspections", body(speciesId), token).jsonField("id")!!
        env.advance(Duration.ofMinutes(30))
        val second = client.postJson("/api/v1/inspections", body(speciesId, lugar = "Pisagua"), token).jsonField("id")!!

        val defaults = client.get("/api/v1/inspections") { bearer(token) }
        val defaultIds = itemsOf(defaults.bodyAsText())
        assertTrue(defaultIds.indexOf("\"id\":$second,") < defaultIds.indexOf("\"id\":$first,"), "orden por defecto: $defaultIds")

        val asc = client.get("/api/v1/inspections?sort=createdAt&direction=asc") { bearer(token) }
        val ascIds = itemsOf(asc.bodyAsText())
        assertTrue(ascIds.indexOf("\"id\":$first,") < ascIds.indexOf("\"id\":$second,"), "orden explícito: $ascIds")

        env.advance(Duration.ofMinutes(30))
        val updated = client.putJson(
            "/api/v1/inspections/$first",
            body(speciesId, observations = "editada", expectedVersion = 1),
            token,
        )
        assertEquals(HttpStatusCode.OK, updated.status, updated.bodyAsText())
        val afterEdit = client.get("/api/v1/inspections") { bearer(token) }
        val afterIds = itemsOf(afterEdit.bodyAsText())
        assertTrue(afterIds.indexOf("\"id\":$first,") < afterIds.indexOf("\"id\":$second,"), "vuelve al tope: $afterIds")
    }

    @Test
    fun `pagina los resultados`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        repeat(3) {
            env.advance(Duration.ofMinutes(10))
            client.postJson("/api/v1/inspections", body(speciesId), token)
        }

        val page1 = client.get("/api/v1/inspections?page=1&pageSize=2") { bearer(token) }
        assertEquals("3", page1.jsonField("total"))
        assertEquals("2", page1.jsonField("pageSize"))
        val page2 = client.get("/api/v1/inspections?page=2&pageSize=2") { bearer(token) }
        assertEquals(1, itemsOf(page2.bodyAsText()).split("\"documentId\"").size - 1, "la segunda página lleva el sobrante")
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/inspections?pageSize=1000") { bearer(token) }.status)
    }

    @Test
    fun `rechaza estado, orden y filtro de fecha invalidos y audita la busqueda`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        client.postJson("/api/v1/inspections", body(speciesId), token)

        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/inspections?status=Inexistente") { bearer(token) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/inspections?sort=password") { bearer(token) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/inspections?direction=sideways") { bearer(token) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/inspections?from=31/02/2026") { bearer(token) }.status)

        val ok = client.get("/api/v1/inspections?status=Borrador") { bearer(token) }
        assertEquals(HttpStatusCode.OK, ok.status)
        val audit = env.app.audit.forUser("fiscal1").first { it.action == "INSPECTION_SEARCHED" }
        assertTrue(audit.module == "INSPECCIONES")
        assertTrue(audit.objectRef!!.contains("resultados="), "la auditoría registra la cantidad: ${audit.objectRef}")
        assertTrue(audit.objectRef.contains("orden=lastModified desc"))
        val criteria = Json.parseToJsonElement(checkNotNull(audit.detailsJson)).jsonObject
        assertEquals("\"BORRADOR\"", criteria.getValue("estado").toString())
        assertEquals("1", criteria.getValue("results").toString())
    }

    @Test
    fun `el detalle inexistente responde 404 y el real trae especie, historial y auditoria`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = client.postJson("/api/v1/inspections", body(speciesId), token).jsonField("id")!!

        val detail = client.get("/api/v1/inspections/$id") { bearer(token) }
        assertEquals(HttpStatusCode.OK, detail.status)
        val body = detail.bodyAsText()
        assertTrue(body.contains("Merluccius gayi"), "el detalle trae la especie del área")
        assertTrue(body.contains("\"action\":\"CREATED\""), "el historial va sellado")
        assertTrue(body.contains("\"signature\":\"firma\""))
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "INSPECTION_VIEWED" })

        val missing = client.get("/api/v1/inspections/9999") { bearer(token) }
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertTrue(missing.bodyAsText().contains("INSPECTION_NOT_FOUND"))
    }

    @Test
    fun `los tres roles buscan y ven pero solo el fiscalizador edita`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()
        val fiscal = fiscalToken(env)
        val certificador = tokenFor(env, "cert1", Role.CERTIFICADOR)
        val speciesId = species(env)
        val id = client.postJson("/api/v1/inspections", body(speciesId), fiscal).jsonField("id")!!

        listOf(fiscal, certificador, admin).forEach { token ->
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/inspections") { bearer(token) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/inspections/$id") { bearer(token) }.status)
        }

        listOf(certificador, admin).forEach { token ->
            val denied = client.putJson(
                "/api/v1/inspections/$id",
                body(speciesId, observations = "no debería", expectedVersion = 1),
                token,
            )
            assertEquals(HttpStatusCode.Forbidden, denied.status, denied.bodyAsText())
            assertTrue(denied.bodyAsText().contains("FORBIDDEN_ROLE"))
        }

        val allowed = client.putJson(
            "/api/v1/inspections/$id",
            body(speciesId, observations = "sí edita el fiscal", expectedVersion = 1),
            fiscal,
        )
        assertEquals(HttpStatusCode.OK, allowed.status, allowed.bodyAsText())
    }


    @Test
    fun `no guarda una edicion sin cambios y rechaza una version obsoleta`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val created = client.postJson("/api/v1/inspections", body(speciesId), token)
        val id = created.jsonField("id")!!

        val unchanged = client.putJson("/api/v1/inspections/$id", body(speciesId, expectedVersion = 1), token)
        assertEquals(HttpStatusCode.OK, unchanged.status, unchanged.bodyAsText())
        val versionStr = Json.parseToJsonElement(unchanged.bodyAsText()).jsonObject["version"].toString()
        assertEquals("1", versionStr)

        val stale = client.putJson("/api/v1/inspections/$id", body(speciesId, observations = "otra", expectedVersion = 99), token)
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertTrue(stale.bodyAsText().contains("STALE_VERSION"))

        val withoutVersion = client.putJson("/api/v1/inspections/$id", body(speciesId, observations = "sin versión"), token)
        assertEquals(HttpStatusCode.BadRequest, withoutVersion.status)
        assertTrue(withoutVersion.bodyAsText().contains("expectedVersion"))
    }

    @Test
    fun `no deja cambiar folio, documento ni tipo de documento`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val created = client.postJson("/api/v1/inspections", body(speciesId), token)
        val id = created.jsonField("id")!!
        val folio = created.jsonField("folio")!!

        val wrongFolio = client.putJson("/api/v1/inspections/$id", body(speciesId, folio = "INS-000999", expectedVersion = 1), token)
        assertEquals(HttpStatusCode.BadRequest, wrongFolio.status)
        assertTrue(wrongFolio.bodyAsText().contains("folio"))

        val wrongType = client.putJson("/api/v1/inspections/$id", body(speciesId, documentType = "COMETIDO", expectedVersion = 1), token)
        assertEquals(HttpStatusCode.BadRequest, wrongType.status)

        val ok = client.putJson("/api/v1/inspections/$id", body(speciesId, folio = folio, observations = "ok", expectedVersion = 1), token)
        assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
    }

    @Test
    fun `un cambio critico sin motivo no persiste`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = client.postJson("/api/v1/inspections", body(speciesId), token).jsonField("id")!!

        val denied = client.putJson(
            "/api/v1/inspections/$id",
            body(speciesId, adminMeasure = "AOL", expectedVersion = 1),
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, denied.status, denied.bodyAsText())
        assertTrue(denied.bodyAsText().contains("REASON_REQUIRED"))

        val detail = client.get("/api/v1/inspections/$id") { bearer(token) }
        assertEquals("VEDA", detail.jsonField("adminMeasure"))
        assertEquals("1", detail.jsonField("version"))
        assertEquals("false", detail.jsonField("reviewPending"))
    }

    @Test
    fun `un cambio critico con motivo activa la revision y el administrador la cierra`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = client.postJson("/api/v1/inspections", body(speciesId), token).jsonField("id")!!

        val updated = client.putJson(
            "/api/v1/inspections/$id",
            body(speciesId, adminMeasure = "AOL", eventDate = "2026-03-15", expectedVersion = 1, reason = "corrección de la medida"),
            token,
        )
        assertEquals(HttpStatusCode.OK, updated.status, updated.bodyAsText())
        val body = updated.bodyAsText()
        assertEquals("2", updated.jsonField("version"))
        assertEquals("true", updated.jsonField("reviewPending"))
        assertEquals("corrección de la medida", updated.jsonField("reviewReason"))
        assertTrue(body.contains("\"action\":\"CRITICAL_UPDATED\""))
        assertTrue(body.contains("\"critical\":true"))
        assertTrue(body.contains("\"reason\":\"corrección de la medida\""))
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "INSPECTION_CRITICAL_CHANGE" })

        val admin = adminToken()
        val reviewed = client.postJson("/api/v1/inspections/$id/review", "", admin)
        assertEquals(HttpStatusCode.OK, reviewed.status, reviewed.bodyAsText())
        assertEquals("false", reviewed.jsonField("reviewPending"))
        assertEquals("admin", reviewed.jsonField("reviewedBy"))
        assertTrue(reviewed.bodyAsText().contains("\"action\":\"REVIEWED\""))
        assertTrue(env.app.audit.forUser("admin").any { it.action == "INSPECTION_REVIEWED" })

        val again = client.postJson("/api/v1/inspections/$id/review", "", admin)
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertTrue(again.bodyAsText().contains("REVIEW_NOT_PENDING"))

        val fresh = client.postJson("/api/v1/inspections", body(speciesId, lugar = "Pisagua"), token).jsonField("id")!!
        val notPending = client.postJson("/api/v1/inspections/$fresh/review", "", admin)
        assertEquals(HttpStatusCode.Conflict, notPending.status)
        assertTrue(notPending.bodyAsText().contains("REVIEW_NOT_PENDING"))
    }

    @Test
    fun `un cambio no critico deja historial UPDATED sin revision pendiente`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = client.postJson("/api/v1/inspections", body(speciesId), token).jsonField("id")!!

        val updated = client.putJson(
            "/api/v1/inspections/$id",
            body(speciesId, observations = "nueva observación", expectedVersion = 1),
            token,
        )
        assertEquals(HttpStatusCode.OK, updated.status, updated.bodyAsText())
        val body = updated.bodyAsText()
        assertTrue(body.contains("\"action\":\"UPDATED\""))
        assertTrue(body.contains("observaciones: — → nueva observación"))
        assertTrue(body.contains("\"previousSnapshot\""))
        assertEquals("false", updated.jsonField("reviewPending"))
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "INSPECTION_UPDATED" })
        assertTrue(env.app.audit.forUser("fiscal1").none { it.action == "INSPECTION_CRITICAL_CHANGE" })
    }


    @Test
    fun `archiva con motivo y confirmacion y luego bloquea edicion, cierre y evidencias`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = client.postJson("/api/v1/inspections", body(speciesId), token).jsonField("id")!!

        val noReason = client.postJson("/api/v1/inspections/$id/archive", """{"reason":"","confirm":true}""", admin)
        assertEquals(HttpStatusCode.BadRequest, noReason.status)
        val noConfirm = client.postJson("/api/v1/inspections/$id/archive", """{"reason":"duplicado","confirm":false}""", admin)
        assertEquals(HttpStatusCode.BadRequest, noConfirm.status)
        val tooLong = client.postJson("/api/v1/inspections/$id/archive", """{"reason":"${"x".repeat(600)}","confirm":true}""", admin)
        assertEquals(HttpStatusCode.BadRequest, tooLong.status)

        val deniedRole = client.postJson("/api/v1/inspections/$id/archive", """{"reason":"duplicado","confirm":true}""", token)
        assertEquals(HttpStatusCode.Forbidden, deniedRole.status)

        val archived = client.postJson("/api/v1/inspections/$id/archive", """{"reason":"duplicado","confirm":true}""", admin)
        assertEquals(HttpStatusCode.OK, archived.status, archived.bodyAsText())
        assertEquals("ANULADO", archived.jsonField("status"))
        assertEquals("admin", archived.jsonField("archivedBy"))
        assertEquals("duplicado", archived.jsonField("archiveReason"))
        assertTrue(archived.bodyAsText().contains("\"action\":\"ARCHIVED\""))
        assertTrue(env.app.audit.forUser("admin").any { it.action == "INSPECTION_ARCHIVED" })

        assertEquals("1", client.get("/api/v1/inspections?status=ANULADO") { bearer(token) }.jsonField("total"))

        val edit = client.putJson("/api/v1/inspections/$id", body(speciesId, observations = "x", expectedVersion = 2), token)
        assertEquals(HttpStatusCode.Conflict, edit.status)
        assertTrue(edit.bodyAsText().contains("INSPECTION_ARCHIVED"))

        val close = client.postJson("/api/v1/inspections/$id/finalize", "{}", token)
        assertEquals(HttpStatusCode.Conflict, close.status)
        assertTrue(close.bodyAsText().contains("INSPECTION_ARCHIVED"))

        val evidence = client.postJson("/api/v1/inspections/$id/evidence", photoBody(), token)
        assertEquals(HttpStatusCode.Conflict, evidence.status)
        assertTrue(evidence.bodyAsText().contains("INSPECTION_ARCHIVED"))

        val again = client.postJson("/api/v1/inspections/$id/archive", """{"reason":"otra vez","confirm":true}""", admin)
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertTrue(again.bodyAsText().contains("INSPECTION_ARCHIVED"))
    }

    @Test
    fun `un informe cerrado sigue rechazando evidencias con INSPECTION_NOT_EDITABLE`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = client.postJson("/api/v1/inspections", body(speciesId), token).jsonField("id")!!
        client.postJson("/api/v1/inspections/$id/evidence", photoBody(), token)
        val closed = client.postJson("/api/v1/inspections/$id/finalize", "{}", token)
        assertEquals(HttpStatusCode.OK, closed.status, closed.bodyAsText())

        val evidence = client.postJson("/api/v1/inspections/$id/evidence", photoBody(), token)
        assertEquals(HttpStatusCode.Conflict, evidence.status)
        assertTrue(evidence.bodyAsText().contains("INSPECTION_NOT_EDITABLE"), "un cerrado no es un anulado")
    }


    @Test
    fun `dos ediciones simultaneas con la misma version dan una ok y una obsoleta`() {
        val env = TestEnvironment()
        val speciesId = species(env)
        val context = fiscalContext(env)
        val created = env.app.inspections.create(context, input(speciesId, observations = "inicial"))
        val id = created.inspection.id
        val version = created.inspection.version

        val outcomes = runConcurrently(
            { env.app.inspections.update(context, id, input(speciesId, observations = "una"), version, null) },
            { env.app.inspections.update(context, id, input(speciesId, observations = "otra"), version, null) },
        )

        assertEquals(1, outcomes.count { it.isSuccess }, "una sola edición gana: ${summarize(outcomes)}")
        val error = outcomes.single { it.isFailure }.exceptionOrNull() as ApiException
        assertEquals(HttpStatusCode.Conflict, error.status)
        assertEquals(ErrorCode.STALE_VERSION, error.code)

        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspections WHERE id = $id AND version = ${version + 1}"))
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspection_history WHERE inspection_id = $id AND version = ${version + 1}"))
    }

    @Test
    fun `la cadena de auditoria sigue integra tras buscar, editar, revisar y anular`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()
        val token = fiscalToken(env)
        val speciesId = species(env)
        val id = client.postJson("/api/v1/inspections", body(speciesId), token).jsonField("id")!!

        client.get("/api/v1/inspections") { bearer(token) }
        client.get("/api/v1/inspections/$id") { bearer(token) }
        client.putJson("/api/v1/inspections/$id", body(speciesId, adminMeasure = "AOL", expectedVersion = 1, reason = "ajuste"), token)
        client.postJson("/api/v1/inspections/$id/review", "", admin)
        client.postJson("/api/v1/inspections/$id/archive", """{"reason":"fin","confirm":true}""", admin)

        assertTrue(env.app.audit.verifyChain(), "la cadena de auditoría queda íntegra")
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "INSPECTION_SEARCHED" })
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "INSPECTION_VIEWED" })
        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "INSPECTION_UPDATED" })
    }


    private suspend fun ApplicationTestBuilder.adminToken(): String =
        client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

    private suspend fun ApplicationTestBuilder.fiscalToken(env: TestEnvironment): String =
        tokenFor(env, "fiscal1", Role.FISCALIZADOR)

    private suspend fun ApplicationTestBuilder.tokenFor(env: TestEnvironment, username: String, role: Role): String {
        env.app.users.create(username, "Cuenta $username", env.app.hasher.hash(PASSWORD), role, Time.format(env.now))
        return client.postJson("/api/v1/auth/login", loginBody(username, PASSWORD)).jsonField("token")!!
    }

    private fun species(env: TestEnvironment, commonName: String = "Merluza común", scientificName: String = "Merluccius gayi"): Long {
        val issued = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", rememberMe = false)
        val context: AuthContext = env.app.auth.authenticate(issued.token)
        return env.app.species.create(context, SpeciesInput(commonName, scientificName, "Vulnerable")).species.id
    }

    private fun fiscalContext(env: TestEnvironment): AuthContext {
        env.app.users.create("fiscal1", "Cuenta fiscal1", env.app.hasher.hash(PASSWORD), Role.FISCALIZADOR, Time.format(env.now))
        val issued = env.app.auth.login("fiscal1", PASSWORD, "dev-1", "2.0.0", rememberMe = false)
        return env.app.auth.authenticate(issued.token)
    }

    private fun input(speciesId: Long, observations: String? = null): InspectionInput = InspectionInput(
        documentType = "INSPECCION",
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
        observations = observations,
        signature = "firma",
        speciesIds = listOf(speciesId),
        inspectors = listOf("fiscal1"),
    )

    private fun body(
        speciesId: Long,
        folio: String = "",
        documentType: String = "INSPECCION",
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
        signature: String? = "firma",
        speciesIds: List<Long>? = listOf(speciesId),
        inspectors: List<String> = listOf("fiscal1"),
        expectedVersion: Int? = null,
        reason: String? = null,
        documentId: String? = null,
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
        expectedVersion?.let { fields.add("\"expectedVersion\":$it") }
        reason?.let { fields.add("\"reason\":\"$it\"") }
        documentId?.let { fields.add("\"documentId\":\"$it\"") }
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

    private fun itemsOf(text: String): String = Json.parseToJsonElement(text).jsonObject["items"].toString()

    private suspend fun HttpClient.putJson(path: String, body: String, token: String): HttpResponse =
        put(path) {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(body)
        }

    private fun io.ktor.client.request.HttpRequestBuilder.bearer(token: String) {
        header(HttpHeaders.Authorization, "Bearer $token")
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
            connection.createStatement().executeQuery(sql).use { rs ->
                check(rs.next())
                rs.getLong(1)
            }
        }

    private companion object {
        const val PASSWORD = "ClaveFiscalSegura2026"
    }
}
