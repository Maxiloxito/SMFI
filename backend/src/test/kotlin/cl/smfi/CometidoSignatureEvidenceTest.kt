package cl.smfi

import cl.smfi.cometido.CometidoRules
import cl.smfi.entity.CometidoDetail
import cl.smfi.entity.Role
import cl.smfi.error.ErrorCode
import cl.smfi.security.Time
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

class CometidoSignatureEvidenceTest {


    private suspend fun ApplicationTestBuilder.createCometido(env: TestEnvironment, token: String): Long {
        val response = client.postJson("/api/cometidos", createBody(), token)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.jsonField("id")!!.toLong()
    }

    private fun base64Image(sizeKb: Int = 10): String {
        val bytes = ByteArray(sizeKb * 1024)
        bytes[0] = 0xFF.toByte()
        bytes[1] = 0xD8.toByte()
        bytes[2] = 0xFF.toByte()
        bytes[3] = 0xE0.toByte()
        return Base64.getEncoder().encodeToString(bytes)
    }

    private fun sha256(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun evidenceBody(
        fileName: String = "foto.jpg",
        contentType: String = "image/jpeg",
        sizeKb: Int = 10,
        shaOverride: String? = null,
    ): String {
        val b64 = base64Image(sizeKb)
        val bytes = Base64.getDecoder().decode(b64)
        val sha = shaOverride ?: sha256(bytes)
        return """{
            "fileName": "$fileName",
            "contentType": "$contentType",
            "sizeBytes": ${bytes.size},
            "sha256": "$sha",
            "capturedAt": "2026-01-15T10:00:00Z",
            "bytesBase64": "$b64"
        }"""
    }

    private fun signatureBody(signature: String = "firma-digital-base64", timestamp: String = "2026-01-15T10:00:00Z"): String {
        return """{"signature": "$signature", "timestamp": "$timestamp"}"""
    }

    private fun refusalBody(timestamp: String = "2026-01-15T10:00:00Z"): String {
        return """{"timestamp": "$timestamp"}"""
    }

    private fun closeBody(timestamp: String = "2026-01-15T10:00:00Z"): String {
        return """{"timestamp": "$timestamp"}"""
    }

    private fun createBody(): String = """{
        "cometidoType": "FISCALIZACION_EXTRACTIVA",
        "eventDate": "2026-01-15",
        "startTime": "08:00",
        "endTime": "14:00",
        "viaticType": "UN_DIA",
        "overtimeType": "PORC_25",
        "overtimeQty": 2,
        "observations": "Observaciones de prueba",
        "participants": [{"programInstitution": "PROGRAMA FISCALIZACION", "rut": "12.345.678-5", "fullName": "Juan Pérez"}],
        "vehicles": [{"plate": "AA1111", "kmStart": 1000, "kmEnd": 1150, "observations": null}]
    }"""


    @Test
    fun `firma del responsable por fiscalizador dueño`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val response = client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertEquals("BORRADOR", response.jsonField("status"))
        assertEquals(2, response.jsonField("version")!!.toInt(), "versión incrementa a 2")
        assertNotNull(response.jsonField("signatureResponsible"), "firma se registra")
        assertTrue(response.jsonField("signatureResponsible")!!.isNotBlank())

        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "COMETIDO_FIRMA_RESPONSABLE" })
    }

    @Test
    fun `firma del responsable por administrador en cometido ajeno`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()
        val id = createCometido(env, token)

        val response = client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), admin)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertNotNull(response.jsonField("signatureResponsible"))
    }

    @Test
    fun `firma del responsable rechazada para certificador`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val cert = tokenFor(env, "cert1", Role.CERTIFICADOR)
        val id = createCometido(env, token)

        val response = client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), cert)
        assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
        assertEquals(ErrorCode.FORBIDDEN_ROLE, response.jsonField("code"))
    }

    @Test
    fun `firma del responsable rechazada si estado no es BORRADOR`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo-firma"), adminToken())
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)
        val closed = client.putJson("/api/cometidos/$id/close", closeBody(), token)
        assertEquals(HttpStatusCode.OK, closed.status, closed.bodyAsText())

        val response = client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Solo se puede firmar en estado BORRADOR"))
    }

    @Test
    fun `firma del responsable rechazada si ya existe firma`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        val response = client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Ya existe firma del responsable"))
    }

    @Test
    fun `firma del responsable rechazada si firma vacía`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val response = client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(signature = "   "), token)
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Firma requerida"))
    }

    @Test
    fun `firma del responsable rechazada si timestamp inválido`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val response = client.putJson("/api/cometidos/$id/signature-responsible", """{"signature": "firma", "timestamp": "invalido"}""", token)
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Marca de tiempo inválida"))
    }


    @Test
    fun `V°B° administrador válido tras firma responsable`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        val response = client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo-firma-base64"), admin)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertEquals(3, response.jsonField("version")!!.toInt(), "versión incrementa a 3")
        assertNotNull(response.jsonField("signatureVobo"), "V°B° se registra")
    }

    @Test
    fun `V°B° rechazado si no hay firma responsable`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()
        val id = createCometido(env, fiscalToken(env))

        val response = client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo-firma"), admin)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Debe existir firma del responsable"))
    }

    @Test
    fun `V°B° rechazado para fiscalizador`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        val response = client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo-firma"), token)
        assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
        assertEquals(ErrorCode.FORBIDDEN_ROLE, response.jsonField("code"))
    }

    @Test
    fun `V°B° rechazado para certificador`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val cert = tokenFor(env, "cert1", Role.CERTIFICADOR)
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        val response = client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo-firma"), cert)
        assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
    }

    @Test
    fun `V°B° rechazado si ya existe V°B°`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo-firma"), admin)
        val response = client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "otro-vobo"), admin)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Ya existe V°B°"))
    }

    @Test
    fun `V°B° rechazado si firma vacía`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        val response = client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "   "), admin)
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Firma V°B° requerida"))
    }


    @Test
    fun `negativa a firmar por fiscalizador dueño`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val response = client.putJson("/api/cometidos/$id/signature-refusal", refusalBody(), token)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertEquals(2, response.jsonField("version")!!.toInt())
        assertEquals("true", response.jsonField("signatureRefusal"), "negativa registrada")

        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "COMETIDO_NEGATIVA_FIRMA" })
    }

    @Test
    fun `negativa a firmar por administrador en cometido ajeno`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()
        val id = createCometido(env, token)

        val response = client.putJson("/api/cometidos/$id/signature-refusal", refusalBody(), admin)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertEquals("true", response.jsonField("signatureRefusal"))
    }

    @Test
    fun `negativa rechazada para certificador`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val cert = tokenFor(env, "cert1", Role.CERTIFICADOR)
        val id = createCometido(env, fiscalToken(env))

        val response = client.putJson("/api/cometidos/$id/signature-refusal", refusalBody(), cert)
        assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
        assertEquals(ErrorCode.FORBIDDEN_ROLE, response.jsonField("code"))
    }

    @Test
    fun `negativa rechazada si ya existe firma responsable`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        val response = client.putJson("/api/cometidos/$id/signature-refusal", refusalBody(), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Ya existe firma registrada"))
    }

    @Test
    fun `negativa rechazada si ya existe V°B°`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo"), admin)
        val response = client.putJson("/api/cometidos/$id/signature-refusal", refusalBody(), admin)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
    }

    @Test
    fun `negativa rechazada si ya existe negativa`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-refusal", refusalBody(), token)
        val response = client.putJson("/api/cometidos/$id/signature-refusal", refusalBody(), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
    }


    @Test
    fun `adjuntar evidencia válida JPEG 100 KB`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val response = client.postJson("/api/cometidos/$id/evidence", evidenceBody(sizeKb = 100), token)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        assertNotNull(response.jsonField("id"))
        assertEquals("image/jpeg", response.jsonField("contentType"))
        assertEquals(102400, response.jsonField("sizeBytes")!!.toInt())
        assertNotNull(response.jsonField("sha256"))

        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "COMETIDO_EVIDENCIA_AGREGAR" })
    }

    @Test
    fun `adjuntar evidencia válida PNG 200 KB`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val response = client.postJson("/api/cometidos/$id/evidence", evidenceBody(fileName = "foto.png", contentType = "image/png", sizeKb = 200), token)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        assertEquals("image/png", response.jsonField("contentType"))
    }

    @Test
    fun `evidencia rechazada si contentType no es JPEG ni PNG`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val response = client.postJson("/api/cometidos/$id/evidence", evidenceBody(contentType = "image/gif", sizeKb = 10), token)
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("no permitido"))
    }

    @Test
    fun `evidencia rechazada si excede 500 KB`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val response = client.postJson("/api/cometidos/$id/evidence", evidenceBody(sizeKb = 501), token)
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("500 KB"))
    }

    @Test
    fun `evidencia rechazada si base64 excede límite calculado`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val bytes = Base64.getDecoder().decode(base64Image(10))
        val body = """{
            "fileName": "foto.jpg",
            "contentType": "image/jpeg",
            "sizeBytes": 100,
            "sha256": "${sha256(bytes)}",
            "capturedAt": "2026-01-15T10:00:00Z",
            "bytesBase64": "${"x".repeat(CometidoRules.MAX_EVIDENCE_BASE64_CHARS + 100)}"
        }"""
        val response = client.postJson("/api/cometidos/$id/evidence", body, token)
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("base64"))
    }

    @Test
    fun `evidencia rechazada si SHA-256 no coincide`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val body = evidenceBody(shaOverride = "f".repeat(64))
        val response = client.postJson("/api/cometidos/$id/evidence", body, token)
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("SHA-256 no coincide"))
    }

    @Test
    fun `evidencia rechazada si sizeBytes no coincide con base64 decodificado`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val body = evidenceBody(sizeKb = 10).replace("\"sizeBytes\": 10240,", "\"sizeBytes\": 9999,")
        val response = client.postJson("/api/cometidos/$id/evidence", body, token)
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Tamaño no coincide"))
    }

    @Test
    fun `evidencia rechazada si timestamp inválido`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        val body = evidenceBody().replace("\"capturedAt\": \"2026-01-15T10:00:00Z\"", "\"capturedAt\": \"invalido\"")
        val response = client.postJson("/api/cometidos/$id/evidence", body, token)
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Fecha de captura inválida"))
    }

    @Test
    fun `evidencia rechazada si estado no es BORRADOR`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo"), admin)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)
        client.putJson("/api/cometidos/$id/close", closeBody(), token)

        val response = client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Solo se puede agregar evidencia en estado BORRADOR"))
    }

    @Test
    fun `evidencia rechazada por fiscalizador ajeno`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token1 = fiscalToken(env)
        val token2 = tokenFor(env, "fiscal2", Role.FISCALIZADOR)
        val id = createCometido(env, token1)

        val response = client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token2)
        assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
        assertEquals("COMETIDO_FORBIDDEN", response.jsonField("code"))
    }


    @Test
    fun `permite hasta 10 evidencias y rechaza la 11ª`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        repeat(10) { i ->
            val response = client.postJson("/api/cometidos/$id/evidence", evidenceBody(fileName = "foto${i + 1}.jpg"), token)
            assertEquals(HttpStatusCode.Created, response.status, "Evidencia ${i + 1} falló: ${response.bodyAsText()}")
        }

        val response11 = client.postJson("/api/cometidos/$id/evidence", evidenceBody(fileName = "foto11.jpg"), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response11.status, response11.bodyAsText())
        assertTrue(response11.bodyAsText().contains("Límite de evidencias alcanzado"))
    }

    @Test
    fun `concurrencia 10ma foto dos requests simultaneos cuando hay 9 solo una entra`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        repeat(9) { i ->
            client.postJson("/api/cometidos/$id/evidence", evidenceBody(fileName = "foto${i + 1}.jpg"), token)
        }

        val responses = coroutineScope {
            listOf(
                async { client.postJson("/api/cometidos/$id/evidence", evidenceBody(fileName = "foto10a.jpg"), token) },
                async { client.postJson("/api/cometidos/$id/evidence", evidenceBody(fileName = "foto10b.jpg"), token) }
            ).awaitAll()
        }

        val created = responses.count { it.status == HttpStatusCode.Created }
        val failed = responses.count { it.status == HttpStatusCode.ServiceUnavailable }
        assertEquals(1, created, "Exactamente una debe crearse: ${responses.map { it.status }}")
        assertEquals(1, failed, "La otra debe fallar por límite")

        val detail = client.get("/api/cometidos/$id") { bearer(token) }
        val cometido = Json.decodeFromString<CometidoDetail>(detail.bodyAsText())
        assertEquals(10, cometido.evidence.size, "Debe haber exactamente 10 evidencias")
    }

    @Test
    fun `eliminar evidencia reduce contador y permite agregar más`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        repeat(10) { i ->
            client.postJson("/api/cometidos/$id/evidence", evidenceBody(fileName = "foto${i + 1}.jpg"), token)
        }

        val detail = client.get("/api/cometidos/$id") { bearer(token) }
        val cometido = Json.decodeFromString<CometidoDetail>(detail.bodyAsText())
        val firstEvidenceId = cometido.evidence.first().id

        val deleteResponse = client.delete("/api/cometidos/$id/evidence/$firstEvidenceId") { bearer(token) }
        assertEquals(HttpStatusCode.NoContent, deleteResponse.status, deleteResponse.bodyAsText())

        val newResponse = client.postJson("/api/cometidos/$id/evidence", evidenceBody(fileName = "foto_nueva.jpg"), token)
        assertEquals(HttpStatusCode.Created, newResponse.status, newResponse.bodyAsText())

        val detail2 = client.get("/api/cometidos/$id") { bearer(token) }
        val cometido2 = Json.decodeFromString<CometidoDetail>(detail2.bodyAsText())
        assertEquals(10, cometido2.evidence.size)
    }


    @Test
    fun `cierre válido con firma responsable + V°B° + ≥1 evidencia`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo-firma"), admin)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)

        val response = client.putJson("/api/cometidos/$id/close", closeBody(), token)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertEquals("LISTO_PARA_SINCRONIZAR", response.jsonField("status"), "estado cambia a LISTO_PARA_SINCRONIZAR")
        assertEquals(5, response.jsonField("version")!!.toInt(), "versión incrementa: 1 alta + 1 firma + 1 vobo + 1 evidencia + 1 cierre")

        assertTrue(env.app.audit.forUser("fiscal1").any { it.action == "COMETIDO_CERRAR" })
    }

    @Test
    fun `cierre válido con negativa a firmar + ≥1 evidencia (sin V°B°)`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-refusal", refusalBody(), token)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)

        val response = client.putJson("/api/cometidos/$id/close", closeBody(), token)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertEquals("LISTO_PARA_SINCRONIZAR", response.jsonField("status"))
    }

    @Test
    fun `cierre rechazado con firma responsable y evidencia pero sin V°B°`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)

        val response = client.putJson("/api/cometidos/$id/close", closeBody(), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
    }

    @Test
    fun `cierre rechazado si falta firma y negativa`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val id = createCometido(env, token)

        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)

        val response = client.putJson("/api/cometidos/$id/close", closeBody(), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Debe tener firma del responsable y V°B° o negativa registrada"))
    }

    @Test
    fun `cierre rechazado si falta evidencia`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo"), admin)

        val response = client.putJson("/api/cometidos/$id/close", closeBody(), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Debe tener al menos 1 evidencia"))
    }

    @Test
    fun `cierre rechazado si estado no es BORRADOR`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo"), admin)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)
        client.putJson("/api/cometidos/$id/close", closeBody(), token)

        val response = client.putJson("/api/cometidos/$id/close", closeBody(), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Solo se puede cerrar un informe en estado BORRADOR"))
    }

    @Test
    fun `cierre rechazado para certificador`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()
        val cert = tokenFor(env, "cert1", Role.CERTIFICADOR)
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo"), admin)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)

        val response = client.putJson("/api/cometidos/$id/close", closeBody(), cert)
        assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
        assertEquals(ErrorCode.FORBIDDEN_ROLE, response.jsonField("code"))
    }

    @Test
    fun `cierre rechazado por fiscalizador ajeno`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token1 = fiscalToken(env)
        val token2 = tokenFor(env, "fiscal2", Role.FISCALIZADOR)
        val admin = adminToken()
        val id = createCometido(env, token1)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token1)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo"), admin)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token1)

        val response = client.putJson("/api/cometidos/$id/close", closeBody(), token2)
        assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
        assertEquals("COMETIDO_FORBIDDEN", response.jsonField("code"))
    }

    @Test
    fun `cierre rechazado si timestamp inválido`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo"), admin)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)

        val response = client.putJson("/api/cometidos/$id/close", """{"timestamp": "invalido"}""", token)
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertTrue(response.bodyAsText().contains("Marca de tiempo inválida"))
    }


    @Test
    fun `cierre requiere firmas completas o negativa registrada y evidencia`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()

        var id = createCometido(env, token)
        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)
        var response = client.putJson("/api/cometidos/$id/close", closeBody(), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, "Caso 1: falta V°B°")

        id = createCometido(env, token)
        client.putJson("/api/cometidos/$id/signature-refusal", refusalBody(), token)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)
        response = client.putJson("/api/cometidos/$id/close", closeBody(), token)
        assertEquals(HttpStatusCode.OK, response.status, "Caso 2: negativa + evidencia")

        id = createCometido(env, token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo"), admin)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)
        response = client.putJson("/api/cometidos/$id/close", closeBody(), token)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status, "Caso 3: V°B° sin firma responsable")

        id = createCometido(env, token)
        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo"), admin)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)
        response = client.putJson("/api/cometidos/$id/close", closeBody(), token)
        assertEquals(HttpStatusCode.OK, response.status, "Caso 4: firma + V°B° + evidencia")
    }


    @Test
    fun `historial registra acciones de firma, V°B°, negativa, evidencia y cierre`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = fiscalToken(env)
        val admin = adminToken()
        val id = createCometido(env, token)

        client.putJson("/api/cometidos/$id/signature-responsible", signatureBody(), token)
        client.putJson("/api/cometidos/$id/signature-vobo", signatureBody(signature = "vobo"), admin)
        val refusalId = createCometido(env, token)
        val refusal = client.putJson("/api/cometidos/$refusalId/signature-refusal", refusalBody(), admin)
        assertEquals(HttpStatusCode.OK, refusal.status, refusal.bodyAsText())
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(), token)
        client.postJson("/api/cometidos/$id/evidence", evidenceBody(fileName = "foto2.jpg"), token)
        client.putJson("/api/cometidos/$id/close", closeBody(), token)

        val detail = client.get("/api/cometidos/$id") { bearer(token) }
        val cometido = Json.decodeFromString<CometidoDetail>(detail.bodyAsText())

        val actions = cometido.history.map { it.action }.toSet()
        assertTrue(actions.contains("FIRMA_RESPONSABLE"))
        assertTrue(actions.contains("FIRMA_VOBO"))
        val refused = client.get("/api/cometidos/$refusalId") { bearer(token) }
        val refusedHistory = Json.decodeFromString<CometidoDetail>(refused.bodyAsText()).history
        val event = refusedHistory.single { it.action == "NEGATIVA_FIRMA" }
        assertEquals(2, event.version)
        assertEquals("admin", event.changedBy)
        assertTrue(actions.contains("COMETIDO_EVIDENCIA_AGREGAR"))
        assertTrue(actions.contains("CERRAR"))
        assertEquals(listOf(1, 2, 3, 4, 5, 6), cometido.history.map { it.version })
    }


    private suspend fun ApplicationTestBuilder.fiscalToken(env: TestEnvironment): String =
        tokenFor(env, "fiscal1", Role.FISCALIZADOR)

    private suspend fun ApplicationTestBuilder.adminToken(): String =
        client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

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