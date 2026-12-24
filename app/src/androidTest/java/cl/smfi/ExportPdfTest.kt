package cl.smfi

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import cl.smfi.data.export.ExportRecord
import cl.smfi.data.export.ExportType
import cl.smfi.data.export.writeExportPdf
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportPdfTest {
    @Test
    fun pdfDeDocumentoAnuladoConFirmaContinuaEnOtraPagina() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File.createTempFile("reporte", ".pdf", context.cacheDir)
        try {
            val record = ExportRecord(
                documentId = "d40eec60-a607-4dd0-b223-f1b612a7db5e",
                folio = "COM-001",
                folioStatus = "EMITIDO",
                status = "ANULADO",
                version = 2,
                fields = mapOf("observations" to ("Trazabilidad de la fiscalización en terreno.\n".repeat(80))),
                signatures = mapOf("Responsable" to "0,0;500,700;1000,1000"),
            )
            file.outputStream().use {
                writeExportPdf(ExportType.COMETIDO, listOf(record), "26/11/2026", partial = true, it)
            }

            val renderer = PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
            try {
                assertTrue(renderer.pageCount >= 3)
            } finally {
                renderer.close()
            }
        } finally {
            file.delete()
        }
    }
}
