package cl.smfi.ui

import cl.smfi.data.export.exportValue
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import cl.smfi.data.api.field
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.repository.vesselKey
import kotlinx.serialization.json.JsonObject

@Composable
internal fun CaptureFields(
    data: JsonObject, editable: Boolean, species: Map<String, String>, areas: Map<String, String>,
    sites: List<JsonObject>, vessels: List<JsonObject>, sources: Map<String, String>, speciesRows: List<CatalogSpeciesEntity>,
    onChange: (JsonObject) -> Unit,
) {
    if (editable) {
        if (vessels.isNotEmpty()) {
            ReportChoice("Embarcación registrada", vesselKey(data.field("vesselName"), data.field("registrationNumber"))
                .takeIf { key -> vessels.any { it.field("key") == key } }.orEmpty(),
                vessels.take(60).associate { it.field("key") to listOf(it.field("name"), it.field("registration"))
                    .filter(String::isNotBlank).joinToString(" · ") }) { key ->
                vessels.firstOrNull { it.field("key") == key }?.let {
                    onChange(data.withField("vesselName", it.field("name")).withField("registrationNumber", it.field("registration")))
                }
            }
        }
        val options = sites.filter { it.field("landingPlace").isNotBlank() }.associateBy { it.field("landingPlace") }
        ReportChoice("Puerto de desembarque", data.field("landingPlace"), options.keys.associateWith { it }) { name ->
            onChange(data.withField("landingPlace", name).withField("areaCode", options[name]?.field("areaCode").orEmpty()))
        }
        ReportChoice("Área", data.field("areaCode"), areas) { onChange(data.withField("areaCode", it)) }
        PlaceLocation(data.field("latitude"), data.field("longitude"), editable = true) { latitude, longitude ->
            onChange(data.withField("latitude", coordinate(latitude)).withField("longitude", coordinate(longitude)))
        }
        SpeciesField("Especie del catálogo", data.field("speciesId"), speciesRows, editable = true,
            fallback = species[data.field("speciesId")].orEmpty(), clearLabel = "No está en la lista") {
            onChange(data.withField("speciesId", it).withField("speciesName", ""))
        }
        if (data.field("speciesId").isBlank()) ReportField("Especie que no está en la lista (queda por revisar)", data.field("speciesName")) {
            onChange(data.withField("speciesName", it))
        }
        ReportChoice("Documento de origen", "${data.field("sourceType")}/${data.field("sourceDocumentId")}",
            mapOf("/" to "Captura independiente") + sources) { encoded ->
            onChange(data.withField("sourceType", encoded.substringBefore('/')).withField("sourceDocumentId", encoded.substringAfter('/')))
        }
    } else {
        Text("Puerto de desembarque · ${data.field("landingPlace")}")
        data.field("areaCode").takeIf(String::isNotBlank)?.let { Text("Área · ${areas[it] ?: it}") }
        PlaceLocation(data.field("latitude"), data.field("longitude"), editable = false) { _, _ -> }
        Text("Especie · ${data.field("commonName").ifBlank { species[data.field("speciesId")] ?: data.field("speciesName") }}")
        data.field("scientificName").takeIf(String::isNotBlank)?.let { Text("Nombre científico · $it") }
        data.field("conservationCategory").takeIf(String::isNotBlank)?.let { Text("Conservación · $it") }
        data.field("sourceDocumentId").takeIf(String::isNotBlank)?.let { id ->
            Text("Origen · ${inspectionType(data.field("sourceType"))} · ${sources["${data.field("sourceType")}/$id"] ?: id}")
        }
    }
    listOf("vesselName" to "Nombre de la embarcación", "registrationNumber" to "Matrícula", "eventDate" to "Fecha de captura",
        "eventTime" to "Hora de captura", "quantity" to "Cantidad", "weightKg" to "Peso en kg", "observations" to "Observaciones")
        .forEach { (key, label) ->
            if (editable) ReportField(label, data.field(key)) { onChange(data.withField(key, it)) }
            else data.field(key).takeIf(String::isNotBlank)?.let { DetailRow(label, exportValue(key, it)) }
        }
    if (editable && sites.none { it.field("landingPlace").isNotBlank() }) {
        ReportField("Puerto de desembarque", data.field("landingPlace")) { onChange(data.withField("landingPlace", it)) }
    }
    val state = when (data.field("regulatoryStatus")) {
        "PERMITIDA" -> "Permitida"
        "EN_VEDA" -> "En veda"
        "PROTEGIDA" -> "Protegida"
        "POR_REVISAR" -> "Por revisar"
        else -> null
    }
    state?.let { Text("Estado regulatorio · $it") }
}
