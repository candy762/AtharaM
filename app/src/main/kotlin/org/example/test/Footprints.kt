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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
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
import org.maplibre.geojson.MultiLineString
import org.maplibre.geojson.MultiPolygon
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
const val FP_AREA = "area"
const val FP_INFRA = "infrastructure"
const val FP_HEIGHT_M = 10.0              // every saved footprint is drawn as the same 10 m block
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
    val type: String = FP_BUILDING,     // FP_BUILDING / FP_AREA / FP_INFRA
    val ring: List<Pt> = emptyList(),
    val osmKey: String? = null,   // set when the shape started as an OSM footprint
) {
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
    fun editCopyOf(osmKey: String, ring: List<Pt>, name: String) =
        startEdit(Footprint(id = nextId, name = name, ring = ring, osmKey = osmKey), true)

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

    fun applyDetails(name: String, business: String, type: String) {
        val d = draft ?: return
        val n = d.copy(name = name.trim(), business = business.trim(), type = type)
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

    private val GRAY = AColor.parseColor("#868e96")   // every saved footprint, whatever its type: solid gray, no outline
    private val EDIT_COLOR = AColor.parseColor("#ff6d00")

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

        // saved polygons: solid gray, no outline. A flat fill under the basemap buildings + a fixed-height block on top.
        put(FillLayer(FILL, SAVED).withProperties(fillColor(GRAY), fillOpacity(1f)), belowBuildings)
        put(FillExtrusionLayer(EXTRUSION, SAVED).withProperties(
            fillExtrusionColor(GRAY), fillExtrusionHeight(FP_HEIGHT_M.toFloat()),
            fillExtrusionBase(0f), fillExtrusionOpacity(1f)))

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
                    it.addStringProperty("type", f.type)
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
        val f = m.queryRenderedFeatures(pt, FpLayers.EXTRUSION, FpLayers.FILL).firstOrNull() ?: return false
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
        )
        toast(ctx, "OSM building copied - adjust it, then Save")
        return true
    }

    /** A faint background shape for the sheet's preview: a road line or a building outline near the footprint. */
    class Outline(val pts: List<Pt>, val closed: Boolean, val cls: String = "")

    /** Rendered roads / building outlines around [ring] (capped), for the preview background. Main thread only. */
    fun nearbyOutlines(m: MapLibreMap, ring: List<Pt>): List<Outline> {
        val style = m.style ?: return emptyList()
        if (ring.isEmpty()) return emptyList()
        val padLat = max((ring.maxOf { it.lat } - ring.minOf { it.lat }) * 0.8, 0.00035)
        val padLon = max((ring.maxOf { it.lon } - ring.minOf { it.lon }) * 0.8, 0.00035)
        val corners = listOf(
            LatLng(ring.minOf { it.lat } - padLat, ring.minOf { it.lon } - padLon),
            LatLng(ring.minOf { it.lat } - padLat, ring.maxOf { it.lon } + padLon),
            LatLng(ring.maxOf { it.lat } + padLat, ring.minOf { it.lon } - padLon),
            LatLng(ring.maxOf { it.lat } + padLat, ring.maxOf { it.lon } + padLon),
        ).map { m.projection.toScreenLocation(it) }
        val rect = RectF(corners.minOf { it.x }, corners.minOf { it.y }, corners.maxOf { it.x }, corners.maxOf { it.y })

        val roadIds = style.layers.filterIsInstance<LineLayer>()
            .filter { runCatching { it.sourceLayer }.getOrNull() == "transportation" }.map { it.id }
        val buildingIds = listOf("osm-footprint-fill", FpLayers.FILL).filter { style.getLayer(it) != null }

        fun pts(l: List<Point>) = l.map { Pt(it.latitude(), it.longitude()) }
        val out = ArrayList<Outline>()
        if (roadIds.isNotEmpty()) m.queryRenderedFeatures(rect, *roadIds.toTypedArray()).take(200).forEach { f ->
            when (val g = f.geometry()) {
                is LineString -> out.add(Outline(pts(g.coordinates()), false, f.getStringProperty("class").orEmpty()))
                is MultiLineString -> g.coordinates().forEach { out.add(Outline(pts(it), false, f.getStringProperty("class").orEmpty())) }
                else -> {}
            }
        }
        if (buildingIds.isNotEmpty()) m.queryRenderedFeatures(rect, *buildingIds.toTypedArray()).take(80).forEach { f ->
            when (val g = f.geometry()) {
                is Polygon -> g.coordinates().firstOrNull()?.let { out.add(Outline(pts(it), true)) }
                is MultiPolygon -> g.coordinates().forEach { poly -> poly.firstOrNull()?.let { out.add(Outline(pts(it), true)) } }
                else -> {}
            }
        }
        return out
    }

    fun toast(ctx: Context, s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()
}

// ---------------------------------------------------------------- UI

// Footprint sheet palette: Material Blue 700 + light tints (replaces the theme's purple/dynamic primary for this sheet only).
private val FpBlue = Color(0xFF1976D2)
private val FpBlueTint = Color(0xFFE3F0FC)
private val FpBlueDeep = Color(0xFF0D47A1)

internal fun fpIcon(name: String, path: String): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(path), fill = SolidColor(Color.Black))
        .build()

private val FpIconUndo = fpIcon("undo", "M12.5,8c-2.65,0 -5.05,0.99 -6.9,2.6L2,7v9h9l-3.62,-3.62c1.39,-1.16 3.16,-1.88 5.12,-1.88 3.54,0 6.55,2.31 7.6,5.5l2.37,-0.78C21.08,11.03 17.15,8 12.5,8z")
private val FpIconRedo = fpIcon("redo", "M18.4,10.6C16.55,8.99 14.15,8 11.5,8c-4.65,0 -8.58,3.03 -9.96,7.22L3.9,16c1.05,-3.19 4.05,-5.5 7.6,-5.5 1.95,0 3.73,0.72 5.12,1.88L13,16h9V7l-3.6,3.6z")
private val FpIconDelete = fpIcon("delete", "M6,19c0,1.1 0.9,2 2,2h8c1.1,0 2,-0.9 2,-2V7H6v12zM19,4h-3.5l-1,-1h-5l-1,1H5v2h14V4z")
private val FpIconCheck = fpIcon("check", "M9,16.17L4.83,12l-1.42,1.41L9,19 21,7l-1.41,-1.41z")
private val FpIconLocate = fpIcon("my_location", "M12,8c-2.21,0 -4,1.79 -4,4s1.79,4 4,4 4,-1.79 4,-4 -1.79,-4 -4,-4zM20.94,11c-0.46,-4.17 -3.77,-7.48 -7.94,-7.94L13,1h-2v2.06C6.83,3.52 3.52,6.83 3.06,11L1,11v2h2.06c0.46,4.17 3.77,7.48 7.94,7.94L11,23h2v-2.06c4.17,-0.46 7.48,-3.77 7.94,-7.94L23,13v-2h-2.06zM12,19c-3.87,0 -7,-3.13 -7,-7s3.13,-7 7,-7 7,3.13 7,7 -3.13,7 -7,7z")
internal val FpIconBuilding = fpIcon("apartment", "M17,11L17,5c0,-1.1 -0.9,-2 -2,-2L9,3c-1.1,0 -2,0.9 -2,2v2L5,7c-1.1,0 -2,0.9 -2,2v12h8v-4h2v4h8L21,13c0,-1.1 -0.9,-2 -2,-2h-2zM7,19L5,19v-2h2v2zM7,15L5,15v-2h2v2zM7,11L5,11L5,9h2v2zM11,15L9,15v-2h2v2zM11,11L9,11L9,9h2v2zM11,7L9,7L9,5h2v2zM15,15h-2v-2h2v2zM15,11h-2L13,9h2v2zM15,7h-2L13,5h2v2zM19,19h-2v-2h2v2zM19,15h-2v-2h2v2z")

/** Icon-over-label outlined action tile (Undo / Redo / Remove point). */
@Composable
private fun FpAction(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f)
    Column(
        modifier
            .clip(RoundedCornerShape(20.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, contentDescription = null, tint = ink)
        Text(label, style = MaterialTheme.typography.labelLarge, color = ink, textAlign = TextAlign.Center, minLines = 2, maxLines = 2)
    }
}

/** Lightweight live drawing of the shape being edited (no second map view), over faint nearby roads / outlines. */
@Composable
private fun FpPreview(ring: List<Pt>, outlines: List<FpTap.Outline>, selected: Int, modifier: Modifier = Modifier) {
    Box(modifier.clip(RoundedCornerShape(20.dp)).background(Color(0xFFECEFF3))) {
        Canvas(Modifier.fillMaxSize()) {
            if (ring.isEmpty()) return@Canvas
            val lat0 = ring.sumOf { it.lat } / ring.size
            val kx = cos(Math.toRadians(lat0))
            val minX = ring.minOf { it.lon * kx }; val maxX = ring.maxOf { it.lon * kx }
            val minY = ring.minOf { -it.lat }; val maxY = ring.maxOf { -it.lat }
            val spanX = max(maxX - minX, 1e-9); val spanY = max(maxY - minY, 1e-9)
            val pad = 28.dp.toPx()
            val s = minOf((size.width - 2 * pad) / spanX, (size.height - 2 * pad) / spanY).toFloat()
            val offX = (size.width - (spanX * s).toFloat()) / 2f
            val offY = (size.height - (spanY * s).toFloat()) / 2f
            fun at(p: Pt) = Offset(offX + ((p.lon * kx - minX) * s).toFloat(), offY + ((-p.lat - minY) * s).toFloat())
            fun pathOf(l: List<Pt>, close: Boolean) = androidx.compose.ui.graphics.Path().apply {
                l.forEachIndexed { i, p -> val o = at(p); if (i == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y) }
                if (close) close()
            }

            // faint context: buildings first, roads on top (white, like the mockup)
            outlines.filter { it.closed && it.pts.size >= 3 }.forEach {
                val path = pathOf(it.pts, true)
                drawPath(path, Color(0xFFDDE2E8))
                drawPath(path, Color(0xFFC9D0D8), style = Stroke(1.dp.toPx()))
            }
            val roads = outlines.filter { !it.closed && it.pts.size >= 2 }
            val isMajor = { c: String -> c.removeSuffix("_link") in setOf("motorway", "trunk", "primary", "secondary") }
            roads.filter { !isMajor(it.cls) }.forEach {
                drawPath(pathOf(it.pts, false), Color.White,
                    style = Stroke(6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            // major + national (secondary) roads: dark slate with a darker casing, on top of the local streets
            roads.filter { isMajor(it.cls) }.forEach {
                drawPath(pathOf(it.pts, false), Color(0xFF3B5571),
                    style = Stroke(8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            roads.filter { isMajor(it.cls) }.forEach {
                drawPath(pathOf(it.pts, false), Color(0xFF53708F),
                    style = Stroke(5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }

            val pts = ring.map { at(it) }
            if (pts.size >= 3) {
                val path = pathOf(ring, true)
                drawPath(path, FpBlue.copy(alpha = 0.28f))
                drawPath(path, FpBlue, style = Stroke(2.5.dp.toPx(), join = StrokeJoin.Round))
            } else if (pts.size == 2) {
                drawLine(FpBlue, pts[0], pts[1], strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
            }
            pts.forEachIndexed { i, p ->
                val sel = i == selected
                drawCircle(Color.White, radius = (if (sel) 9.dp else 8.dp).toPx(), center = p)
                drawCircle(if (sel) FpBlueDeep else FpBlue, radius = (if (sel) 6.dp else 5.dp).toPx(), center = p)
            }
        }
        if (ring.isEmpty()) {
            Text("Points you place will show here", Modifier.align(Alignment.Center),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            "Drag points to adjust",
            Modifier.align(Alignment.TopEnd).padding(8.dp)
                .background(Color.White.copy(alpha = 0.85f), RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun FootprintToolbar(ed: FootprintEditor, onStartWalk: () -> Unit, modifier: Modifier = Modifier, map: MapLibreMap? = null) {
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

    val title = if (ed.mode == FpMode.Draw) "Draw Building Footprint" else d.label
    val hint = when {
        ed.mode == FpMode.Draw && gps.active ->
            "Walk to each corner and tap Mark corner. The blue line is the path you walked. You can still tap the map to add points."
        ed.mode == FpMode.Draw -> "Tap to place points, or drag to reposition. Long-press to add a point."
        else -> "Drag ● points · tap ○ to add a point · drag the black dot to move it all"
    }

    // faint roads / outlines behind the preview; re-queried when the shape's bounds move by ~10 m or more
    val r = d.ring
    val boundsKey = if (r.isEmpty()) null else listOf(r.minOf { it.lat }, r.maxOf { it.lat }, r.minOf { it.lon }, r.maxOf { it.lon })
        .map { Math.round(it * 10_000) }
    val outlines by produceState<List<FpTap.Outline>>(emptyList(), map, boundsKey) {
        value = if (map == null) emptyList() else runCatching { FpTap.nearbyOutlines(map, r) }.getOrDefault(emptyList())
    }

    // Blue (#1976D2) instead of the purple / wallpaper-derived primary, for everything inside this sheet.
    val scheme = MaterialTheme.colorScheme.copy(
        primary = FpBlue, onPrimary = Color.White,
        primaryContainer = FpBlueTint, onPrimaryContainer = FpBlueDeep,
        secondaryContainer = FpBlueTint, onSecondaryContainer = FpBlueDeep,
    )
    MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography, shapes = MaterialTheme.shapes) {
        Surface(
            modifier.fillMaxWidth().heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.72f).dp), // taller content scrolls
            shape = RoundedCornerShape(28.dp),
            color = Color(0xFFF8FAFD),
            tonalElevation = 2.dp,
            shadowElevation = 8.dp,
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(top = 10.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // drag handle (decorative)
                Box(Modifier.align(Alignment.CenterHorizontally).size(width = 40.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.outlineVariant))

                // header: icon tile + title + hint
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(56.dp).clip(RoundedCornerShape(16.dp)).background(FpBlueTint), contentAlignment = Alignment.Center) {
                        Icon(FpIconBuilding, contentDescription = null, tint = FpBlue, modifier = Modifier.size(32.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1)
                        Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                if (ed.mode == FpMode.Draw) {
                    if (!gps.active) {
                        // walk-mode banner
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(FpBlueTint)
                                .clickable(onClick = onStartWalk).padding(horizontal = 16.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(FpIconLocate, contentDescription = null, tint = FpBlue)
                            Text("Walk mode: mark corners with GPS", style = MaterialTheme.typography.bodyLarge, color = FpBlue)
                        }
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

                selInfo?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = FpBlue) }

                // stats
                Text(
                    "Points: ${d.ring.size} • Area: %,.0f m²".format(FpGeo.areaM2(d.ring)),
                    Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // actions
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FpAction(FpIconUndo, "Undo", ed.canUndo, { ed.undo() }, Modifier.weight(1f).fillMaxHeight())
                    FpAction(FpIconRedo, "Redo", ed.canRedo, { ed.redo() }, Modifier.weight(1f).fillMaxHeight())
                    FpAction(FpIconDelete, "Remove point", ed.selectedVertex >= 0,
                        { ed.deleteSelectedVertex()?.let { FpTap.toast(ctx, it) } }, Modifier.weight(1f).fillMaxHeight())
                }

                // live polygon preview
                FpPreview(d.ring, outlines, ed.selectedVertex, Modifier.fillMaxWidth().height(120.dp))

                // bottom buttons
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ if (ed.isDirty) ed.confirmDiscard = true else ed.discard() }, Modifier.weight(1f).height(56.dp), contentPadding = pad) { Text("Cancel") }
                    if (ed.mode == FpMode.Draw) {
                        Button(
                            { ed.closeDraw()?.let { FpTap.toast(ctx, it) } },
                            Modifier.weight(2.5f).height(56.dp),
                        ) {
                            Icon(FpIconCheck, contentDescription = null, modifier = Modifier.size(28.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Done", style = MaterialTheme.typography.titleLarge)
                        }
                    } else {
                        FilledTonalButton({ ed.saveAfterDetails = false; ed.detailsOpen = true }, Modifier.weight(1.2f).height(56.dp), contentPadding = pad) { Text("Details") }
                        Button(
                            {
                                val err = ed.validate()
                                when {
                                    err != null -> FpTap.toast(ctx, err)
                                    ed.needsDetailsBeforeSave -> { ed.saveAfterDetails = true; ed.detailsOpen = true }
                                    else -> ed.commit()
                                }
                            },
                            Modifier.weight(1.2f).height(56.dp), contentPadding = pad,
                        ) { Text("Save") }
                    }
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
        AlertDialog(
            onDismissRequest = { ed.detailsOpen = false; ed.saveAfterDetails = false },
            title = { Text("Footprint details") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(business, { business = it }, label = { Text("Business name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(type == FP_BUILDING, { type = FP_BUILDING }, label = { Text("Building") })
                        FilterChip(type == FP_AREA, { type = FP_AREA }, label = { Text("Area") })
                        FilterChip(type == FP_INFRA, { type = FP_INFRA }, label = { Text("Infrastructure") })
                    }
                }
            },
            confirmButton = {
                TextButton({
                    ed.applyDetails(name, business, type)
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
