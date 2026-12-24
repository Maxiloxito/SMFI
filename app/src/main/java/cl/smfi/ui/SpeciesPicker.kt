package cl.smfi.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SetMeal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cl.smfi.data.db.CatalogSpeciesEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale

internal fun speciesPhotoFile(scientificName: String): String =
    searchKey(scientificName).replace(Regex("[^a-z]+"), "-").trim('-') + ".jpg"

internal fun filterSpecies(species: List<CatalogSpeciesEntity>, query: String, onlyVeda: Boolean): List<CatalogSpeciesEntity> {
    val words = searchKey(query).split(' ').filter(String::isNotEmpty)
    return species.filter { row ->
        (!onlyVeda || row.vedaStatus == "ACTIVA") && searchKey("${row.commonName} ${row.scientificName}").let { text -> words.all(text::contains) }
    }.sortedBy { searchKey(it.commonName) }
}

private fun searchKey(text: String) =
    Normalizer.normalize(text.trim().lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

private object SpeciesPhotos {
    private val cache = LruCache<String, ImageBitmap>(24)
    @Volatile private var files: Set<String>? = null

    fun load(context: Context, scientificName: String): ImageBitmap? {
        val file = speciesPhotoFile(scientificName)
        val available = files ?: context.assets.list("especies").orEmpty().toSet().also { files = it }
        if (file !in available) return null
        return cache.get(file) ?: context.assets.open("especies/$file").use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 })
        }?.asImageBitmap()?.also { cache.put(file, it) }
    }
}

@Composable
internal fun SpeciesPhoto(scientificName: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val photo by produceState<ImageBitmap?>(null, scientificName) {
        value = withContext(Dispatchers.IO) { runCatching { SpeciesPhotos.load(context, scientificName) }.getOrNull() }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        val image = photo
        if (image != null) Image(image, contentDescription = null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Outlined.SetMeal, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun SpeciesPicker(
    species: List<CatalogSpeciesEntity>,
    selected: List<Long>,
    multiple: Boolean,
    onDismiss: () -> Unit,
    onConfirm: ((List<Long>) -> Unit)?,
) {
    var chosen by remember { mutableStateOf(selected.toSet()) }
    var query by remember { mutableStateOf("") }
    var onlyVeda by remember { mutableStateOf(false) }
    var credits by remember { mutableStateOf(false) }
    val visible = remember(species, query, onlyVeda) { filterSpecies(species, query, onlyVeda) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Paper) {
            Column(Modifier.fillMaxSize()) {
                FieldScreenHeader(
                    when {
                        onConfirm == null -> "Guía de especies"
                        multiple -> "Elegir especies"
                        else -> "Elegir especie"
                    },
                    onDismiss,
                    subtitle = "${species.size} especies guardadas en este equipo",
                )
                Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Buscar por nombre común o científico") },
                        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                        singleLine = true,
                    )
                    ChipRow {
                        FilterChip(!onlyVeda, { onlyVeda = false }, label = { Text("Todas (${species.size})") })
                        FilterChip(onlyVeda, { onlyVeda = true }, label = { Text("En veda hoy (${species.count { it.vedaStatus == "ACTIVA" }})") })
                    }
                }
                if (visible.isEmpty()) Text(
                    if (species.isEmpty()) "Sin especies guardadas. Actualiza los catálogos cuando tengas conexión."
                    else "No hay especies que coincidan con la búsqueda.",
                    Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyLarge,
                )
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(156.dp),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(visible, key = { it.id }) { row ->
                        val checked = row.id in chosen
                        SpeciesCard(row, checked, when {
                            onConfirm == null -> Modifier
                            multiple -> Modifier.toggleable(checked, role = Role.Checkbox) { add ->
                                chosen = if (add) chosen + row.id else chosen - row.id
                            }
                            else -> Modifier.clickable(role = Role.Button) { onConfirm(listOf(row.id)) }
                        })
                    }
                }
                TextButton(onClick = { credits = true }, modifier = Modifier.padding(horizontal = 4.dp).heightIn(min = 48.dp)) {
                    Text("Fotos de iNaturalist con licencia Creative Commons. Ver créditos")
                }
                if (multiple && onConfirm != null) ActionBar {
                    SignalButton(
                        when (chosen.size) {
                            0 -> "Listo"
                            1 -> "Agregar 1 especie"
                            else -> "Agregar ${chosen.size} especies"
                        },
                        { onConfirm(chosen.toList()) },
                        Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        if (credits) PhotoCreditsDialog { credits = false }
    }
}

@Composable
private fun SpeciesCard(row: CatalogSpeciesEntity, checked: Boolean, action: Modifier) {
    Surface(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).then(action),
        shape = MaterialTheme.shapes.medium,
        color = Sheet,
        border = BorderStroke(if (checked) 3.dp else 1.dp, if (checked) Ink else MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            Box {
                SpeciesPhoto(row.scientificName, Modifier.fillMaxWidth().aspectRatio(4f / 3f))
                if (row.vedaStatus == "ACTIVA") Box(Modifier.padding(6.dp)) { ToneChip("En veda", SmfiStatus.error) }
                if (checked) Icon(
                    Icons.Filled.CheckCircle, contentDescription = "Elegida",
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(32.dp).background(Sheet, CircleShape),
                    tint = Ink,
                )
            }
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(row.commonName, color = Ink, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(row.scientificName, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                    fontStyle = FontStyle.Italic)
            }
        }
    }
}

@Composable
private fun PhotoCreditsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val credits = remember {
        runCatching { context.assets.open("especies/creditos.csv").bufferedReader().use { it.readLines() } }.getOrDefault(emptyList())
            .drop(1).map { it.split(';') }.filter { it.size >= 6 }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cerrar") } },
        title = { Text("Créditos de las fotos") },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item { Text("Fotos de iNaturalist reducidas para la app. Cada una mantiene la licencia de su autor.") }
                items(credits) { credit ->
                    Column {
                        Text("${credit[1]} · ${credit[2]}", style = MaterialTheme.typography.titleSmall)
                        Text("${credit[3]} · ${credit[4]}", style = MaterialTheme.typography.bodyMedium)
                        Text(credit[5], style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
    )
}

@Composable
internal fun SpeciesRow(name: String, scientificName: String?, veda: Boolean, onRemove: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SpeciesPhoto(scientificName.orEmpty(), Modifier.size(width = 76.dp, height = 56.dp).clip(MaterialTheme.shapes.small))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, color = Ink, style = MaterialTheme.typography.titleMedium)
            if (!scientificName.isNullOrBlank()) Text(scientificName, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall, fontStyle = FontStyle.Italic)
            if (veda) ToneChip("En veda", SmfiStatus.error)
        }
        if (onRemove != null) TextButton(onClick = onRemove, modifier = Modifier.heightIn(min = 48.dp)) { Text("Quitar") }
    }
}

@Composable
internal fun SpeciesField(
    label: String,
    selectedId: String,
    species: List<CatalogSpeciesEntity>,
    editable: Boolean,
    fallback: String = "",
    clearLabel: String? = null,
    onSelect: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val current = species.firstOrNull { it.id.toString() == selectedId }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        when {
            current != null -> SpeciesRow(current.commonName, current.scientificName, current.vedaStatus == "ACTIVA", null)
            fallback.isNotBlank() -> Text(fallback, style = MaterialTheme.typography.bodyLarge)
            else -> Text("Sin especie elegida.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (editable) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { open = true },
                modifier = Modifier.heightIn(min = 48.dp),
                enabled = species.isNotEmpty(),
                shape = MaterialTheme.shapes.small,
            ) { Text(if (current == null) "Elegir especie" else "Cambiar especie") }
            if (clearLabel != null && selectedId.isNotBlank()) {
                TextButton(onClick = { onSelect("") }, modifier = Modifier.heightIn(min = 48.dp)) { Text(clearLabel) }
            }
        }
    }
    if (open) SpeciesPicker(species, listOfNotNull(selectedId.toLongOrNull()), multiple = false, onDismiss = { open = false }) { ids ->
        open = false
        ids.firstOrNull()?.let { onSelect(it.toString()) }
    }
}
