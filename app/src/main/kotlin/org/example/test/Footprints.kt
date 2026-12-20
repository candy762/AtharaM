package org.example.test

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color as AColor
import android.graphics.PointF
import android.graphics.RectF
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.Layer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max

/*
 * Building Polygon tool ("pin footprint").
 *
 *  - Model:   Footprint = GIS building polygon (open ring of lat/lon points) + business metadata.
 *  - Editor:  FootprintEditor (Compose state): draw -> edit -> save, with undo/redo.
 *  - Map:     FpLayers (saved polygons, 3D extrusion, edit outline, vertex / midpoint / move handles).
 *  - Touch:   FpTouch (drag vertices, insert at midpoints, move the whole polygon).
 *  - Taps:    FpTap (add points, pick an OSM footprint or a saved polygon to edit).
 *  - Store:   FpStore (SharedPreferences JSON).
 *  - UI:      FootprintToolbar + FootprintDialogs.
 */

const val FP_BUILDING = "building"
const val FP_INFRA = "infrastructure"
private const val FLOOR_M = 3.2           // metres per floor when only floors are given
private const val FP_PREFS = "map_prefs"

// ---------------------------------------------------------------- model

/**
 * A coordinate. Points captured by GPS ("Mark corner") also carry where they came from: horizontal accuracy (+/- m),
 * UTC time (ms), altitude (m) and how many fixes were averaged. Dragging a point or moving the polygon clears this
 * metadata, because the coordinate no longer is the raw GPS fix.
 */
data class Pt(
    val lat: Double,
    val lon: Double,
    val accM: Float? = null,
    val timeMs: Long? = null,
    val altM: Double? = null,
    val fixes: Int? = null,
) { val fromGps: Boolean get() = accM != null || timeMs != null }

/** A building / infrastructure footprint. [ring] is open (first point is not repeated), 3+ points when saved. */
data class Footprint(
    val id: Long,
    val name: String = "",
    val business: String = "",
    val type: String = FP_BUILDING,
    val floors: Int? = null,
    val heightM: Double? = null,
    val ring: List<Pt> = emptyList(),
    val osmKey: String? = null,   // set when the shape started as an OSM footprint
) {
    /** Extrusion height in metres: explicit height wins, otherwise floors x 3.2 m, otherwise flat (0). */
    val extrudeM: Double get() = heightM ?: floors?.let { it * FLOOR_M } ?: 0.0
    val label: String get() = name.ifBlank { business }.ifBlank { "Footprint $id" }
}

// ---------------------------------------------------------------- geometry helpers

object FpGeo {
    /** Local metric projection (metres) around the first point; plenty accurate at building scale. */
    private fun xy(r: List<Pt>): List<DoubleArray> {
        val o = r.first()
        val kx = 111_320.0 * cos(Math.toRadians(o.lat))
        val ky = 110_540.0
        return r.map { doubleArrayOf((it.lon - o.lon) * kx, (it.lat - o.lat) * ky) }
    }

    fun areaM2(r: List<Pt>): Double {
        if (r.size < 3) return 0.0
        val p = xy(r)
        var s = 0.0
        for (i in p.indices) {
            val a = p[i]; val b = p[(i + 1) % p.size]
            s += a[0] * b[1] - b[0] * a[1]
        }
        return abs(s) / 2
    }

    private fun ccw(a: DoubleArray, b: DoubleArray, c: DoubleArray) =
        (c[1] - a[1]) * (b[0] - a[0]) > (b[1] - a[1]) * (c[0] - a[0])

    private fun cross(a: DoubleArray, b: DoubleArray, c: DoubleArray, d: DoubleArray) =
        ccw(a, c, d) != ccw(b, c, d) && ccw(a, b, c) != ccw(a, b, d)

    /** True when two non-adjacent edges of the closed ring cross (a bow-tie is not a valid polygon). */
    fun selfIntersects(r: List<Pt>): Boolean {
        val n = r.size
        if (n < 4) return false
        val p = xy(r)
        for (i in 0 until n) for (j in i + 1 until n) {
            if ((j + 1) % n == i || (i + 1) % n == j) continue // neighbours share a corner
            if (cross(p[i], p[(i + 1) % n], p[j], p[(j + 1) % n])) return true
        }
        return false
    }

    fun centroid(r: List<Pt>) = Pt(r.sumOf { it.lat } / r.size, r.sumOf { it.lon } / r.size)
}

// ---------------------------------------------------------------- GPS walk-around

/**
 * Live GPS for "walk mode": keeps the latest fix (for Mark corner) and records the walked path as a guide line.
 * The path is only a visual guide: it is not saved with the polygon.
 */
class FpGps {
    var active by mutableStateOf(false); private set
    var latest by mutableStateOf<Location?>(null); private set
    var trackVersion by mutableIntStateOf(0); private set
    val track = ArrayList<Pt>()

    private var lm: LocationManager? = null
    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) = onFix(location)
    }

    /** False when the GPS provider is switched off. Needs the location permission (checked by the caller). */
    @SuppressLint("MissingPermission")
    fun start(ctx: Context): Boolean {
        if (active) return true
        val m = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (!m.isProviderEnabled(LocationManager.GPS_PROVIDER)) return false
        lm = m
        latest = m.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
        active = true
        return true
    }

    fun stop() { lm?.removeUpdates(listener); lm = null; active = false }

    fun clearTrack() { track.clear(); trackVersion++; latest = null }

    private fun onFix(loc: Location) {
        latest = loc
        if (loc.hasAccuracy() && loc.accuracy > 30f) return           // too rough to draw a guide line with
        val p = ptOf(loc)
        val prev = track.lastOrNull()
        if (prev == null || distanceM(prev, p) >= 1.5f) { track.add(p); trackVersion++ }
    }

    /** The latest fix if it is recent enough to mark a corner with (else null). */
    fun freshFix(): Location? = latest?.takeIf {
        SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < 10_000_000_000L
    }

    companion object {
        fun ptOf(l: Location) = Pt(
            lat = l.latitude, lon = l.longitude,
            accM = if (l.hasAccuracy()) l.accuracy else null,
            timeMs = l.time,
            altM = if (l.hasAltitude()) l.altitude else null,
            fixes = 1, // "take the current fix as is"
        )

        fun distanceM(a: Pt, b: Pt): Float {
            val r = FloatArray(1)
            Location.distanceBetween(a.lat, a.lon, b.lat, b.lon, r)
            return r[0]
        }
    }
}

// ---------------------------------------------------------------- editor state

enum class FpMode { Off, Draw, Edit }

class FootprintEditor(initial: List<Footprint>) {
    val saved = mutableStateListOf<Footprint>().apply { addAll(initial) }

    var mode by mutableStateOf(FpMode.Off); private set
    var draft by mutableStateOf<Footprint?>(null); private set   // the shape being drawn / edited
    var isNew by mutableStateOf(true); private set                // not saved yet
    var selectedVertex by mutableIntStateOf(-1)

    var detailsOpen by mutableStateOf(false)
    var saveAfterDetails by mutableStateOf(false)
    var confirmDiscard by mutableStateOf(false)
    var confirmDelete by mutableStateOf(false)

    val gps = FpGps()

    private val undoStack = ArrayList<List<Pt>>()
    private val redoStack = ArrayList<List<Pt>>()
    private var historyTick by mutableIntStateOf(0)
    private var metaChanged by mutableStateOf(false)
    private var nextId = (initial.maxOfOrNull { it.id } ?: 0L) + 1L

    val canUndo: Boolean get() = historyTick.let { undoStack.isNotEmpty() }
    val canRedo: Boolean get() = historyTick.let { redoStack.isNotEmpty() }
    val isDirty: Boolean get() = historyTick.let { undoStack.isNotEmpty() || metaChanged }

    // ---- lifecycle
    private fun resetHistory() { undoStack.clear(); redoStack.clear(); historyTick++; metaChanged = false }

    fun startDraw() {
        resetHistory(); gps.stop(); gps.clearTrack()
        draft = Footprint(id = nextId); isNew = true; selectedVertex = -1; mode = FpMode.Draw
    }

    fun startEdit(fp: Footprint, new: Boolean) {
        resetHistory(); gps.stop(); gps.clearTrack()
        draft = fp; isNew = new; selectedVertex = -1; mode = FpMode.Edit
    }

    fun editSaved(id: Long): Boolean {
        val fp = saved.firstOrNull { it.id == id } ?: return false
        startEdit(fp, false); return true
    }

    /** A new, unsaved copy of an OSM footprint, ready to be tweaked. */
    fun editCopyOf(osmKey: String, ring: List<Pt>, name: String, floors: Int?) =
        startEdit(Footprint(id = nextId, name = name, floors = floors, ring = ring, osmKey = osmKey), true)

    private fun closeEditor() {
        gps.stop(); gps.clearTrack()
        mode = FpMode.Off; draft = null; selectedVertex = -1
        detailsOpen = false; saveAfterDetails = false; confirmDiscard = false; confirmDelete = false
        resetHistory()
    }

    fun discard() = closeEditor()

    // ---- ring edits (each one is one undo step)
    private fun setRing(r: List<Pt>) { draft = draft?.copy(ring = r) }

    fun pushUndo(before: List<Pt>) {
        undoStack.add(before)
        if (undoStack.size > 100) undoStack.removeAt(0)
        redoStack.clear(); historyTick++
    }

    private fun mutate(r: List<Pt>) { val d = draft ?: return; pushUndo(d.ring); setRing(r) }

    fun addVertex(p: Pt) {
        val d = draft ?: return
        mutate(d.ring + p); selectedVertex = d.ring.size
    }

    fun insertVertex(at: Int, p: Pt) {
        val d = draft ?: return
        mutate(d.ring.toMutableList().apply { add(at.coerceIn(0, size), p) }); selectedVertex = at
    }

    /** Live drag updates: no history entry (the caller pushes one undo step when the drag starts). */
    fun moveVertexLive(i: Int, p: Pt) {
        val d = draft ?: return
        if (i !in d.ring.indices) return
        setRing(d.ring.toMutableList().also { it[i] = p })
    }

    fun translateLive(dLat: Double, dLon: Double) {
        val d = draft ?: return
        setRing(d.ring.map { Pt(it.lat + dLat, it.lon + dLon) })
    }

    /** Returns an error message, or null when the point was removed. */
    fun deleteSelectedVertex(): String? {
        val d = draft ?: return null
        val i = selectedVertex
        if (i !in d.ring.indices) return "Tap a point first"
        if (mode == FpMode.Edit && d.ring.size <= 3) return "A polygon needs at least 3 points"
        mutate(d.ring.toMutableList().apply { removeAt(i) }); selectedVertex = -1
        return null
    }

    fun undo() {
        val d = draft ?: return
        if (undoStack.isEmpty()) return
        redoStack.add(d.ring); setRing(undoStack.removeAt(undoStack.lastIndex)); afterHistoryStep()
    }

    fun redo() {
        val d = draft ?: return
        if (redoStack.isEmpty()) return
        undoStack.add(d.ring); setRing(redoStack.removeAt(redoStack.lastIndex)); afterHistoryStep()
    }

    private fun afterHistoryStep() {
        selectedVertex = -1; historyTick++
        val n = draft?.ring?.size ?: 0
        if (mode == FpMode.Edit && isNew && n < 3) mode = FpMode.Draw // undid back into the drawing phase
    }

    // ---- finishing
    /** "Done": close the shape and switch to editing. Returns an error message or null. */
    fun closeDraw(): String? {
        val d = draft ?: return null
        if (d.ring.size < 3) return "Add at least 3 points"
        if (FpGeo.selfIntersects(d.ring)) return "The outline crosses itself - move a point"
        selectedVertex = -1; mode = FpMode.Edit
        gps.stop() // the walked path stays on the map as a guide until the editor closes
        return null
    }

    /** Mark a corner at the current GPS fix. Returns an error message or null. */
    fun markCorner(): String? {
        val d = draft ?: return null
        val loc = gps.freshFix() ?: return "Waiting for a GPS fix…"
        val p = FpGps.ptOf(loc)
        d.ring.lastOrNull()?.let { if (FpGps.distanceM(it, p) < 1f) return "Same spot as the last corner - walk to the next one" }
        addVertex(p)
        return null
    }

    fun validate(): String? {
        val d = draft ?: return "Nothing to save"
        if (d.ring.size < 3) return "A polygon needs at least 3 points"
        if (FpGeo.selfIntersects(d.ring)) return "The outline crosses itself - move a point"
        return null
    }

    fun applyDetails(name: String, business: String, type: String, floors: Int?, heightM: Double?) {
        val d = draft ?: return
        val n = d.copy(name = name.trim(), business = business.trim(), type = type, floors = floors, heightM = heightM)
        if (n != d) { draft = n; metaChanged = true }
    }

    val needsDetailsBeforeSave: Boolean
        get() = draft?.let { isNew && it.name.isBlank() && it.business.isBlank() } ?: false

    fun commit() {
        val d = draft ?: return
        val done = if (d.name.isBlank() && d.business.isBlank()) d.copy(name = "Footprint ${d.id}") else d
        val i = saved.indexOfFirst { it.id == d.id }
        if (i >= 0) saved[i] = done else saved.add(done)
        nextId = max(nextId, d.id + 1)
        closeEditor()
    }

    fun deleteCurrent() {
        val d = draft ?: return
        saved.removeAll { it.id == d.id }
        closeEditor()
    }
}

// ---------------------------------------------------------------- storage

object FpStore {
    private const val KEY = "footprints"

    fun load(ctx: Context): List<Footprint> = runCatching {
        val arr = JSONArray(ctx.getSharedPreferences(FP_PREFS, Context.MODE_PRIVATE).getString(KEY, "[]"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val r = o.getJSONArray("ring")
            Footprint(
                id = o.getLong("id"),
                name = o.optString("name"),
                business = o.optString("business"),
                type = o.optString("type", FP_BUILDING),
                floors = if (o.has("floors")) o.getInt("floors") else null,
                heightM = if (o.has("heightM")) o.getDouble("heightM") else null,
                ring = (0 until r.length()).map { j ->
                    val a = r.getJSONArray(j)
                    fun num(i: Int): Double? = if (a.length() > i && !a.isNull(i)) a.getDouble(i) else null
                    Pt(a.getDouble(0), a.getDouble(1), num(2)?.toFloat(), num(3)?.toLong(), num(4), num(5)?.toInt())
                },
                osmKey = if (o.has("osmKey")) o.getString("osmKey") else null,
            )
        }
    }.getOrDefault(emptyList())

    fun save(ctx: Context, list: List<Footprint>) {
        val arr = JSONArray()
        list.forEach { f ->
            val o = JSONObject().put("id", f.id).put("name", f.name).put("business", f.business).put("type", f.type)
                .put("ring", JSONArray().also { a ->
                    // [lat, lon] for hand-placed points; [lat, lon, accuracyM, timeMs, altitudeM, fixes] for GPS corners
                    f.ring.forEach { p ->
                        val e = JSONArray().put(p.lat).put(p.lon)
                        if (p.fromGps) e.put(p.accM?.toDouble() ?: JSONObject.NULL).put(p.timeMs ?: JSONObject.NULL)
                            .put(p.altM ?: JSONObject.NULL).put(p.fixes ?: JSONObject.NULL)
                        a.put(e)
                    }
                })
            f.floors?.let { o.put("floors", it) }
            f.heightM?.let { o.put("heightM", it) }
            f.osmKey?.let { o.put("osmKey", it) }
            arr.put(o)
        }
        ctx.getSharedPreferences(FP_PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }
}

// ---------------------------------------------------------------- map layers

object FpLayers {
    private const val SAVED = "fp-saved-source"
    private const val EDIT = "fp-edit-source"
    private const val HANDLES = "fp-handles-source"
    private const val TRACK = "fp-track-source"

    const val FILL = "fp-fill"
    const val EXTRUSION = "fp-extrusion"
    const val VTX = "fp-vtx"
    const val MID = "fp-mid"
    const val CENTER = "fp-center"

    private const val BUILDING_COLOR = "#0ca678"
    private const val INFRA_COLOR = "#7048e8"
    private val EDIT_COLOR = AColor.parseColor("#ff6d00")

    private fun colorOf(type: String) = if (type == FP_INFRA) INFRA_COLOR else BUILDING_COLOR
    private fun kind(k: String) = Expression.eq(Expression.get("k"), Expression.literal(k))

    fun addLayers(style: Style) {
        for (id in listOf(SAVED, EDIT, HANDLES, TRACK))
            if (style.getSource(id) == null) style.addSource(GeoJsonSource(id, FeatureCollection.fromFeatures(emptyList<Feature>())))

        val belowBuildings = style.layers
            .firstOrNull { it is FillExtrusionLayer && it.id.contains("building") }?.id

        fun put(l: Layer, below: String? = null) {
            if (style.getLayer(l.id) != null) return
            if (below != null) style.addLayerBelow(l, below) else style.addLayer(l)
        }
        val tint = Expression.toColor(Expression.get("color"))

        // saved polygons: flat fill under the basemap buildings, 3D block + outline on top
        put(FillLayer(FILL, SAVED).withProperties(fillColor(tint), fillOpacity(0.35f)), belowBuildings)
        put(FillExtrusionLayer(EXTRUSION, SAVED).withProperties(
            fillExtrusionColor(tint), fillExtrusionHeight(Expression.get("h")),
            fillExtrusionBase(0f), fillExtrusionOpacity(0.85f),
        ).also { it.setFilter(Expression.gt(Expression.get("h"), Expression.literal(0))) })
        put(LineLayer("fp-line", SAVED).withProperties(
            lineColor(tint), lineWidth(3f), lineJoin(Property.LINE_JOIN_ROUND)))

        // the path walked in walk mode (guide only)
        put(LineLayer("fp-track", TRACK).withProperties(
            lineColor(AColor.parseColor("#1c7ed6")), lineWidth(4f), lineOpacity(0.75f),
            lineJoin(Property.LINE_JOIN_ROUND), lineCap(Property.LINE_CAP_ROUND)))

        // the shape being drawn / edited
        put(FillLayer("fp-edit-fill", EDIT).withProperties(fillColor(EDIT_COLOR), fillOpacity(0.25f))
            .also { it.setFilter(kind("area")) })
        put(LineLayer("fp-edit-line", EDIT).withProperties(
            lineColor(EDIT_COLOR), lineWidth(3.5f), lineJoin(Property.LINE_JOIN_ROUND), lineCap(Property.LINE_CAP_ROUND))
            .also { it.setFilter(kind("line")) })

        // handles: midpoints (insert), vertices (drag), selected vertex, move-all handle
        put(CircleLayer(MID, HANDLES).withProperties(
            circleRadius(6f), circleColor(AColor.WHITE), circleOpacity(0.9f),
            circleStrokeColor(EDIT_COLOR), circleStrokeWidth(2f)).also { it.setFilter(kind("m")) })
        put(CircleLayer(VTX, HANDLES).withProperties(
            circleRadius(9f), circleColor(AColor.WHITE),
            circleStrokeColor(EDIT_COLOR), circleStrokeWidth(3f)).also { it.setFilter(kind("v")) })
        put(CircleLayer("fp-vtx-gps", HANDLES).withProperties(   // corners captured by GPS get a blue ring
            circleRadius(9f), circleColor(AColor.WHITE),
            circleStrokeColor(AColor.parseColor("#1c7ed6")), circleStrokeWidth(3.5f)).also { it.setFilter(kind("vg")) })
        put(CircleLayer("fp-vtx-sel", HANDLES).withProperties(
            circleRadius(11f), circleColor(EDIT_COLOR),
            circleStrokeColor(AColor.WHITE), circleStrokeWidth(3f)).also { it.setFilter(kind("vs")) })
        put(CircleLayer(CENTER, HANDLES).withProperties(
            circleRadius(13f), circleColor(AColor.BLACK),
            circleStrokeColor(AColor.WHITE), circleStrokeWidth(3f)).also { it.setFilter(kind("c")) })
        put(CircleLayer("fp-center-dot", HANDLES).withProperties(
            circleRadius(4f), circleColor(AColor.WHITE)).also { it.setFilter(kind("c")) })
    }

    private fun closed(r: List<Pt>): List<Point> =
        (r + r.first()).map { Point.fromLngLat(it.lon, it.lat) }

    fun push(style: Style, ed: FootprintEditor) { pushSaved(style, ed); pushEdit(style, ed) }

    fun pushSaved(style: Style, ed: FootprintEditor) {
        val d = ed.draft
        val feats = ed.saved
            .filter { ed.mode == FpMode.Off || d == null || it.id != d.id } // the edited one is drawn by the edit layers
            .filter { it.ring.size >= 3 }
            .map { f ->
                Feature.fromGeometry(Polygon.fromLngLats(listOf(closed(f.ring)))).also {
                    it.addNumberProperty("id", f.id)
                    it.addStringProperty("color", colorOf(f.type))
                    // +0.2 m so a copy of an OSM building doesn't z-fight with the basemap's own block
                    it.addNumberProperty("h", if (f.extrudeM > 0) f.extrudeM + 0.2 else 0.0)
                }
            }
        style.getSourceAs<GeoJsonSource>(SAVED)?.setGeoJson(FeatureCollection.fromFeatures(feats))
    }

    fun pushTrack(style: Style, track: List<Pt>) {
        val fc = if (track.size >= 2)
            FeatureCollection.fromFeature(Feature.fromGeometry(LineString.fromLngLats(track.map { Point.fromLngLat(it.lon, it.lat) })))
        else FeatureCollection.fromFeatures(emptyList<Feature>())
        style.getSourceAs<GeoJsonSource>(TRACK)?.setGeoJson(fc)
    }

    fun pushEdit(style: Style, ed: FootprintEditor) {
        val d = ed.draft
        val edit = ArrayList<Feature>()
        val handles = ArrayList<Feature>()
        if (d != null && ed.mode != FpMode.Off) {
            val r = d.ring
            if (r.size >= 3) edit.add(Feature.fromGeometry(Polygon.fromLngLats(listOf(closed(r)))).also { it.addStringProperty("k", "area") })
            if (r.size >= 2) {
                val pts = if (r.size >= 3) closed(r) else r.map { Point.fromLngLat(it.lon, it.lat) }
                edit.add(Feature.fromGeometry(LineString.fromLngLats(pts)).also { it.addStringProperty("k", "line") })
            }
            fun point(p: Pt, k: String, idx: Int = -1) = Feature.fromGeometry(Point.fromLngLat(p.lon, p.lat)).also {
                it.addStringProperty("k", k); it.addNumberProperty("idx", idx)
            }
            if (r.size >= 3) {
                r.forEachIndexed { i, a ->
                    val b = r[(i + 1) % r.size]
                    handles.add(point(Pt((a.lat + b.lat) / 2, (a.lon + b.lon) / 2), "m", i))
                }
                handles.add(point(FpGeo.centroid(r), "c"))
            }
            r.forEachIndexed { i, p ->
                handles.add(point(p, "v", i))
                if (p.fromGps) handles.add(point(p, "vg", i))
            }
            ed.selectedVertex.takeIf { it in r.indices }?.let { handles.add(point(r[it], "vs", it)) }
        }
        style.getSourceAs<GeoJsonSource>(EDIT)?.setGeoJson(FeatureCollection.fromFeatures(edit))
        style.getSourceAs<GeoJsonSource>(HANDLES)?.setGeoJson(FeatureCollection.fromFeatures(handles))
    }
}

// ---------------------------------------------------------------- touch: drag vertices / insert / move all

object FpTouch {
    /**
     * While the tool is active, a touch that lands on a handle is consumed here (so the map doesn't pan) and
     * drags that handle; any other touch falls through to the map (pan / zoom / tilt / tap).
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attach(view: MapView, m: MapLibreMap, ed: FootprintEditor) {
        val density = view.resources.displayMetrics.density
        val hitR = 24f * density
        val slop = 6f * density

        var kind = ""                // "" (not ours), "v" vertex, "c" move-all
        var idx = -1
        var downX = 0f; var downY = 0f
        var offX = 0f; var offY = 0f // keeps the vertex where it was relative to the finger
        var moved = false
        var startRing: List<Pt> = emptyList()
        var last: LatLng? = null

        fun nearest(x: Float, y: Float, layer: String): Feature? {
            val box = RectF(x - hitR, y - hitR, x + hitR, y + hitR)
            return m.queryRenderedFeatures(box, layer).minByOrNull { f ->
                val p = f.geometry() as? Point ?: return@minByOrNull Float.MAX_VALUE
                val s = m.projection.toScreenLocation(LatLng(p.latitude(), p.longitude()))
                hypot(s.x - x, s.y - y)
            }
        }

        view.setOnTouchListener { v, e ->
            if (ed.mode == FpMode.Off) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    kind = ""; moved = false
                    val d = ed.draft ?: return@setOnTouchListener false
                    if (m.style == null) return@setOnTouchListener false
                    val vtx = nearest(e.x, e.y, FpLayers.VTX)
                    val mid = if (vtx == null) nearest(e.x, e.y, FpLayers.MID) else null
                    val ctr = if (vtx == null && mid == null) nearest(e.x, e.y, FpLayers.CENTER) else null
                    startRing = d.ring
                    when {
                        vtx != null -> { kind = "v"; idx = vtx.getNumberProperty("idx").toInt() }
                        mid != null -> { // tapping a midpoint inserts a vertex there, which can be dragged straight away
                            val i = mid.getNumberProperty("idx").toInt()
                            if (i in d.ring.indices) {
                                val a = d.ring[i]; val b = d.ring[(i + 1) % d.ring.size]
                                ed.insertVertex(i + 1, Pt((a.lat + b.lat) / 2, (a.lon + b.lon) / 2))
                                kind = "v"; idx = i + 1; moved = true // the insert already made its undo step
                            }
                        }
                        ctr != null -> { kind = "c"; last = m.projection.fromScreenLocation(PointF(e.x, e.y)) }
                    }
                    if (kind == "v") {
                        val ring = ed.draft?.ring ?: emptyList()
                        if (idx !in ring.indices) { kind = ""; return@setOnTouchListener false }
                        ed.selectedVertex = idx
                        val s = m.projection.toScreenLocation(LatLng(ring[idx].lat, ring[idx].lon))
                        offX = s.x - e.x; offY = s.y - e.y
                    }
                    if (kind.isEmpty()) return@setOnTouchListener false
                    downX = e.x; downY = e.y
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    m.style?.let { FpLayers.pushEdit(it, ed) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kind.isEmpty()) return@setOnTouchListener false
                    if (!moved) {
                        if (hypot(e.x - downX, e.y - downY) < slop) return@setOnTouchListener true
                        moved = true
                        ed.pushUndo(startRing) // one undo step per drag
                    }
                    if (kind == "v") {
                        val ll = m.projection.fromScreenLocation(PointF(e.x + offX, e.y + offY))
                        ed.moveVertexLive(idx, Pt(ll.latitude, ll.longitude))
                    } else {
                        val ll = m.projection.fromScreenLocation(PointF(e.x, e.y))
                        last?.let { ed.translateLive(ll.latitude - it.latitude, ll.longitude - it.longitude) }
                        last = ll
                    }
                    m.style?.let { FpLayers.pushEdit(it, ed) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val ours = kind.isNotEmpty(); kind = ""; ours
                }
                else -> kind.isNotEmpty()
            }
        }
    }
}

// ---------------------------------------------------------------- taps

object FpTap {
    /** Taps while the tool is active (Draw / Edit). */
    fun onMapTap(ctx: Context, m: MapLibreMap, ed: FootprintEditor, ll: LatLng) {
        when (ed.mode) {
            FpMode.Edit -> ed.selectedVertex = -1
            FpMode.Draw -> {
                val empty = ed.draft?.ring?.isEmpty() ?: return
                if (empty && openExistingAt(ctx, m, ed, ll)) return
                ed.addVertex(Pt(ll.latitude, ll.longitude))
            }
            FpMode.Off -> {}
        }
    }

    /** Tap on a saved polygon while the tool is off: open it for editing. */
    fun openSavedAt(ctx: Context, m: MapLibreMap, ed: FootprintEditor, ll: LatLng): Boolean {
        if (m.style?.getLayer(FpLayers.FILL) == null) return false
        val pt = m.projection.toScreenLocation(ll)
        val f = m.queryRenderedFeatures(pt, FpLayers.EXTRUSION, "fp-line", FpLayers.FILL).firstOrNull() ?: return false
        val id = f.getNumberProperty("id")?.toLong() ?: return false
        if (!ed.editSaved(id)) return false
        toast(ctx, "Editing ${ed.draft?.label}")
        return true
    }

    /** Draw mode with no points yet: a tap on a saved polygon or an OSM building outline opens it for editing. */
    private fun openExistingAt(ctx: Context, m: MapLibreMap, ed: FootprintEditor, ll: LatLng): Boolean {
        if (openSavedAt(ctx, m, ed, ll)) return true
        val pt = m.projection.toScreenLocation(ll)
        val hit = m.queryRenderedFeatures(pt, "osm-footprint-fill").firstOrNull() ?: return false
        val key = hit.getStringProperty("fkey") ?: return false
        ed.saved.firstOrNull { it.osmKey == key }?.let { ed.editSaved(it.id); toast(ctx, "Editing ${it.label}"); return true }
        // prefer the full footprint kept by the OSM overlay (a rendered feature can be clipped at tile edges)
        val geom = (Detail.osmFootprint(key)?.geometry() ?: hit.geometry()) as? Polygon ?: return false
        var pts = geom.coordinates().firstOrNull() ?: return false
        if (pts.size > 1 && pts.first().longitude() == pts.last().longitude() && pts.first().latitude() == pts.last().latitude())
            pts = pts.dropLast(1)
        if (pts.size < 3) return false
        ed.editCopyOf(
            osmKey = key,
            ring = pts.map { Pt(it.latitude(), it.longitude()) },
            name = hit.getStringProperty("name").orEmpty(),
            floors = hit.getStringProperty("levels")?.toIntOrNull(),
        )
        toast(ctx, "OSM building copied - adjust it, then Save")
        return true
    }

    fun toast(ctx: Context, s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()
}

// ---------------------------------------------------------------- UI

@Composable
fun FootprintToolbar(ed: FootprintEditor, onStartWalk: () -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val d = ed.draft
    if (ed.mode == FpMode.Off || d == null) return
    val pad = PaddingValues(horizontal = 8.dp, vertical = 6.dp)

    val gps = ed.gps
    val acc = gps.latest?.takeIf { it.hasAccuracy() }?.accuracy
    val sel = d.ring.getOrNull(ed.selectedVertex)
    val selInfo = sel?.takeIf { it.fromGps }?.let { p ->
        buildList {
            add("Point ${ed.selectedVertex + 1}: GPS ±%.1f m".format(p.accM ?: 0f))
            p.altM?.let { add("alt %.0f m".format(it)) }
            p.timeMs?.let { add(java.text.DateFormat.getTimeInstance().format(java.util.Date(it))) }
            p.fixes?.let { add("$it fix" + if (it == 1) "" else "es") }
        }.joinToString(" · ")
    }

    val title = if (ed.mode == FpMode.Draw) "Draw building footprint" else d.label
    val hint = when {
        ed.mode == FpMode.Draw && gps.active ->
            "Walk to each corner and tap Mark corner. The blue line is the path you walked. You can still tap the map to add points."
        ed.mode == FpMode.Draw && d.ring.isEmpty() ->
            "Tap the map to place points, or tap a building outline to edit it. Long-press to start a point on top of a building."
        ed.mode == FpMode.Draw -> "${d.ring.size} point(s). Tap Done to close the shape (3+ points)."
        else -> "Drag ● points · tap ○ to add a point · drag the black dot to move it all · %,.0f m²".format(FpGeo.areaM2(d.ring))
    }

    Card(modifier.fillMaxWidth(), elevation = CardDefaults.cardElevation(6.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            selInfo?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }

            if (ed.mode == FpMode.Draw) {
                if (!gps.active) {
                    FilledTonalButton(onStartWalk, Modifier.fillMaxWidth(), contentPadding = pad) { Text("Walk mode: mark corners with GPS") }
                } else {
                    Text(
                        if (acc != null) "GPS ±%.0f m · %d path points".format(acc, gps.trackVersion.let { gps.track.size })
                        else "Waiting for a GPS fix…",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            {
                                val err = ed.markCorner()
                                if (err != null) FpTap.toast(ctx, err) else haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            },
                            Modifier.weight(2f), contentPadding = pad,
                        ) { Text("Mark corner") }
                        OutlinedButton({ gps.stop() }, Modifier.weight(1f), contentPadding = pad) { Text("Stop") }
                    }
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ ed.undo() }, Modifier.weight(1f), enabled = ed.canUndo, contentPadding = pad) { Text("Undo") }
                OutlinedButton({ ed.redo() }, Modifier.weight(1f), enabled = ed.canRedo, contentPadding = pad) { Text("Redo") }
                OutlinedButton(
                    { ed.deleteSelectedVertex()?.let { FpTap.toast(ctx, it) } },
                    Modifier.weight(1.4f), enabled = ed.selectedVertex >= 0, contentPadding = pad,
                ) { Text("Remove point", maxLines = 1) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton({ if (ed.isDirty) ed.confirmDiscard = true else ed.discard() }, Modifier.weight(1f), contentPadding = pad) { Text("Cancel") }
                if (ed.mode == FpMode.Draw) {
                    Button({ ed.closeDraw()?.let { FpTap.toast(ctx, it) } }, Modifier.weight(2f), contentPadding = pad) { Text("Done") }
                } else {
                    FilledTonalButton({ ed.saveAfterDetails = false; ed.detailsOpen = true }, Modifier.weight(1f), contentPadding = pad) { Text("Details") }
                    Button(
                        {
                            val err = ed.validate()
                            when {
                                err != null -> FpTap.toast(ctx, err)
                                ed.needsDetailsBeforeSave -> { ed.saveAfterDetails = true; ed.detailsOpen = true }
                                else -> ed.commit()
                            }
                        },
                        Modifier.weight(1f), contentPadding = pad,
                    ) { Text("Save") }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FootprintDialogs(ed: FootprintEditor) {
    val ctx = LocalContext.current
    val d = ed.draft

    if (ed.detailsOpen && d != null) {
        var name by remember(d.id, ed.detailsOpen) { mutableStateOf(d.name) }
        var business by remember(d.id, ed.detailsOpen) { mutableStateOf(d.business) }
        var type by remember(d.id, ed.detailsOpen) { mutableStateOf(d.type) }
        var floors by remember(d.id, ed.detailsOpen) { mutableStateOf(d.floors?.toString().orEmpty()) }
        var height by remember(d.id, ed.detailsOpen) { mutableStateOf(d.heightM?.let { "%.1f".format(java.util.Locale.US, it) }.orEmpty()) }

        AlertDialog(
            onDismissRequest = { ed.detailsOpen = false; ed.saveAfterDetails = false },
            title = { Text("Footprint details") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(business, { business = it }, label = { Text("Business name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(type == FP_BUILDING, { type = FP_BUILDING }, label = { Text("Building") })
                        FilterChip(type == FP_INFRA, { type = FP_INFRA }, label = { Text("Infrastructure") })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            floors, { floors = it.filter(Char::isDigit).take(3) }, label = { Text("Floors") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            height, { height = it.filter { c -> c.isDigit() || c == '.' || c == ',' }.take(6) },
                            label = { Text("Height (m)") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        "Shown as a 3D block. A height wins over floors (floors × 3.2 m). Leave both empty for a flat footprint.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton({
                    ed.applyDetails(
                        name, business, type,
                        floors.toIntOrNull()?.takeIf { it > 0 },
                        height.replace(',', '.').toDoubleOrNull()?.takeIf { it > 0 },
                    )
                    val save = ed.saveAfterDetails
                    ed.detailsOpen = false; ed.saveAfterDetails = false
                    if (save) {
                        val err = ed.validate()
                        if (err != null) FpTap.toast(ctx, err) else ed.commit()
                    }
                }) { Text(if (ed.saveAfterDetails) "Save" else "Apply") }
            },
            dismissButton = {
                Row {
                    if (!ed.isNew) TextButton(
                        { ed.detailsOpen = false; ed.confirmDelete = true },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text("Delete") }
                    TextButton({ ed.detailsOpen = false; ed.saveAfterDetails = false }) { Text("Cancel") }
                }
            },
        )
    }

    if (ed.confirmDiscard) {
        AlertDialog(
            onDismissRequest = { ed.confirmDiscard = false },
            title = { Text("Discard changes?") },
            text = { Text("The changes to this footprint haven't been saved.") },
            confirmButton = { TextButton({ ed.discard() }) { Text("Discard") } },
            dismissButton = { TextButton({ ed.confirmDiscard = false }) { Text("Keep editing") } },
        )
    }

    if (ed.confirmDelete) {
        AlertDialog(
            onDismissRequest = { ed.confirmDelete = false },
            title = { Text("Delete this footprint?") },
            text = { Text("“${d?.label.orEmpty()}” will be removed from the map.") },
            confirmButton = {
                TextButton({ ed.deleteCurrent() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
            },
            dismissButton = { TextButton({ ed.confirmDelete = false }) { Text("Cancel") } },
        )
    }
}
