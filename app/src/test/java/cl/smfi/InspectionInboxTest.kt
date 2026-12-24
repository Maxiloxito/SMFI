package cl.smfi

import cl.smfi.data.repository.InspectionFilters
import cl.smfi.data.repository.InspectionInboxItem
import cl.smfi.data.repository.inspectionInbox
import cl.smfi.data.repository.inspectionChanges
import cl.smfi.data.api.InspectionRequest
import org.junit.Assert.assertEquals
import org.junit.Test

class InspectionInboxTest {
    private val server = InspectionInboxItem(
        documentId = "abc-de", folio = "INS-000001", documentType = "INSPECCION",
        status = "SINCRONIZADO", lugar = "Caleta", unit = "Lancha", eventDate = "2026-11-20",
        observations = "Red", speciesIds = listOf(4), createdAt = "2026-11-20T10:00:00Z",
        updatedAt = "2026-11-20T10:00:01Z", serverId = 1,
    )

    @Test fun `la edicion local reemplaza por documento antes de filtrar`() {
        val local = server.copy(lugar = "Puerto", observations = "Cambio pendiente", draftId = 2)
        assertEquals(emptyList<InspectionInboxItem>(), inspectionInbox(listOf(server), listOf(local), InspectionFilters(q = "Caleta")))
        assertEquals(listOf(local), inspectionInbox(listOf(server), listOf(local), InspectionFilters(q = "pendiente")))
        assertEquals(listOf(local), inspectionInbox(listOf(server), listOf(local), InspectionFilters(q = "ABC-DE")))
    }

    @Test fun `filtra por especie y fecha y ordena instantes con distinta precision`() {
        val seconds = server.copy(documentId = "later", updatedAt = "2026-11-20T10:00:01.100Z")
        val wrongSpecies = server.copy(documentId = "species", speciesIds = listOf(1))
        val filters = InspectionFilters(speciesId = 4, from = "2026-11-20", to = "2026-11-20", unit = "lan")
        assertEquals(listOf(seconds, server), inspectionInbox(listOf(server, seconds, wrongSpecies), emptyList(), filters))
    }

    @Test fun `el diff identifica cambios criticos e ignora folio y orden de especies`() {
        val before = InspectionRequest(folio = "PROV-1", speciesIds = listOf(4, 2), eventDate = "2026-11-20")
        val after = before.copy(folio = "INS-1", speciesIds = listOf(2, 4), eventDate = "21/11/2026", observations = "Red")
        val changes = inspectionChanges(before, after)
        assertEquals(listOf("Fecha del hecho", "Observaciones"), changes.map { it.field })
        assertEquals(listOf(true, false), changes.map { it.critical })
    }
}
