package cl.smfi.ui

import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cl.smfi.SmfiApplication
import cl.smfi.data.db.InspectionEvidenceLocalEntity
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun EvidenceGalleryScreen(userId: Long, onBack: () -> Unit) {
    val application = LocalContext.current.applicationContext as SmfiApplication
    val result by produceState<Result<List<InspectionEvidenceLocalEntity>>?>(null, userId) {
        value = try {
            Result.success(application.container.inspectionRepository.getGalleryEvidence(userId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    var selected by remember { mutableStateOf<InspectionEvidenceLocalEntity?>(null) }
    BackHandler { onBack() }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FieldScreenHeader("Galería de evidencias", onBack, "Fotos guardadas en este dispositivo")
        val photos = result?.getOrNull()
        when {
            result == null -> FieldPanel {
                Text("Cargando fotos…")
                CircularProgressIndicator()
            }
            photos == null -> FieldNotice("No se pudieron cargar las fotos guardadas.", error = true)
            photos.isEmpty() -> FieldPanel {
                FieldSectionTitle("No hay fotos guardadas")
                Text("Las fotos que captures en los formularios aparecerán aquí.")
            }
            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(144.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.5f)),
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(photos, key = { it.id }) { photo ->
                    Surface(
                        onClick = { selected = photo },
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column {
                            EvidencePhoto(photo, maxEdge = 360, scale = ContentScale.Crop, modifier = Modifier.aspectRatio(1f))
                            Text(evidenceDate(photo), Modifier.padding(10.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }

    selected?.let { photo ->
        Dialog(onDismissRequest = { selected = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(modifier = Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
                Column(Modifier.fillMaxSize().padding(12.dp), horizontalAlignment = Alignment.Start) {
                    TextButton(onClick = { selected = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Volver a la galería", color = Color.White)
                    }
                    EvidencePhoto(photo, maxEdge = 2048, scale = ContentScale.Fit, modifier = Modifier.fillMaxWidth().weight(1f))
                    Text(evidenceDate(photo), Modifier.padding(vertical = 10.dp), color = Color.White)
                }
            }
        }
    }
}

private fun evidenceDate(photo: InspectionEvidenceLocalEntity): String =
    runCatching {
        DateTimeFormatter.ofPattern("dd/MM/yyyy · HH:mm").withZone(ZoneId.systemDefault())
            .format(Instant.parse(photo.capturedAt))
    }.getOrDefault("Fecha de captura no disponible")

@Composable
private fun EvidencePhoto(photo: InspectionEvidenceLocalEntity, maxEdge: Int, scale: ContentScale, modifier: Modifier) {
    val resolver = LocalContext.current.contentResolver
    val result by produceState<Result<ImageBitmap>?>(null, photo.contentUri, maxEdge) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val source = ImageDecoder.createSource(resolver, Uri.parse(photo.contentUri))
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val ratio = maxOf(info.size.width, info.size.height).toFloat() / maxEdge
                    if (ratio > 1f) {
                        decoder.setTargetSize(
                            (info.size.width / ratio).toInt().coerceAtLeast(1),
                            (info.size.height / ratio).toInt().coerceAtLeast(1),
                        )
                    }
                }.asImageBitmap()
            }
        }
    }

    Box(modifier, contentAlignment = Alignment.Center) {
        val bitmap = result?.getOrNull()
        when {
            bitmap != null -> Image(bitmap, "Foto de evidencia", Modifier.matchParentSize(), contentScale = scale)
            result == null -> CircularProgressIndicator()
            else -> Text("Foto no disponible")
        }
    }
}
