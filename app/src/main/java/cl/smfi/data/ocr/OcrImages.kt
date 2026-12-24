package cl.smfi.data.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.util.Base64
import cl.smfi.data.crypto.KeystoreCipher
import cl.smfi.data.repository.SyncRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal object OcrImages {
    private val cipher = KeystoreCipher("smfi_ocr_artifacts")

    suspend fun store(context: Context, userId: Long, device: String, workId: String, name: String, bytes: ByteArray): OcrAsset =
        withContext(Dispatchers.IO) {
            require(bytes.size in 1..SyncRepository.MAX_EVIDENCE_BYTES) { "Cada imagen admite hasta 500 KB." }
            UUID.fromString(workId)
            require(name.matches(Regex("[a-f0-9-]{36}-(original|processed)\\.jpg")))
            val file = File(directory(context, userId), "$workId-${UUID.randomUUID()}.sealed")
            try {
                file.writeText(cipher.encrypt(Base64.encodeToString(bytes, Base64.NO_WRAP), scope(userId, device, workId, name, file.name)))
            } catch (failure: Exception) {
                file.delete()
                throw failure
            }
            OcrAsset(name, bytes.size, sha256(bytes), Uri.fromFile(file).toString())
        }

    suspend fun read(context: Context, userId: Long, device: String, workId: String, name: String, uri: String): ByteArray =
        withContext(Dispatchers.IO) {
            UUID.fromString(workId)
            val fileName = Uri.parse(uri).lastPathSegment.orEmpty()
            val file = File(directory(context, userId), fileName)
            require(owns(workId, fileName) && Uri.fromFile(file).toString() == uri &&
                file.length() in 1..(2L * SyncRepository.MAX_EVIDENCE_BYTES)) { "La página cifrada no está disponible." }
            Base64.decode(cipher.decrypt(file.readText(), scope(userId, device, workId, name, fileName)), Base64.NO_WRAP)
        }

    fun remove(context: Context, userId: Long, workId: String, asset: OcrAsset) {
        val name = Uri.parse(asset.file).lastPathSegment.orEmpty()
        if (owns(workId, name)) File(directory(context, userId), name).delete()
    }

    private fun owns(workId: String, fileName: String) = fileName.startsWith("$workId-") &&
        fileName.removePrefix("$workId-").matches(Regex("[a-f0-9-]{36}\\.sealed"))

    private fun directory(context: Context, userId: Long) = File(context.filesDir, "ocr/$userId").apply { mkdirs() }
    private fun scope(userId: Long, device: String, id: String, name: String, file: String) = "ocr/$userId/$device/$id/$name/$file"
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

internal data class PreparedPage(val jpeg: ByteArray, val qualityLow: Boolean)

internal suspend fun preparePage(original: ByteArray, crop: OcrCrop): PreparedPage = withContext(Dispatchers.Default) {
    require(crop.valid()) { "Ajusta el recorte para conservar una zona válida." }
    val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(original))) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val size = max(info.size.width, info.size.height)
        if (size > 1600) decoder.setTargetSize((1600L * info.size.width / size).toInt(), (1600L * info.size.height / size).toInt())
    }
    val image = if (crop.angle == 0f) decoded else Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height,
        Matrix().apply { postRotate(crop.angle) }, true)
    val left = crop.left * image.width
    val top = crop.top * image.height
    val right = crop.right * image.width
    val bottom = crop.bottom * image.height
    val width = (right - left).toInt().coerceAtLeast(1)
    val height = (bottom - top).toInt().coerceAtLeast(1)
    val from = floatArrayOf(left + crop.topInset * width, top, right - crop.topInset * width, top,
        right - crop.bottomInset * width, bottom, left + crop.bottomInset * width, bottom)
    val to = floatArrayOf(0f, 0f, width.toFloat(), 0f, width.toFloat(), height.toFloat(), 0f, height.toFloat())
    val transform = Matrix()
    require(transform.setPolyToPoly(from, 0, to, 0, 4))
    val corrected = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        Canvas(corrected).apply {
            drawColor(android.graphics.Color.WHITE)
            drawBitmap(image, transform, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val lowQuality = binarize(corrected)
        PreparedPage(jpeg(corrected), lowQuality)
    } finally {
        corrected.recycle()
        if (image !== decoded) image.recycle()
        decoded.recycle()
    }
}

private fun binarize(bitmap: Bitmap): Boolean {
    val width = bitmap.width
    val height = bitmap.height
    val pixels = IntArray(width * height)
    bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
    val gray = IntArray(pixels.size) { index ->
        val color = pixels[index]
        (77 * (color shr 16 and 255) + 150 * (color shr 8 and 255) + 29 * (color and 255)) shr 8
    }
    val stride = width + 1
    val integral = IntArray(stride * (height + 1))
    var contrast = 0L
    for (y in 0 until height) {
        var sum = 0
        for (x in 0 until width) {
            val point = y * width + x
            sum += gray[point]
            if (x > 0) contrast += abs(gray[point] - gray[point - 1])
            val cell = (y + 1) * stride + x + 1
            integral[cell] = sum + integral[cell - stride]
        }
    }
    val radius = (min(width, height) / 32).coerceIn(5, 48)
    for (y in 0 until height) {
        val top = max(0, y - radius)
        val bottom = min(height, y + radius + 1)
        for (x in 0 until width) {
            val left = max(0, x - radius)
            val right = min(width, x + radius + 1)
            val mean = (integral[bottom * stride + right] - integral[top * stride + right] -
                integral[bottom * stride + left] + integral[top * stride + left]) / ((bottom - top) * (right - left))
            val index = y * width + x
            pixels[index] = if (gray[index] + 14 < mean) 0xff111111.toInt() else 0xffffffff.toInt()
        }
    }
    bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
    return min(width, height) < 420 || contrast.toDouble() / pixels.size < 3.0
}

private fun jpeg(bitmap: Bitmap): ByteArray {
    for (quality in listOf(88, 73, 55, 35)) {
        val output = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output))
        if (output.size() <= SyncRepository.MAX_EVIDENCE_BYTES) return output.toByteArray()
    }
    throw IllegalArgumentException("La imagen procesada supera 500 KB. Ajusta el recorte o vuelve a capturar la página.")
}
