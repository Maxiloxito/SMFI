package cl.smfi

import cl.smfi.data.api.ClosureAreaResponse
import cl.smfi.data.api.PendingClosureResponse
import cl.smfi.data.repository.CatalogFilters
import cl.smfi.data.repository.CatalogKind
import cl.smfi.data.repository.CatalogRecord
import cl.smfi.data.repository.CatalogWindow
import cl.smfi.data.repository.catalogBinomialError
import cl.smfi.data.repository.catalogDateText
import cl.smfi.data.repository.catalogInstant
import cl.smfi.data.repository.catalogOverlap
import cl.smfi.ui.CatalogEdit
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CatalogManagementTest {
    @Test
    fun `consulta de vedas requiere un filtro o todas las activas`() {
        val query = CatalogFilters()
        assertNotNull(query.validationError(CatalogKind.CLOSURES))
        assertNull(query.copy(allActive = true).validationError(CatalogKind.CLOSURES))
        assertNull(query.validationError(CatalogKind.SPECIES))
    }

    @Test
    fun `veda programada reemplaza periodo y areas al llegar a su sello`() {
        val closure = closure()
        val before = closure.effective(Instant.parse("2026-03-10T11:59:59Z"))
        assertEquals("ACTIVA", before.status)
        assertEquals(listOf("A"), before.window?.areas?.map { it.code })

        val after = closure.effective(Instant.parse("2026-03-10T12:00:00Z"))
        assertEquals("ACTIVA", after.status)
        assertEquals(listOf("B"), after.window?.areas?.map { it.code })
    }

    @Test
    fun `solape local compara areas futuras y omite la propia veda`() {
        val start = Instant.parse("2026-03-10T12:00:00Z")
        val end = Instant.parse("2026-03-11T00:00:00Z")
        val now = Instant.parse("2026-03-09T12:00:00Z")
        assertNotNull(catalogOverlap(listOf(closure()), 4, listOf("B"), start, end, null, now))
        assertNull(catalogOverlap(listOf(closure()), 4, listOf("A"), start, end, null, start))
        assertNull(catalogOverlap(listOf(closure()), 4, listOf("B"), start, end, 9, now))
    }

    @Test
    fun `fechas de veda se leen en hora de Chile y el termino cubre el dia completo`() {
        val chile = ZoneId.of("America/Santiago")
        assertEquals(Instant.parse("2026-12-10T03:00:00Z"), catalogInstant("10/12/2026", zone = chile))
        assertEquals(Instant.parse("2027-02-01T02:59:59Z"), catalogInstant("31/01/2027", endOfDay = true, zone = chile))
        assertEquals(Instant.parse("2026-12-10T11:30:00Z"), catalogInstant("10/12/2026 08:30", endOfDay = true, zone = chile))
        assertEquals(Instant.parse("2026-12-10T03:00:00Z"), catalogInstant("2026-12-10", zone = chile))
        assertEquals(Instant.parse("2026-12-10T00:00:00Z"), catalogInstant("2026-12-10T00:00:00Z", endOfDay = true, zone = chile))
        assertNull(catalogInstant("31/02/2027", zone = chile))
        assertEquals("10/12/2026", catalogDateText("2026-12-10T03:00:00Z", zone = chile))
        assertEquals("31/01/2027", catalogDateText("2027-02-01T02:59:59Z", endOfDay = true, zone = chile))
        assertEquals("09/12/2026 21:00", catalogDateText("2026-12-10T00:00:00Z", zone = chile))
        assertEquals("09/12/2026 21:00:30", catalogDateText("2026-12-10T00:00:30Z", zone = chile))
        assertEquals(Instant.parse("2026-12-10T00:00:30Z"), catalogInstant("09/12/2026 21:00:30", zone = chile))
        assertEquals("sin fecha", catalogDateText("sin fecha", zone = chile))
        assertEquals("La fecha de término debe ser igual o posterior al inicio.",
            CatalogFilters(from = "01/02/2027", to = "31/01/2027").validationError(CatalogKind.CLOSURES))
        assertNull(CatalogFilters(from = "31/01/2027", to = "31/01/2027").validationError(CatalogKind.CLOSURES))
    }

    @Test
    fun `formulario de veda envia instantes y vuelve a mostrar las mismas fechas`() {
        val areas = mapOf("A" to "Zona A")
        val edit = CatalogEdit(CatalogKind.CLOSURES, speciesId = 4, startsAt = "10/12/2026", endsAt = "31/01/2027", areaCodes = setOf("A"))
        assertNull(edit.validationError(areas))
        val payload = edit.payload()
        val start = payload.getValue("startsAt").jsonPrimitive.content
        val end = payload.getValue("endsAt").jsonPrimitive.content
        assertEquals(catalogInstant("10/12/2026").toString(), start)
        assertEquals(catalogInstant("31/01/2027", endOfDay = true).toString(), end)
        val saved = CatalogRecord(CatalogKind.CLOSURES, 9, 4, "Merluza", "Merluccius gayi", "ACTIVA", 2,
            window = CatalogWindow(start, end, listOf(ClosureAreaResponse("A", "Zona A", "REGION"))))
        val again = CatalogEdit.from(saved)
        assertEquals("10/12/2026", again.startsAt)
        assertEquals("31/01/2027", again.endsAt)
        assertEquals(emptyList<String>(), again.summary(areas))
        assertEquals("Ingresa las fechas como DD/MM/AAAA, con hora opcional HH:MM.",
            edit.copy(endsAt = "2027/01/31").validationError(areas))
    }

    @Test
    fun `binomial exige capitalizacion y excluye sufijos`() {
        assertNull(catalogBinomialError("  Merluccius   gayi  "))
        assertNotNull(catalogBinomialError("merluccius gayi"))
        assertNotNull(catalogBinomialError("Merluccius gayi 2"))
        assertNotNull(catalogBinomialError("Merluccius g-ayi"))
    }

    private fun closure() = CatalogRecord(
        kind = CatalogKind.CLOSURES, id = 9, speciesId = 4, commonName = "Merluza",
        scientificName = "Merluccius gayi", status = "ACTIVA", version = 2,
        window = CatalogWindow("2026-03-01T00:00:00Z", "2026-03-20T00:00:00Z", listOf(ClosureAreaResponse("A", "Zona A", "REGION"))),
        pending = PendingClosureResponse(
            startsAt = "2026-03-10T12:00:00Z", endsAt = "2026-03-22T00:00:00Z",
            version = 2, inForce = false, areas = listOf(ClosureAreaResponse("B", "Zona B", "REGION")),
        ),
    )
}
