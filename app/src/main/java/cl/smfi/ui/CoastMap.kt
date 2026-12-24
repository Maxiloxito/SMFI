package cl.smfi.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.location.LocationComponent
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal const val COAST_NORTH = -19.15
internal const val COAST_SOUTH = -21.50
internal const val COAST_WEST = -70.40
internal const val COAST_EAST = -69.92
internal val IQUIQUE = -20.2141 to -70.1524

internal data class KnownPlace(val name: String, val commune: String, val latitude: Double, val longitude: Double)

internal val inspectionPlaces = listOf(
    KnownPlace("Chanavayita", "Iquique", -20.702685, -70.187417),
    KnownPlace("San Marcos", "Iquique", -21.115103, -70.123954),
    KnownPlace("Los Verdes", "Iquique", -20.425513, -70.162258),
    KnownPlace("Caleta Cavancha", "Iquique", -20.230088, -70.151385),
    KnownPlace("Pisagua", "Huara", -19.597204, -70.213274),
    KnownPlace("Caleta Buena", "Huara", -19.880849, -70.131683),
)

internal fun distanceMeters(fromLatitude: Double, fromLongitude: Double, toLatitude: Double, toLongitude: Double): Double {
    val latitude = Math.toRadians(toLatitude - fromLatitude)
    val longitude = Math.toRadians(toLongitude - fromLongitude)
    val a = sin(latitude / 2).pow(2) +
        cos(Math.toRadians(fromLatitude)) * cos(Math.toRadians(toLatitude)) * sin(longitude / 2).pow(2)
    return 2 * 6_371_000.0 * asin(sqrt(a))
}

internal fun nearestPlace(latitude: Double, longitude: Double, maxMeters: Double = 3_000.0): Pair<KnownPlace, Double>? =
    inspectionPlaces.map { it to distanceMeters(latitude, longitude, it.latitude, it.longitude) }
        .minByOrNull { it.second }?.takeIf { it.second <= maxMeters }

internal fun distanceLabel(meters: Double): String =
    if (meters < 1_000) "${((meters / 10).roundToInt() * 10).coerceAtLeast(10)} m"
    else "%.1f km".format(Locale.forLanguageTag("es-CL"), meters / 1_000)

internal fun onCoast(latitude: Double, longitude: Double) = latitude in COAST_SOUTH..COAST_NORTH && longitude in COAST_WEST..COAST_EAST

internal fun coastStart(latitude: String, longitude: String): Pair<Pair<Double, Double>, Boolean> {
    val lat = latitude.trim().replace(',', '.').toDoubleOrNull()
    val lon = longitude.trim().replace(',', '.').toDoubleOrNull()
    return if (lat != null && lon != null && onCoast(lat, lon)) (lat to lon) to true else IQUIQUE to false
}

internal fun coordinate(value: Double): String = "%.6f".format(Locale.ROOT, value)

@Composable
private fun rememberCoastMapView(start: Pair<Double, Double>, zoom: Double, interactive: Boolean): MapView {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mapView = remember {
        MapLibre.getInstance(context)
        MapView(context, MapLibreMapOptions.createFromAttributes(context).logoEnabled(false).attributionEnabled(false)
            .compassEnabled(false).rotateGesturesEnabled(false).tiltGesturesEnabled(false)
            .scrollGesturesEnabled(interactive).zoomGesturesEnabled(interactive).doubleTapGesturesEnabled(interactive)
            .textureMode(!interactive)
            .minZoomPreference(8.0).maxZoomPreference(18.0)
            .camera(CameraPosition.Builder().target(LatLng(start.first, start.second)).zoom(zoom).build()))
            .apply { onCreate(null) }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) mapView.onPause()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) mapView.onStop()
            mapView.onDestroy()
        }
    }
    return mapView
}

@Composable
internal fun PlaceLocation(
    latitude: String,
    longitude: String,
    editable: Boolean,
    autoLocate: Boolean = false,
    onPick: (Double, Double) -> Unit,
) {
    val context = LocalContext.current
    val pick by rememberUpdatedState(onPick)
    var message by remember { mutableStateOf<String?>(null) }
    var mapOpen by remember { mutableStateOf(false) }
    val point = latitude.toDoubleOrNull()?.let { lat -> longitude.toDoubleOrNull()?.let { lat to it } }
    fun capture() {
        val started = currentLocation(context) { location ->
            message = when {
                location == null -> "No se obtuvo la ubicación. Inténtalo al aire libre."
                else -> {
                    pick(location.latitude, location.longitude)
                    if (onCoast(location.latitude, location.longitude)) null
                    else "Tu ubicación quedó guardada, pero está fuera del mapa de la costa de Tarapacá."
                }
            }
        }
        message = if (started) "Obteniendo ubicación…" else "Activa la ubicación del teléfono."
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.any { it }) capture() else message = "Permite el acceso a la ubicación para registrar las coordenadas."
    }
    LaunchedEffect(Unit) {
        if (autoLocate && editable && point == null && hasLocationPermission(context)) capture()
    }
    if (!editable && point == null) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CoastMiniMap(point, Modifier.fillMaxWidth().height(180.dp).clip(MaterialTheme.shapes.medium)) { if (editable) mapOpen = true }
        Text(
            point?.let { "Lat ${coordinate(it.first)} · Lon ${coordinate(it.second)} · funciona sin señal" }
                ?: "Sin ubicación registrada. El mapa funciona sin señal.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (editable) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { if (hasLocationPermission(context)) capture() else request.launch(locationPermissions) },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
                colors = ButtonDefaults.buttonColors(containerColor = Chart, contentColor = Color.White),
            ) {
                Icon(Icons.Outlined.MyLocation, contentDescription = null, Modifier.padding(end = 6.dp).size(20.dp))
                Text("Mi ubicación")
            }
            OutlinedButton(
                onClick = { mapOpen = true },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
            ) {
                Icon(Icons.Outlined.Map, contentDescription = null, Modifier.padding(end = 6.dp).size(20.dp))
                Text("Ajustar en el mapa")
            }
        }
    }
    if (mapOpen) CoastMapPicker(latitude, longitude, { lat, lon ->
        pick(lat, lon)
        message = null
        mapOpen = false
    }) { mapOpen = false }
}

@Composable
private fun CoastMiniMap(point: Pair<Double, Double>?, modifier: Modifier, onOpen: () -> Unit) {
    val mapView = rememberCoastMapView(point ?: IQUIQUE, if (point != null) 14.0 else 8.5, interactive = false)
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    LaunchedEffect(map, point) {
        val target = point ?: return@LaunchedEffect
        map?.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(target.first, target.second), 14.0))
    }
    Box(modifier.semantics(mergeDescendants = true) {
        contentDescription = if (point != null) "Mapa con la ubicación registrada" else "Mapa de la costa de Tarapacá"
    }) {
        AndroidView({
            mapView.also { view ->
                view.getMapAsync { ready ->
                    map = ready
                    ready.setStyle(Style.Builder().fromUri("asset://map/style.json"))
                }
            }
        }, Modifier.matchParentSize())
        if (point != null) Icon(Icons.Filled.Place, null, Modifier.align(Alignment.Center).offset(y = (-16).dp).size(36.dp),
            tint = MaterialTheme.colorScheme.error)
        Box(Modifier.matchParentSize().clickable(onClickLabel = "Ajustar en el mapa", onClick = onOpen))
        Text("© OpenStreetMap", Modifier.align(Alignment.BottomEnd).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f))
            .padding(horizontal = 4.dp), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
internal fun CoastMapPicker(latitude: String, longitude: String, onPick: (Double, Double) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val (start, saved) = remember { coastStart(latitude, longitude) }
    var target by remember { mutableStateOf(start) }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var permitted by remember { mutableStateOf(hasLocationPermission(context)) }
    val mapView = rememberCoastMapView(start, if (saved) 15.0 else 11.0, interactive = true)

    fun showUser(style: Style) {
        val component = map?.locationComponent ?: return
        if (!component.isLocationComponentActivated) {
            component.activateLocationComponent(LocationComponentActivationOptions.builder(context, style).build())
        }
        enableLocation(component)
    }

    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        permitted = granted.values.any { it }
        if (permitted) map?.style?.let(::showUser) else message = "Permite la ubicación para ver tu posición en el mapa."
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize()) {
            AndroidView({
                mapView.also { view ->
                    view.getMapAsync { ready ->
                        map = ready
                        ready.setLatLngBoundsForCameraTarget(LatLngBounds.from(COAST_NORTH, COAST_EAST, COAST_SOUTH, COAST_WEST))
                        ready.addOnCameraIdleListener { ready.cameraPosition.target?.let { target = it.latitude to it.longitude } }
                        ready.setStyle(Style.Builder().fromUri("asset://map/style.json")) { style -> if (permitted) showUser(style) }
                    }
                }
            }, Modifier.fillMaxSize())

            Icon(Icons.Filled.Place, null, Modifier.align(Alignment.Center).offset(y = (-22).dp).size(44.dp),
                tint = MaterialTheme.colorScheme.error)

            Surface(Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().padding(12.dp),
                shape = MaterialTheme.shapes.large, tonalElevation = 3.dp, shadowElevation = 3.dp) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Mueve el mapa hasta dejar el marcador en el lugar que quieres registrar.", style = MaterialTheme.typography.bodyMedium)
                    Text("Lat ${coordinate(target.first)} · Lon ${coordinate(target.second)}",
                        style = MaterialTheme.typography.titleSmall)
                    message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            }

            FilledTonalButton(
                onClick = {
                    val location = map?.locationComponent?.takeIf { permitted && it.isLocationComponentActivated }?.lastKnownLocation
                    when {
                        !permitted -> request.launch(locationPermissions)
                        location == null -> message = "Buscando tu ubicación. Si estás bajo techo, acércate a una ventana."
                        !onCoast(location.latitude, location.longitude) -> message = "Tu ubicación está fuera de la costa de Tarapacá cubierta por el mapa."
                        else -> {
                            message = null
                            map?.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(location.latitude, location.longitude), 16.0), 600)
                        }
                    }
                },
                modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 16.dp, bottom = 96.dp)
                    .size(56.dp).semantics { contentDescription = "Ir a mi ubicación" },
                contentPadding = PaddingValues(0.dp),
            ) { Icon(Icons.Outlined.MyLocation, null) }

            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("© OpenStreetMap", Modifier.background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f)).padding(horizontal = 4.dp),
                    style = MaterialTheme.typography.labelSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                        colors = ButtonDefaults.outlinedButtonColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Text("Cancelar")
                    }
                    Button(onClick = { onPick(target.first, target.second) }, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) {
                        Text("Usar este punto")
                    }
                }
            }
        }
    }
}

internal val locationPermissions = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

internal fun hasLocationPermission(context: Context) =
    locationPermissions.any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

@SuppressLint("MissingPermission")
internal fun currentLocation(context: Context, onResult: (Location?) -> Unit): Boolean {
    val manager = context.getSystemService(LocationManager::class.java)
    val provider = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).firstOrNull(manager::isProviderEnabled)
        ?: return false
    LocationManagerCompat.getCurrentLocation(manager, provider, null as CancellationSignal?, ContextCompat.getMainExecutor(context)) {
        onResult(it)
    }
    return true
}

@SuppressLint("MissingPermission")
private fun enableLocation(component: LocationComponent) {
    component.isLocationComponentEnabled = true
    component.cameraMode = CameraMode.NONE
    component.renderMode = RenderMode.COMPASS
}
