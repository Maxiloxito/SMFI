package cl.smfi.data.ocr

import android.graphics.BitmapFactory
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal suspend fun recognizePageLocally(jpeg: ByteArray): OcrResult = suspendCancellableCoroutine { result ->
    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)) { "No se pudo abrir la página." }
    try {
        val client = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            client.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener { task ->
                try {
                    if (result.isActive) {
                        if (task.isSuccessful) {
                            val recognized = task.result
                            val uncertain = recognized.textBlocks.flatMap { it.lines }.filter { it.confidence < .65f }
                                .map { OcrSegment(it.text, it.confidence) }.take(100)
                            result.resume(OcrResult(recognized.text, uncertain))
                        } else result.resumeWithException(task.exception ?: IllegalStateException("OCR local interrumpido."))
                    }
                } finally {
                    client.close()
                    bitmap.recycle()
                }
            }
        } catch (error: Throwable) {
            client.close()
            throw error
        }
    } catch (error: Throwable) {
        bitmap.recycle()
        result.resumeWithException(error)
    }
}
