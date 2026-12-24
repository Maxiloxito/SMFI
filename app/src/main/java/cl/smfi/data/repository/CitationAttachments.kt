package cl.smfi.data.repository

import android.content.Context
import android.net.Uri
import android.util.Base64
import cl.smfi.data.crypto.KeystoreCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.UUID

internal object CitationAttachments {
    private val cipher = KeystoreCipher("smfi_citation_attachments")

    private fun scope(userId: Long, documentId: String, name: String) = "citation-attachment/$userId/$documentId/$name"

    suspend fun store(context: Context, userId: Long, documentId: String, content: ByteArray, type: String): FieldPhoto =
        withContext(Dispatchers.IO) {
            require(content.size in 1..SyncRepository.MAX_EVIDENCE_BYTES) { "El archivo admite hasta 500 KB." }
            val extension = if (type == "application/pdf") "pdf" else "jpg"
            val name = "evidencia_${UUID.randomUUID()}.$extension"
            val directory = File(context.filesDir, "citacion-$userId").apply { mkdirs() }
            val file = File(directory, "$name.sealed")
            try {
                file.writeText(cipher.encrypt(Base64.encodeToString(content, Base64.NO_WRAP), scope(userId, documentId, name)))
            } catch (failure: Exception) {
                file.delete()
                throw failure
            }
            val hash = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
            FieldPhoto(name, content.size, hash, Uri.fromFile(file).toString(), type)
        }

    suspend fun read(context: Context, userId: Long, documentId: String, name: String, uri: String): ByteArray =
        withContext(Dispatchers.IO) {
            val file = File(context.filesDir, "citacion-$userId/$name.sealed")
            require(Uri.fromFile(file).toString() == uri && file.length() <= 2 * SyncRepository.MAX_EVIDENCE_BYTES) {
                "La evidencia cifrada no está disponible."
            }
            Base64.decode(cipher.decrypt(file.readText(), scope(userId, documentId, name)), Base64.NO_WRAP)
        }
}
