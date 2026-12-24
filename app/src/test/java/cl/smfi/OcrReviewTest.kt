package cl.smfi

import cl.smfi.data.ocr.OcrCrop
import cl.smfi.data.ocr.mapOcrFields
import cl.smfi.data.ocr.mergeReviewedFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrReviewTest {
    @Test fun correctedTextUpdatesDerivedFieldsAndKeepsOtherEntries() {
        val prior = mapOf("Folio" to "INS-000001", "Lugar" to "Caleta")
        val corrected = mapOcrFields(listOf("Folio: INS-000002"))
        assertEquals(mapOf("Folio" to "INS-000002", "Lugar" to "Caleta"), mergeReviewedFields(prior, corrected.fields))
    }

    @Test fun mapsKnownFieldsAndKeepsEveryUnmappedLine() {
        val mapped = mapOcrFields(listOf(
            "Fecha: 26/11/2026\nLugar: Caleta Cavancha\nSello ilegible\nLugar: texto alternativo",
            "Especie: Merluza\nMargen manuscrito\nPeso: 30 kg",
        ))
        assertEquals("26/11/2026", mapped.fields["Fecha"])
        assertEquals("Caleta Cavancha", mapped.fields["Lugar"])
        assertEquals("Merluza", mapped.fields["Especie"])
        assertEquals("30 kg", mapped.fields["Peso"])
        assertEquals("Sello ilegible\nLugar: texto alternativo\nMargen manuscrito", mapped.freeText)
    }

    @Test fun rejectsEmptyOrOutOfBoundsCrop() {
        assertTrue(OcrCrop().valid())
        assertFalse(OcrCrop(left = .8f, right = .2f).valid())
        assertFalse(OcrCrop(top = Float.NaN).valid())
        assertFalse(OcrCrop(topInset = .6f).valid())
    }
}
