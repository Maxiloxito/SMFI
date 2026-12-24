package cl.smfi

import cl.smfi.data.export.ExportRecord
import cl.smfi.data.export.ExportTable
import cl.smfi.data.export.PeriodReportType
import cl.smfi.data.export.TabularExport
import cl.smfi.data.export.buildPeriodReport
import cl.smfi.data.export.periodCriteria
import cl.smfi.data.export.writeTableCsv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class PeriodReportTest {
    @Test
    fun `los filtros usan la edición local y no duplican el documento`() {
        val official = listOf(
            record("a", "2026-10-03", "Muelle", listOf("ana")),
            record("b", "2026-10-03", "Caleta", listOf("ben")),
            record("c", "2026-10-05", "Caleta", listOf("ben"), status = "ANULADO"),
        )
        val local = listOf(
            record("a", "2026-10-08", "Muelle", listOf("ana"), pending = true),
            record("b", "2026-10-04", "Muelle", listOf("ana", "ana"), pending = true),
            record("d", "2026-10-03", "Puerto", listOf("ana"), pending = true),
            record("c", "2026-10-04", "Muelle", listOf("ana"), pending = true),
        )
        val criteria = periodCriteria("03/10/2026", "2026-10-07", "ana", null)
        val report = buildPeriodReport(PeriodReportType.INSPECTORS, criteria, official, local)
        assertEquals(2, report.count)
        assertEquals(listOf(listOf("ana", "2")), report.sections.first().rows)
        assertEquals(listOf(
            listOf("03/10/2026", "Puerto", "PROV-d", "PROVISIONAL"),
            listOf("04/10/2026", "Muelle", "INS-b", ""),
        ), report.sections[1].rows)
    }

    @Test
    fun `el porcentaje usa las inspecciones del periodo y agrupa por ID de especie`() {
        val official = listOf(
            record("a", "2026-10-03", "Muelle", listOf("ana"), species = mapOf(1L to "Anchoveta", 2L to "Jurel")),
            record("b", "2026-10-05", "Muelle", listOf("ana", "ben"), species = mapOf(1L to "Anchoveta antigua")),
            record("c", "2026-10-07", "Muelle", listOf("ana")),
            record("d", "2026-10-05", "Caleta", listOf("ana"), species = mapOf(2L to "Jurel")),
        )
        val criteria = periodCriteria("2026-10-03", "2026-10-07", "ANA", "Muelle")
        val report = buildPeriodReport(PeriodReportType.SPECIES, criteria, official, emptyList())
        assertEquals(3, report.count)
        assertEquals(listOf("2", "1"), report.sections.first().rows.map { it[1] })
        assertEquals(listOf("66,67", "33,33"), report.sections.first().rows.map { it[2] })
        assertEquals("03/10/2026", report.filters["Desde"])
        assertEquals(listOf(2, 1), report.bars.map { it.second })
    }

    @Test
    fun `el rango es obligatorio y rechaza fechas invalidas o invertidas`() {
        assertThrows(IllegalStateException::class.java) { periodCriteria("", "2026-10-07", null, null) }
        assertThrows(IllegalStateException::class.java) { periodCriteria("31/02/2026", "2026-10-07", null, null) }
        assertThrows(IllegalStateException::class.java) { periodCriteria("2026-10-08", "2026-10-07", null, null) }
    }

    @Test
    fun `el CSV parcial incluye filtros totales y tabla escapada`() {
        val report = TabularExport("REPORTE-ESPECIES", "Especies más inspeccionadas", mapOf("Lugar" to "Muelle, sur"),
            listOf(ExportTable(listOf("Especie", "Total"), listOf(listOf("=1+1", "2")))), count = 3)
        val output = ByteArrayOutputStream()
        writeTableCsv(report, partial = true, output)
        val csv = output.toString("UTF-8")
        assertTrue("Origen,Parcial (sin conexión)" in csv)
        assertTrue("Lugar,\"Muelle, sur\"" in csv)
        assertTrue("Total,3" in csv)
        assertTrue("Especie,Total\r\n'=1+1,2" in csv)
    }

    private fun record(
        id: String, date: String, place: String, inspectors: List<String>, pending: Boolean = false,
        status: String = "SINCRONIZADO", species: Map<Long, String> = emptyMap(),
    ): ExportRecord = ExportRecord(
        id, if (pending) "PROV-$id" else "INS-$id", if (pending) "PROVISIONAL" else "EMITIDO", status, 2, pending,
        fields = mapOf("eventDate" to date, "lugar" to place), inspectorUsernames = inspectors, inspectedSpecies = species,
    )
}
