package cl.smfi.security

import de.mkammerer.argon2.Argon2
import de.mkammerer.argon2.Argon2Factory

class PasswordHasher(
    private val argon2: Argon2 = Argon2Factory.create(Argon2Factory.Argon2Types.ARGON2id),
) {
    fun hash(plain: String): String {
        val chars = plain.toCharArray()
        try {
            return argon2.hash(ITERATIONS, MEMORY_KIB, PARALLELISM, chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    fun verify(hash: String, plain: String): Boolean {
        val chars = plain.toCharArray()
        try {
            return argon2.verify(hash, chars)
        } catch (_: Exception) {
            return false
        } finally {
            chars.fill('\u0000')
        }
    }

    private companion object {
        const val ITERATIONS = 2
        const val MEMORY_KIB = 19456
        const val PARALLELISM = 1
    }
}
