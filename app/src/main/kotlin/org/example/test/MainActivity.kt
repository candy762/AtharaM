package org.example.test

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color as AColor
import android.content.Context
import android.location.Location
import android.os.Bundle
import android.os.Looper
import android.graphics.PointF
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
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

/** A dropped pin; when [category] is set it is a local business listing (see BusinessEditor.kt). [building] = suggested-building id it sits on. */
data class Pin(
    val id: Long, val title: String, val lat: Double, val lon: Double,
    val category: String = "", val opens: String = "", val closes: String = "",
    val phone: String = "", val notes: String = "", val building: String = "",
    val outlineSrc: String = "", // where the outline came from: "ai" (imagery detector) | "osm" | "overture" | "basemap"
    val outline: String = "", // building outline, "lon,lat;lon,lat;..." (auto-detected from imagery, see Footprints.kt)
    val outlineStatus: String = "", // "draft" (not reviewed; also what "" means when there is an outline) | "confirmed" (owner said it looks right)
    val address: String = "",       // optional street address, only used to sanity-check the outline's position
)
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

/** State of a dropped pin being dragged (long-press it, then move the finger). [pinId] < 0 = no drag. */
private class PinDrag {
    var pinId = -1L
    var dx = 0f; var dy = 0f          // finger minus pin tip, in px, so the pin does not jump under the finger
    var mapCancelled = false          // the map's own gesture detector got a CANCEL, so it stops panning
    fun reset() { pinId = -1L; mapCancelled = false }
}

/** The dropped pin under [pt] (generous finger-sized box; the icon is anchored at its tip, so the box reaches up to the head). */
private fun findDroppedPin(m: MapLibreMap, pt: PointF, pins: List<Pin>, density: Float): Pin? {
    val st = m.style ?: return null
    val r = 28f * density
    val box = RectF(pt.x - r, pt.y - 2f * r, pt.x + r, pt.y + r)
    val pid = m.queryRenderedFeatures(box, *PinAnim.tapLayers(st))
        .mapNotNull { PinAnim.normalize(it)?.getStringProperty("pid") }
        .firstOrNull { it.startsWith("drop:") } ?: return null
    val id = pid.removePrefix("drop:").toLongOrNull() ?: return null
    return pins.firstOrNull { it.id == id }
}

/** An outline being edited by hand (corner handles). [ring] is live; nothing is saved to the pin until "Save outline". */
private class OutlineEdit(val pinId: Long, val ring: MutableList<DoubleArray>) {
    var owns = false            // the current touch started on a handle, so this listener owns the gesture
    var grab = -1               // index of the corner being dragged
    var dragged = false
    var downX = 0f; var downY = 0f
    var longPress: Runnable? = null
}

/** A new outline that overlaps existing buildings: the person picks "use the existing shape" or "trim mine". */
private class PendingOverlap(val pinId: Long, val ring: List<DoubleArray>, val src: String?, val fromEditor: Boolean, val ov: Footprints.OverlapResult)

/** Warnings found before confirming an outline; the person can still confirm. */
private class PendingConfirm(val pinId: Long, val ring: List<DoubleArray>?, val src: String?, val msgs: List<String>, val fromEditor: Boolean)

private const val KEY_PINS = "saved_pins"

private fun savePins(ctx: Context, pins: List<Pin>) {
    val arr = JSONArray()
    pins.forEach {
        arr.put(JSONObject().put("id", it.id).put("title", it.title).put("lat", it.lat).put("lon", it.lon)
            .put("category", it.category).put("opens", it.opens).put("closes", it.closes)
            .put("phone", it.phone).put("notes", it.notes).put("building", it.building).put("outline", it.outline).put("outlineSrc", it.outlineSrc)
            .put("outlineStatus", it.outlineStatus).put("address", it.address))
    }
    ctx.getSharedPreferences("map_prefs", Context.MODE_PRIVATE).edit().putString(KEY_PINS, arr.toString()).apply()
}

private fun loadPins(ctx: Context): List<Pin> = runCatching {
    val arr = JSONArray(ctx.getSharedPreferences("map_prefs", Context.MODE_PRIVATE).getString(KEY_PINS, "[]"))
    (0 until arr.length()).map {
        val o = arr.getJSONObject(it)
        Pin(id = o.getLong("id"), title = o.getString("title"), lat = o.getDouble("lat"), lon = o.getDouble("lon"),
            category = o.optString("category"), opens = o.optString("opens"), closes = o.optString("closes"),
            phone = o.optString("phone"), notes = o.optString("notes"), building = o.optString("building"),
            outlineSrc = o.optString("outlineSrc"), outline = o.optString("outline"),
            outlineStatus = o.optString("outlineStatus"), address = o.optString("address"))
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
    val drag = remember { PinDrag() }
    var detecting by remember { mutableStateOf<Long?>(null) } // pin id whose outline is being detected
    var editing by remember { mutableStateOf<Pin?>(null) } // business editor dialog
    var outlineEdit by remember { mutableStateOf<OutlineEdit?>(null) }  // outline corner editor
    var pendingConfirm by remember { mutableStateOf<PendingConfirm?>(null) } // "check this outline" dialog
    var pendingOverlap by remember { mutableStateOf<PendingOverlap?>(null) } // "overlaps an existing building" dialog
    var checking by remember { mutableStateOf(false) }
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

    /**
     * Gives a pin its building outline. With the detector set up: aerial imagery + on-device model first, and the map's
     * existing building (OSM / Overture / basemap) if that fails. Without models: the existing building straight away.
     * [quiet]: no toast when nothing could be found.
     */
    fun detectOutline(id: Long, quiet: Boolean = false) {
        val p = pins.firstOrNull { it.id == id } ?: return
        if (detecting != null) return
        fun toast(msg: String) { if (!quiet) android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show() }
        fun store(ring: List<DoubleArray>, src: String) {
            val i = pins.indexOfFirst { it.id == id }
            if (i < 0 || pins[i].lat != p.lat || pins[i].lon != p.lon) return // removed or moved meanwhile: result is stale
            pins[i] = pins[i].copy(outline = Footprints.encode(ring), outlineSrc = src, outlineStatus = "draft")
            if (selected?.id == id) selected = pins[i]
        }
        // read the map's own buildings now (needs the main thread and the pin on screen)
        val existing = map?.let { Footprints.existingAt(it, p.lat, p.lon, mapView.width, mapView.height) }
        if (!Footprints.ready(context)) {
            if (existing != null) store(existing.ring, existing.src) else toast(Footprints.SETUP_HINT)
            return
        }
        if (existing != null) store(existing.ring, existing.src) // show the map's own building at once; the imagery result replaces it
        detecting = id
        scope.launch {
            val res = Footprints.detect(context, p.lat, p.lon)
            detecting = null
            when {
                res is Footprints.Outcome.Ok -> store(res.ring, "ai")
                existing == null && res is Footprints.Outcome.Fail -> toast(res.msg)
            }
        }
    }

    fun addPin(title: String, lat: Double, lon: Double, building: String = ""): Pin {
        val p = Pin(nextId++, title, lat, lon, building = building)
        pins.add(p); selected = p
        detectOutline(p.id, quiet = true) // existing building at once; the imagery detector (if set up) takes a few seconds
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
                if (outlineEdit != null) return@addOnMapClickListener true // editing an outline: taps are for the handles
                val pt = m.projection.toScreenLocation(latLng)
                // tap a pin: it tilts in 3D (tap it again, or the empty map, to tilt it back). Nothing else for now.
                val st = m.style
                val hit = if (st == null) null else m.queryRenderedFeatures(pt, *PinAnim.tapLayers(st))
                    .firstOrNull { PinAnim.normalize(it) != null }
                val hitPid = hit?.let { PinAnim.normalize(it) }?.getStringProperty("pid")
                val wasSelected = PinAnim.current
                PinAnim.onTap(scope, m, hit)
                // a dropped pin opens its card (move / edit / remove); tapping it again, another pin or the empty map closes it
                selected = if (hitPid != null && hitPid.startsWith("drop:") && hitPid != wasSelected)
                    pins.firstOrNull { it.id == hitPid.removePrefix("drop:").toLongOrNull() } else null
                // a terminal pin: show where its vehicles go; anything else (or empty map) clears the route
                val pid = hit?.let { PinAnim.normalize(it) }?.getStringProperty("pid")
                if (pid != null && pid.startsWith("transit:"))
                    Transit.select(scope, m, transitUi, pid.removePrefix("transit:"), cardPadPx)
                else if (transitUi.terminal != null) Transit.clear(m, transitUi)
                hit != null
            }
            m.addOnMapLongClickListener { latLng ->
                if (outlineEdit != null) return@addOnMapLongClickListener true
                val pt = m.projection.toScreenLocation(latLng)
                val grabbed = findDroppedPin(m, pt, pins, context.resources.displayMetrics.density)
                if (grabbed != null) {
                    // long-press ON a dropped pin: pick it up. The touch listener below moves it with the finger.
                    PinAnim.onTap(scope, m, null) // release a tilted (selected) copy first
                    val tip = m.projection.toScreenLocation(LatLng(grabbed.lat, grabbed.lon))
                    drag.pinId = grabbed.id; drag.dx = pt.x - tip.x; drag.dy = pt.y - tip.y; drag.mapCancelled = false
                    selected = null
                    mapView.parent?.requestDisallowInterceptTouchEvent(true)
                    mapView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                } else {
                    addPin("Dropped pin", latLng.latitude, latLng.longitude, Suggested.buildingAt(m, latLng))
                }
                true
            }
            // While a pin is being dragged this listener swallows the touch stream, so the map does not pan under it.
            // Outline editor: drag a corner, tap a mid-edge dot to add a corner, long-press a corner to delete it.
            fun editTouch(oe: OutlineEdit, ev: MotionEvent): Boolean {
            val density = context.resources.displayMetrics.density
            val slop = ViewConfiguration.get(context).scaledTouchSlop
            fun redraw() { m.style?.let { Footprints.renderEdit(it, oe.ring) } }
            return when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val h = Footprints.hit(m, oe.ring, ev.x, ev.y, 28f * density)
                    if (h == null) { oe.owns = false; return false } // not on a handle: the map pans as usual
                    oe.owns = true; oe.dragged = false; oe.downX = ev.x; oe.downY = ev.y
                    if (h.second) { // mid-edge dot: add a corner there (and drag it, if the finger moves)
                        val a = oe.ring[h.first]; val b = oe.ring[(h.first + 1) % oe.ring.size]
                        oe.ring.add(h.first + 1, doubleArrayOf((a[0] + b[0]) / 2, (a[1] + b[1]) / 2))
                        oe.grab = h.first + 1
                        redraw()
                    } else {
                        oe.grab = h.first
                        oe.longPress = Runnable {
                            if (oe.owns && oe.grab >= 0 && !oe.dragged && oe.ring.size > 3) {
                                oe.ring.removeAt(oe.grab); oe.grab = -1
                                mapView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                redraw()
                            }
                        }.also { mapView.postDelayed(it, ViewConfiguration.getLongPressTimeout().toLong()) }
                    }
                    mapView.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!oe.owns) return false
                    if (oe.grab >= 0) {
                        if (!oe.dragged && Math.hypot((ev.x - oe.downX).toDouble(), (ev.y - oe.downY).toDouble()) > slop) {
                            oe.dragged = true; oe.longPress?.let { mapView.removeCallbacks(it) }
                        }
                        if (oe.dragged) {
                            val ll = m.projection.fromScreenLocation(PointF(ev.x, ev.y))
                            oe.ring[oe.grab] = doubleArrayOf(ll.longitude, ll.latitude)
                            redraw()
                        }
                    }
                    true
                }
                else -> { // UP / CANCEL
                    val mine = oe.owns
                    oe.longPress?.let { mapView.removeCallbacks(it) }
                    oe.owns = false; oe.grab = -1; oe.dragged = false
                    mine
                }
            }
            }
            mapView.setOnTouchListener { _, ev ->
                val oe = outlineEdit
                if (oe != null) return@setOnTouchListener editTouch(oe, ev)
                if (drag.pinId < 0) return@setOnTouchListener false
                if (!drag.mapCancelled) { // the map saw the DOWN and the long-press: tell it the gesture is over
                    val c = MotionEvent.obtain(ev); c.action = MotionEvent.ACTION_CANCEL
                    mapView.onTouchEvent(c); c.recycle(); drag.mapCancelled = true
                }
                val i = pins.indexOfFirst { it.id == drag.pinId }
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> if (i >= 0) {
                        val ll = m.projection.fromScreenLocation(PointF(ev.x - drag.dx, ev.y - drag.dy))
                        pins[i] = pins[i].copy(lat = ll.latitude, lon = ll.longitude)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (i >= 0) {
                            val p = pins[i]
                            var moved = p.copy(building = Suggested.buildingAt(m, LatLng(p.lat, p.lon))) // may sit on another building now
                            val offBuilding = moved.outline.isEmpty() || !Footprints.contains(moved.outline, moved.lat, moved.lon)
                            if (offBuilding) moved = moved.copy(outline = "", outlineSrc = "", outlineStatus = "") // left its building: drop the old outline
                            pins[i] = moved; selected = moved // card reopens with the new coordinates
                            if (offBuilding) detectOutline(moved.id, quiet = true) // ...and outline the new one
                        }
                        drag.reset()
                    }
                }
                true
            }
        }
    }

    // --- load the single 3D style (Liberty)
    LaunchedEffect(map) {
        val m = map ?: return@LaunchedEffect
        val suggested = withContext(Dispatchers.IO) { Suggested.prepare(context) } // null when the APK has no data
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
            Footprints.addLayers(style) // auto-detected building outlines under the dropped pins
            Suggested.addLayers(style, suggested) // buildings OSM lacks (Overture, built in CI), coloured by dataset
            ensureBuildingGround(style) // gray underlay beneath the extrusions (hides roof glitches)
            Transit.addLayers(style) // shaded terminal lots + route lines / tricycle zones
            styleVersion++
        }
    }

    // --- persist pins whenever they change
    LaunchedEffect(pins.toList()) { savePins(context, pins.toList()) }

    // --- push pins into the style whenever they (or the style) change
    LaunchedEffect(styleVersion, pins.toList(), zoomKey, outlineEdit) {
        val m = map ?: return@LaunchedEffect
        if (styleVersion == 0) return@LaunchedEffect
        Detail.setUserPins(pins.toList()) // dropped pins use the same 3D pin as POIs
        m.style?.let { Footprints.render(it, pins.toList(), outlineEdit?.pinId) }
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

    // ---- outline review: "Looks right" / hand editing, with warnings (never blocking) -------------------------------
    fun gpsFix(): Location? = map?.locationComponent?.takeIf { it.isLocationComponentActivated }?.lastKnownLocation

    /** Marks the outline confirmed by the owner; [ring] (if given) replaces the stored outline first (a hand edit). */
    fun applyConfirm(pinId: Long, ring: List<DoubleArray>?, src: String?) {
        val i = pins.indexOfFirst { it.id == pinId }
        if (i < 0) return
        var p = pins[i]
        if (ring != null) p = p.copy(outline = Footprints.encode(ring), outlineSrc = src ?: p.outlineSrc)
        p = p.copy(outlineStatus = "confirmed")
        pins[i] = p
        if (selected?.id == pinId) selected = p
    }

    fun endEdit() {
        val oe = outlineEdit ?: return
        outlineEdit = null
        map?.style?.let { Footprints.renderEdit(it, null) }
        selected = pins.firstOrNull { it.id == oe.pinId }
    }

    /**
     * Last step before an outline counts as confirmed: it must not sit on top of an existing building. Looks at the OSM overlay,
     * suggested buildings, the basemap's buildings and other pins' confirmed outlines. A clean outline is confirmed at once;
     * an overlapping one asks: use the existing building's shape, or trim to the free space.
     * An outline that already IS an existing building (OSM / Overture / basemap) skips this.
     */
    fun finishConfirm(pinId: Long, ring: List<DoubleArray>?, src: String?, fromEditor: Boolean) {
        val p = pins.firstOrNull { it.id == pinId } ?: return
        val r = ring ?: Footprints.decode(p.outline)
        val m = map
        if (m == null || !Footprints.isNewGeometry(src ?: p.outlineSrc) || r.size < 3) {
            applyConfirm(pinId, ring, src); if (fromEditor) endEdit(); return
        }
        checking = true
        scope.launch {
            fun onScreen() = r.all { v ->
                m.projection.toScreenLocation(LatLng(v[1], v[0])).let { it.x in 0f..mapView.width.toFloat() && it.y in 0f..mapView.height.toFloat() }
            }
            if (m.cameraPosition.zoom < 17.0 || !onScreen()) { // the building layers must be loaded and drawn to be compared with
                flyTo(r.map { it[1] }.average(), r.map { it[0] }.average(), 18.5)
                delay(1800)
                Detail.request(scope, m, m.cameraPosition.zoom)
                var waited = 0
                while (Detail.loading && waited < 8000) { delay(300); waited += 300 }
                delay(600)
            }
            val existing = Footprints.existingAround(m, r, mapView.width, mapView.height).toMutableList()
            pins.filter { it.id != pinId && Footprints.statusOf(it) == "confirmed" && Footprints.isNewGeometry(it.outlineSrc) }.forEach { o ->
                Footprints.decode(o.outline).takeIf { it.size >= 3 }?.let { existing += Footprints.Existing(it, "pin") }
            }
            val ov = withContext(Dispatchers.Default) { Footprints.overlapWith(r, existing) }
            checking = false
            if (ov == null) { applyConfirm(pinId, ring, src); if (fromEditor) endEdit() }
            else pendingOverlap = PendingOverlap(pinId, r, src, fromEditor, ov)
        }
    }

    /** Runs the cross-checks; goes on to the overlap check when clean, otherwise shows the warnings and lets the person decide. */
    fun confirmOutline(pinId: Long, ring: List<DoubleArray>?, src: String?, fromEditor: Boolean) {
        val p = pins.firstOrNull { it.id == pinId } ?: return
        val r = ring ?: Footprints.decode(p.outline)
        if (checking) return
        checking = true
        scope.launch {
            val msgs = Footprints.check(context, p, r, pins.toList(), gpsFix())
            checking = false
            if (msgs.isEmpty()) finishConfirm(pinId, ring, src, fromEditor)
            else pendingConfirm = PendingConfirm(pinId, ring, src, msgs, fromEditor)
        }
    }

    /** Opens the corner editor on a pin's outline (or on a small square around the pin when it has none). */
    fun startEdit(pin: Pin) {
        val m = map ?: return
        val ring = Footprints.decode(pin.outline).toMutableList().ifEmpty { Footprints.defaultSquare(pin.lat, pin.lon) }
        selected = null
        PinAnim.onTap(scope, m, null)
        outlineEdit = OutlineEdit(pin.id, ring)
        m.style?.let { Footprints.renderEdit(it, ring) }
        if (m.cameraPosition.zoom < 18.0) flyTo(pin.lat, pin.lon, 19.0)
    }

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

        // ---- search bar + results
        Column(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp)) {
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
        if (transitUi.terminal == null && outlineEdit == null) selected?.let { pin ->
            Card(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp).fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(pin.title, style = MaterialTheme.typography.titleMedium)
                    val sub = listOf(businessCategoryLabel(pin.category), openStatus(pin)).filter { it.isNotEmpty() }.joinToString(" · ")
                    if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodyMedium)
                    if (pin.phone.isNotEmpty()) Text(pin.phone, style = MaterialTheme.typography.bodySmall)
                    if (pin.notes.isNotEmpty()) Text(pin.notes, style = MaterialTheme.typography.bodySmall)
                    if (pin.address.isNotEmpty()) Text(pin.address, style = MaterialTheme.typography.bodySmall)
                    Text("%.5f, %.5f".format(pin.lat, pin.lon), style = MaterialTheme.typography.bodySmall)
                    val status = Footprints.statusOf(pin)
                    if (status.isNotEmpty()) Text("Outline: " + when (pin.outlineSrc) {
                        "ai" -> "detected from imagery"; "osm" -> "OpenStreetMap building"
                        "overture" -> "Overture suggested building"; "basemap" -> "basemap building"
                        "manual" -> "drawn by hand"; else -> "saved" } +
                        (if (status == "confirmed") " · Confirmed by owner" else " · Unreviewed (dashed)"),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (status == "confirmed") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary)
                    Text("Long-press the pin, then drag to move it", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                        if (detecting == pin.id) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text("  Detecting outline…", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                        } else {
                            Spacer(Modifier.weight(1f))
                            if (pin.outline.isNotEmpty()) TextButton({
                                pins.indexOfFirst { it.id == pin.id }.let { i -> if (i >= 0) { pins[i] = pins[i].copy(outline = "", outlineSrc = ""); selected = pins[i] } }
                            }) { Text("Clear outline") }
                            TextButton({ detectOutline(pin.id) }) { Text(if (pin.outline.isEmpty()) "Detect outline" else "Re-detect") }
                            if (pin.outline.isEmpty()) TextButton({ startEdit(pin) }) { Text("Trace outline") }
                        }
                    }
                    if (pin.outline.isNotEmpty() && detecting != pin.id) {
                        val draft = Footprints.statusOf(pin) != "confirmed"
                        if (draft) Text("Does this outline look right?", style = MaterialTheme.typography.labelMedium)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                            if (checking) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Text("  Checking…", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                            } else {
                                Spacer(Modifier.weight(1f))
                                if (draft) TextButton({ confirmOutline(pin.id, null, null, false) }) { Text("Looks right") }
                                TextButton({ startEdit(pin) }) { Text("Edit outline") }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton({ editing = pin }) { Text("Edit") }
                        TextButton({ flyTo(pin.lat, pin.lon) }) { Text("Zoom") }
                        TextButton({
                            pins.removeAll { it.id == pin.id }; selected = null
                            map?.let { PinAnim.onTap(scope, it, null) } // clear its tilted copy, if it was selected
                        }) { Text("Remove") }
                        TextButton({ selected = null }) { Text("Close") }
                    }
                }
            }
        }

        // ---- outline corner editor bar
        outlineEdit?.let { oe ->
            Card(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp).fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("Edit outline", style = MaterialTheme.typography.titleMedium)
                    Text("Drag a white corner to move it. Tap a small dot on an edge to add a corner. Long-press a corner to delete it.",
                        style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                        if (checking) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text("  Checking…", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                        } else Spacer(Modifier.weight(1f))
                        TextButton(enabled = !checking, onClick = { endEdit() }) { Text("Cancel") }
                        TextButton(enabled = !checking, onClick = { confirmOutline(oe.pinId, oe.ring.toList(), "manual", true) }) { Text("Save outline") }
                    }
                }
            }
        }

        // ---- warnings before confirming an outline (they never block)
        pendingConfirm?.let { pc ->
            AlertDialog(
                onDismissRequest = { pendingConfirm = null },
                title = { Text("Check this outline") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        pc.msgs.forEach { Text("• $it") }
                        Text("You can still confirm it if it is right.", style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = {
                    TextButton({
                        pendingConfirm = null
                        finishConfirm(pc.pinId, pc.ring, pc.src, pc.fromEditor)
                    }) { Text("Confirm anyway") }
                },
                dismissButton = {
                    TextButton({
                        pendingConfirm = null
                        if (!pc.fromEditor) pins.firstOrNull { it.id == pc.pinId }?.let { startEdit(it) }
                    }) { Text(if (pc.fromEditor) "Keep editing" else "Edit outline") }
                },
            )
        }

        // ---- the outline overlaps an existing building: choose how to resolve it
        pendingOverlap?.let { po ->
            val ov = po.ov
            AlertDialog(
                onDismissRequest = { pendingOverlap = null },
                title = { Text("Overlaps an existing building") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("About ${ov.sharePct}% of this outline (around ${ov.overlapM2.roundToInt()} m²) covers buildings that are already on the map (${ov.sources}). Two buildings can't share the same ground, so pick one:")
                        Text("• Use the existing shape: your pin keeps that building's outline and nothing new is drawn." +
                            (if (ov.snapSrc == "basemap") " (Basemap shapes can be cut off at map tile edges.)" else ""),
                            style = MaterialTheme.typography.bodySmall)
                        Text(if (ov.trimmed != null) "• Trim mine: keep only the part that is free (about ${Footprints.areaM2(ov.trimmed).roundToInt()} m²)."
                             else "• Trim mine isn't possible: nothing usable would be left.", style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = {
                    Column(horizontalAlignment = Alignment.End) {
                        TextButton({
                            pendingOverlap = null
                            applyConfirm(po.pinId, ov.snapRing, if (ov.snapSrc == "pin") "manual" else ov.snapSrc)
                            if (po.fromEditor) endEdit()
                        }) { Text("Use the existing shape") }
                        if (ov.trimmed != null) TextButton({
                            pendingOverlap = null
                            applyConfirm(po.pinId, ov.trimmed, "manual")
                            if (po.fromEditor) endEdit()
                        }) { Text("Trim mine") }
                    }
                },
                dismissButton = {
                    TextButton({
                        pendingOverlap = null
                        if (!po.fromEditor) pins.firstOrNull { it.id == po.pinId }?.let { startEdit(it) }
                    }) { Text(if (po.fromEditor) "Keep editing" else "Edit outline") }
                },
            )
        }

        // ---- business editor (local only)
        editing?.let { p ->
            BusinessDialog(p, onDismiss = { editing = null }, onSave = { saved ->
                val i = pins.indexOfFirst { it.id == saved.id }
                if (i >= 0) pins[i] = saved
                selected = saved; editing = null
            })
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
