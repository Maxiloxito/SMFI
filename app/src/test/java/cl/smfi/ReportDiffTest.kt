package cl.smfi

import cl.smfi.ui.reportDiffLines
import cl.smfi.ui.reportDiffValue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class ReportDiffTest {
    @Test fun `el resumen de cambios muestra nombres legibles y oculta identificadores`() {
        assertEquals("Fiscalización extractiva", reportDiffValue("cometidoType", JsonPrimitive("FISCALIZACION_EXTRACTIVA")))
        assertEquals("Artesanal", reportDiffValue("vesselType", JsonPrimitive("ARTESANAL")))
        assertEquals("Descarga normal", reportDiffValue("operationType", JsonPrimitive("NORMAL")))
        assertEquals("seleccionado", reportDiffValue("sourceDocumentId", JsonPrimitive("d251a3b8-9c7d-4e0d-b24c-1abe238a3c04")))
        assertEquals("1 registro", reportDiffValue("participants", JsonArray(listOf(buildJsonObject { put("rut", "22222222-2") }))))
        assertEquals("—", reportDiffValue("observations", null))
        assertEquals("—", reportDiffValue("observations", JsonNull))
        assertEquals("08:00", reportDiffValue("startTime", JsonPrimitive("08:00")))
        assertEquals("En veda", reportDiffValue("regulatoryStatus", JsonPrimitive("EN_VEDA")))
    }

    @Test fun `el historial de citaciones usa sus nombres y detalla los datos de cada persona`() {
        fun edit(before: String, after: String) = buildJsonObject { put("before", before); put("after", after) }
        val diff = buildJsonObject {
            put("place", edit("Caleta Riquelme", "Muelle Prat"))
            put("eventTime", edit("08:00", "09:30"))
            put("sendOffender", buildJsonObject { put("before", false); put("after", true) })
            put("offender", buildJsonObject {
                put("before", buildJsonObject { put("name", "Ana Pérez"); put("email", "ana@correo.cl") })
                put("after", buildJsonObject { put("name", "Ana Pérez"); put("email", "ana.perez@correo.cl") })
            })
            put("signatureOffender", buildJsonObject { put("before", JsonNull); put("after", "firma") })
            put("officerSignature", buildJsonObject { put("before", JsonNull); put("after", "firma") })
            put("signatureCapturedAt", edit("", "2026-12-05T10:00:00Z"))
            put("vehicles", buildJsonObject { put("before", JsonNull); put("after", JsonArray(emptyList())) })
        }
        assertEquals(listOf(
            "Lugar de infracción · Caleta Riquelme → Muelle Prat",
            "Hora de infracción · 08:00 → 09:30",
            "Enviar también al infractor · No → Sí",
            "Correo del infractor · ana@correo.cl → ana.perez@correo.cl",
            "Firmas o negativa actualizadas",
        ), reportDiffLines(diff, citation = true))
        assertEquals("Hora · 08:00 → 09:30", reportDiffLines(diff, citation = false)[1])
    }
}
