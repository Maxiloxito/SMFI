package cl.smfi

import cl.smfi.data.db.PendingQueueRow
import cl.smfi.data.repository.InspectionFilters
import cl.smfi.data.repository.InspectionInboxItem
import cl.smfi.data.repository.PendingSummary
import cl.smfi.ui.inboxExport
import cl.smfi.ui.pendingLines
import org.junit.Assert.assertEquals
import org.junit.Test

class MissingRequirementsTest {
    @Test fun `la lista exportada lleva los filtros aplicados y una fila por documento`() {
        val rows = listOf(
            InspectionInboxItem("a", "INS-000051", "INSPECCION", "SINCRONIZADO", "Caleta Cavancha", "Bote", "2026-12-01",
                createdAt = "2026-12-01T21:28:00Z", updatedAt = "2026-12-01T21:31:00Z"),
            InspectionInboxItem("b", "CMT-000202", "COMETIDO", "BORRADOR", "", "", "2026-12-01",
                createdAt = "2026-12-02T02:10:00Z", updatedAt = "2026-12-02T02:22:00Z", local = true),
        )
        val report = inboxExport(InspectionFilters(status = "SINCRONIZADO", from = "2026-12-01", speciesId = 7), rows, mapOf(7L to "Jurel"))
        assertEquals("BANDEJA", report.code)
        assertEquals(2, report.count)
        assertEquals(mapOf("Estado" to "Sincronizado", "Desde" to "01/12/2026", "Especie" to "Jurel",
            "Orden" to "Última modificación · Descendente"), report.filters)
        val table = report.sections.single()
        assertEquals(listOf("Inspección", "INS-000051", "Sincronizado"), table.rows[0].take(3))
        assertEquals("En este equipo", table.rows[1].last())
        assertEquals(table.columns.size, table.rows[0].size)
    }

    @Test fun `el cierre de sesion resume los pendientes por tipo`() {
        val summary = PendingSummary(listOf(
            PendingQueueRow("INSPECCION", "a", "PENDIENTE"), PendingQueueRow("INSPECCION", "a", "PENDIENTE"),
            PendingQueueRow("INSPECCION", "b", "CONFLICTO"), PendingQueueRow("COMETIDO", "c", "ERROR"),
        ), photos = 3)
        assertEquals(listOf(
            "Informes de Cometido · 1 (1 con error o conflicto)",
            "Informes de inspección · 2 (1 con error o conflicto)",
            "Fotos por enviar · 3",
        ), pendingLines(summary))
    }
}
