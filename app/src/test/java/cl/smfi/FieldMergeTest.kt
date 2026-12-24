package cl.smfi

import cl.smfi.data.repository.mergeFieldReport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class FieldMergeTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun `los cambios en campos distintos se combinan sin preguntar`() {
        val local = json("""{"activities":"Patrullaje costero","observations":"Sin novedad","endTime":"12:00"}""")
        val server = json("""{"activities":"Patrullaje","observations":"Revisado por jefatura","endTime":"12:00"}""")
        val merge = mergeFieldReport(mapOf("activities" to JsonPrimitive("Patrullaje")), local, server)
        assertEquals(emptyList<String>(), merge.conflicts)
        assertEquals(listOf("observations"), merge.fromServer)
        assertEquals(json("""{"activities":"Patrullaje costero","observations":"Revisado por jefatura","endTime":"12:00"}"""), merge.merged)
    }

    @Test fun `solo pregunta por los campos que ambos cambiaron y por defecto conserva el dispositivo`() {
        val local = json("""{"overtimeQty":3,"observations":"Mía"}""")
        val server = json("""{"overtimeQty":4,"observations":"Base"}""")
        val merge = mergeFieldReport(mapOf("overtimeQty" to JsonPrimitive(2), "observations" to JsonPrimitive("Base")), local, server)
        assertEquals(listOf("overtimeQty"), merge.conflicts)
        assertEquals(JsonPrimitive(3), merge.merged["overtimeQty"])
        assertEquals(JsonPrimitive("Mía"), merge.merged["observations"])
    }

    @Test fun `un mismo valor en ambos lados no es conflicto y las firmas del servidor se conservan`() {
        val local = json("""{"plant":"Planta Sur","signatureVobo":"mia"}""")
        val server = json("""{"plant":"Planta Sur","signatureVobo":"admin"}""")
        val merge = mergeFieldReport(mapOf("plant" to JsonPrimitive("Planta"), "signatureVobo" to null), local, server)
        assertEquals(emptyList<String>(), merge.conflicts)
        assertEquals(JsonPrimitive("admin"), merge.merged["signatureVobo"])
    }

    @Test fun `un campo que el dispositivo borro se quita si el servidor no lo toco`() {
        val merge = mergeFieldReport(mapOf("colleague" to JsonPrimitive("Ana")), json("{}"), json("""{"colleague":"Ana"}"""))
        assertEquals(json("{}"), merge.merged)
    }
}
