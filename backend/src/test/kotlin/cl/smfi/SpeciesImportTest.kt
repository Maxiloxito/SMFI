package cl.smfi

import cl.smfi.catalog.SpeciesImport
import cl.smfi.catalog.importSpecies
import cl.smfi.inspection.InspectionRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SpeciesImportTest {

    @Test
    fun `importa las especies de Tarapaca una sola vez`() {
        val env = TestEnvironment()
        val issued = env.app.auth.login("admin", TestEnvironment.ADMIN_PASSWORD, "dev-1", "2.0.0", rememberMe = false)
        val context = env.app.auth.authenticate(issued.token)
        val csv = checkNotNull(SpeciesImport::class.java.getResource("/catalog/especies-tarapaca.csv")).readText()

        val first = importSpecies(env.app.species, context, csv)
        assertEquals(15, first.created.size)
        assertEquals(emptyList<String>(), first.existing)

        val second = importSpecies(env.app.species, context, csv)
        assertEquals(emptyList<String>(), second.created)
        assertEquals(first.created, second.existing)
    }

    @Test
    fun `normaliza coordenadas y rechaza pares incompletos o fuera de rango`() {
        assertEquals("-20.214100" to "-70.152400", InspectionRules.coordenadas(" -20.2141 ", "-70.1524"))
        assertEquals(null to null, InspectionRules.coordenadas(null, " "))
        assertNull(InspectionRules.coordenadas("-20.2", null))
        assertNull(InspectionRules.coordenadas("91", "-70.1"))
        assertNull(InspectionRules.coordenadas("-20.2", "-181"))
        assertNull(InspectionRules.coordenadas("NaN", "-70.1"))
    }
}
