package cl.smfi

import cl.smfi.data.api.FIELD_COMETIDO
import cl.smfi.data.api.FIELD_LANDING
import cl.smfi.data.api.field
import cl.smfi.data.api.rows
import cl.smfi.data.repository.fieldReportError
import cl.smfi.data.repository.fieldReportErrors
import cl.smfi.data.repository.captureFieldErrors
import cl.smfi.data.repository.citationFieldErrors
import cl.smfi.data.repository.normalizeFieldReport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FieldReportTest {
    @Test fun `un formulario incompleto informa todos los campos pendientes de una vez`() {
        val landing = Json.parseToJsonElement("""{"vesselType":"ARTESANAL","eventDate":"2026-11-26","entryTime":"20:00","exitTime":"19:00"}""").jsonObject
        val fields = fieldReportErrors(FIELD_LANDING, landing, false, 0).map { it.field }
        assertEquals(listOf("Hora salida", "Embarcación o nave", "Armador o representante", "Lugar de desembarque", "Número CUR", "Planta"), fields.take(6))
        assertEquals(fields, fields.distinct())
        assertEquals(listOf("Nombre o matrícula", "Puerto de desembarque", "Fecha de captura", "Hora de captura", "Especie", "Cantidad", "Peso en kg"),
            captureFieldErrors(Json.parseToJsonElement("{}").jsonObject).map { it.field })
        val citation = citationFieldErrors(Json.parseToJsonElement("""{"eventDate":"2026-11-26","hearingDate":"2026-11-26","eventTime":"10:00","hearingTime":"9x"}""").jsonObject, true).map { it.field }
        assertEquals(true, "Nombre del infractor" in citation && "Juzgado" in citation && "Hora de comparecencia" in citation)
    }

    @Test fun `cometido exige kilometraje coherente`() {
        val data = Json.parseToJsonElement("""{
            "cometidoType":"FISCALIZACION_EXTRACTIVA","eventDate":"2026-11-26","startTime":"08:00","endTime":"09:00",
            "vehicles":[{"plate":"ABCD12","kmStart":20,"kmEnd":10}]
        }""").jsonObject
        assertEquals("Km término", fieldReportError(FIELD_COMETIDO, data, false, 0)?.field)
    }

    @Test fun `desembarque nocturno acepta fechas distintas y exige inspector al cerrar`() {
        val data = Json.parseToJsonElement("""{
            "vesselType":"ARTESANAL","eventDate":"2026-11-26","entryTime":"20:00","exitTime":"23:00",
            "vesselName":"Estrella","representativeName":"Ana","landingPlace":"Caleta","operationType":"NORMAL",
            "unloadingStartDate":"2026-11-26","unloadingStartTime":"23:50","unloadingEndDate":"2026-11-27","unloadingEndTime":"00:15",
            "curNumber":"3","plant":"Planta","totalUnloaded":1.5,"signatureRefusal":true,
            "summary":[{"speciesId":1,"samples":1,"boxes":2,"average":1.0,"subtotal":1.0,"factor":2.0}]
        }""").jsonObject
        assertNull(fieldReportError(FIELD_LANDING, data, false, 0))
        assertEquals("Firma del inspector", fieldReportError(FIELD_LANDING, data, true, 0)?.field)
    }

    @Test fun `descarga parcial actualiza el total automatico y exige el manual`() {
        val payload = """{
            "vesselType":"ARTESANAL","eventDate":"2026-11-26","entryTime":"20:00","exitTime":"23:00",
            "vesselName":"Estrella","representativeName":"Ana","landingPlace":"Caleta","operationType":"PARCIAL",
            "unloadingStartDate":"2026-11-26","unloadingStartTime":"20:30","unloadingEndDate":"2026-11-26","unloadingEndTime":"22:15",
            "curNumber":"3","plant":"Planta","totalUnloaded":1.5,
            "summary":[{"speciesId":1,"samples":1,"boxes":2,"average":1.0,"subtotal":"2,5","factor":4,%s}]
        }"""
        fun form(fields: String) = normalizeFieldReport(FIELD_LANDING, Json.parseToJsonElement(payload.format(fields)).jsonObject)
        val automatic = form(""""calculateTotal":true,"totalCaught":6.0""")
        assertEquals("10.0", automatic.rows("summary").single().field("totalCaught"))
        assertNull(fieldReportError(FIELD_LANDING, automatic, false, 0))
        val manual = form(""""calculateTotal":false""")
        assertEquals("Total capturado", fieldReportError(FIELD_LANDING, manual, false, 0)?.field)
    }
}
