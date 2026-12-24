package cl.smfi

import cl.smfi.data.export.ExportRecord
import cl.smfi.data.export.ExportType
import cl.smfi.data.export.columnWidths
import cl.smfi.data.export.mergeExportRecords
import cl.smfi.data.export.writeExportCsv
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportReportTest {
    @Test
    fun `las columnas del pdf respetan la palabra mas larga y reparten el ancho`() {
        fun widths(minimum: List<Float>, natural: List<Float>, total: Float) = columnWidths(minimum, natural, total).toFloatArray()
        assertArrayEquals(floatArrayOf(46.8f, 223.2f, 30f), widths(listOf(40f, 60f, 30f), listOf(50f, 300f, 30f), 300f), 0.01f)
        assertArrayEquals(floatArrayOf(95f, 105f), widths(listOf(20f, 30f), listOf(50f, 60f), 200f), 0.01f)
        assertArrayEquals(floatArrayOf(150f, 150f), widths(listOf(200f, 200f), listOf(400f, 400f), 300f), 0.01f)
        assertArrayEquals(floatArrayOf(20f, 140f, 40f), widths(listOf(20f, 300f, 40f), listOf(20f, 300f, 40f), 200f), 0.01f)
        assertArrayEquals(floatArrayOf(150f, 150f), widths(listOf(50f, 50f), listOf(50f, 50f), 300f), 0.01f)
    }

    @Test
    fun `mezcla paginas oficiales con pendientes sin duplicar registros`() {
        val official = listOf(record("a", "INS-1"), record("b", "INS-2"), record("c", "INS-3", status = "ANULADO"))
        val drafts = listOf(
            record("a", "PROV-a", pending = true, observation = "Editado sin red"),
            record("b", "PROV-b", observation = "Copia local antigua"),
            record("c", "PROV-c", pending = true),
            record("d", "PROV-d", pending = true),
            record("e", "INS-5"),
        )

        val online = mergeExportRecords(official, drafts).associateBy { it.documentId }
        assertEquals(setOf("a", "b", "c", "d"), online.keys)
        assertEquals("Editado sin red", online.getValue("a").fields["observations"])
        assertEquals("INS-1", online.getValue("a").folio)
        assertEquals("", online.getValue("b").fields["observations"])
        assertEquals("ANULADO", online.getValue("c").status)
        assertEquals("PROVISIONAL", online.getValue("d").mark)
        assertEquals(5, mergeExportRecords(null, drafts).size)
    }

    @Test
    fun `CSV UTF 8 escapa caracteres preserva folios y neutraliza formulas`() {
        val output = ByteArrayOutputStream()
        val row = record("a", "PROV-a", observation = "=SUMA(1,2)\nInformación \"válida\"")
        writeExportCsv(ExportType.INSPECTION, listOf(row), output)

        val csv = output.toString("UTF-8")
        assertTrue(csv.startsWith("ID,Folio,Estado del folio,Estado,Marca"))
        assertTrue(csv.contains("\r\na,PROV-a,PROVISIONAL,BORRADOR,PROVISIONAL,"))
        assertTrue(csv.contains("\"'=SUMA(1,2)\nInformación \"\"válida\"\"\""))
        assertEquals(2, csv.windowed(2).count { it == "\r\n" })
    }

    private fun record(
        id: String,
        folio: String,
        status: String = "BORRADOR",
        pending: Boolean = false,
        observation: String = "",
    ) = ExportRecord(
        documentId = id,
        folio = folio,
        folioStatus = if (folio.startsWith("PROV-")) "PROVISIONAL" else "EMITIDO",
        status = status,
        version = 1,
        pending = pending,
        fields = mapOf("observations" to observation),
    )
}
