package org.example.test

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.mapbox.bindgen.Value
import com.mapbox.geojson.Point
import com.mapbox.maps.CameraOptions
import com.mapbox.maps.MapView
import com.mapbox.maps.Style
import com.mapbox.maps.plugin.animation.MapAnimationOptions.Companion.mapAnimationOptions
import com.mapbox.maps.plugin.animation.camera
import com.mapbox.maps.plugin.locationcomponent.OnIndicatorPositionChangedListener
import com.mapbox.maps.plugin.locationcomponent.location
import org.example.test.ui.theme.TestTheme

/**
 * Mapbox Standard style: real 3D terrain, detailed 3D buildings and landmarks, elevated structures
 * (bridges, overpasses), dynamic lighting with shadows. All of it comes from the style itself, so
 * there is no hand-built geometry here: pitch the map and you get terrain + buildings.
 *
 * Needs a PUBLIC Mapbox token (pk...) in res/values/mapbox_access_token.xml and an internet connection.
 */
class MapboxActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { TestTheme { MapboxScreen() } }
    }
}

private const val IMPORT_ID = "basemap" // id of the Standard style import

private class Place(val name: String, val lon: Double, val lat: Double, val zoom: Double, val pitch: Double, val bearing: Double)

// chosen so terrain, towers and big bridges are all easy to see
private val PLACES = listOf(
    Place("San Francisco", -122.4194, 37.7749, 15.6, 68.0, 20.0),
    Place("New York", -74.0110, 40.7061, 15.8, 66.0, 330.0),
    Place("Zermatt", 7.7491, 46.0207, 13.4, 72.0, 200.0),
    Place("Hong Kong", 114.1628, 22.2855, 15.2, 68.0, 160.0),
)
private val LIGHTS = listOf("day", "dusk", "night", "dawn")

private fun applyConfig(style: Style, light: String, objects3d: Boolean) {
    style.setStyleImportConfigProperty(IMPORT_ID, "lightPreset", Value.valueOf(light))
    style.setStyleImportConfigProperty(IMPORT_ID, "show3dObjects", Value.valueOf(objects3d))
}

private fun flyTo(mv: MapView, p: Place) {
    mv.camera.flyTo(
        CameraOptions.Builder().center(Point.fromLngLat(p.lon, p.lat)).zoom(p.zoom).pitch(p.pitch).bearing(p.bearing).build(),
        mapAnimationOptions { duration(3500) },
    )
}

private fun goToMe(mv: MapView) {
    mv.location.updateSettings { enabled = true; pulsingEnabled = true }
    val once = object : OnIndicatorPositionChangedListener {
        override fun onIndicatorPositionChanged(point: Point) {
            mv.camera.flyTo(
                CameraOptions.Builder().center(point).zoom(16.5).pitch(66.0).build(),
                mapAnimationOptions { duration(2500) },
            )
            mv.location.removeOnIndicatorPositionChangedListener(this)
        }
    }
    mv.location.addOnIndicatorPositionChangedListener(once)
}

@Composable
private fun MapboxScreen() {
    val context = LocalContext.current
    val token = remember { context.getString(R.string.mapbox_access_token) }
    if (!token.startsWith("pk.")) {
        Box(Modifier.fillMaxSize().statusBarsPadding().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                "Mapbox token missing.\n\nPut your PUBLIC token (starts with pk.) in\n" +
                    "app/src/main/res/values/mapbox_access_token.xml and rebuild.\n\n" +
                    "Get one at account.mapbox.com/access-tokens",
            )
        }
        return
    }

    var light by remember { mutableStateOf("day") }
    var objects3d by remember { mutableStateOf(true) }
    var mapView by remember { mutableStateOf<MapView?>(null) }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.any { it }) mapView?.let { goToMe(it) }
    }

    // re-apply when the user flips a switch
    LaunchedEffect(light, objects3d, mapView) {
        mapView?.mapboxMap?.getStyle { applyConfig(it, light, objects3d) }
    }

    Box(Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                MapView(ctx).also { mv ->
                    val start = PLACES.first()
                    mv.mapboxMap.setCamera(
                        CameraOptions.Builder().center(Point.fromLngLat(start.lon, start.lat))
                            .zoom(start.zoom).pitch(start.pitch).bearing(start.bearing).build()
                    )
                    mv.mapboxMap.loadStyle(Style.STANDARD) { style -> applyConfig(style, light, objects3d) }
                    mapView = mv
                }
            },
        )

        // places
        Row(
            Modifier.align(Alignment.TopStart).statusBarsPadding().padding(8.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PLACES.forEach { p -> FilledTonalButton(onClick = { mapView?.let { flyTo(it, p) } }) { Text(p.name) } }
        }

        // controls
        Column(
            Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.End,
        ) {
            FilledTonalButton(onClick = {
                permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }) { Text("My location") }
            FilledTonalButton(onClick = { light = LIGHTS[(LIGHTS.indexOf(light) + 1) % LIGHTS.size] }) { Text("Light: $light") }
            FilledTonalButton(onClick = { objects3d = !objects3d }) { Text(if (objects3d) "3D objects: on" else "3D objects: off") }
        }
    }
}
