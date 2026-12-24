package cl.smfi.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class EvidencePreview(val name: String, val type: String, val bytes: ByteArray)

@Composable
internal fun FieldEvidencePreview(item: EvidencePreview, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var page by remember(item) { mutableIntStateOf(0) }
    var image by remember(item) { mutableStateOf<Pair<Bitmap, Int>?>(null) }
    var failed by remember(item) { mutableStateOf(false) }
    LaunchedEffect(item, page) {
        failed = false
        image = null
        try {
            image = withContext(Dispatchers.IO) {
                if (item.type == "application/pdf") renderPdf(context, item.bytes, page)
                else {
                    val options = BitmapFactory.Options().apply { inSampleSize = 2 }
                    requireNotNull(BitmapFactory.decodeByteArray(item.bytes, 0, item.bytes.size, options)) to 1
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(item.name) }, text = {
        val current = image
        if (current == null) Text(if (failed) "No se pudo mostrar la evidencia." else "Cargando evidencia…")
        else Column {
            Image(current.first.asImageBitmap(), "Evidencia", Modifier.fillMaxWidth().heightIn(max = 400.dp))
            if (current.second > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { page-- }, enabled = page > 0) { Text("Anterior") }
                Text("${page + 1} de ${current.second}")
                TextButton(onClick = { page++ }, enabled = page + 1 < current.second) { Text("Siguiente") }
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("Cerrar") } })
}

private fun renderPdf(context: Context, bytes: ByteArray, index: Int): Pair<Bitmap, Int> {
    val callbacks = HandlerThread("smfi-evidence-pdf").apply { start() }
    try {
        val manager = context.getSystemService(StorageManager::class.java)
        val descriptor = manager.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, object : ProxyFileDescriptorCallback() {
            override fun onRelease() = Unit
            override fun onGetSize() = bytes.size.toLong()
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                if (offset !in 0 until bytes.size.toLong()) return 0
                val start = offset.toInt()
                val length = minOf(size, bytes.size - start)
                bytes.copyInto(data, endIndex = start + length, startIndex = start)
                return length
            }
        }, Handler(callbacks.looper))
        val pdf = try {
            PdfRenderer(descriptor)
        } catch (failure: Exception) {
            descriptor.close()
            throw failure
        }
        return pdf.use {
            it.openPage(index).use { page ->
                val scale = 900f / maxOf(page.width, page.height)
                val width = (page.width * scale).toInt().coerceAtLeast(1)
                val height = (page.height * scale).toInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(android.graphics.Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap to it.pageCount
            }
        }
    } finally {
        callbacks.quitSafely()
    }
}
