package cl.smfi

import cl.smfi.data.decodeSignature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportSignaturesTest {
    @Test
    fun `conserva orden puntos extremos y trazos separados`() {
        assertEquals(
            listOf(listOf(0f to 12f, 1000f to 21f), listOf(120f to 1000f)),
            decodeSignature("0,12;1000,21|120,1000"),
        )
    }

    @Test
    fun `el formato invalido se conserva sin interpretar como trazos`() {
        for (signature in listOf("firma registrada", "1001,10", "0,12;", "0,12||1,2", "NaN,20", "-1,20")) {
            assertTrue(signature, decodeSignature(signature).isEmpty())
        }
    }

    @Test
    fun `una firma remota queda acotada aun usando coordenadas cortas`() {
        assertTrue(decodeSignature(List(1001) { "1,0" }.joinToString(";")).isEmpty())
    }
}
