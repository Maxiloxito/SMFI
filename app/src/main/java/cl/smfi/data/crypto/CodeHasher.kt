package cl.smfi.data.crypto

import com.lambdapioneer.argon2kt.Argon2Kt
import com.lambdapioneer.argon2kt.Argon2Mode
import java.security.SecureRandom

interface CodeHasher {
    fun hash(code: String): String
    fun verify(encoded: String, code: String): Boolean
}

class Argon2idCodeHasher(
    private val argon2: Argon2Kt = Argon2Kt(),
    private val random: SecureRandom = SecureRandom(),
) : CodeHasher {

    override fun hash(code: String): String =
        argon2.hash(
            mode = Argon2Mode.ARGON2_ID,
            password = code.toByteArray(Charsets.UTF_8),
            salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) },
            tCostInIterations = ITERATIONS,
            mCostInKibibyte = MEMORY_KIB,
        ).encodedOutputAsString()

    override fun verify(encoded: String, code: String): Boolean =
        runCatching {
            argon2.verify(
                mode = Argon2Mode.ARGON2_ID,
                encoded = encoded,
                password = code.toByteArray(Charsets.UTF_8),
            )
        }.getOrDefault(false)

    private companion object {
        const val SALT_BYTES = 16
        const val ITERATIONS = 2
        const val MEMORY_KIB = 19456
    }
}
