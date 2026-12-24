package cl.smfi

import cl.smfi.cometido.CometidoRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalTime

class CometidoRulesTest {

    @Test
    fun `tipos de cometido validos`() {
        CometidoRules.cometidoTypes.forEach { t ->
            assertTrue(CometidoRules.isValidCometidoType(t), "tipo válido: $t")
            assertTrue(CometidoRules.isValidCometidoType(t.lowercase()), "case-insensitive: $t")
        }
        assertFalse(CometidoRules.isValidCometidoType("INVALIDO"))
        assertFalse(CometidoRules.isValidCometidoType(""))
    }

    @Test
    fun `tipos de viatico validos`() {
        CometidoRules.viaticTypes.forEach { t ->
            assertTrue(CometidoRules.isValidViaticType(t))
        }
        assertTrue(CometidoRules.isValidViaticType(null), "null es válido (opcional)")
        assertFalse(CometidoRules.isValidViaticType("INVALIDO"))
    }

    @Test
    fun `tipos de horas extras validos`() {
        CometidoRules.overtimeTypes.forEach { t ->
            assertTrue(CometidoRules.isValidOvertimeType(t))
        }
        assertTrue(CometidoRules.isValidOvertimeType(null), "null es válido (opcional)")
        assertFalse(CometidoRules.isValidOvertimeType("INVALIDO"))
    }

    @Test
    fun `estados almacenados validos`() {
        CometidoRules.storedStatuses.forEach { s ->
            assertTrue(CometidoRules.isValidStatus(s))
        }
        assertFalse(CometidoRules.isValidStatus("INVALIDO"))
    }

    @Test
    fun `normaliza fecha ISO y ddMMyyyy`() {
        assertEquals("2026-01-15", CometidoRules.normalizarFecha("2026-01-15"))
        assertEquals("2026-03-05", CometidoRules.normalizarFecha("05/03/2026"))
        assertNull(CometidoRules.normalizarFecha("31/02/2026"))
        assertNull(CometidoRules.normalizarFecha("no-fecha"))
        assertNull(CometidoRules.normalizarFecha(""))
    }

    @Test
    fun `normaliza hora HHmm y Hmm trunca segundos`() {
        assertEquals("08:00", CometidoRules.normalizarHora("08:00"))
        assertEquals("08:00", CometidoRules.normalizarHora("8:00"))
        assertEquals("23:59", CometidoRules.normalizarHora("23:59"))
        assertEquals("14:30", CometidoRules.normalizarHora("14:30:45"))
        assertNull(CometidoRules.normalizarHora("25:00"))
        assertNull(CometidoRules.normalizarHora("12:60"))
        assertNull(CometidoRules.normalizarHora("no-hora"))
    }

    @Test
    fun `valida horario termino posterior a inicio`() {
        assertTrue(CometidoRules.validarHorario("08:00", "14:00"))
        assertTrue(CometidoRules.validarHorario("23:00", "23:59"))
        assertFalse(CometidoRules.validarHorario("10:00", "09:00"))
        assertFalse(CometidoRules.validarHorario("10:00", "10:00"))
        assertFalse(CometidoRules.validarHorario("invalido", "14:00"))
    }

    @Test
    fun `valida kilometraje final mayor o igual a inicial`() {
        assertTrue(CometidoRules.validarKilometraje(1000, 1150))
        assertTrue(CometidoRules.validarKilometraje(1000, 1000))
        assertFalse(CometidoRules.validarKilometraje(1000, 500))
    }

    @Test
    fun `normaliza patente a mayusculas sin espacios`() {
        assertEquals("AA1111", CometidoRules.normalizarPatente("aa1111"))
        assertEquals("AA1111", CometidoRules.normalizarPatente("AA 11 11"))
        assertEquals("ABC1234", CometidoRules.normalizarPatente("  abc 1234  "))
    }

    @Test
    fun `normaliza RUT chileno con digito verificador`() {
        assertEquals("12345678-5", CometidoRules.normalizarRut("12.345.678-5"))
        assertEquals("12345678-5", CometidoRules.normalizarRut("12345678-5"))
        assertEquals("8888888-K", CometidoRules.normalizarRut("8.888.888-K"))
        assertEquals("8888888-K", CometidoRules.normalizarRut("8888888-K"))
        assertNull(CometidoRules.normalizarRut("12.345.678-4"))
        assertNull(CometidoRules.normalizarRut("12345678"))
        assertNull(CometidoRules.normalizarRut(null))
        assertNull(CometidoRules.normalizarRut(""))
    }

    @Test
    fun `valida longitud de observaciones y motivo`() {
        assertTrue(CometidoRules.validarObservaciones("x".repeat(2000)))
        assertFalse(CometidoRules.validarObservaciones("x".repeat(2001)))
        assertTrue(CometidoRules.validarObservaciones(null))

        assertTrue(CometidoRules.validarMotivo("x".repeat(500)))
        assertFalse(CometidoRules.validarMotivo("x".repeat(501)))
    }

    @Test
    fun `normaliza marca de tiempo ISO-8601 a UTC ancho fijo`() {
        val now = CometidoRules.normalizarMarcaTiempo("2026-01-15T12:00:00Z")
        assertNotNull(now)
        assertTrue(now!!.endsWith("Z"))

        val withOffset = CometidoRules.normalizarMarcaTiempo("2026-01-15T12:00:00+00:00")
        assertNotNull(withOffset)
        assertTrue(withOffset!!.endsWith("Z"))

        assertNull(CometidoRules.normalizarMarcaTiempo("no-timestamp"))
    }
}