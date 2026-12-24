package cl.smfi.demo

import cl.smfi.data.api.field
import cl.smfi.data.decodeSignature
import cl.smfi.data.repository.FieldReportError
import cl.smfi.data.repository.captureFieldErrors
import cl.smfi.data.repository.citationFieldErrors
import cl.smfi.data.repository.citationRut
import cl.smfi.data.repository.missingFields
import cl.smfi.ui.InspectionFormState
import cl.smfi.ui.inspectionPlaces
import cl.smfi.ui.speciesPhotoFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID

class DemoDataTest {
    private val yesterday = LocalDateTime.of(2026, 12, 12, 8, 40)

    private fun closed(index: Int) = demoClosedVisits[index].request(UUID.randomUUID().toString(), "INS-000001", yesterday, "Demo",
        listOf(1L, 2L), closed = true)

    @Test
    fun `autocompletar deja para la demo solo el mapa y las especies`() {
        val form = DemoData.fill(InspectionFormState(inspectors = listOf("demo")), LocalDateTime.of(2026, 12, 13, 10, 5))

        assertEquals(listOf("comuna", "lugar", "speciesIds"), form.toRequest().missingFields().map { it.first })
        assertEquals("" to "", form.latitude to form.longitude)
        assertEquals("13/12/2026" to "10:05", form.eventDate to form.eventTime)
        assertNotNull(citationRut(form.rut))
        assertTrue(decodeSignature(form.signature).isNotEmpty())
    }

    @Test
    fun `autocompletar no reemplaza lo que ya se escribió`() {
        val typed = InspectionFormState(rut = "11.111.111-1", unit = "Planta Norte", tool = "Balanza", pr = true, eventTime = "07:00")
        val form = DemoData.fill(typed, LocalDateTime.of(2026, 12, 13, 10, 5))

        assertEquals(listOf("11.111.111-1", "Planta Norte", "Balanza", "07:00"), listOf(form.rut, form.unit, form.tool, form.eventTime))
        assertFalse(form.cr)
        assertTrue(form.pr)
    }

    @Test
    fun `las inspecciones cerradas de la demo están completas y las abiertas no`() {
        demoClosedVisits.indices.map(::closed).forEach { request ->
            assertEquals(emptyList<Pair<String, String>>(), request.missingFields())
            assertNotNull(citationRut(request.rut))
            assertTrue(inspectionPlaces.any { it.name == request.lugar && it.commune == request.comuna })
            assertFalse(request.signature.isNullOrBlank())
            assertEquals(listOf("demo"), request.inspectors)
        }
        demoOpenVisits.forEach { visit ->
            val request = visit.request(UUID.randomUUID().toString(), "INS-000002", yesterday, "demo", listOf(3L), closed = false)
            assertTrue(request.missingFields().isNotEmpty())
            assertTrue(request.signature == null)
        }
    }

    @Test
    fun `las citaciones de la demo solo esperan la firma del funcionario`() {
        val inspection = closed(0)
        listOf(0, 1).forEach { index ->
            val citation = demoCitation(index, inspection, LocalDate.of(2026, 12, 13), "Fiscalizador Demo")

            assertEquals(listOf("Firma del funcionario denunciante"), citationFieldErrors(citation, close = true).map { it.field })
            assertEquals(emptyList<FieldReportError>(), citationFieldErrors(citation, close = false))
            assertEquals(inspection.documentId, citation.field("inspectionId"))
        }
    }

    @Test
    fun `las capturas de la demo son válidas y quedan vinculadas a su inspección`() {
        demoClosedVisits.forEachIndexed { index, visit ->
            val inspection = closed(index)
            val capture = demoCapture(visit, inspection, 7L)

            assertEquals(emptyList<FieldReportError>(), captureFieldErrors(capture))
            assertEquals("INSPECCION" to inspection.documentId, capture.field("sourceType") to capture.field("sourceDocumentId"))
        }
    }

    @Test
    fun `cada especie de la demo tiene su foto`() {
        (demoClosedVisits + demoOpenVisits).flatMap { it.species }.forEach { name ->
            assertTrue(name, File("src/main/assets/especies", speciesPhotoFile(name)).isFile)
        }
    }
}
