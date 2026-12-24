package cl.smfi

import cl.smfi.catalog.SpeciesInput
import cl.smfi.entity.Role
import cl.smfi.landing.LandingDocument
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import cl.smfi.sync.*
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.Base64

class FieldDocumentSyncTest {
    @Test
    fun `cometido conserva el recibo provisional y admite edición y anulación versionada`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val owner = fiscal(env, "dueno")
        val other = fiscal(env, "otro")
        val admin = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!
        val id = UUID.randomUUID().toString()
        val provisional = "PROV-$id"
        val payload = """{"cometidoType":"CAPACITACION","eventDate":"2026-01-01","startTime":"09:00","endTime":"11:00","folio":"$provisional"}"""
        val create = operation(id, "COMETIDO", SyncAction.CREATE, 0, payload)
        val first = submit(owner, create)
        assertEquals(SyncStatus.APPLIED, first.status)
        assertEquals("PROVISIONAL", first.folioStatus)
        assertEquals(first.copy(status = SyncStatus.ALREADY_APPLIED), submit(owner, create))
        assertEquals(HttpStatusCode.Forbidden, detail(other, "/api/cometidos/document/$id").status)
        val remap = client.postJson("/api/v1/folios/reconcile", """{"documentType":"COMETIDO","documentId":"$id","localFolio":"$provisional"}""", owner)
        assertEquals(HttpStatusCode.OK, remap.status)
        assertEquals("2", remap.jsonField("serverVersion"))
        val update = operation(id, "COMETIDO", SyncAction.UPDATE, 2, payload.dropLast(1) + ""","reason":"Actividad corregida","activities":"Monitoreo"}""")
        assertEquals(3, submit(owner, update).serverVersion)
        val delete = operation(id, "COMETIDO", SyncAction.DELETE, 3, """{"reason":"Registro duplicado"}""")
        assertEquals(SyncStatus.REJECTED, submit(owner, delete).status)
        assertEquals(4, submit(admin, delete).serverVersion)
        val saved = detail(owner, "/api/cometidos/document/$id")
        assertEquals("ANULADO", saved.jsonField("cometido.status"))
        assertEquals("Monitoreo", saved.jsonField("cometido.activities"))
        assertEquals(SyncStatus.REJECTED, submit(owner, update.copy(operationId = UUID.randomUUID().toString(), baseVersion = 4)).status)
    }

    @Test
    fun `desembarque exige cierre firmado y limita cambios críticos sincronizados`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val owner = fiscal(env, "dueno")
        val adminLogin = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD))
        val admin = env.app.auth.authenticate(adminLogin.jsonField("token")!!)
        val speciesId = env.app.species.create(admin, SpeciesInput("Anchoveta", "Engraulis ringens", "Vulnerable")).species.id
        val id = UUID.randomUUID().toString()
        val payload = """
            {"vesselType":"ARTESANAL","eventDate":"2026-01-01","entryTime":"09:00","exitTime":"11:00",
            "vesselName":"Nave","representativeName":"Armador","landingPlace":"Caleta","operationType":"NORMAL",
            "unloadingStartDate":"2026-01-01","unloadingStartTime":"09:10","unloadingEndDate":"2026-01-01","unloadingEndTime":"10:30",
            "curNumber":"CUR-23","plant":"Planta","totalUnloaded":2,
            "summary":[{"speciesId":$speciesId,"samples":1,"boxes":2,"average":1,"subtotal":2,"factor":1}]}
        """.trimIndent()
        assertEquals(SyncStatus.REJECTED, submit(adminLogin.jsonField("token")!!, operation(id, "CONTROL_DESEMBARQUE", SyncAction.CREATE, 0, payload)).status)
        assertEquals(1, submit(owner, operation(id, "CONTROL_DESEMBARQUE", SyncAction.CREATE, 0, payload)).serverVersion)
        assertEquals(SyncStatus.REJECTED, submit(owner, operation(id, "CONTROL_DESEMBARQUE", SyncAction.CLOSE, 1, payload)).status)
        val signed = payload.dropLast(1) + ""","signatureInspector":"firma","signatureRefusal":true}"""
        assertEquals(2, submit(owner, operation(id, "CONTROL_DESEMBARQUE", SyncAction.CLOSE, 1, signed)).serverVersion)
        val corrected = signed.dropLast(1) + ""","observations":"Corrección","reason":"Aclaración"}"""
        assertEquals(3, submit(owner, operation(id, "CONTROL_DESEMBARQUE", SyncAction.UPDATE, 2, corrected)).serverVersion)
        val critical = corrected.replace("CUR-23", "CUR-24")
        assertEquals(SyncStatus.REJECTED, submit(owner, operation(id, "CONTROL_DESEMBARQUE", SyncAction.UPDATE, 3, critical)).status)
        val saved = detail(owner, "/api/v1/landings/$id")
        assertEquals("SINCRONIZADO", saved.jsonField("status"))
        assertEquals("true", saved.jsonField("payload.signatureRefusal"))
        assertEquals("Corrección", saved.jsonField("payload.observations"))
    }

    @Test
    fun `descarga parcial conserva el modo de total capturado al editar`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val owner = fiscal(env, "dueno")
        val adminToken = client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!
        val admin = env.app.auth.authenticate(adminToken)
        val species = env.app.species.create(admin, SpeciesInput("Anchoveta", "Engraulis ringens", "Vulnerable")).species.id
        val id = UUID.randomUUID().toString()
        val form = """{
            "vesselType":"ARTESANAL","eventDate":"2026-01-01","entryTime":"09:00","exitTime":"11:00",
            "vesselName":"Nave","representativeName":"Armador","landingPlace":"Caleta","operationType":"PARCIAL",
            "unloadingStartDate":"2026-01-01","unloadingStartTime":"09:10","unloadingEndDate":"2026-01-01","unloadingEndTime":"10:30",
            "curNumber":"CUR-23","plant":"Planta","totalUnloaded":2,"reason":"Corrección del muestreo",
            "summary":[{"speciesId":$species,"samples":1,"boxes":2,"average":1,"subtotal":2,"factor":3,%s}]
        }""".trimIndent()
        suspend fun summary() = Json.decodeFromString<LandingDocument>(detail(owner, "/api/v1/landings/$id").bodyAsText()).payload.summary.single()
        val auto = form.format(""""calculateTotal":true,"totalCaught":99""")
        assertEquals(SyncStatus.APPLIED, submit(owner, operation(id, "CONTROL_DESEMBARQUE", SyncAction.CREATE, 0, auto)).status)
        assertEquals(6.0, summary().totalCaught)
        val edited = auto.replace("\"factor\":3", "\"factor\":4").replace("\"totalCaught\":99", "\"totalCaught\":6")
        assertEquals(SyncStatus.APPLIED, submit(owner, operation(id, "CONTROL_DESEMBARQUE", SyncAction.UPDATE, 1, edited)).status)
        assertEquals(8.0, summary().totalCaught)
        val missing = form.format(""""calculateTotal":false""")
        assertEquals(SyncStatus.REJECTED, submit(owner, operation(id, "CONTROL_DESEMBARQUE", SyncAction.UPDATE, 2, missing)).status)
        val manual = form.format(""""calculateTotal":false,"totalCaught":9""")
        assertEquals(SyncStatus.APPLIED, submit(owner, operation(id, "CONTROL_DESEMBARQUE", SyncAction.UPDATE, 2, manual)).status)
        assertEquals(9.0, summary().totalCaught)
    }

    @Test
    fun `cometido reanuda fotos antes del cierre y exporta snapshot paginado con evidencia`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val owner = fiscal(env, "dueno")
        val other = fiscal(env, "otro")
        val id = UUID.randomUUID().toString()
        val photo = UUID.randomUUID().toString()
        val bytes = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAACklEQVR42mNgAAAAAgABSK+kcQAAAABJRU5ErkJggg==")
        val parts = listOf(bytes.copyOfRange(0, 15), bytes.copyOfRange(15, bytes.size))
        val payload = """{"cometidoType":"CAPACITACION","eventDate":"2026-01-01","startTime":"09:00","endTime":"11:00","signatureRefusal":true}"""
        val created = submit(owner, operation(id, "COMETIDO", SyncAction.CREATE, 0, payload))
        val base = checkNotNull(created.serverVersion)
        suspend fun send(index: Int): EvidenceChunkResponse {
            val part = parts[index]
            val request = EvidenceChunkRequest(id, photo, index, parts.size, Tokens.sha256(part),
                Base64.getEncoder().encodeToString(part), "image/png", "foto.png", Tokens.sha256(bytes),
                entityType = "COMETIDO")
            val response = client.postJson(SyncContract.EVIDENCE_CHUNK_PATH, Json.encodeToString(request), owner)
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return Json.decodeFromString(response.bodyAsText())
        }
        assertFalse(send(0).complete)
        val statusPath = "/api/v1/sync/evidence/$id/$photo?entityType=COMETIDO"
        assertEquals(HttpStatusCode.Forbidden, detail(other, statusPath).status)
        val pending = Json.decodeFromString<EvidenceStatusResponse>(detail(owner, statusPath).bodyAsText())
        assertEquals(listOf(1), pending.missing)
        val received = send(1)
        assertEquals(base + 1, received.serverVersion)
        assertEquals(received.serverEvidenceId, send(1).serverEvidenceId)
        assertEquals(base + 2, submit(owner, operation(id, "COMETIDO", SyncAction.CLOSE, base + 1, payload)).serverVersion)
        val snapshots = detail(owner, "/api/cometidos?limit=1&offset=0&includeSnapshot=true")
        assertEquals(HttpStatusCode.OK, snapshots.status)
        val report = Json { ignoreUnknownKeys = true }.decodeFromString<cl.smfi.routes.CometidoDetailPage>(snapshots.bodyAsText())
        assertEquals("SINCRONIZADO", report.data.single().cometido.status)
        assertEquals("foto.png", report.data.single().evidence.single().fileName)
        assertEquals(0, report.data.single().history.size)
    }

    private suspend fun ApplicationTestBuilder.fiscal(env: TestEnvironment, username: String): String {
        env.app.users.create(username, username, env.app.hasher.hash("ClavePrueba2026"), Role.FISCALIZADOR, Time.format(env.now))
        return client.postJson("/api/v1/auth/login", loginBody(username, "ClavePrueba2026")).jsonField("token")!!
    }

    private suspend fun ApplicationTestBuilder.detail(token: String, path: String) =
        client.get(path) { header(HttpHeaders.Authorization, "Bearer $token") }

    private suspend fun ApplicationTestBuilder.submit(token: String, op: SyncOperation): SyncOperationResult {
        val request = SyncBatchRequest("dev-1", "2.0.0", listOf(op))
        val response = client.postJson(SyncContract.SYNC_PATH, Json.encodeToString(request), token)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return Json.decodeFromString<SyncBatchResponse>(response.bodyAsText()).results.single()
    }

    private fun operation(id: String, type: String, action: SyncAction, base: Int, payload: String) =
        SyncOperation(UUID.randomUUID().toString(), id, type, action, id, base, payload, Tokens.sha256(payload), "2026-01-01T12:00:00Z")
}
