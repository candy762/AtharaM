package org.example.test

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color as AColor
import android.content.Context
import android.location.Location
import android.os.Bundle
import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.test.ui.theme.TestTheme
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.engine.LocationEngineCallback
import org.maplibre.android.location.engine.LocationEngineRequest
import org.maplibre.android.location.engine.LocationEngineResult
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this) // must run before any MapView is created
        enableEdgeToEdge()
        setContent { TestTheme { MapScreen() } }
    }
}

// ---------------------------------------------------------------- data

data class Pin(val id: Long, val title: String, val lat: Double, val lon: Double)
data class SearchHit(val name: String, val lat: Double, val lon: Double, val distanceM: Double? = null)

private const val LIBERTY_STYLE = "https://tiles.openfreemap.org/styles/liberty"

private const val PINS_SOURCE = "pins-source"
private const val PINS_LAYER = "pins-layer" // 3D extruded pins
private const val TILT_3D = 60.0
private const val ZOOM_STREET = 17.0 // street-level view
private const val ZOOM_MEDIUM = 15.5 // auto-locate: the place plus its surroundings

// ---------------------------------------------------------------- helpers

/**
 * Photon geocoding (OpenStreetMap data, built for search-as-you-type). Public server: fair use, no key needed.
 * [near] biases results toward that point (the map centre) without excluding results elsewhere.
 */
private suspend fun geocode(query: String, near: LatLng? = null): List<SearchHit> = withContext(Dispatchers.IO) {
    val bias = if (near == null) "" else "&lat=${near.latitude}&lon=${near.longitude}"
    val url = URL("https://photon.komoot.io/api/?limit=6&lang=en$bias&q=" + URLEncoder.encode(query, "UTF-8"))
    val c = url.openConnection() as HttpURLConnection
    c.setRequestProperty("User-Agent", "org.example.test-maplibre-demo/1.0")
    c.connectTimeout = 8000; c.readTimeout = 8000
    try {
        val feats = org.json.JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("features")
        (0 until feats.length()).mapNotNull {
            val f = feats.getJSONObject(it)
            val xy = f.getJSONObject("geometry").getJSONArray("coordinates")
            val p = f.getJSONObject("properties")
            // "Name, street, district, city, county, state, country", leaving out what is missing or repeated
            val name = listOf("name", "street", "district", "city", "county", "state", "country")
                .mapNotNull { k -> p.optString(k).takeIf { s -> s.isNotBlank() } }.distinct().joinToString(", ")
            if (name.isBlank()) null
            else {
                val lat = xy.getDouble(1); val lon = xy.getDouble(0)
                SearchHit(name, lat, lon, near?.distanceTo(LatLng(lat, lon)))
            }
        }.sortedBy { it.distanceM ?: Double.MAX_VALUE } // nearest first
    } finally { c.disconnect() }
}

/** "450 m", "3.2 km", "120 km". */
private fun formatDistance(m: Double): String = when {
    m < 1000 -> "${(Math.round(m / 10.0) * 10).toInt()} m"
    m < 10_000 -> "%.1f km".format(m / 1000)
    else -> "${Math.round(m / 1000)} km"
}

/** Hides MapLibre's compass widget for good (disabling it via UiSettings can leave its view on screen). */
private fun hideCompassView(v: android.view.View) {
    if (v is org.maplibre.android.maps.widgets.CompassView) { v.isEnabled = false; v.visibility = android.view.View.GONE; return }
    if (v is ViewGroup) for (i in 0 until v.childCount) hideCompassView(v.getChildAt(i))
}

private fun addPinsLayer(style: Style) {
    style.addSource(GeoJsonSource(PINS_SOURCE, FeatureCollection.fromFeatures(emptyList<Feature>())))
    style.addLayer(
        FillExtrusionLayer(PINS_LAYER, PINS_SOURCE).withProperties(
            fillExtrusionColor(Expression.toColor(Expression.get("color"))),
            fillExtrusionBase(Expression.get("base")),
            fillExtrusionHeight(Expression.get("top")),
            fillExtrusionOpacity(1f),
        )
    )
}

/** Square footprint of [halfM] metres around a point. */
private fun square(lat: Double, lon: Double, halfM: Double): Polygon {
    val dLat = halfM / 111_320.0
    val dLon = halfM / (111_320.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.01))
    val a = Point.fromLngLat(lon - dLon, lat - dLat)
    val ring = listOf(a, Point.fromLngLat(lon + dLon, lat - dLat),
        Point.fromLngLat(lon + dLon, lat + dLat), Point.fromLngLat(lon - dLon, lat + dLat), a)
    return Polygon.fromLngLats(listOf(ring))
}

/** Each pin = a pole + a head, extruded upward from the ground. Sizes scale with zoom so pins stay visible. */
private fun List<Pin>.toCollection(zoom: Double): FeatureCollection {
    val s = 2.0.pow(16.0 - zoom.coerceIn(1.0, 20.0)).coerceAtLeast(0.5) // never shrink below a clearly visible street-level size
    fun part(p: Pin, half: Double, base: Double, top: Double, color: String) =
        Feature.fromGeometry(square(p.lat, p.lon, half * s)).also {
            it.addNumberProperty("id", p.id)
            it.addNumberProperty("base", base * s)
            it.addNumberProperty("top", top * s)
            it.addStringProperty("color", color)
        }
    return FeatureCollection.fromFeatures(flatMap {
        listOf(
            part(it, half = 2.0, base = 0.0, top = 30.5, color = "#424242"),   // pole (pokes into the head: no coplanar faces)
            part(it, half = 8.0, base = 30.0, top = 55.0, color = "#E53935"),  // head
        )
    })
}

private const val KEY_PINS = "saved_pins"

private fun savePins(ctx: Context, pins: List<Pin>) {
    val arr = JSONArray()
    pins.forEach { arr.put(JSONObject().put("id", it.id).put("title", it.title).put("lat", it.lat).put("lon", it.lon)) }
    ctx.getSharedPreferences("map_prefs", Context.MODE_PRIVATE).edit().putString(KEY_PINS, arr.toString()).apply()
}

private fun loadPins(ctx: Context): List<Pin> = runCatching {
    val arr = JSONArray(ctx.getSharedPreferences("map_prefs", Context.MODE_PRIVATE).getString(KEY_PINS, "[]"))
    (0 until arr.length()).map {
        val o = arr.getJSONObject(it)
        Pin(o.getLong("id"), o.getString("title"), o.getDouble("lat"), o.getDouble("lon"))
    }
}.getOrDefault(emptyList())

private const val KEY_RECENTS = "recent_places"
private const val MAX_RECENTS = 8

private fun saveRecents(ctx: Context, list: List<SearchHit>) {
    val arr = JSONArray()
    list.forEach { arr.put(org.json.JSONObject().put("name", it.name).put("lat", it.lat).put("lon", it.lon)) }
    ctx.getSharedPreferences("map_prefs", Context.MODE_PRIVATE).edit().putString(KEY_RECENTS, arr.toString()).apply()
}

private fun loadRecents(ctx: Context): List<SearchHit> = runCatching {
    val arr = JSONArray(ctx.getSharedPreferences("map_prefs", Context.MODE_PRIVATE).getString(KEY_RECENTS, "[]"))
    (0 until arr.length()).map {
        val o = arr.getJSONObject(it)
        SearchHit(o.getString("name"), o.getDouble("lat"), o.getDouble("lon"))
    }
}.getOrDefault(emptyList())

private const val PREFS = "map_prefs"
private const val KEY_CAM = "last_camera"

private fun saveCamera(ctx: Context, p: CameraPosition) {
    val t = p.target ?: return
    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        .putString(KEY_CAM, "${t.latitude},${t.longitude},${p.zoom},${p.bearing},${p.tilt}").apply()
}

private fun loadCamera(ctx: Context): CameraPosition? {
    val v = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CAM, null)?.split(",") ?: return null
    if (v.size != 5) return null
    return runCatching {
        CameraPosition.Builder().target(LatLng(v[0].toDouble(), v[1].toDouble()))
            .zoom(v[2].toDouble()).bearing(v[3].toDouble()).tilt(v[4].toDouble()).build()
    }.getOrNull()
}

// ---------------------------------------------------------------- UI

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("MissingPermission")
@Composable
fun MapScreen() {
    val context = LocalContext.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()

    val mapView = remember { MapView(context).apply { layoutParams = ViewGroup.LayoutParams(-1, -1) } }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var styleVersion by remember { mutableIntStateOf(0) }   // bumps each time a style finishes loading
    var zoom by remember { mutableDoubleStateOf(3.0) }
    var infraTick by remember { mutableIntStateOf(0) } // bumps when the camera settles; drives infrastructure refresh
    var zoomKey by remember { mutableIntStateOf(12) } // zoom in quarter steps; pins rescale smoothly while zooming
    var hasLocation by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED)
    }

    val pins = remember { mutableStateListOf<Pin>().apply { addAll(loadPins(context)) } }
    var selected by remember { mutableStateOf<Pin?>(null) }
    val filterUi = remember { FilterUi(PoiFilter.options) }                                // always-visible category pills
    val transitUi = remember { TransitUi() }                           // jeepney / tricycle terminal card + routes
    val capture = remember { CaptureState() }                          // "Add my business": trace a building outline
    val ownerBuildings = remember { mutableStateListOf<OwnerBuilding>().apply { addAll(OwnerStore.load(context)) } }
    var nextOwnerId by remember { mutableLongStateOf((ownerBuildings.maxOfOrNull { it.id } ?: 0L) + 1L) }
    var selectedOwnerId by remember { mutableStateOf<Long?>(null) }
    var confirmDeleteOwner by remember { mutableStateOf<OwnerBuilding?>(null) }
    var gpsAcc by remember { mutableStateOf<Float?>(null) }
    var scanning by remember { mutableStateOf(false) }                 // radar scan screen is open
    val cardPadPx = (270 * context.resources.displayMetrics.density).toInt() // camera bottom padding that clears the card

    var showModels by remember { mutableStateOf(false) }
    var indoor by remember { mutableStateOf(false) }
    var level by remember { mutableIntStateOf(0) }
    var venue by remember { mutableStateOf<IndoorVenue?>(null) }
    var nextId by remember { mutableLongStateOf((pins.maxOfOrNull { it.id } ?: 0L) + 1L) }

    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<SearchHit>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        hasLocation = it[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                it[Manifest.permission.ACCESS_COARSE_LOCATION] == true
    }

    // --- MapView lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_CREATE -> mapView.onCreate(null)
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> mapView.onDestroy()
                else -> {}
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fun addPin(title: String, lat: Double, lon: Double): Pin {
        val p = Pin(nextId++, title, lat, lon)
        pins.add(p); selected = p
        return p
    }

    // --- one-time map setup + click listeners
    LaunchedEffect(Unit) {
        mapView.getMapAsync { m ->
            map = m
            m.uiSettings.isCompassEnabled = false // compass button removed
            hideCompassView(mapView) // isCompassEnabled=false alone can leave the view visible
            m.uiSettings.isAttributionEnabled = true
            m.setMinZoomPreference(1.0)
            m.setMaxZoomPreference(20.0) // beyond this, tilted extrusions start clipping against the camera
            // start from the last viewed place (or a tilted world view the very first time)
            m.cameraPosition = loadCamera(context) ?: CameraPosition.Builder().zoom(3.0).tilt(TILT_3D).build()
            m.uiSettings.isTiltGesturesEnabled = true
            m.uiSettings.isRotateGesturesEnabled = true // free rotation by gesture
            // Everything that rebuilds GeoJSON waits for the camera to SETTLE. Updating it while the
            // user pinches/pans re-parsed the source every quarter zoom step and made 3D objects flash.
            m.addOnCameraIdleListener {
                zoom = m.cameraPosition.zoom
                zoomKey = (zoom * 4).roundToInt()
                infraTick++
                saveCamera(context, m.cameraPosition)
            }
            m.addOnMapClickListener { latLng ->
                // tracing a building: taps place corners / the entrance and do nothing else
                if (capture.active) { capture.onMapTap(latLng); return@addOnMapClickListener true }
                val pt = m.projection.toScreenLocation(latLng)
                // tap an owner-traced building: show its card
                val st0 = m.style
                if (st0 != null && st0.getLayer(OwnerShapes.SAVED_WALLS) != null) {
                    val ob = m.queryRenderedFeatures(pt, OwnerShapes.SAVED_WALLS, OwnerShapes.SAVED_ROOF).firstOrNull()
                    val oid = ob?.getNumberProperty("id")?.toLong()
                    if (oid != null) { selected = null; selectedOwnerId = oid; return@addOnMapClickListener true }
                }
                selectedOwnerId = null
                // tap a pin: it tilts in 3D (tap it again, or the empty map, to tilt it back). Nothing else for now.
                val st = m.style
                val hit = if (st == null) null else m.queryRenderedFeatures(pt, *PinAnim.tapLayers(st))
                    .firstOrNull { PinAnim.normalize(it) != null }
                PinAnim.onTap(scope, m, hit)
                // a terminal pin: show where its vehicles go; anything else (or empty map) clears the route
                val pid = hit?.let { PinAnim.normalize(it) }?.getStringProperty("pid")
                if (pid != null && pid.startsWith("transit:"))
                    Transit.select(scope, m, transitUi, pid.removePrefix("transit:"), cardPadPx)
                else if (transitUi.terminal != null) Transit.clear(m, transitUi)
                hit != null
            }
            m.addOnMapLongClickListener { latLng ->
                if (capture.active) return@addOnMapLongClickListener true
                addPin("Dropped pin", latLng.latitude, latLng.longitude); true
            }
        }
    }

    // --- load the single 3D style (Liberty)
    LaunchedEffect(map) {
        val m = map ?: return@LaunchedEffect
        m.setStyle(Style.Builder().fromUri(LIBERTY_STYLE)) { style ->
            Buildings.apply(style) // 3D blocks, height-graded colour, underlay + contact shadow (see Buildings.kt)
            MapPalette.apply(style) // slate / white / cyan / mint / off-white palette
            Indoor.addLayers(style)
            Infra.addLayer(style) // real bridges / tunnels / stairs + curved props
            addPinsLayer(style)
            Detail.addLayers(style) // OSM detail + 3D pins for POIs / entrances / parking
            Buildings.addUnderlay(style) // gray underlay beneath the extrusions (hides roof glitches)
            Transit.addLayers(style) // shaded terminal lots + route lines / tricycle zones
            OwnerShapes.addLayers(style) // owner-traced buildings + the live tracing draft (see OwnerBuildings.kt)
            styleVersion++
        }
    }

    // --- persist pins whenever they change
    LaunchedEffect(pins.toList()) { savePins(context, pins.toList()) }

    // --- push pins into the style whenever they (or the style) change
    LaunchedEffect(styleVersion, pins.toList(), zoomKey) {
        val m = map ?: return@LaunchedEffect
        if (styleVersion == 0) return@LaunchedEffect
        Detail.setUserPins(pins.toList()) // dropped pins use the same 3D pin as POIs
        Detail.request(scope, m, m.cameraPosition.zoom)
    }

    // --- real infrastructure (roads, curbs, sidewalks, rails, platforms, bridges, tunnels, stairs):
    //     read lines from the loaded vector tiles, build curved 3D geometry off the main thread, then
    //     swap it in atomically. Retries while tiles are still loading, so nothing needs a nudge to appear.
    var lastInfraKey by remember { mutableStateOf("") }
    LaunchedEffect(styleVersion, infraTick, indoor) {
        val m = map ?: return@LaunchedEffect
        if (styleVersion == 0 || indoor) return@LaunchedEffect
        val z = m.cameraPosition.zoom
        if (z < Infra.MIN_ZOOM) return@LaunchedEffect
        val style = m.style ?: return@LaunchedEffect
        var raw = emptyList<Infra.Raw>()
        for (attempt in 0 until 6) {
            delay(if (attempt == 0) 300L else 1200L) // cancelled automatically if the camera moves again
            raw = Infra.queryRaw(m, style)
            if (raw.isNotEmpty()) break
        }
        if (raw.isEmpty()) return@LaunchedEffect
        val key = "$styleVersion:${raw.size}:${raw.sumOf { it.pts.size }}:${z >= 16.0}"
        if (key == lastInfraKey) return@LaunchedEffect // same data: don't reset the source (that caused flashing)
        val fc = withContext(Dispatchers.Default) { Infra.generate(raw, z) }
        style.getSourceAs<GeoJsonSource>(Infra.SOURCE)?.setGeoJson(fc)
        lastInfraKey = key
    }

    // --- OSM detail (footprints, paths, parking) + 3D pins; refreshed when the camera settles
    LaunchedEffect(styleVersion, infraTick, indoor) {
        val m = map ?: return@LaunchedEffect
        if (styleVersion == 0 || indoor) return@LaunchedEffect
        Detail.request(scope, m, m.cameraPosition.zoom)
    }

    // --- transit terminals (jeepney / tricycle / UV): shaded lots + pins, refreshed when the camera settles
    LaunchedEffect(styleVersion, infraTick, indoor) {
        val m = map ?: return@LaunchedEffect
        if (styleVersion == 0 || indoor) return@LaunchedEffect
        Transit.request(scope, m, transitUi)
    }

    // --- indoor mode: venue visibility, selected floor, hide outdoor buildings
    LaunchedEffect(styleVersion, indoor, level, venue) {
        if (styleVersion == 0) return@LaunchedEffect
        map?.getStyle { Indoor.apply(it, indoor, level, venue); OwnerShapes.setVisible(it, !indoor) }
    }

    // --- owner-traced buildings: draw saved ones (the one being edited is hidden) and hide the imported ones they replace
    LaunchedEffect(styleVersion, ownerBuildings.toList(), capture.editingId) {
        if (styleVersion == 0) return@LaunchedEffect
        map?.getStyle { OwnerShapes.showSaved(it, ownerBuildings.filter { b -> b.id != capture.editingId }) }
    }

    // --- the outline being traced, plus a 3D preview from the details step on
    LaunchedEffect(styleVersion, capture.active, capture.step, capture.corners.toList(), capture.entrance, capture.storeys, capture.roof) {
        if (styleVersion == 0) return@LaunchedEffect
        map?.getStyle { st ->
            if (capture.active) OwnerShapes.showDraft(st, capture.corners.toList(), capture.entrance, capture.storeys,
                capture.roof, capture.step == CaptureState.Step.DETAILS)
            else OwnerShapes.clearDraft(st)
        }
    }

    // --- shapes proposed by the radar scan (selected one drawn stronger)
    LaunchedEffect(styleVersion, capture.proposals.toList(), capture.proposalSel) {
        if (styleVersion == 0) return@LaunchedEffect
        map?.getStyle { OwnerShapes.showProposals(it, capture.proposals.toList(), capture.proposalSel) }
    }

    // --- GPS accuracy readout while tracing
    LaunchedEffect(capture.active, map, hasLocation) {
        while (capture.active) {
            gpsAcc = runCatching {
                map?.locationComponent?.takeIf { it.isLocationComponentActivated }?.lastKnownLocation
                    ?.takeIf { it.hasAccuracy() }?.accuracy
            }.getOrNull()
            kotlinx.coroutines.delay(1000)
        }
    }

    // --- user location: show the blue dot, and center on the user ONCE (no continuous following)
    var centeredOnce by remember { mutableStateOf(false) }
    LaunchedEffect(map, hasLocation, styleVersion) {
        val m = map ?: return@LaunchedEffect
        if (!hasLocation || styleVersion == 0) return@LaunchedEffect
        m.getStyle { style ->
            val lc = m.locationComponent
            if (!lc.isLocationComponentActivated) {
                lc.activateLocationComponent(
                    LocationComponentActivationOptions.builder(context, style).useDefaultLocationEngine(true).build()
                )
            }
            lc.isLocationComponentEnabled = true
            lc.renderMode = RenderMode.COMPASS
            lc.cameraMode = CameraMode.NONE

            if (centeredOnce) return@getStyle
            fun centerOn(loc: Location) {
                m.moveCamera(CameraUpdateFactory.newCameraPosition(
                    CameraPosition.Builder(m.cameraPosition)
                        .target(LatLng(loc.latitude, loc.longitude)).zoom(ZOOM_STREET).tilt(TILT_3D).build()))
                centeredOnce = true
            }
            val last = lc.lastKnownLocation
            if (last != null) {
                centerOn(last)
            } else {
                // no fix yet: wait for the first one, center once, then stop listening
                val engine = lc.locationEngine
                val cb = object : LocationEngineCallback<LocationEngineResult> {
                    override fun onSuccess(result: LocationEngineResult?) {
                        val loc = result?.lastLocation ?: return
                        if (!centeredOnce) centerOn(loc)
                        engine?.removeLocationUpdates(this)
                    }
                    override fun onFailure(exception: Exception) {}
                }
                engine?.requestLocationUpdates(
                    LocationEngineRequest.Builder(1000L)
                        .setPriority(LocationEngineRequest.PRIORITY_HIGH_ACCURACY).build(),
                    cb, Looper.getMainLooper()
                )
            }
        }
    }

    // --- ask for permission on first launch
    LaunchedEffect(Unit) {
        if (!hasLocation) permissionLauncher.launch(
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        )
    }

    fun flyTo(lat: Double, lon: Double, zoom: Double = ZOOM_STREET) {
        val m = map ?: return
        if (m.locationComponent.isLocationComponentActivated) m.locationComponent.cameraMode = CameraMode.NONE
        m.animateCamera(CameraUpdateFactory.newCameraPosition(
            CameraPosition.Builder().target(LatLng(lat, lon)).zoom(zoom).tilt(TILT_3D).build()
        ), 1500)
    }

    // ---- "Add my business": trace the outline, enter details, save on this phone
    fun cameraTo(target: LatLng?, zoom: Double, tilt: Double) {
        val m = map ?: return
        val b = CameraPosition.Builder(m.cameraPosition).zoom(zoom).tilt(tilt)
        if (target != null) b.target(target)
        m.animateCamera(CameraUpdateFactory.newCameraPosition(b.build()), 800)
    }

    fun startCapture(edit: OwnerBuilding? = null) {
        val m = map ?: return
        selected = null; selectedOwnerId = null
        if (transitUi.terminal != null) Transit.clear(m, transitUi)
        PinAnim.onTap(scope, m, null)
        capture.begin(edit)
        if (m.locationComponent.isLocationComponentActivated) m.locationComponent.cameraMode = CameraMode.NONE
        val here = runCatching { m.locationComponent.takeIf { it.isLocationComponentActivated }?.lastKnownLocation }.getOrNull()
        val target = edit?.let { OwnerGeo.centroid(it.corners) }
            ?: here?.let { LatLng(it.latitude, it.longitude) } ?: m.cameraPosition.target
        cameraTo(target, 19.5, 0.0) // flat and close: easiest to tap corners accurately
    }

    fun captureGpsCorner() {
        val loc = runCatching { map?.locationComponent?.takeIf { it.isLocationComponentActivated }?.lastKnownLocation }.getOrNull()
        when {
            loc == null -> capture.message = "No GPS fix yet. Turn on location, or tap the corner on the map."
            loc.hasAccuracy() && loc.accuracy > 25f ->
                capture.message = "GPS is only accurate to ±${loc.accuracy.toInt()} m here. Move to open sky, or tap the corner on the map."
            else -> capture.addCorner(LatLng(loc.latitude, loc.longitude))
        }
    }

    fun captureNext() {
        OwnerGeo.validate(capture.corners.toList())?.let { capture.message = it; return }
        capture.message = null; capture.step = CaptureState.Step.DETAILS
        cameraTo(OwnerGeo.centroid(capture.corners.toList()), maxOf(map?.cameraPosition?.zoom ?: 18.5, 18.5), 55.0)
    }

    fun captureSave() {
        val corners = capture.corners.toList()
        OwnerGeo.validate(corners)?.let { capture.message = it; return }
        val id = capture.editingId ?: nextOwnerId++
        val b = OwnerBuilding(id, capture.name.trim(), capture.category, capture.storeys, capture.roof, corners, capture.entrance,
            System.currentTimeMillis())
        val i = ownerBuildings.indexOfFirst { it.id == id }
        if (i >= 0) ownerBuildings[i] = b else {
            ownerBuildings.add(b)
            val at = b.entrance ?: OwnerGeo.centroid(corners) // the business pin goes at the door, else the middle
            addPin(b.name, at.latitude, at.longitude)
        }
        OwnerStore.save(context, ownerBuildings.toList())
        capture.end()
        cameraTo(null, maxOf(map?.cameraPosition?.zoom ?: 18.0, 18.0), TILT_3D)
    }

    fun selectProposal(i: Int) {
        val p = capture.proposals.getOrNull(i) ?: return
        capture.proposalSel = i
        cameraTo(OwnerGeo.centroid(p.corners), maxOf(map?.cameraPosition?.zoom ?: 19.0, 19.0), 0.0)
    }

    /** The scanned shape is the owner's own building: load it into the outline tool, where it can still be redrawn. */
    fun proposalIsMine(i: Int) {
        val p = capture.proposals.getOrNull(i) ?: return
        capture.corners.clear(); capture.corners.addAll(p.corners)
        capture.storeys = p.storeys; capture.entrance = null
        capture.proposals.removeAt(i); capture.proposalSel = 0
    }

    /** A neighbouring building the owner confirms: saved as an unnamed, unverified building on this phone. */
    fun proposalAsNearby(i: Int) {
        val p = capture.proposals.getOrNull(i) ?: return
        ownerBuildings.add(OwnerBuilding(nextOwnerId++, "Nearby building", "Other", p.storeys, Roof.FLAT, p.corners, null,
            System.currentTimeMillis(), source = "owner-scan"))
        OwnerStore.save(context, ownerBuildings.toList())
        capture.proposals.removeAt(i); capture.proposalSel = 0
    }

    fun proposalDiscard(i: Int) {
        if (i in capture.proposals.indices) { capture.proposals.removeAt(i); capture.proposalSel = 0 }
    }

    fun captureCancel() { capture.end(); cameraTo(null, map?.cameraPosition?.zoom ?: 18.0, TILT_3D) }

    /** A text search starts fresh: reset the picked pills and the map filter, and drop the selected pin. */
    fun resetFilters() {
        filterUi.clear()
        selected = null
        map?.let { mp ->
            mp.style?.let { PoiFilter.set(it, emptyList()) }
            PinAnim.onTap(scope, mp, null)
        }
    }

    var searchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var lastQuery by remember { mutableStateOf("") }   // the query last sent, so a pending auto-search never repeats it
    var showSearchHint by remember { mutableStateOf(false) }
    var searchFocused by remember { mutableStateOf(false) }
    var confirmClearRecents by remember { mutableStateOf(false) }
    var undoRecent by remember { mutableStateOf<Pair<Int, SearchHit>?>(null) }   // the last single recent removed, and where it was
    val imeOpen = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0
    val recents = remember { mutableStateListOf<SearchHit>().apply { addAll(loadRecents(context)) } }

    fun fetchHits(q: String) {
        searchJob?.cancel()
        lastQuery = q
        searching = true; searchError = null
        searchJob = scope.launch {
            try {
                // bias toward, and measure distance from, the map centre (read before the request goes out)
                val near = runCatching { map?.cameraPosition?.target }.getOrNull()
                hits = geocode(q, near); if (hits.isEmpty()) searchError = "No results"
            }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { searchError = "Search failed: ${e.message}" }
            searching = false
        }
    }

    /** Pressing search: close the keyboard, start fresh (pills, filter, selected pin) and look the text up now. */
    fun runSearch() {
        if (query.isBlank()) return
        keyboard?.hide(); focusManager.clearFocus()
        resetFilters()
        fetchHits(query.trim())
    }

    /** Picking a place (from the results or from the recent list): start fresh, drop a pin there, remember it. */
    fun pickHit(h: SearchHit) {
        resetFilters()
        addPin(h.name.substringBefore(","), h.lat, h.lon)
        flyTo(h.lat, h.lon); hits = emptyList(); keyboard?.hide(); focusManager.clearFocus()
        recents.removeAll { it.name == h.name }
        recents.add(0, SearchHit(h.name, h.lat, h.lon))   // the distance is only valid for the search it came from
        while (recents.size > MAX_RECENTS) recents.removeAt(recents.lastIndex)
        saveRecents(context, recents.toList())
    }

    // search as you type: only after a pause and from 3 characters on
    LaunchedEffect(query) {
        val q = query.trim()
        if (q.length < 3) {
            searchJob?.cancel(); searching = false; lastQuery = ""
            if (q.isEmpty()) { hits = emptyList(); searchError = null }
            return@LaunchedEffect
        }
        if (q == lastQuery) return@LaunchedEffect
        kotlinx.coroutines.delay(1000)
        fetchHits(q)
    }

    // the undo offer for a removed recent lasts 5 seconds
    LaunchedEffect(undoRecent) {
        if (undoRecent != null) { kotlinx.coroutines.delay(5000); undoRecent = null }
    }

    // the "Searching…" hint only appears when a search takes longer than 300 ms, so quick ones don't flicker
    LaunchedEffect(searching) {
        if (searching) { kotlinx.coroutines.delay(300); showSearchHint = true } else showSearchHint = false
    }

    if (confirmClearRecents) {
        AlertDialog(
            onDismissRequest = { confirmClearRecents = false },
            title = { Text("Clear all recent searches?") },
            text = { Text("This removes every place in your recent list.") },
            confirmButton = {
                TextButton({ recents.clear(); saveRecents(context, emptyList()); undoRecent = null; confirmClearRecents = false }) { Text("Clear") }
            },
            dismissButton = { TextButton({ confirmClearRecents = false }) { Text("Cancel") } },
        )
    }

    Box(Modifier.fillMaxSize()) {
        AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())

        // ---- search bar + results (hidden while tracing a building)
        if (!capture.active) Column(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp)) {
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth()
                    .shadow(2.dp, androidx.compose.foundation.shape.CircleShape, clip = false)
                    .onFocusChanged { searchFocused = it.isFocused },
                singleLine = true,
                shape = androidx.compose.foundation.shape.CircleShape,
                placeholder = { Text("Search places…") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = "Search") },
                trailingIcon = {
                    if (searching) Row(Modifier.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        // the placeholder is hidden once text is typed, so the hint sits beside the spinner instead
                        if (showSearchHint) {
                            Text("Searching…", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(8.dp))
                        }
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                    else if (query.isNotEmpty()) IconButton({ query = ""; hits = emptyList(); searchError = null }) {
                        Icon(Icons.Default.Close, contentDescription = "Clear")
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { runSearch() }),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    focusedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
                    unfocusedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
                ),
            )
            // hidden while the keyboard is open for typing a search
            if (!imeOpen) {
                FilterBar(filterUi, onChange = {
                    map?.let { m ->
                        val st = m.style
                        st?.let { PoiFilter.set(it, filterUi.options) }
                        // auto-locate: fly to the nearest place (map places or dropped pins) matching the picked pills
                        val center = m.cameraPosition.target
                        val hit = if (st != null && center != null) PoiFilter.nearest(st, center) else null
                        val g = hit?.geometry() as? org.maplibre.geojson.Point
                        val pinHit = if (center == null || filterUi.options.isEmpty()) null
                            else pins.filter { PoiFilter.matchesPin(it.title) }.minByOrNull { PoiFilter.distSq(center, it.lat, it.lon) }
                        val mapD = if (g != null && center != null) PoiFilter.distSq(center, g.latitude(), g.longitude()) else Double.MAX_VALUE
                        val pinD = if (pinHit != null && center != null) PoiFilter.distSq(center, pinHit.lat, pinHit.lon) else Double.MAX_VALUE
                        if (pinHit != null && pinD <= mapD) {
                            PinAnim.onTap(scope, m, null)          // release any selected map place
                            flyTo(pinHit.lat, pinHit.lon, ZOOM_MEDIUM)
                            selected = pinHit                      // opens the dropped pin's card
                        } else if (hit != null && g != null) {
                            selected = null
                            flyTo(g.latitude(), g.longitude(), ZOOM_MEDIUM)
                            if (PinAnim.normalize(hit)?.getStringProperty("pid") != PinAnim.current) PinAnim.onTap(scope, m, hit)
                        } else {
                            PinAnim.onTap(scope, m, null) // drop any selected pin: it may have just been filtered out
                            if (filterUi.options.isNotEmpty())
                                android.widget.Toast.makeText(context, "None found on the loaded map. Zoom in or pan, then tap again.",
                                    android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                })
            }
            if (imeOpen && searchFocused && query.isBlank() && (recents.isNotEmpty() || undoRecent != null)) {
                Card(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Recent searches", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (recents.isNotEmpty()) TextButton({ confirmClearRecents = true }) { Text("Clear") }
                    }
                    undoRecent?.let { (index, removed) ->
                        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Removed “${removed.name.substringBefore(",")}”", Modifier.weight(1f), maxLines = 1,
                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton({
                                recents.add(index.coerceIn(0, recents.size), removed)
                                saveRecents(context, recents.toList()); undoRecent = null
                            }) { Text("Undo") }
                        }
                        HorizontalDivider()
                    }
                    recents.toList().forEach { h ->
                        Row(Modifier.fillMaxWidth().clickable { pickHit(h) }.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(h.name, Modifier.weight(1f).padding(vertical = 12.dp), maxLines = 2)
                            IconButton({
                                undoRecent = recents.indexOfFirst { it.name == h.name }.takeIf { it >= 0 }?.let { it to h }
                                recents.removeAll { it.name == h.name }; saveRecents(context, recents.toList())
                            }) {
                                Icon(Icons.Default.Close, contentDescription = "Remove from recent searches",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
            if (hits.isNotEmpty() || searchError != null) {
                Card(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    searchError?.let { Text(it, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    hits.forEach { h ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { pickHit(h) }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(h.name, Modifier.weight(1f), maxLines = 2)
                            h.distanceM?.let {
                                Text(formatDistance(it), Modifier.padding(start = 12.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }

        // ---- right-hand controls
        Column(
            Modifier.align(Alignment.CenterEnd).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.End,
        ) {
            SmallFloatingActionButton(onClick = {
                if (!hasLocation) {
                    permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                } else map?.locationComponent?.takeIf { it.isLocationComponentActivated }?.lastKnownLocation?.let {
                    flyTo(it.latitude, it.longitude)
                }
            }) {
                val c = LocalContentColor.current
                Canvas(Modifier.size(24.dp).semantics { contentDescription = "My location" }) {
                    val ctr = Offset(size.width / 2, size.height / 2)
                    val r = size.minDimension * 0.28f
                    val w = 2.dp.toPx()
                    drawCircle(c, radius = r, center = ctr, style = Stroke(w))          // ring
                    drawCircle(c, radius = r * 0.45f, center = ctr)                      // center dot
                    val tick = size.minDimension * 0.16f
                    val edge = size.minDimension / 2
                    drawLine(c, Offset(ctr.x, ctr.y - edge), Offset(ctr.x, ctr.y - edge + tick), w)
                    drawLine(c, Offset(ctr.x, ctr.y + edge), Offset(ctr.x, ctr.y + edge - tick), w)
                    drawLine(c, Offset(ctr.x - edge, ctr.y), Offset(ctr.x - edge + tick, ctr.y), w)
                    drawLine(c, Offset(ctr.x + edge, ctr.y), Offset(ctr.x + edge - tick, ctr.y), w)
                }
            }
            SmallFloatingActionButton(onClick = {
                val m = map ?: return@SmallFloatingActionButton
                if (indoor) { indoor = false } else {
                    val v = venue ?: Indoor.demoVenue(m.cameraPosition.target ?: LatLng(0.0, 0.0)).also { venue = it }
                    level = 0; indoor = true
                    flyTo(v.origin.latitude, v.origin.longitude, 19.0)
                }
            }) { Text(if (indoor) "Out" else "In") }
            SmallFloatingActionButton(onClick = { showModels = true }) { Text("GLB") }
        }

        // ---- "Add my business": entry button, tracing banner + panel, owner building card
        if (!capture.active && !indoor && selected == null && transitUi.terminal == null && selectedOwnerId == null) {
            ExtendedFloatingActionButton(
                onClick = { startCapture() },
                modifier = Modifier.align(Alignment.BottomStart).navigationBarsPadding().padding(16.dp),
            ) { Text("Add my business") }
        }
        if (capture.active) {
            CaptureBanner(capture, Modifier.align(Alignment.TopCenter).statusBarsPadding())
            if (capture.proposals.isNotEmpty()) ProposalReview(
                capture,
                onSelect = { selectProposal(it) },
                onMine = { proposalIsMine(it) },
                onNearby = { proposalAsNearby(it) },
                onDiscard = { proposalDiscard(it) },
                onDone = { capture.proposals.clear(); capture.proposalSel = 0 },
                onRescan = { capture.proposals.clear(); scanning = true },
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding(),
            ) else CapturePanel(
                capture, gpsAcc,
                onGpsCorner = { captureGpsCorner() },
                onScan = { capture.message = null; scanning = true },
                onNext = { captureNext() },
                onBack = {
                    capture.step = CaptureState.Step.TRACE; capture.pickingEntrance = false; capture.message = null
                    cameraTo(null, maxOf(map?.cameraPosition?.zoom ?: 19.0, 19.0), 0.0)
                },
                onSave = { captureSave() },
                onCancel = { captureCancel() },
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().imePadding(),
            )
        } else if (selected == null && transitUi.terminal == null) ownerBuildings.firstOrNull { it.id == selectedOwnerId }?.let { b ->
            OwnerBuildingCard(
                b,
                onEdit = { startCapture(b) },
                onDelete = { confirmDeleteOwner = b },
                onClose = { selectedOwnerId = null },
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding(),
            )
        }
        confirmDeleteOwner?.let { b ->
            AlertDialog(
                onDismissRequest = { confirmDeleteOwner = null },
                title = { Text("Delete “${b.name}”?") },
                text = { Text("The traced building is removed from this phone and the imported shape comes back. Its pin stays until you remove it.") },
                confirmButton = {
                    TextButton({
                        ownerBuildings.remove(b); OwnerStore.save(context, ownerBuildings.toList())
                        selectedOwnerId = null; confirmDeleteOwner = null
                    }) { Text("Delete") }
                },
                dismissButton = { TextButton({ confirmDeleteOwner = null }) { Text("Cancel") } },
            )
        }

        // ---- floor selector (indoor mode only)
        if (indoor) venue?.let { v ->
            Column(
                Modifier.align(Alignment.CenterStart).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                v.levels.reversed().forEach { lv ->
                    SmallFloatingActionButton(
                        onClick = { level = lv },
                        containerColor = if (lv == level) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surface,
                    ) { Text("L$lv") }
                }
            }
        }

        // ---- transit terminal card (route chips, tricycle zone note)
        if (transitUi.terminal != null) {
            TransitCard(
                ui = transitUi,
                onFocus = { key -> map?.let { Transit.focus(it, transitUi, key) } },
                onZoom = { map?.let { Transit.zoomToRoutes(it, transitUi, cardPadPx) } },
                onRetry = { transitUi.terminal?.let { t -> map?.let { Transit.select(scope, it, transitUi, t.id, cardPadPx) } } },
                onClose = { map?.let { m -> Transit.clear(m, transitUi); PinAnim.onTap(scope, m, null) } },
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp),
            )
        }

        // ---- marker popup
        if (transitUi.terminal == null) selected?.let { pin ->
            Card(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp).fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(pin.title, style = MaterialTheme.typography.titleMedium)
                    Text("%.5f, %.5f".format(pin.lat, pin.lon), style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton({ flyTo(pin.lat, pin.lon) }) { Text("Zoom") }
                        TextButton({ pins.remove(pin); selected = null }) { Text("Remove") }
                        TextButton({ selected = null }) { Text("Close") }
                    }
                }
            }
        }

        // ---- radar scan: camera + compass, drawn over everything while it is open
        if (scanning) ScanScreen(
            locationProvider = { runCatching { map?.locationComponent?.takeIf { it.isLocationComponentActivated }?.lastKnownLocation }.getOrNull() },
            onDone = { origin, found ->
                scanning = false
                capture.proposals.clear(); capture.proposals.addAll(found); capture.proposalSel = 0
                cameraTo(origin, 19.0, 0.0)
            },
            onCancel = { scanning = false },
        )

        // ---- glTF model map (WebView: MapLibre GL JS + three.js), drawn over everything
        if (showModels) {
            ModelMapScreen(hasLocation = hasLocation, onClose = {
                loadCamera(context)?.let { map?.moveCamera(CameraUpdateFactory.newCameraPosition(it)) }
                showModels = false
            })
        }
    }
}
