package cl.smfi

import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.repository.fieldStatusAfterReceipt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class CitationSyncStatusTest {
    @Test fun `sellado aplica estado legal y las siguientes ediciones conservan ese estado`() {
        assertEquals("PENDIENTE", fieldStatusAfterReceipt(FIELD_CITATION, "CLOSE", "CERRADA", data("{}"), false))
        assertEquals("CUMPLIDA", fieldStatusAfterReceipt(FIELD_CITATION, "UPDATE", "CERRADA", data("""{"status":"CUMPLIDA"}"""), false))
        assertEquals("ARCHIVADA", fieldStatusAfterReceipt(FIELD_CITATION, "DELETE", "ARCHIVADA", data("""{"archive":true}"""), false))
        assertEquals("SINCRONIZADO", fieldStatusAfterReceipt(FIELD_CAPTURE, "CLOSE", "CERRADA", data("{}"), false))
    }

    @Test fun `alta seguida de cierre conserva listo para sincronizar hasta el sello`() {
        assertEquals("CERRADA", fieldStatusAfterReceipt(FIELD_CITATION, "CREATE", "CERRADA", data("{}"), true))
        assertEquals("BORRADOR", fieldStatusAfterReceipt(FIELD_CITATION, "CREATE", "LISTO_PARA_SINCRONIZAR", data("{}"), false))
    }

    private fun data(raw: String): JsonObject = Json.decodeFromString(raw)
}
