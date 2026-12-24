package cl.smfi

import cl.smfi.ui.IQUIQUE
import cl.smfi.ui.coastStart
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CoastMapTest {
    @Test fun `abre en el punto guardado solo si esta en la costa cubierta`() {
        assertEquals((-20.3 to -70.12) to true, coastStart("-20,3", "-70.12"))
        assertEquals(IQUIQUE to false, coastStart("-33.45", "-70.66"))
        assertEquals(IQUIQUE to false, coastStart("", ""))
        assertEquals(IQUIQUE to false, coastStart("abc", "-70.1"))
    }

    @Test fun `el estilo usa el mapa local y solo fuentes incluidas en la app`() {
        val assets = File("src/main/assets")
        val style = Json.parseToJsonElement(File(assets, "map/style.json").readText()).jsonObject
        val source = style.getValue("sources").jsonObject.getValue("costa").jsonObject
        assertEquals("pmtiles://asset://map/tarapaca.pmtiles", source.getValue("url").jsonPrimitive.content)
        val glyphs = style.getValue("glyphs").jsonPrimitive.content
        val fonts = style.getValue("layers").jsonArray.mapNotNull { layer ->
            (layer.jsonObject["layout"] as? JsonObject)?.get("text-font") as? JsonArray
        }.flatten().map { it.jsonPrimitive.content }.toSet()
        assertTrue(fonts.isNotEmpty())
        fonts.forEach { font ->
            val path = glyphs.removePrefix("asset://").replace("{fontstack}", font).replace("{range}", "0-255")
            assertTrue("Falta $path", File(assets, path).isFile)
        }
    }
}
