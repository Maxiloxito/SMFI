package cl.smfi

import cl.smfi.data.api.AuditEventResponse
import cl.smfi.data.api.AuditPageResponse
import cl.smfi.data.repository.AuditCriteria
import cl.smfi.data.repository.AuditTimeline
import cl.smfi.data.repository.auditIntegrity
import cl.smfi.data.repository.auditEventHash
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditTrailTest {
    @Test
    fun `mezcla pendientes en paginas de cien y consolida el recibo perdido por usuario y dispositivo`() = runBlocking {
        val remote = (120L downTo 1L).map { row(it) }
        val duplicate = row(21L, pending = true)
        val anotherDevice = row(20L, pending = true).copy(deviceId = "otro")
        val new = row(121L, pending = true)
        val timeline = AuditTimeline(listOf(duplicate, anotherDevice, new), false) { page, snapshot ->
            assertEquals(if (page == 1) null else 120L, snapshot)
            AuditPageResponse(remote.drop((page - 1) * 100).take(100), 120, page, 100, 120)
        }
        val first = timeline.page(1)
        val second = timeline.page(2)
        assertEquals(100, first.rows.size)
        assertEquals(22, second.rows.size)
        assertTrue(first.hasNext)
        assertFalse(second.hasNext)
        assertEquals(new, first.rows.first())
        val rows = first.rows + second.rows
        assertEquals(1, rows.count { it.clientEventId == "evento-21" })
        assertEquals(2, rows.count { it.clientEventId == "evento-20" })
    }

    @Test
    fun `valida filtros y permite buscar por fecha local o referencia literal`() {
        val criteria = AuditCriteria(from = "25/11/2026", to = "26/11/2026", objectRef = " INS-%_1 ")
            .normalized()
        assertEquals("INS-%_1", criteria.objectRef)
        assertTrue(criteria.matches(row(1).copy(timestamp = "2026-11-26T12:00:00Z", objectRef = "Doc INS-%_1")))
        assertFalse(criteria.matches(row(1).copy(timestamp = "2026-11-26T12:00:00Z", objectRef = "Doc INS-A_1")))
        assertTrue(runCatching { AuditCriteria(from = "2026-11-26").normalized() }.isFailure)
    }

    @Test
    fun `la edicion de metadatos rompe el sello y el enlace anterior se verifica por separado`() {
        val original = row(1).copy(detailsJson = """{"despues":"cerrado"}""", previousHashMatches = true)
        val sealed = original.copy(hash = auditEventHash(original))
        assertEquals("Hash y enlace verificados", auditIntegrity(sealed))
        assertEquals("Integridad inválida", auditIntegrity(sealed.copy(action = "EDITADO")))
        assertEquals("Integridad inválida", auditIntegrity(sealed.copy(previousHashMatches = false)))
    }

    private fun row(sequence: Long, pending: Boolean = false) = AuditEventResponse(
        id = if (pending) -sequence else sequence, userId = "admin", role = "ADMINISTRADOR",
        action = "INSPECTION_CREATED", module = "INSPECCIONES", objectRef = "INS-1", result = "SUCCESS",
        origin = "OFFLINE", deviceId = "equipo", appVersion = "2.0", timestamp = java.time.Instant.ofEpochSecond(sequence).toString(),
        prevHash = "", clientEventId = "evento-$sequence",
    )
}
