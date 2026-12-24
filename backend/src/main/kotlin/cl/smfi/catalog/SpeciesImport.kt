package cl.smfi.catalog

import cl.smfi.auth.AuthContext
import cl.smfi.error.ApiException
import cl.smfi.error.ErrorCode

data class SpeciesImport(val created: List<String>, val existing: List<String>)

fun importSpecies(service: SpeciesService, context: AuthContext, csv: String): SpeciesImport {
    val created = mutableListOf<String>()
    val existing = mutableListOf<String>()
    csv.lineSequence().drop(1).map(String::trim).filter(String::isNotEmpty).forEach { line ->
        val cells = line.split(';').map(String::trim)
        require(cells.size >= 4) { "Fila incompleta: $line" }
        val input = SpeciesInput(cells[0], cells[1], cells[2], cells[3], cells.getOrNull(4))
        try {
            service.create(context, input)
            created += input.scientificName
        } catch (e: ApiException) {
            if (e.code != ErrorCode.SPECIES_DUPLICATE) throw e
            existing += input.scientificName
        }
    }
    return SpeciesImport(created, existing)
}
