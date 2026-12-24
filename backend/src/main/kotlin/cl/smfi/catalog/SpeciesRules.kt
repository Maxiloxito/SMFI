package cl.smfi.catalog

import java.text.Normalizer

object SpeciesRules {

    const val ACTIVE = "ACTIVA"
    const val ARCHIVED = "ARCHIVADA"
    const val SIN_VEDA = "SIN_VEDA"

    val categories: List<String> = listOf(
        "Extinta",
        "Extinta en Estado Silvestre",
        "En Peligro Crítico",
        "En Peligro",
        "Vulnerable",
        "Casi Amenazada",
        "Preocupación Menor",
        "Datos Insuficientes",
        "No Evaluada",
    )

    val families: List<String> = listOf(
        "Atherinopsidae", "Cancridae", "Carangidae", "Centrolophidae", "Clupeidae", "Coryphaenidae", "Engraulidae",
        "Gadidae", "Haemulidae", "Haliotidae", "Loliginidae", "Merlucciidae", "Mugilidae", "Ophidiidae",
        "Paralichthyidae", "Pectinidae", "Percichthyidae", "Salmonidae", "Sciaenidae", "Scombridae", "Serranidae",
    )

    val vedaStatuses: List<String> = listOf("ACTIVA", "PROGRAMADA", "EXPIRADA", ARCHIVED)

    fun canonical(name: String): String = name.trim().replace(Regex("\\s+"), " ")

    fun normalize(name: String): String =
        Normalizer.normalize(canonical(name), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()

    fun binomialError(name: String): String? {
        val words = canonical(name).split(" ")
        if (words.size != 2 || words.any { it.isEmpty() }) {
            return "El nombre científico debe tener exactamente dos palabras en formato binomial (\"Género especie\")."
        }
        val genus = words[0]
        val epithet = words[1]
        if (!Regex("^\\p{Lu}\\p{Ll}+$").matches(genus)) {
            return "El género debe comenzar con mayúscula y continuar en minúsculas, sin números ni símbolos."
        }
        if (!Regex("^\\p{Ll}+$").matches(epithet)) {
            return "El epíteto específico debe escribirse en minúsculas, sin números ni símbolos."
        }
        return null
    }

    fun category(value: String): String? = categories.firstOrNull { it.equals(value.trim(), ignoreCase = true) }

    fun family(value: String): String? = families.firstOrNull { it.equals(value.trim(), ignoreCase = true) }
}