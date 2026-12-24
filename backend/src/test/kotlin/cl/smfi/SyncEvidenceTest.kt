package cl.smfi

import cl.smfi.auth.AuthContext
import cl.smfi.catalog.SpeciesInput
import cl.smfi.entity.Role
import cl.smfi.inspection.InspectionInput
import cl.smfi.routes.InspectionRequest
import cl.smfi.security.Time
import cl.smfi.security.Tokens
import cl.smfi.sync.EvidenceChunkRequest
import cl.smfi.sync.EvidenceChunkResponse
import cl.smfi.sync.EvidenceStatusResponse
import cl.smfi.sync.SyncAction
import cl.smfi.sync.SyncBatchRequest
import cl.smfi.sync.SyncBatchResponse
import cl.smfi.sync.SyncContract
import cl.smfi.sync.SyncOperation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID

class SyncEvidenceTest {


    @Test
    fun `los fragmentos se ensamblan, la evidencia queda con el SHA-256 correcto y se descarga igual`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection

        val file = jpeg(4000)
        val fileSha = Tokens.sha256(file)
        val evidenceId = UUID.randomUUID().toString()
        val parts = split(file, total = 3)

        val first = chunk(token, chunkRequest(draft.documentId, evidenceId, 0, 3, parts[0], fileSha))
        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals(false, chunkResponse(first).complete)

        chunk(token, chunkRequest(draft.documentId, evidenceId, 1, 3, parts[1], fileSha))
        val last = chunk(token, chunkRequest(draft.documentId, evidenceId, 2, 3, parts[2], fileSha))
        val done = chunkResponse(last)
        assertTrue(done.complete)
        assertEquals(3, done.receivedChunks)
        val serverEvidenceId = checkNotNull(done.serverEvidenceId)

        val detail = env.app.inspections.detail(context, draft.id)
        assertEquals(1, detail.evidence.size)
        assertEquals(fileSha, detail.evidence.first().sha256)
        assertEquals(file.size, detail.evidence.first().sizeBytes)

        val downloaded = download(token, draft.id, serverEvidenceId)
        assertEquals(file.size, downloaded.size)
        assertEquals(fileSha, Tokens.sha256(downloaded))
        assertTrue(file.contentEquals(downloaded))

        assertEquals(0L, count(env, "SELECT COUNT(*) FROM sync_evidence_chunks WHERE evidence_id = '$evidenceId'"))
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM sync_applied_evidence WHERE evidence_id = '$evidenceId'"))
        assertTrue(env.app.audit.verifyChain(), "la cadena de auditoría sigue íntegra")
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM audit_events WHERE action = 'SYNC_EVIDENCE_APPLIED'"))
    }


    @Test
    fun `reenviar un fragmento con el mismo hash no lo duplica`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection

        val file = jpeg(2000)
        val fileSha = Tokens.sha256(file)
        val evidenceId = UUID.randomUUID().toString()
        val parts = split(file, total = 2)

        val request = chunkRequest(draft.documentId, evidenceId, 0, 2, parts[0], fileSha)
        assertEquals(false, chunkResponse(chunk(token, request)).replay)

        val retry = chunkResponse(chunk(token, request))
        assertTrue(retry.replay, "el reintento del mismo fragmento se marca como replay")
        assertTrue(retry.received)
        assertEquals(1, retry.receivedChunks)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM sync_evidence_chunks WHERE evidence_id = '$evidenceId'"))
    }

    @Test
    fun `el mismo indice con otro hash es un CHUNK_CONFLICT`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection

        val file = jpeg(2000)
        val fileSha = Tokens.sha256(file)
        val evidenceId = UUID.randomUUID().toString()
        val parts = split(file, total = 2)

        chunk(token, chunkRequest(draft.documentId, evidenceId, 0, 2, parts[0], fileSha))

        val other = jpeg(2000).also { it[5] = (it[5] + 1).toByte() }
        val conflict = chunk(token, chunkRequest(draft.documentId, evidenceId, 0, 2, other, Tokens.sha256(other)))
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertEquals("CHUNK_CONFLICT", errorCode(conflict))
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM sync_evidence_chunks WHERE evidence_id = '$evidenceId'"))
    }


    @Test
    fun `el estado lista lo que falta y permite reanudar tras un corte`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection

        val file = jpeg(4000)
        val fileSha = Tokens.sha256(file)
        val evidenceId = UUID.randomUUID().toString()
        val parts = split(file, total = 4)

        chunk(token, chunkRequest(draft.documentId, evidenceId, 0, 4, parts[0], fileSha))
        chunk(token, chunkRequest(draft.documentId, evidenceId, 2, 4, parts[2], fileSha))

        val status = statusResponse(token, draft.documentId, evidenceId)
        assertEquals(4, status.totalChunks)
        assertEquals(listOf(0, 2), status.received)
        assertEquals(listOf(1, 3), status.missing)
        assertEquals(false, status.complete)
        assertNull(status.serverEvidenceId)

        chunk(token, chunkRequest(draft.documentId, evidenceId, 1, 4, parts[1], fileSha))
        val done = chunkResponse(chunk(token, chunkRequest(draft.documentId, evidenceId, 3, 4, parts[3], fileSha)))
        assertTrue(done.complete)
        val serverEvidenceId = checkNotNull(done.serverEvidenceId)
        assertTrue(file.contentEquals(download(token, draft.id, serverEvidenceId)))

        val after = statusResponse(token, draft.documentId, evidenceId)
        assertTrue(after.complete)
        assertEquals(serverEvidenceId, after.serverEvidenceId)
        assertEquals(emptyList<Int>(), after.missing)
    }


    @Test
    fun `fileSha256 incorrecto descarta los fragmentos`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection

        val file = jpeg(2000)
        val evidenceId = UUID.randomUUID().toString()
        val parts = split(file, total = 2)
        val wrong = Tokens.sha256("otro-archivo".toByteArray())

        chunk(token, chunkRequest(draft.documentId, evidenceId, 0, 2, parts[0], wrong))
        val last = chunk(token, chunkRequest(draft.documentId, evidenceId, 1, 2, parts[1], wrong))
        assertEquals(HttpStatusCode.Conflict, last.status)
        assertEquals("EVIDENCE_HASH_MISMATCH", errorCode(last))
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM sync_evidence_chunks WHERE evidence_id = '$evidenceId'"))
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM inspection_evidence WHERE inspection_id = ${draft.id}"))
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `chunkSha256 incorrecto no guarda el fragmento`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection

        val file = jpeg(2000)
        val evidenceId = UUID.randomUUID().toString()
        val parts = split(file, total = 2)
        val request = chunkRequest(draft.documentId, evidenceId, 0, 2, parts[0], Tokens.sha256(file), chunkSha256 = Tokens.sha256("otro"))

        val response = chunk(token, request)
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("VALIDATION_ERROR", errorCode(response))
        assertEquals("chunkSha256", errorField(response))
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM sync_evidence_chunks WHERE evidence_id = '$evidenceId'"))
    }


    @Test
    fun `el recibo de evidencia permite cerrar la inspección y conserva la versión al reintentar`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, _) = fiscal(env)
        val documentId = createViaBatch(env, token, species(env))

        val file = jpeg(2000)
        val fileSha = Tokens.sha256(file)
        val evidenceId = UUID.randomUUID().toString()
        val parts = split(file, total = 2)

        chunk(token, chunkRequest(documentId, evidenceId, 0, 2, parts[0], fileSha))
        val finalChunk = chunkRequest(documentId, evidenceId, 1, 2, parts[1], fileSha)
        val appliedJson = chunk(token, finalChunk).bodyAsText()
        val applied = Json.decodeFromString<EvidenceChunkResponse>(appliedJson)
        val serverEvidenceId = checkNotNull(applied.serverEvidenceId)
        val serverVersion = Json.parseToJsonElement(appliedJson).jsonObject["serverVersion"]?.jsonPrimitive?.int
        assertEquals(2, serverVersion)

        val close = SyncOperation(
            operationId = UUID.randomUUID().toString(), documentId = documentId, entityType = "INSPECCION",
            action = SyncAction.CLOSE, localId = "local-close", baseVersion = serverVersion,
            payload = "", checksum = Tokens.sha256(""), createdAt = "2026-01-01T12:00:00Z",
        )
        val closeResponse = client.postJson(
            SyncContract.SYNC_PATH, Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", listOf(close))), token,
        )
        assertEquals(HttpStatusCode.OK, closeResponse.status, closeResponse.bodyAsText())
        val closed = Json.decodeFromString<SyncBatchResponse>(closeResponse.bodyAsText()).results.single()
        assertEquals("APPLIED", closed.status.name)
        assertEquals(3, closed.serverVersion)

        chunk(token, chunkRequest(documentId, evidenceId, 0, 2, parts[0], fileSha))
        val replayJson = chunk(token, finalChunk).bodyAsText()
        val replay = Json.decodeFromString<EvidenceChunkResponse>(replayJson)
        assertTrue(replay.replay)
        assertEquals(serverEvidenceId, replay.serverEvidenceId)
        assertEquals(2, Json.parseToJsonElement(replayJson).jsonObject["serverVersion"]?.jsonPrimitive?.int)
        val statusPath = SyncContract.EVIDENCE_STATUS_PATH.replace("{documentId}", documentId).replace("{evidenceId}", evidenceId)
        val status = client.get(statusPath) { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, status.status, status.bodyAsText())
        assertEquals(2, Json.parseToJsonElement(status.bodyAsText()).jsonObject["serverVersion"]?.jsonPrimitive?.int)
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM inspection_evidence"))
        assertEquals(1L, count(env, "SELECT COUNT(*) FROM sync_applied_evidence WHERE evidence_id = '$evidenceId'"))
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM sync_evidence_chunks WHERE evidence_id = '$evidenceId'"))

        val wrongHash = chunk(token, finalChunk.copy(fileSha256 = Tokens.sha256("archivo distinto")))
        assertEquals(HttpStatusCode.Conflict, wrongHash.status)
        assertEquals("EVIDENCE_HASH_MISMATCH", errorCode(wrongHash))
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM sync_evidence_chunks WHERE evidence_id = '$evidenceId'"))
        assertTrue(env.app.audit.verifyChain())
    }


    @Test
    fun `un fragmento mayor de 256 KiB se rechaza antes de decodificar`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection

        val evidenceId = UUID.randomUUID().toString()
        val big = jpeg(300_000)
        val request = chunkRequest(draft.documentId, evidenceId, 0, 1, big, Tokens.sha256(big))
        val response = chunk(token, request)
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("EVIDENCE_TOO_LARGE", errorCode(response))
        assertEquals("contentBase64", errorField(response))
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM sync_evidence_chunks WHERE evidence_id = '$evidenceId'"))
    }

    @Test
    fun `totalChunks y chunkIndex fuera de rango se rechazan`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, _) = fiscal(env)
        val documentId = UUID.randomUUID().toString()
        val evidenceId = UUID.randomUUID().toString()
        val part = jpeg(100)

        val cases = listOf(
            chunkRequest(documentId, evidenceId, 0, 0, part, Tokens.sha256(part)) to "totalChunks",
            chunkRequest(documentId, evidenceId, 0, 9, part, Tokens.sha256(part)) to "totalChunks",
            chunkRequest(documentId, evidenceId, 4, 4, part, Tokens.sha256(part)) to "chunkIndex",
            chunkRequest(documentId, evidenceId, -1, 4, part, Tokens.sha256(part)) to "chunkIndex",
        )
        cases.forEach { (request, field) ->
            val response = chunk(token, request)
            assertEquals(HttpStatusCode.BadRequest, response.status, "campo $field")
            assertEquals("VALIDATION_ERROR", errorCode(response))
            assertEquals(field, errorField(response), "campo $field")
        }
    }

    @Test
    fun `tipo y nombre invalidos se rechazan`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, _) = fiscal(env)
        val documentId = UUID.randomUUID().toString()
        val evidenceId = UUID.randomUUID().toString()
        val part = jpeg(100)

        val badType = chunk(token, chunkRequest(documentId, evidenceId, 0, 1, part, Tokens.sha256(part), contentType = "image/gif"))
        assertEquals(HttpStatusCode.BadRequest, badType.status)
        assertEquals("contentType", errorField(badType))

        val longName = "x".repeat(121) + ".jpg"
        val badName = chunk(token, chunkRequest(documentId, evidenceId, 0, 1, part, Tokens.sha256(part), fileName = longName))
        assertEquals(HttpStatusCode.BadRequest, badName.status)
        assertEquals("fileName", errorField(badName))
    }


    @Test
    fun `un deviceId del cuerpo distinto al de la sesion se rechaza`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, _) = fiscal(env)
        val documentId = UUID.randomUUID().toString()
        val evidenceId = UUID.randomUUID().toString()
        val part = jpeg(100)

        val response = chunk(token, chunkRequest(documentId, evidenceId, 0, 1, part, Tokens.sha256(part), deviceId = "otro-dispositivo"))
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("VALIDATION_ERROR", errorCode(response))
        assertEquals("deviceId", errorField(response))
    }

    @Test
    fun `un documento de otro dispositivo no admite evidencias`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)

        val documentId = createViaBatch(env, token, speciesId)
        val otherToken = login(env, "fiscal1", PASSWORD, deviceId = "dev-2")

        val file = jpeg(1000)
        val response = chunk(otherToken, chunkRequest(documentId, UUID.randomUUID().toString(), 0, 1, file, Tokens.sha256(file)))
        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertEquals("SYNC_DEVICE_MISMATCH", errorCode(response))

        val ok = chunk(token, chunkRequest(documentId, UUID.randomUUID().toString(), 0, 1, file, Tokens.sha256(file)))
        assertEquals(HttpStatusCode.OK, ok.status)
        assertTrue(env.app.audit.verifyChain())
    }

    @Test
    fun `una evidencia sobre un documento anulado responde INSPECTION_ARCHIVED`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection
        env.app.inspections.archive(adminContext(env), draft.id, "duplicado", true)

        val file = jpeg(1000)
        val response = chunk(token, chunkRequest(draft.documentId, UUID.randomUUID().toString(), 0, 1, file, Tokens.sha256(file)))
        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals("INSPECTION_ARCHIVED", errorCode(response))
        assertEquals(0L, count(env, "SELECT COUNT(*) FROM inspection_evidence WHERE inspection_id = ${draft.id}"))
    }


    @Test
    fun `certificador y administrador no pueden subir fragmentos`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val (token, context) = fiscal(env)
        val speciesId = species(env)
        val draft = env.app.inspections.create(context, input(speciesId)).inspection

        env.app.users.create("cert1", "Cuenta cert1", env.app.hasher.hash(PASSWORD), Role.CERTIFICADOR, Time.format(env.now))
        val certToken = login(env, "cert1", PASSWORD, deviceId = "dev-1")
        val adminToken = login(env, "admin", TestEnvironment.ADMIN_PASSWORD, deviceId = "dev-1")

        val file = jpeg(500)
        val request = chunkRequest(draft.documentId, UUID.randomUUID().toString(), 0, 1, file, Tokens.sha256(file))
        assertEquals(HttpStatusCode.Forbidden, chunk(certToken, request).status)
        assertEquals(HttpStatusCode.Forbidden, chunk(adminToken, request).status)
        assertEquals(HttpStatusCode.OK, chunk(token, request).status)
        assertTrue(env.app.audit.verifyChain())
    }


    private suspend fun ApplicationTestBuilder.chunk(token: String, request: EvidenceChunkRequest) =
        client.postJson(SyncContract.EVIDENCE_CHUNK_PATH, Json.encodeToString(request), token)

    private suspend fun chunkResponse(response: io.ktor.client.statement.HttpResponse): EvidenceChunkResponse =
        Json.decodeFromString(response.bodyAsText())

    private suspend fun ApplicationTestBuilder.statusResponse(token: String, documentId: String, evidenceId: String): EvidenceStatusResponse {
        val response = client.get("${SyncContract.EVIDENCE_STATUS_PATH.replace("{documentId}", documentId).replace("{evidenceId}", evidenceId)}") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return Json.decodeFromString(response.bodyAsText())
    }

    private suspend fun ApplicationTestBuilder.download(token: String, id: Long, evidenceId: Long): ByteArray =
        client.get("/api/v1/inspections/$id/evidence/$evidenceId") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }.readRawBytes()

    private fun chunkRequest(
        documentId: String,
        evidenceId: String,
        index: Int,
        total: Int,
        chunk: ByteArray,
        fileSha256: String,
        chunkSha256: String = Tokens.sha256(chunk),
        contentType: String = "image/jpeg",
        fileName: String = "foto.jpg",
        deviceId: String? = null,
    ): EvidenceChunkRequest = EvidenceChunkRequest(
        documentId = documentId,
        evidenceId = evidenceId,
        chunkIndex = index,
        totalChunks = total,
        chunkSha256 = chunkSha256,
        contentBase64 = Base64.getEncoder().encodeToString(chunk),
        contentType = contentType,
        fileName = fileName,
        fileSha256 = fileSha256,
        deviceId = deviceId,
    )

    private suspend fun ApplicationTestBuilder.createViaBatch(env: TestEnvironment, token: String, speciesId: Long): String {
        val documentId = UUID.randomUUID().toString()
        val payload = requestJson(speciesId)
        val operation = SyncOperation(
            operationId = UUID.randomUUID().toString(),
            documentId = documentId,
            entityType = "INSPECCION",
            action = SyncAction.CREATE,
            localId = "local-1",
            baseVersion = 0,
            payload = payload,
            checksum = Tokens.sha256(payload),
            createdAt = "2026-01-01T12:00:00Z",
        )
        val response = client.postJson(SyncContract.SYNC_PATH, Json.encodeToString(SyncBatchRequest("dev-1", "2.0.0", listOf(operation))), token)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val result = Json.decodeFromString<SyncBatchResponse>(response.bodyAsText()).results.single()
        assertEquals("APPLIED", result.status.name)
        return documentId
    }

    private fun requestJson(speciesId: Long): String = Json.encodeToString(
        InspectionRequest(
            comuna = "Iquique", rut = "12.345.678-5", lugar = "Chanavayita", placeType = "CALETA", cr = true, pr = false,
            adminMeasure = "VEDA", unit = "Embarcación Don Pedro", tool = "Inspección visual", eventDate = "2026-02-10",
            eventTime = "08:30", signature = "firma", speciesIds = listOf(speciesId), inspectors = listOf("fiscal1"),
        ),
    )

    private fun input(speciesId: Long): InspectionInput = InspectionInput(
        documentType = "INSPECCION", comuna = "Iquique", rut = "12.345.678-5", lugar = "Chanavayita", placeType = "CALETA",
        cr = true, pr = false, adminMeasure = "VEDA", unit = "Embarcación Don Pedro", tool = "Inspección visual",
        eventDate = "2026-02-10", eventTime = "08:30", signature = "firma",
        speciesIds = listOf(speciesId), inspectors = listOf("fiscal1"),
    )

    private fun jpeg(payload: Int): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + ByteArray(payload) { (it % 251).toByte() }

    private fun split(file: ByteArray, total: Int): List<ByteArray> {
        val size = (file.size + total - 1) / total
        return (0 until total).map { index ->
            file.copyOfRange(index * size, minOf(file.size, (index + 1) * size))
        }
    }

    private suspend fun ApplicationTestBuilder.fiscal(env: TestEnvironment): Pair<String, AuthContext> {
        env.app.users.create("fiscal1", "Cuenta fiscal1", env.app.hasher.hash(PASSWORD), Role.FISCALIZADOR, Time.format(env.now))
        val token = login(env, "fiscal1", PASSWORD, deviceId = "dev-1")
        return token to env.app.auth.authenticate(token)
    }

    private suspend fun ApplicationTestBuilder.login(env: TestEnvironment, username: String, password: String, deviceId: String): String =
        client.postJson("/api/v1/auth/login", loginBody(username, password, deviceId = deviceId)).jsonField("token")!!

    private suspend fun ApplicationTestBuilder.adminContext(env: TestEnvironment): AuthContext {
        val token = login(env, "admin", TestEnvironment.ADMIN_PASSWORD, deviceId = "dev-1")
        return env.app.auth.authenticate(token)
    }

    private fun species(env: TestEnvironment): Long {
        val issued = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", rememberMe = false)
        val context: AuthContext = env.app.auth.authenticate(issued.token)
        return env.app.species.create(context, SpeciesInput("Merluza común", "Merluccius gayi", "Vulnerable")).species.id
    }

    private fun count(env: TestEnvironment, sql: String): Long =
        env.dataSource.connection.use { connection ->
            connection.createStatement().executeQuery(sql).use { rs ->
                check(rs.next())
                rs.getLong(1)
            }
        }

    private suspend fun errorCode(response: io.ktor.client.statement.HttpResponse): String? =
        Json.parseToJsonElement(response.bodyAsText()).jsonObject["code"]?.jsonPrimitive?.content

    private suspend fun errorField(response: io.ktor.client.statement.HttpResponse): String? {
        val details = Json.parseToJsonElement(response.bodyAsText()).jsonObject["details"] as? JsonObject ?: return null
        return details["field"]?.jsonPrimitive?.content
    }

    private companion object {
        const val PASSWORD = "ClaveFiscalSegura2026"
    }
}
