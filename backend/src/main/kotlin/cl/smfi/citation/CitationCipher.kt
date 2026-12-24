package cl.smfi.citation

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class CitationCipher private constructor(key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")
    private val proofKey = SecretKeySpec(key, "HmacSHA256")
    private val random = SecureRandom()

    fun seal(scope: String, text: String): String =
        Base64.getEncoder().encodeToString(seal(scope, text.toByteArray(Charsets.UTF_8)))

    fun open(scope: String, text: String): String =
        open(scope, Base64.getDecoder().decode(text)).toString(Charsets.UTF_8)

    fun seal(scope: String, bytes: ByteArray): ByteArray {
        val nonce = ByteArray(12).also(random::nextBytes)
        return nonce + cipher(Cipher.ENCRYPT_MODE, scope, nonce).doFinal(bytes)
    }

    fun open(scope: String, bytes: ByteArray): ByteArray =
        cipher(Cipher.DECRYPT_MODE, scope, bytes.copyOfRange(0, 12)).doFinal(bytes, 12, bytes.size - 12)

    private fun cipher(mode: Int, scope: String, nonce: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD(scope.toByteArray(Charsets.UTF_8))
        }

    internal fun archiveKey(userId: Long, deviceId: String, passwordHash: String): String =
        hmac(proofKey, "smfi-citation-archive/v1\n$userId\n$deviceId\n$passwordHash")

    companion object {
        fun fromSecrets(secret: String?, databasePassword: String): CitationCipher {
            val key = secret?.takeIf(String::isNotBlank)?.let(Base64.getDecoder()::decode)
                ?: MessageDigest.getInstance("SHA-256").digest(("smfi-citations-v1:" + databasePassword).toByteArray())
            require(key.size == 32) { "SMFI_CITATION_ENCRYPTION_KEY debe contener 32 bytes en Base64." }
            return CitationCipher(key)
        }
    }
}

internal fun citationArchiveProof(
    key: String, operationId: String, documentId: String, version: Int, archive: Boolean, reason: String,
): String = hmac(SecretKeySpec(Base64.getUrlDecoder().decode(key), "HmacSHA256"),
    "$operationId\n$documentId\n$version\n$archive\n$reason")

private fun hmac(key: SecretKeySpec, data: String): String {
    val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(data.toByteArray(Charsets.UTF_8)))
}
