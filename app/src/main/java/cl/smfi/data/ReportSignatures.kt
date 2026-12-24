package cl.smfi.data

internal const val MAX_SIGNATURE_POINTS = 1_000
internal const val SIGNATURE_SCALE = 1_000

internal fun decodeSignature(value: String): List<List<Pair<Float, Float>>> {
    if (value.isBlank() || value.length > MAX_SIGNATURE_POINTS * 10) return emptyList()
    val strokes = value.split('|').map { stroke ->
        stroke.split(';').map { point ->
            val x = point.substringBefore(',').toIntOrNull() ?: return emptyList()
            val y = point.substringAfter(',', "").toIntOrNull() ?: return emptyList()
            if (x !in 0..SIGNATURE_SCALE || y !in 0..SIGNATURE_SCALE) return emptyList()
            x.toFloat() to y.toFloat()
        }
    }
    return strokes.takeIf { it.sumOf { stroke -> stroke.size } <= MAX_SIGNATURE_POINTS }.orEmpty()
}
