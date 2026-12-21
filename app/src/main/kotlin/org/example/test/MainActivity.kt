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
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.res.painterResource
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
        // light mode only: dark status / navigation bar icons whatever the system theme is
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(AColor.TRANSPARENT, AColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(AColor.TRANSPARENT, AColor.TRANSPARENT),
        )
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

/** Adds extruded buildings if the style has an OpenMapTiles source but no 3D layer yet. */
private fun ensureBuildings3D(style: Style) {
    if (style.getSource("openmaptiles") == null) return
    if (style.layers.any { it.id == "building-3d" || it.id == "buildings-3d" }) return
    val layer = FillExtrusionLayer("buildings-3d", "openmaptiles").withSourceLayer("building")
    layer.minZoom = 14f
    layer.setProperties(
        fillExtrusionColor(AColor.rgb(205, 200, 195)),
        fillExtrusionHeight(Expression.get("render_height")),
        fillExtrusionBase(Expression.get("render_min_height")),
        fillExtrusionOpacity(0.85f),
    )
    style.addLayer(layer)
}

/** Make sure no building extrusion layer switches itself off at high (street-level) zoom. */
private fun keepExtrusionsVisible(style: Style) {
    style.layers.filterIsInstance<FillExtrusionLayer>()
        .filter { it.id.contains("building") }
        .forEach { it.maxZoom = 24f }
}

/**
 * Buildings are solid, opaque light gray (#D3D8DE). Zoomed out (before the 3D blocks appear) they are
 * flat filled squares from the style's own 2D building layer; zoomed in they are 3D blocks with real height.
 */
private fun solidBuildings(style: Style) {
    style.layers.filterIsInstance<org.maplibre.android.style.layers.FillLayer>()
        .filter { it.id.contains("building") && it.id != BUILDING_GROUND }
        .forEach {
            it.maxZoom = 24f // the 2D footprint no longer fades away at the zoom where the 3D blocks start
            it.setProperties(
                fillColor(AColor.parseColor("#D3D8DE")),
                fillOutlineColor(AColor.parseColor("#D3D8DE")), // no light outline: a plain filled square
                fillOpacity(1f),
            )
        }
    style.layers.filterIsInstance<FillExtrusionLayer>()
        .filter { it.id.contains("building") }
        .forEach {
            it.setProperties(
                fillExtrusionColor(AColor.parseColor("#D3D8DE")),
                fillExtrusionOpacity(1f),
            )
        }
}

/** Hides MapLibre's compass widget for good (disabling it via UiSettings can leave its view on screen). */
private fun hideCompassView(v: android.view.View) {
    if (v is org.maplibre.android.maps.widgets.CompassView) { v.isEnabled = false; v.visibility = android.view.View.GONE; return }
    if (v is ViewGroup) for (i in 0 until v.childCount) hideCompassView(v.getChildAt(i))
}

private const val BUILDING_GROUND = "building-ground-fill"

/**
 * Safety net for roof glitches: a flat, opaque gray fill of every building footprint on the ground,
 * right beneath the extrusions. If a roof triangle fails to draw (bad polygon, coplanar parts), the viewer
 * sees gray instead of the white / park colour showing through. Same colour as the walls, so a healthy
 * roof is unaffected.
 */
private fun ensureBuildingGround(style: Style) {
    if (style.getSource("openmaptiles") == null) return
    if (style.getLayer(BUILDING_GROUND) != null) return
    val ext = style.layers.firstOrNull { it is FillExtrusionLayer && it.id.contains("building") } as? FillExtrusionLayer ?: return
    val fill = org.maplibre.android.style.layers.FillLayer(BUILDING_GROUND, "openmaptiles").withSourceLayer("building")
    fill.minZoom = 14f // only where the 3D blocks are; the 2D layer above covers lower zooms
    fill.setProperties(
        fillColor(AColor.parseColor("#B9C1C9")), // a bit darker than the roofs so it reads as shade, not as a hole
        fillOpacity(1f),
        fillAntialias(false),
    )
    runCatching { ext.filter?.let { fill.setFilter(it) } }
    style.addLayerBelow(fill, ext.id)
}

private const val CONTACT_SHADOW = "building-contact-shadow"

/**
 * Cheap "ambient occlusion": a soft, blurred dark halo along building footprints at ground
 * level, drawn beneath the building extrusions. Approximates contact shadows only; it does
 * not shade wall corners. Works with whichever building extrusion layer the style provides.
 */
private fun ensureContactShadow(style: Style) {
    if (style.getSource("openmaptiles") == null) return
    if (style.getLayer(CONTACT_SHADOW) != null) return
    val ext = style.layers.firstOrNull { it is FillExtrusionLayer && it.id.contains("building") } as? FillExtrusionLayer ?: return
    val shadow = LineLayer(CONTACT_SHADOW, "openmaptiles").withSourceLayer("building").withProperties(
        lineColor(AColor.BLACK),
        lineOpacity(0.18f),
        lineBlur(6f),
        lineJoin(Property.LINE_JOIN_ROUND), // mitre joins were drawing black spikes at every corner
        lineCap(Property.LINE_CAP_ROUND),
        lineWidth(
            Expression.interpolate(
                Expression.linear(), Expression.zoom(),
                Expression.stop(15, 3f), Expression.stop(19, 14f),
            )
        ),
    )
    // only outline buildings that are really extruded, so no shadow appears under a missing building
    runCatching { ext.filter?.let { shadow.setFilter(it) } }
    style.addLayerBelow(shadow, ext.id)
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
    var selected by remember { mutableStateOf<Pin?>(null) }          // a dropped pin whose sheet is open
    val fp = remember { FootprintEditor(FpStore.load(context)) }     // building-polygon ("pin footprint") tool
    var dropPin by remember { mutableStateOf<Pin?>(null) }           // pin just dropped by the pin button: its "Dropped pin" sheet is open
    var fpPinId by remember { mutableStateOf<Long?>(null) }          // pin that started the footprint tool: moves to the new footprint's centre when saved
    var fpIdsBefore by remember { mutableStateOf<Set<Any>>(emptySet()) }
    var gettingFix by remember { mutableStateOf(false) }             // waiting for an accurate GPS fix before dropping the pin
    val fixCancel = remember { arrayOfNulls<() -> Unit>(1) }         // cancels that wait
    DisposableEffect(Unit) { onDispose { fixCancel[0]?.invoke() } }
    var dropBarPx by remember { mutableIntStateOf(0) }               // measured height of that sheet (lifts the buttons)
    var fpBarPx by remember { mutableIntStateOf(0) }                 // measured height of the footprint toolbar (lifts the buttons)
    var transitCardPx by remember { mutableIntStateOf(0) }           // measured height of the transit card (lifts the locate button)
    var place by remember { mutableStateOf<PlaceInfo?>(null) }       // a map pin whose sheet is open
    val filterUi = remember { FilterUi(PoiFilter.options) }                                // always-visible category pills
    val transitUi = remember { TransitUi() }                           // jeepney / tricycle terminal card + routes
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
            m.uiSettings.isLogoEnabled = false         // MapLibre logo hidden
            m.uiSettings.isAttributionEnabled = false  // "i" button hidden (data credit: OpenStreetMap contributors, OpenFreeMap)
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
            FpTouch.attach(mapView, m, fp) // drag vertices / midpoints / move-all handle while the footprint tool is active
            m.addOnMapClickListener { latLng ->
                if (fp.mode != FpMode.Off) { FpTap.onMapTap(context, m, fp, latLng); return@addOnMapClickListener true }
                val pt = m.projection.toScreenLocation(latLng)
                // tap a pin: it tilts in 3D (tap it again, or the empty map, to tilt it back). Nothing else for now.
                val st = m.style
                val hit = if (st == null) null else m.queryRenderedFeatures(pt, *PinAnim.tapLayers(st))
                    .firstOrNull { PinAnim.normalize(it) != null }
                // tap a saved building polygon (and no pin): open it for editing
                if (hit == null && FpTap.openSavedAt(context, m, fp, latLng)) {
                    selected = null; place = null; PinAnim.onTap(scope, m, null)
                    if (transitUi.terminal != null) Transit.clear(m, transitUi)
                    return@addOnMapClickListener true
                }
                val before = PinAnim.current
                PinAnim.onTap(scope, m, hit)
                val norm = hit?.let { PinAnim.normalize(it) }
                // a terminal pin: show where its vehicles go; anything else (or empty map) clears the route
                val pid = norm?.getStringProperty("pid")
                if (pid != null && pid.startsWith("transit:"))
                    Transit.select(scope, m, transitUi, pid.removePrefix("transit:"), cardPadPx)
                else if (transitUi.terminal != null) Transit.clear(m, transitUi)
                // info sheet: opens for the newly selected pin; closes on un-select, on a terminal (own card) or on empty map
                val sheetPx = (PlaceSheetSpec.heightDp(context.resources.configuration.screenHeightDp) + 24f) * context.resources.displayMetrics.density
                if (pid == null || pid == before || pid.startsWith("transit:")) { selected = null; place = null }
                else if (pid.startsWith("drop:")) {
                    place = null
                    selected = pins.firstOrNull { it.id.toString() == pid.removePrefix("drop:") }
                    selected?.let { revealAbove(m, it.lat, it.lon, sheetPx, mapView.height.toFloat()) }
                } else {
                    selected = null
                    place = placeInfoOf(norm)
                    place?.let { revealAbove(m, it.lat, it.lon, sheetPx, mapView.height.toFloat()) }
                }
                hit != null
            }
            m.addOnMapLongClickListener { latLng ->
                when (fp.mode) {
                    FpMode.Draw -> fp.addVertex(Pt(latLng.latitude, latLng.longitude)) // long-press: a point even on top of a building
                    FpMode.Edit -> {}
                    FpMode.Off -> addPin("Dropped pin", latLng.latitude, latLng.longitude)
                }
                true
            }
        }
    }

    // --- load the single 3D style (Liberty)
    LaunchedEffect(map) {
        val m = map ?: return@LaunchedEffect
        m.setStyle(Style.Builder().fromUri(LIBERTY_STYLE)) { style ->
            ensureBuildings3D(style)
            keepExtrusionsVisible(style)
            solidBuildings(style)
            MapPalette.apply(style) // slate / white / cyan / mint / off-white palette
            ensureContactShadow(style)
            Indoor.addLayers(style)
            Infra.addLayer(style) // real bridges / tunnels / stairs + curved props
            addPinsLayer(style)
            Detail.addLayers(style) // OSM detail + 3D pins for POIs / entrances / parking
            ensureBuildingGround(style) // gray underlay beneath the extrusions (hides roof glitches)
            Transit.addLayers(style) // shaded terminal lots + route lines / tricycle zones
            FpLayers.addLayers(style) // building polygons: saved shapes, 3D blocks, edit outline + handles
            styleVersion++
        }
    }

    // --- persist pins whenever they change
    LaunchedEffect(pins.toList()) { savePins(context, pins.toList()) }

    // --- building polygons: persist, and push them (plus the edit outline / handles) into the style
    LaunchedEffect(fp.saved.toList()) { FpStore.save(context, fp.saved.toList()) }
    LaunchedEffect(styleVersion, fp.saved.toList(), fp.mode, fp.draft?.id) {
        val st = map?.style ?: return@LaunchedEffect
        if (styleVersion == 0) return@LaunchedEffect
        FpLayers.pushSaved(st, fp)
    }
    LaunchedEffect(styleVersion, fp.draft, fp.selectedVertex, fp.mode) {
        val st = map?.style ?: return@LaunchedEffect
        if (styleVersion == 0) return@LaunchedEffect
        FpLayers.pushEdit(st, fp)
    }
    // walk mode: draw the walked path, keep the screen on, and stop GPS when the screen goes away
    LaunchedEffect(styleVersion, fp.gps.trackVersion) {
        val st = map?.style ?: return@LaunchedEffect
        if (styleVersion == 0) return@LaunchedEffect
        FpLayers.pushTrack(st, fp.gps.track.toList())
    }
    LaunchedEffect(selected, place) { if (selected != null || place != null) dropPin = null } // another pin's sheet replaces it
    // "Create building footprints": once the new footprint is saved, the pin moves to its centre (cancelled: it stays where it was dropped)
    LaunchedEffect(fp.mode, fp.saved.toList()) {
        val id = fpPinId ?: return@LaunchedEffect
        val made = fp.saved.firstOrNull { (it.id as Any) !in fpIdsBefore }
        if (made != null) {
            val c = FpGeo.centroid(made.ring)
            val i = pins.indexOfFirst { it.id == id }
            if (i >= 0) pins[i] = pins[i].copy(lat = c.lat, lon = c.lon)
            fpPinId = null
        } else if (fp.mode == FpMode.Off) fpPinId = null
    }
    LaunchedEffect(fp.gps.active) { mapView.keepScreenOn = fp.gps.active }
    DisposableEffect(Unit) { onDispose { fp.gps.stop() } }
    // system back closes the footprint tool first
    BackHandler(enabled = fp.mode != FpMode.Off) { if (fp.isDirty) fp.confirmDiscard = true else fp.discard() }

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
        map?.getStyle { Indoor.apply(it, indoor, level, venue) }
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

    /** Opens the building-footprint tool (shared by the pin sheet's "Create building footprints"). */
    fun startFootprintTool() {
        selected = null; place = null
        map?.let { m ->
            PinAnim.onTap(scope, m, null)
            if (transitUi.terminal != null) Transit.clear(m, transitUi)
        }
        fp.startDraw()
        if ((map?.cameraPosition?.zoom ?: 0.0) < 16.0)
            android.widget.Toast.makeText(context, "Zoom in to street level to trace or pick buildings", android.widget.Toast.LENGTH_SHORT).show()
    }

    /** Drops the red pin exactly at [loc], opens its sheet and flies there, then lets a better fix refine it for 10 s. */
    fun dropPinHere(loc: Location) {
        val m = map ?: return
        selected = null; place = null
        PinAnim.onTap(scope, m, null)
        if (transitUi.terminal != null) Transit.clear(m, transitUi)
        val p = Pin(nextId++, "Dropped pin", loc.latitude, loc.longitude)
        pins.add(p)                                  // auto-saved (pins are persisted on change); drawn as the red 3D pin
        dropPin = p
        flyTo(loc.latitude, loc.longitude, maxOf(m.cameraPosition.zoom, ZOOM_STREET)) // pins only draw at street zoom
        refinePin(p.id, if (loc.hasAccuracy()) loc.accuracy else 15f)
    }

    /** For 10 s after the drop, nudge the pin whenever a more accurate fix arrives. */
    fun refinePin(id: Long, startAcc: Float) {
        val engine = map?.locationComponent?.takeIf { it.isLocationComponentActivated }?.locationEngine ?: return
        var acc = startAcc
        var stopped = false
        lateinit var cb: LocationEngineCallback<LocationEngineResult>
        fun stop() { if (!stopped) { stopped = true; engine.removeLocationUpdates(cb) } }
        cb = object : LocationEngineCallback<LocationEngineResult> {
            override fun onSuccess(result: LocationEngineResult?) {
                val l = result?.lastLocation ?: return
                if (!l.hasAccuracy() || l.accuracy >= acc) return
                acc = l.accuracy
                val i = pins.indexOfFirst { it.id == id }
                if (i >= 0) {
                    pins[i] = pins[i].copy(lat = l.latitude, lon = l.longitude)
                    if (dropPin?.id == id) dropPin = pins[i]
                }
            }
            override fun onFailure(exception: Exception) { stop() }
        }
        engine.requestLocationUpdates(
            LocationEngineRequest.Builder(1000L).setPriority(LocationEngineRequest.PRIORITY_HIGH_ACCURACY).build(),
            cb, Looper.getMainLooper()
        )
        scope.launch { delay(10_000); stop() }
    }

    /**
     * The pin button: drop the pin at my CURRENT position. A cached or coarse location can be hundreds of metres off,
     * so only a recent fix accurate to 15 m or better is used; until one arrives the button shows a spinner (tap it again
     * to cancel). There is no timeout.
     */
    fun dropPinAtCurrentLocation() {
        val m = map ?: return
        val lc = m.locationComponent.takeIf { it.isLocationComponentActivated }
        if (!hasLocation || lc == null) {
            android.widget.Toast.makeText(context, "Allow location to drop a pin at your position", android.widget.Toast.LENGTH_LONG).show()
            permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            return
        }
        fun good(l: Location?) = l != null && l.hasAccuracy() && l.accuracy <= 15f &&
            android.os.SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos < 15_000_000_000L
        val last = lc.lastKnownLocation
        if (good(last)) { dropPinHere(last!!); return }
        if (gettingFix) return
        gettingFix = true
        android.widget.Toast.makeText(context, "Getting an accurate GPS fix… tap the pin button to cancel", android.widget.Toast.LENGTH_LONG).show()

        val engine = lc.locationEngine
        var done = false
        lateinit var cb: LocationEngineCallback<LocationEngineResult>
        fun stop() { done = true; gettingFix = false; fixCancel[0] = null; engine?.removeLocationUpdates(cb) }
        cb = object : LocationEngineCallback<LocationEngineResult> {
            override fun onSuccess(result: LocationEngineResult?) {
                val l = result?.lastLocation ?: return
                if (!done && good(l)) { stop(); dropPinHere(l) }
            }
            override fun onFailure(exception: Exception) {
                if (done) return
                stop()
                android.widget.Toast.makeText(context, "Couldn't get a GPS fix. Check that location is on.", android.widget.Toast.LENGTH_LONG).show()
            }
        }
        fixCancel[0] = { if (!done) stop() }
        engine?.requestLocationUpdates(
            LocationEngineRequest.Builder(1000L).setPriority(LocationEngineRequest.PRIORITY_HIGH_ACCURACY).build(),
            cb, Looper.getMainLooper()
        )
    }

    /** A text search starts fresh: reset the picked pills and the map filter, and drop the selected pin. */
    fun resetFilters() {
        filterUi.clear()
        selected = null; place = null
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

    FootprintDialogs(fp)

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

        // ---- search bar + results
        // light-gray sheet framing the search bar, the filter pills and the result lists: it runs from the very top of the
        // screen (behind the status bar) and has rounded corners at the bottom
        val headerShape = androidx.compose.foundation.shape.RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp)
        Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth()
                .shadow(6.dp, headerShape, clip = false)
                .background(androidx.compose.ui.graphics.Color(0xFFE8EAED), headerShape)
                .statusBarsPadding().padding(12.dp)
        ) {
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
                            place = null
                            selected = pinHit                      // opens the dropped pin's sheet
                        } else if (hit != null && g != null) {
                            selected = null
                            flyTo(g.latitude(), g.longitude(), ZOOM_MEDIUM)
                            if (PinAnim.normalize(hit)?.getStringProperty("pid") != PinAnim.current) PinAnim.onTap(scope, m, hit)
                            place = placeInfoOf(PinAnim.normalize(hit))
                        } else {
                            PinAnim.onTap(scope, m, null) // drop any selected pin: it may have just been filtered out
                            selected = null; place = null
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

        // ---- my-location button: bottom right; rides up above the place sheet / transit card with a 20 dp gap
        run {
            val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val sheetVisible = transitUi.terminal == null && (selected != null || place != null)
            val target = when {
                fp.mode != FpMode.Off ->
                    nav + 12.dp + with(androidx.compose.ui.platform.LocalDensity.current) { fpBarPx.toDp() } + 20.dp
                dropPin != null ->
                    nav + 12.dp + with(androidx.compose.ui.platform.LocalDensity.current) { dropBarPx.toDp() } + 20.dp
                transitUi.terminal != null ->
                    nav + 16.dp + with(androidx.compose.ui.platform.LocalDensity.current) { transitCardPx.toDp() } + 20.dp
                sheetVisible ->
                    PlaceSheetSpec.heightDp(androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp).dp + nav + 20.dp
                else -> nav + 16.dp
            }
            val bottom by animateDpAsState(target, label = "locate-button-lift")
            SmallFloatingActionButton(
                onClick = {
                    if (!hasLocation) {
                        permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    } else map?.locationComponent?.takeIf { it.isLocationComponentActivated }?.lastKnownLocation?.let {
                        flyTo(it.latitude, it.longitude)
                    }
                },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = bottom + 48.dp), // sits above the pin button
                containerColor = androidx.compose.ui.graphics.Color.White,
                contentColor = androidx.compose.ui.graphics.Color.Black,
            ) {
                // bullseye: black disc, white ring, black centre dot (proportions of the supplied icon)
                Canvas(Modifier.size(26.dp).semantics { contentDescription = "My location" }) {
                    val half = size.minDimension / 2
                    val ctr = Offset(size.width / 2, size.height / 2)
                    drawCircle(androidx.compose.ui.graphics.Color.Black, radius = half * 213f / 256f, center = ctr)
                    drawCircle(androidx.compose.ui.graphics.Color.White, radius = half * 149f / 256f, center = ctr)
                    drawCircle(androidx.compose.ui.graphics.Color.Black, radius = half * 107f / 256f, center = ctr)
                }
            }

            // ---- map-pin button: directly below the my-location button, same style.
            //      Drops a red pin at my current location (nothing without a GPS fix) and opens the "Dropped pin" sheet (footprints / pin only).
            //      While the footprint tool or that sheet is open the button is black; tapping it then closes them.
            val fpActive = fp.mode != FpMode.Off || dropPin != null || gettingFix
            SmallFloatingActionButton(
                onClick = {
                    if (gettingFix) {
                        fixCancel[0]?.invoke()                           // cancel the wait for a GPS fix
                        android.widget.Toast.makeText(context, "Cancelled", android.widget.Toast.LENGTH_SHORT).show()
                    } else if (fp.mode != FpMode.Off) {
                        if (fp.isDirty) fp.confirmDiscard = true else fp.discard()
                    } else if (dropPin != null) {
                        dropPin = null                                   // the pin stays: it was saved when dropped
                    } else {
                        dropPinAtCurrentLocation()
                    }
                },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = bottom),
                containerColor = if (fpActive) androidx.compose.ui.graphics.Color.Black else androidx.compose.ui.graphics.Color.White,
                contentColor = if (fpActive) androidx.compose.ui.graphics.Color.White else androidx.compose.ui.graphics.Color.Black,
            ) {
                if (gettingFix) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = androidx.compose.ui.graphics.Color.White, strokeWidth = 2.5.dp)
                } else {
                    Icon(
                        painterResource(R.drawable.ic_map_pin),
                        contentDescription = "Drop a pin",
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
        }

        // ---- "Dropped pin" sheet (right after the pin button dropped a pin)
        if (dropPin != null && fp.mode == FpMode.Off) {
            BackHandler { dropPin = null }
            DropPinSheet(
                onClose = { dropPin = null },
                onFootprints = {
                    fpPinId = dropPin?.id; fpIdsBefore = fp.saved.map { it.id as Any }.toSet()
                    dropPin = null; startFootprintTool()
                },
                onPinOnly = { dropPin = null },
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(12.dp)
                    .onSizeChanged { dropBarPx = it.height },
            )
        }

        // ---- building polygon toolbar (draw / edit)
        FootprintToolbar(
            fp,
            onStartWalk = {
                if (!hasLocation) {
                    permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                } else if (!fp.gps.start(context)) {
                    android.widget.Toast.makeText(context, "Turn on location (GPS) to mark corners", android.widget.Toast.LENGTH_LONG).show()
                } else {
                    fp.gps.latest?.let { flyTo(it.latitude, it.longitude, 19.0) }
                }
            },
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(12.dp)
                .onSizeChanged { fpBarPx = it.height },
            map = map,
        )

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
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp)
                    .onSizeChanged { transitCardPx = it.height },
            )
        }

        // ---- place sheet (any selected pin except transit terminals, which keep their own card)
        if (transitUi.terminal == null) {
            val dropped = selected
            val info = dropped?.let { PlaceInfo("drop:${it.id}", it.title, "drop", it.lat, it.lon) } ?: place
            info?.let { inf ->
                val distanceM = remember(inf.pid) {
                    runCatching {
                        map?.locationComponent?.takeIf { it.isLocationComponentActivated }?.lastKnownLocation?.let { l ->
                            val r = FloatArray(1)
                            Location.distanceBetween(l.latitude, l.longitude, inf.lat, inf.lon, r)
                            r[0]
                        }
                    }.getOrNull()
                }
                val close = { selected = null; place = null; map?.let { PinAnim.onTap(scope, it, null) }; Unit }
                PlaceSheet(
                    info = inf,
                    distanceM = distanceM,
                    onClose = close,
                    onRemove = dropped?.let { pin -> { pins.remove(pin); close() } },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }

        // ---- glTF model map (WebView: MapLibre GL JS + three.js), drawn over everything
        if (showModels) {
            ModelMapScreen(hasLocation = hasLocation, onClose = {
                loadCamera(context)?.let { map?.moveCamera(CameraUpdateFactory.newCameraPosition(it)) }
                showModels = false
            })
        }
    }
}
