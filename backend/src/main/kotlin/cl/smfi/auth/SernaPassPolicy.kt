package cl.smfi.auth

object SernaPassPolicy {
    const val LENGTH = 5

    fun weakness(code: String): String? {
        if (code.length != LENGTH || code.any { !it.isDigit() }) {
            return "El código debe tener $LENGTH dígitos numéricos."
        }
        if (code.toSet().size == 1) {
            return "No se permiten dígitos repetidos (por ejemplo 11111)."
        }
        val digits = code.map { it - '0' }
        val ascending = digits.zipWithNext().all { (a, b) -> b - a == 1 }
        val descending = digits.zipWithNext().all { (a, b) -> a - b == 1 }
        if (ascending || descending) {
            return "No se permiten secuencias consecutivas (por ejemplo 12345 o 54321)."
        }
        return null
    }

    fun isValid(code: String): Boolean = weakness(code) == null
}
