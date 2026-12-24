package cl.smfi

import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.FieldReport
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.api.field
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.repository.InspectionInboxItem
import cl.smfi.data.repository.missingFields
import cl.smfi.data.repository.toInboxItem
import cl.smfi.ui.InspectionFormState
import cl.smfi.ui.RecordGroup
import cl.smfi.ui.createdLabel
import cl.smfi.ui.dayLabel
import cl.smfi.ui.daySummary
import cl.smfi.ui.distanceLabel
import cl.smfi.ui.eventDefaults
import cl.smfi.ui.filterSpecies
import cl.smfi.ui.fromInspection
import cl.smfi.ui.group
import cl.smfi.ui.missingSummary
import cl.smfi.ui.nearestPlace
import cl.smfi.ui.pickerDate
import cl.smfi.ui.pickerMillis
import cl.smfi.ui.recordDay
import cl.smfi.ui.speciesPhotoFile
import cl.smfi.ui.timelineFraction
import cl.smfi.ui.timelineHours
import cl.smfi.ui.withDefaults
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class FieldRedesignTest {
    private val zone = ZoneOffset.ofHours(-3)
    private val draft = InspectionInboxItem(
        documentId = "doc-1", folio = "PROV-1", documentType = "INSPECCION", status = "BORRADOR", lugar = "",
        unit = "", eventDate = "", createdAt = "2026-12-12T13:00:00Z", updatedAt = "2026-12-12T13:00:00Z", local = true,
    )

    @Test fun `lista en orden los datos obligatorios que faltan`() {
        assertEquals(11, InspectionRequest().missingFields().size)
        val complete = InspectionRequest(
            comuna = "Iquique", lugar = "Caleta Cavancha", placeType = "Caleta", eventDate = "12/12/2026", eventTime = "10:05",
            rut = "12345678-5", unit = "Lancha Esperanza", adminMeasure = "Veda", speciesIds = listOf(1), tool = "Ictiómetro",
            inspectors = listOf("pixel1"),
        )
        assertEquals(emptyList<Pair<String, String>>(), complete.missingFields())
        assertEquals(listOf("lugar" to "Lugar", "speciesIds" to "Especies"), complete.copy(lugar = "  ", speciesIds = emptyList()).missingFields())
        assertEquals("lugar, RUT, fecha y 2 más", missingSummary(listOf("Lugar", "RUT", "Fecha", "Hora", "Especies")))
        assertEquals("lugar y RUT", missingSummary(listOf("Lugar", "RUT")))
    }

    @Test fun `agrupa cada registro segun lo que le falta`() {
        assertEquals(RecordGroup.UNFINISHED, draft.group())
        assertEquals(RecordGroup.PENDING, draft.copy(status = "LISTO_PARA_SINCRONIZAR").group())
        assertEquals(RecordGroup.SENT, draft.copy(status = "SINCRONIZADO", local = false).group())
        assertEquals(RecordGroup.PROBLEM, draft.copy(status = "CONFLICTO").group())
        assertEquals(RecordGroup.PROBLEM, draft.copy(error = "Rechazado por el servidor").group())
        assertEquals("2 registros hoy: Sin terminar 1 · Enviados 1",
            daySummary(listOf(draft, draft.copy(documentId = "doc-2", status = "SINCRONIZADO", local = false))))
        assertEquals("Aún no tienes registros hoy.", daySummary(emptyList()))
    }

    @Test fun `escribe la hora de creacion en palabras del dia`() {
        val now = Instant.parse("2026-12-12T15:30:00Z")
        assertEquals("hoy a las 12:25 · hace 5 min", createdLabel("2026-12-12T15:25:00Z", now, zone))
        assertEquals("hoy a las 12:30 · recién", createdLabel("2026-12-12T15:30:00Z", now, zone))
        assertEquals("hoy a las 10:00 · hace 2 h", createdLabel("2026-12-12T13:00:00Z", now, zone))
        assertEquals("ayer a las 20:00", createdLabel("2026-12-11T23:00:00Z", now, zone))
        assertEquals("el 01/12/2026 a las 09:00", createdLabel("2026-12-01T12:00:00Z", now, zone))
        assertEquals("", createdLabel("sin fecha", now, zone))
        val today = LocalDate.of(2026, 12, 12)
        assertEquals("Hoy", dayLabel(today, today))
        assertEquals("Ayer", dayLabel(today.minusDays(1), today))
        assertEquals("Miércoles 9 de diciembre", dayLabel(LocalDate.of(2026, 12, 9), today))
        assertEquals(LocalDate.of(2026, 12, 11), recordDay("2026-12-12T02:00:00Z", zone))
    }

    @Test fun `la inspeccion nueva parte con la fecha y hora de creacion y con quien la crea`() {
        assertEquals("12/12/2026" to "10:05", eventDefaults("2026-12-12T13:05:00Z", zone))
        val filled = InspectionFormState().withDefaults("2026-12-12T13:05:00Z", " Pixel1 ", zone)
        assertEquals(Triple("12/12/2026", "10:05", listOf("pixel1")), Triple(filled.eventDate, filled.eventTime, filled.inspectors))
        val kept = InspectionFormState(eventDate = "01/12/2026", eventTime = "08:00", inspectors = listOf("pixel2"))
            .withDefaults("2026-12-12T13:05:00Z", "pixel1", zone)
        assertEquals(Triple("01/12/2026", "08:00", listOf("pixel2")), Triple(kept.eventDate, kept.eventTime, kept.inspectors))
        assertEquals(InspectionFormState(), InspectionFormState().withDefaults("sin fecha", " ", zone))
    }

    @Test fun `el calendario y la linea del dia usan valores coherentes`() {
        val millis = pickerMillis("12/12/2026")
        assertEquals(Instant.parse("2026-12-12T00:00:00Z").toEpochMilli(), millis)
        assertEquals(millis, pickerMillis("2026-12-12"))
        assertEquals("12/12/2026", pickerDate(millis!!))
        assertNull(pickerMillis(""))
        assertNull(pickerMillis("31/02/2026"))
        assertEquals(6..20, timelineHours(emptyList(), 10 * 60))
        assertEquals(5..24, timelineHours(listOf(5 * 60 + 30), 23 * 60 + 10))
        assertEquals(0f, timelineFraction(6 * 60, 6..20))
        assertEquals(0.5f, timelineFraction(13 * 60, 6..20))
        assertEquals(1f, timelineFraction(23 * 60, 6..20))
    }

    @Test fun `propone el lugar conocido mas cercano y escribe la distancia`() {
        val (place, meters) = nearestPlace(-20.2301, -70.1514)!!
        assertEquals("Caleta Cavancha" to "Iquique", place.name to place.commune)
        assertTrue(meters < 50)
        assertNull(nearestPlace(-20.0, -69.6))
        assertEquals("150 m", distanceLabel(151.0))
        assertEquals("10 m", distanceLabel(2.0))
        assertEquals("2,3 km", distanceLabel(2_300.0))
    }

    @Test fun `cada especie del catalogo regional tiene su foto y la busqueda ignora tildes`() {
        val rows = File("../backend/src/main/resources/catalog/especies-tarapaca.csv").readLines().drop(1).filter(String::isNotBlank)
        assertEquals(15, rows.size)
        rows.forEach { row ->
            val photo = File("src/main/assets/especies", speciesPhotoFile(row.split(';')[1]))
            assertTrue("Falta ${photo.name}", photo.isFile)
        }
        assertEquals("sardinops-sagax.jpg", speciesPhotoFile(" Sardinops  Sagax "))
        val catalog = listOf(
            species(1, "Jurel", "Trachurus murphyi", "INACTIVA"),
            species(2, "Pejerrey de mar", "Odontesthes regia", "ACTIVA"),
            species(3, "Anchoveta", "Engraulis ringens", "ACTIVA"),
        )
        assertEquals(listOf(3L, 1L, 2L), filterSpecies(catalog, "", false).map { it.id })
        assertEquals(listOf(2L), filterSpecies(catalog, "PEJÉRREY regia", false).map { it.id })
        assertEquals(listOf(3L, 2L), filterSpecies(catalog, "", true).map { it.id })
        assertEquals(emptyList<Long>(), filterSpecies(catalog, "jurel", true).map { it.id })
    }

    @Test fun `la citacion creada desde la inspeccion hereda sus datos`() {
        val request = InspectionRequest(
            documentId = "doc-1", lugar = "Caleta Cavancha", eventDate = "12/12/2026", eventTime = "10:05",
            rut = " 12345678-5 ", latitude = "-20.230088", longitude = "-70.151385",
        )
        val base = JsonObject(mapOf(
            "issuedDate" to JsonPrimitive("2026-12-12"),
            "offender" to JsonObject(mapOf("name" to JsonPrimitive("Infractor de prueba"))),
        ))
        val citation = base.fromInspection(request)
        assertEquals(
            listOf("doc-1", "Caleta Cavancha", "2026-12-12", "10:05", "-20.230088", "-70.151385", "2026-12-12"),
            listOf("inspectionId", "place", "eventDate", "eventTime", "latitude", "longitude", "issuedDate").map(citation::field),
        )
        val offender = citation.getValue("offender").jsonObject
        assertEquals("12345678-5" to "Infractor de prueba", offender.field("rut") to offender.field("name"))
        assertEquals(JsonObject(emptyMap()), JsonObject(emptyMap()).fromInspection(InspectionRequest(eventDate = "mañana")))
    }

    @Test fun `la citacion sin terminar aparece en el inicio con su lugar`() {
        val report = FieldReport(FIELD_CITATION, "doc-2", "CIT-000001", "DEFINITIVO", "BORRADOR", 0, "demo",
            "2026-12-13T13:00:00Z", "2026-12-13T13:00:00Z", JsonObject(mapOf("place" to JsonPrimitive("Los Verdes"))), pending = true)
        val item = report.toInboxItem()
        assertEquals("Los Verdes" to RecordGroup.UNFINISHED, item.lugar to item.group())
    }

    private fun species(id: Long, name: String, scientific: String, veda: String) = CatalogSpeciesEntity(
        id, name, scientific, scientific.lowercase(), "Preocupación Menor", null, null, "ACTIVO", veda, 1, 1,
        "2026-12-01T00:00:00Z", null, null,
    )
}
