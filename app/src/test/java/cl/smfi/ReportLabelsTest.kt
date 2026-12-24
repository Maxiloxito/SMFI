package cl.smfi

import cl.smfi.data.export.exportValue
import cl.smfi.data.repository.FieldReportError
import cl.smfi.ui.auditActionLabel
import cl.smfi.ui.auditUtc
import cl.smfi.ui.fieldErrorSummary
import cl.smfi.ui.historyActionLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class ReportLabelsTest {
    @Test fun `el historial muestra acciones legibles`() {
        assertEquals("Borrador creado", historyActionLabel("COMETIDO_CREAR_BORRADOR"))
        assertEquals("Foto agregada", historyActionLabel("COMETIDO_EVIDENCIA_AGREGAR"))
        assertEquals("Documento creado", historyActionLabel("DESEMBARQUE_CREAR"))
        assertEquals("Visto bueno", historyActionLabel("COMETIDO_FIRMA_VOBO"))
        assertEquals("Accion nueva", historyActionLabel("ACCION_NUEVA"))
    }

    @Test fun `la auditoria muestra acciones legibles y la hora en UTC`() {
        assertEquals("Citación anulada o archivada", auditActionLabel("CITACION_DELETE"))
        assertEquals("Documento creado", auditActionLabel("CITACION_CREATE"))
        assertEquals("Foto agregada", auditActionLabel("CITACION_EVIDENCIA_AGREGADA"))
        assertEquals("Inicio de sesión", auditActionLabel("LOGIN"))
        assertEquals("ACCION_NUEVA", auditActionLabel("ACCION_NUEVA"))
        assertEquals("05/12/2026 21:28:13", auditUtc("2026-12-05T21:28:13.928Z"))
        assertEquals("sin fecha", auditUtc("sin fecha"))
    }

    @Test fun `el resumen de errores enumera los campos y acorta listas largas`() {
        assertEquals("Planta. Completa este campo.", fieldErrorSummary(listOf(FieldReportError("Planta", "Completa este campo."))))
        val many = fieldErrorSummary((1..7).map { FieldReportError("Campo $it", "Falta") })
        assertTrue(many.startsWith("Revisa 7 campos:\n• Campo 1: Falta"))
        assertTrue(many.endsWith("• y 2 más, marcados en el formulario."))
    }

    @Test fun `el pdf muestra nombres y fechas legibles`() {
        assertEquals("Iquique", exportValue("comuna", "IQUIQUE"))
        assertEquals("Caleta", exportValue("placeType", "CALETA"))
        assertEquals("Veda", exportValue("adminMeasure", "VEDA"))
        assertEquals("Fiscalización extractiva", exportValue("cometidoType", "FISCALIZACION_EXTRACTIVA"))
        assertEquals("01/12/2026", exportValue("eventDate", "2026-12-01"))
        val instant = "2026-12-01T21:28:13.928Z"
        assertEquals(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(instant)),
            exportValue("createdAt", instant))
        assertEquals("texto libre", exportValue("observations", "texto libre"))
    }
}
