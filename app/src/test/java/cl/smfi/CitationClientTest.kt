package cl.smfi

import cl.smfi.data.api.FieldReport
import cl.smfi.data.repository.CitationFilters
import cl.smfi.data.export.citationTable
import cl.smfi.data.repository.citationFieldError
import cl.smfi.data.repository.citationKnownOffender
import cl.smfi.data.repository.mergeCitationResults
import cl.smfi.data.repository.normalizeCitation
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CitationClientTest {
    @Test fun `emision valida testigos y fecha de comparecencia sin impedir borrador vacio`() {
        assertNull(citationFieldError(JsonObject(emptyMap()), close = false))
        assertNull(citationFieldError(citation(), close = true))
        val beforeOffence = JsonObject(citation() + ("hearingDate" to JsonPrimitive("19/06/2026")))
        assertEquals("Fecha de comparecencia", citationFieldError(beforeOffence, close = true)?.field)
        val invalidWitness = kotlinx.serialization.json.JsonArray(listOf(buildJsonObject {
            put("name", "Testigo"); put("rut", "12.345.678-5"); put("institution", "Servicio")
            put("signature", "firma"); put("refused", true)
        }))
        val contradictsRefusal = JsonObject(citation() + ("witnesses" to invalidWitness))
        assertEquals("Firma del testigo 1", citationFieldError(contradictsRefusal, close = true)?.field)
    }

    @Test fun `normaliza fechas y cantidades para el contrato servidor`() {
        val raw = JsonObject(citation() + mapOf(
            "latitude" to JsonPrimitive("-20,12"),
            "longitude" to JsonPrimitive("-70.13"),
            "seizure" to buildJsonObject { put("quantity", "2,5"); put("date", "20/06/2026") },
        ))
        val normalized = normalizeCitation(raw)
        assertEquals("2026-06-22", normalized.getValue("hearingDate").jsonPrimitive.content)
        assertEquals("-20.12", normalized.getValue("latitude").jsonPrimitive.content)
        val seizure = normalized.getValue("seizure").jsonObject
        assertFalse(seizure.getValue("quantity").jsonPrimitive.isString)
        assertEquals("2026-06-20", seizure.getValue("date").jsonPrimitive.content)
    }

    @Test fun `busqueda fusiona el pendiente antes de filtrar y omite archivo por defecto`() {
        val old = report("one", "PENDIENTE", "Persona inicial")
        val current = old.copy(payload = citation("Persona nueva"), pending = true, version = 2)
        val archived = report("two", "ARCHIVADA", "Persona nueva")
        assertEquals(emptyList<FieldReport>(), mergeCitationResults(listOf(old), listOf(current), CitationFilters(offender = "inicial")))
        assertEquals(listOf(current), mergeCitationResults(listOf(archived), listOf(current), CitationFilters(offender = "nueva")))
        assertEquals(listOf(archived), mergeCitationResults(listOf(archived), emptyList(),
            CitationFilters(offender = "nueva", status = "ARCHIVADA")))
        val labels = CitationFilters(offender = "12.345.678-5").safeLabels()
        assertFalse(labels.values.any { it.contains("12.345") })
        assertTrue(labels.containsKey("Infractor"))
    }

    @Test fun `rut conocido completa solo los datos vacios del infractor`() {
        val known = mapOf("12345678-5" to buildJsonObject {
            put("name", "Persona registrada"); put("rut", "12345678-5"); put("address", "Caleta 1"); put("phone", "+56911111111")
        })
        val typed = buildJsonObject { put("rut", "12.345.678-5"); put("phone", "+56922222222") }
        val filled = citationKnownOffender(buildJsonObject { put("rut", "12.345.678-") }, typed, known)
        assertEquals("Persona registrada", filled.getValue("name").jsonPrimitive.content)
        assertEquals("Caleta 1", filled.getValue("address").jsonPrimitive.content)
        assertEquals("+56922222222", filled.getValue("phone").jsonPrimitive.content)
        val cleared = JsonObject(filled - "address")
        assertEquals(cleared, citationKnownOffender(filled, cleared, known))
        val unknown = buildJsonObject { put("rut", "11.111.111-1") }
        assertEquals(unknown, citationKnownOffender(JsonObject(emptyMap()), unknown, known))
    }

    @Test fun `lista exportada lleva marca de agua solo si todas comparten el estado terminal`() {
        val archived = listOf(report("one", "ARCHIVADA", "A"), report("two", "ARCHIVADA", "B"))
        assertEquals("ARCHIVADA", citationTable(archived, CitationFilters(status = "ARCHIVADA")).mark)
        assertEquals("", citationTable(archived + report("three", "ANULADA", "C"), CitationFilters(folio = "CIT")).mark)
        assertEquals("", citationTable(listOf(report("four", "PENDIENTE", "D")), CitationFilters(folio = "CIT")).mark)
    }

    private fun report(id: String, status: String, offender: String) = FieldReport(
        "CITACION", id, "CIT-000001", "ASIGNADO", status, 1, "fiscal", "2026-06-20T12:00:00Z",
        "2026-06-20T12:00:00Z", citation(offender),
    )

    private fun citation(offender: String = "Persona de prueba") = buildJsonObject {
        put("inspectionId", "345a9bd3-ef81-4515-9b77-f572ccb66dcc")
        put("offender", buildJsonObject {
            put("name", offender); put("rut", "12.345.678-5"); put("address", "Domicilio prueba"); put("phone", "+56912345678")
        })
        put("court", "Juzgado")
        put("hearingDate", "22/06/2026"); put("hearingTime", "10:00"); put("issuedDate", "20/06/2026")
        put("eventDate", "20/06/2026"); put("eventTime", "09:00"); put("place", "Lugar")
        put("law", "LGPA"); put("description", "Hecho")
        put("notificationMethod", "PERSONAL")
        put("officerName", "Fiscal prueba"); put("officerSignature", "0.1,0.1;0.2,0.2")
    }
}
