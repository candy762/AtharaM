package org.example.test

import android.content.Context
import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// ============================================================================================
// Owner-traced buildings: a business owner pins their place and traces the building outline.
// Stored on this phone only (SharedPreferences) for now; every record carries a `source` and a
// `verified` flag so a sync + verification backend can be added later without changing the format.
// ============================================================================================

enum class Roof(val label: String) { FLAT("Flat"), GABLED("Gabled"), HIP("Hip") }

val BUSINESS_CATEGORIES = listOf(
    "Food & drink", "Shop", "Stay / hotel", "Services", "Health", "Education", "Attraction", "Transport", "Other",
)

data class OwnerBuilding(
    val id: Long,
    val name: String,
    val category: String,
    val storeys: Int,
    val roof: Roof,
    val corners: List<LatLng>,          // footprint ring, not closed
    val entrance: LatLng?,
    val createdAt: Long,
    val verified: Boolean = false,      // becomes true only after the future business-badge check
    val source: String = "owner-trace", // later: "owner-gps", "owner-ar", "imported"
)

object OwnerStore {
    private const val KEY = "owner_buildings"

    fun load(ctx: Context): List<OwnerBuilding> = runCatching {
        val arr = JSONArray(ctx.getSharedPreferences("map_prefs", Context.MODE_PRIVATE).getString(KEY, "[]"))
        (0 until arr.length()).mapNotNull { i ->
            runCatching {
                val o = arr.getJSONObject(i)
                val c = o.getJSONArray("corners")
                val e = o.optJSONArray("entrance")
                OwnerBuilding(
                    id = o.getLong("id"), name = o.getString("name"), category = o.getString("category"),
                    storeys = o.getInt("storeys"), roof = Roof.valueOf(o.getString("roof")),
                    corners = (0 until c.length()).map { c.getJSONArray(it).let { p -> LatLng(p.getDouble(0), p.getDouble(1)) } },
                    entrance = e?.let { LatLng(it.getDouble(0), it.getDouble(1)) },
                    createdAt = o.optLong("createdAt"), verified = o.optBoolean("verified"),
                    source = o.optString("source", "owner-trace"),
                )
            }.getOrNull()
        }
    }.getOrDefault(emptyList())

    fun save(ctx: Context, list: List<OwnerBuilding>) {
        val arr = JSONArray()
        list.forEach { b ->
            arr.put(JSONObject()
                .put("id", b.id).put("name", b.name).put("category", b.category).put("storeys", b.storeys)
                .put("roof", b.roof.name).put("createdAt", b.createdAt).put("verified", b.verified).put("source", b.source)
                .put("corners", JSONArray().also { c -> b.corners.forEach { c.put(JSONArray().put(it.latitude).put(it.longitude)) } })
                .put("entrance", b.entrance?.let { JSONArray().put(it.latitude).put(it.longitude) } ?: JSONObject.NULL))
        }
        ctx.getSharedPreferences("map_prefs", Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }
}

/** Small planar geometry in local metres around a reference point (fine at building scale). */
object OwnerGeo {
    private const val M_LAT = 111_320.0
    private fun mLon(lat: Double) = M_LAT * cos(Math.toRadians(lat)).coerceAtLeast(0.01)

    private fun xy(p: LatLng, o: LatLng) = doubleArrayOf((p.longitude - o.longitude) * mLon(o.latitude), (p.latitude - o.latitude) * M_LAT)
    private fun ll(x: Double, y: Double, o: LatLng) = LatLng(o.latitude + y / M_LAT, o.longitude + x / mLon(o.latitude))

    private fun signedArea(p: List<DoubleArray>): Double {
        var a = 0.0
        for (i in p.indices) { val j = (i + 1) % p.size; a += p[i][0] * p[j][1] - p[j][0] * p[i][1] }
        return a / 2
    }

    fun areaM2(pts: List<LatLng>): Double {
        if (pts.size < 3) return 0.0
        val o = pts[0]
        return abs(signedArea(pts.map { xy(it, o) }))
    }

    fun centroid(pts: List<LatLng>): LatLng {
        if (pts.isEmpty()) return LatLng(0.0, 0.0)
        if (pts.size < 3) return LatLng(pts.map { it.latitude }.average(), pts.map { it.longitude }.average())
        val o = pts[0]
        val p = pts.map { xy(it, o) }
        val a = signedArea(p)
        if (abs(a) < 1e-6) return LatLng(pts.map { it.latitude }.average(), pts.map { it.longitude }.average())
        var cx = 0.0; var cy = 0.0
        for (i in p.indices) {
            val j = (i + 1) % p.size
            val f = p[i][0] * p[j][1] - p[j][0] * p[i][1]
            cx += (p[i][0] + p[j][0]) * f; cy += (p[i][1] + p[j][1]) * f
        }
        return ll(cx / (6 * a), cy / (6 * a), o)
    }

    private fun ccw(a: DoubleArray, b: DoubleArray, c: DoubleArray) = (c[1] - a[1]) * (b[0] - a[0]) > (b[1] - a[1]) * (c[0] - a[0])
    private fun cross(a: DoubleArray, b: DoubleArray, c: DoubleArray, d: DoubleArray) =
        ccw(a, c, d) != ccw(b, c, d) && ccw(a, b, c) != ccw(a, b, d)

    fun selfIntersects(pts: List<LatLng>): Boolean {
        if (pts.size < 4) return false
        val o = pts[0]; val p = pts.map { xy(it, o) }; val n = p.size
        for (i in 0 until n) for (j in i + 1 until n) {
            val iNext = (i + 1) % n; val jNext = (j + 1) % n
            if (i == j || iNext == j || jNext == i) continue // neighbouring edges share a corner
            if (cross(p[i], p[iNext], p[j], p[jNext])) return true
        }
        return false
    }

    /** null when the outline is usable, otherwise a short message for the owner. */
    fun validate(corners: List<LatLng>): String? {
        if (corners.size < 3) return "Add at least 3 corners."
        val area = areaM2(corners)
        if (area < 6) return "That outline is too small. Check the corners."
        if (area > 30_000) return "That outline is too large for one building. Check the corners."
        if (selfIntersects(corners)) return "The outline crosses itself. Undo the last corner or clear and redraw."
        return null
    }

    /** Closest point on the outline to [p] and its distance in metres. */
    fun snapToOutline(p: LatLng, ring: List<LatLng>): Pair<LatLng, Double> {
        val o = ring[0]; val q = xy(p, o); val r = ring.map { xy(it, o) }
        var best = DoubleArray(2); var bestD = Double.MAX_VALUE
        for (i in r.indices) {
            val a = r[i]; val b = r[(i + 1) % r.size]
            val dx = b[0] - a[0]; val dy = b[1] - a[1]
            val len2 = dx * dx + dy * dy
            val t = if (len2 == 0.0) 0.0 else (((q[0] - a[0]) * dx + (q[1] - a[1]) * dy) / len2).coerceIn(0.0, 1.0)
            val c = doubleArrayOf(a[0] + t * dx, a[1] + t * dy)
            val d = hypot(q[0] - c[0], q[1] - c[1])
            if (d < bestD) { bestD = d; best = c }
        }
        return ll(best[0], best[1], o) to bestD
    }

    /** Distance in metres between two points. */
    fun distance(a: LatLng, b: LatLng): Double { val q = xy(b, a); return hypot(q[0], q[1]) }

    /** The outline grown by about [meters] (scaled about its centre). Used to match imported buildings to hide. */
    fun grown(pts: List<LatLng>, meters: Double): List<LatLng> {
        val c = centroid(pts)
        val q = pts.map { xy(it, c) }
        val radius = q.map { hypot(it[0], it[1]) }.average().coerceAtLeast(1.0)
        val k = 1.0 + meters / radius
        return q.map { ll(it[0] * k, it[1] * k, c) }
    }

    /** One horizontal slab of a building: walls or a roof step. */
    data class Slab(val ring: List<LatLng>, val base: Double, val top: Double, val part: String)

    const val STOREY_M = 3.0

    /**
     * Walls from the ground to storeys x 3 m. Gabled and hip roofs are drawn as stacked, shrinking slabs
     * (MapLibre can only extrude flat-topped shapes): hip shrinks on both axes, gabled only across the short
     * side so the ridge runs along the long side. Flat roofs add nothing.
     */
    fun slabs(corners: List<LatLng>, storeys: Int, roof: Roof): List<Slab> {
        if (corners.size < 3) return emptyList()
        val wallTop = storeys.coerceIn(1, 60) * STOREY_M
        val out = mutableListOf(Slab(corners, 0.0, wallTop, "wall"))
        if (roof == Roof.FLAT) return out

        val c = centroid(corners)
        val p = corners.map { xy(it, c) }
        // rotate so the longest edge lies along u
        var bestLen = -1.0; var theta = 0.0
        for (i in p.indices) {
            val a = p[i]; val b = p[(i + 1) % p.size]
            val len = hypot(b[0] - a[0], b[1] - a[1])
            if (len > bestLen) { bestLen = len; theta = atan2(b[1] - a[1], b[0] - a[0]) }
        }
        val ct = cos(-theta); val st = sin(-theta)
        val uv = p.map { doubleArrayOf(it[0] * ct - it[1] * st, it[0] * st + it[1] * ct) }
        val minor = (uv.maxOf { it[1] } - uv.minOf { it[1] }).coerceAtLeast(1.0)
        val rise = (0.35 * minor).coerceIn(1.5, 6.0)
        val steps = 5
        for (k in 0 until steps) {
            val s = 1.0 - k * (0.9 / steps)
            val ring = uv.map {
                val u = if (roof == Roof.HIP) it[0] * s else it[0]
                val v = it[1] * s
                // rotate back by +theta
                val x = u * cos(theta) - v * sin(theta); val y = u * sin(theta) + v * cos(theta)
                ll(x, y, c)
            }
            out.add(Slab(ring, wallTop + k * rise / steps, wallTop + (k + 1) * rise / steps, "roof"))
        }
        return out
    }
}

/** Map layers for saved owner buildings and for the live draft while tracing. */
object OwnerShapes {
    private const val SAVED_SRC = "owner-shapes-src"
    const val SAVED_WALLS = "owner-shapes-walls"
    const val SAVED_ROOF = "owner-shapes-roof"
    private const val DRAFT_3D_SRC = "draft-shapes-src"
    private const val DRAFT_SRC = "draft-outline-src"
    private const val PROPOSAL_SRC = "proposal-src"
    private val ALL_IDS = listOf("proposal-fill", "proposal-line", "draft-fill", "draft-line", "draft-pts", SAVED_WALLS, SAVED_ROOF, "draft-shapes-walls", "draft-shapes-roof")

    private fun empty() = FeatureCollection.fromFeatures(emptyList<Feature>())

    private fun addExtrusionPair(style: Style, src: String, walls: String, roof: String) {
        style.addSource(GeoJsonSource(src, empty()))
        val w = FillExtrusionLayer(walls, src).withProperties(
            fillExtrusionColor(Buildings.heightTone("h")),
            fillExtrusionBase(Expression.get("base")), fillExtrusionHeight(Expression.get("top")),
            fillExtrusionOpacity(1f), fillExtrusionVerticalGradient(true),
        )
        w.setFilter(Expression.eq(Expression.get("part"), "wall"))
        val r = FillExtrusionLayer(roof, src).withProperties(
            fillExtrusionColor(Buildings.heightTone("h")),
            fillExtrusionBase(Expression.get("base")), fillExtrusionHeight(Expression.get("top")),
            fillExtrusionOpacity(1f), fillExtrusionVerticalGradient(false),
        )
        r.setFilter(Expression.eq(Expression.get("part"), "roof"))
        style.addLayer(w); style.addLayer(r)
    }

    /** Call once per style load, after the other layers (so owner shapes draw above the imported ones). */
    fun addLayers(style: Style) {
        ALL_IDS.forEach { style.removeLayer(it) }
        listOf(SAVED_SRC, DRAFT_3D_SRC, DRAFT_SRC, PROPOSAL_SRC).forEach { style.removeSource(it) }

        addExtrusionPair(style, SAVED_SRC, SAVED_WALLS, SAVED_ROOF)
        addExtrusionPair(style, DRAFT_3D_SRC, "draft-shapes-walls", "draft-shapes-roof")

        // scanned proposals: faded orange, the selected one stronger
        style.addSource(GeoJsonSource(PROPOSAL_SRC, empty()))
        style.addLayer(FillLayer("proposal-fill", PROPOSAL_SRC).withProperties(
            fillColor(Color.parseColor("#F59E0B")),
            fillOpacity(Expression.switchCase(Expression.eq(Expression.get("sel"), 1), Expression.literal(0.45f), Expression.literal(0.18f)))))
        style.addLayer(LineLayer("proposal-line", PROPOSAL_SRC).withProperties(
            lineColor(Color.parseColor("#D97706")), lineJoin(Property.LINE_JOIN_ROUND),
            lineWidth(Expression.switchCase(Expression.eq(Expression.get("sel"), 1), Expression.literal(4f), Expression.literal(2f))),
            lineDasharray(arrayOf(2f, 1.5f))))

        style.addSource(GeoJsonSource(DRAFT_SRC, empty()))
        style.addLayer(FillLayer("draft-fill", DRAFT_SRC).withProperties(
            fillColor(Color.parseColor("#2F8CFF")), fillOpacity(0.28f)).also { it.setFilter(Expression.eq(Expression.get("kind"), "area")) })
        style.addLayer(LineLayer("draft-line", DRAFT_SRC).withProperties(
            lineColor(Color.parseColor("#1D4ED8")), lineWidth(3f),
            lineJoin(Property.LINE_JOIN_ROUND), lineCap(Property.LINE_CAP_ROUND),
        ).also { it.setFilter(Expression.eq(Expression.get("kind"), "line")) })
        style.addLayer(CircleLayer("draft-pts", DRAFT_SRC).withProperties(
            circleRadius(Expression.get("r")), circleColor(Expression.toColor(Expression.get("color"))),
            circleStrokeColor(Color.WHITE), circleStrokeWidth(2f), circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP),
        ).also { it.setFilter(Expression.eq(Expression.get("kind"), "pt")) })
    }

    private fun slabFeature(s: OwnerGeo.Slab, h: Double, id: Long): Feature {
        val ring = (s.ring + s.ring.first()).map { Point.fromLngLat(it.longitude, it.latitude) }
        return Feature.fromGeometry(Polygon.fromLngLats(listOf(ring))).also {
            it.addNumberProperty("base", s.base); it.addNumberProperty("top", s.top)
            it.addNumberProperty("h", h); it.addStringProperty("part", s.part); it.addNumberProperty("id", id)
        }
    }

    private fun slabsOf(b: OwnerBuilding, id: Long = b.id): List<Feature> {
        val sl = OwnerGeo.slabs(b.corners, b.storeys, b.roof)
        val h = sl.maxOfOrNull { it.top } ?: 0.0
        return sl.map { slabFeature(it, h, id) }
    }

    /** Saved buildings: draw them and hide the imported buildings they replace. */
    fun showSaved(style: Style, list: List<OwnerBuilding>) {
        style.getSourceAs<GeoJsonSource>(SAVED_SRC)?.setGeoJson(FeatureCollection.fromFeatures(list.flatMap { slabsOf(it) }))
        Buildings.hideWithin(style, list.filter { it.corners.size >= 3 }.map { OwnerGeo.grown(it.corners, 2.5) })
    }

    fun setVisible(style: Style, visible: Boolean) {
        val v = if (visible) Property.VISIBLE else Property.NONE
        listOf(SAVED_WALLS, SAVED_ROOF).forEach { style.getLayer(it)?.setProperties(visibility(v)) }
    }

    /** The outline being traced (flat blue area, line, corner dots, entrance) and, from the details step, a 3D preview. */
    fun showDraft(style: Style, corners: List<LatLng>, entrance: LatLng?, storeys: Int, roof: Roof, preview3d: Boolean) {
        val feats = mutableListOf<Feature>()
        fun pt(p: LatLng, color: String, r: Float) = Feature.fromGeometry(Point.fromLngLat(p.longitude, p.latitude)).also {
            it.addStringProperty("kind", "pt"); it.addStringProperty("color", color); it.addNumberProperty("r", r)
        }
        if (corners.size >= 3) {
            val ring = (corners + corners.first()).map { Point.fromLngLat(it.longitude, it.latitude) }
            feats.add(Feature.fromGeometry(Polygon.fromLngLats(listOf(ring))).also { it.addStringProperty("kind", "area") })
        }
        if (corners.size >= 2) {
            val line = (if (corners.size >= 3) corners + corners.first() else corners).map { Point.fromLngLat(it.longitude, it.latitude) }
            feats.add(Feature.fromGeometry(org.maplibre.geojson.LineString.fromLngLats(line)).also { it.addStringProperty("kind", "line") })
        }
        corners.forEachIndexed { i, c -> feats.add(pt(c, if (i == 0) "#16A34A" else "#1D4ED8", if (i == 0) 8f else 6f)) }
        entrance?.let { feats.add(pt(it, "#F59E0B", 8f)) }
        style.getSourceAs<GeoJsonSource>(DRAFT_SRC)?.setGeoJson(FeatureCollection.fromFeatures(feats))

        val solid = if (preview3d && corners.size >= 3 && OwnerGeo.validate(corners) == null)
            slabsOf(OwnerBuilding(-1, "", "", storeys, roof, corners, entrance, 0L)) else emptyList()
        style.getSourceAs<GeoJsonSource>(DRAFT_3D_SRC)?.setGeoJson(FeatureCollection.fromFeatures(solid))
    }

    fun showProposals(style: Style, list: List<Proposal>, selected: Int) {
        val feats = list.mapIndexed { i, p ->
            val ring = (p.corners + p.corners.first()).map { Point.fromLngLat(it.longitude, it.latitude) }
            Feature.fromGeometry(Polygon.fromLngLats(listOf(ring))).also { it.addNumberProperty("sel", if (i == selected) 1 else 0) }
        }
        style.getSourceAs<GeoJsonSource>(PROPOSAL_SRC)?.setGeoJson(FeatureCollection.fromFeatures(feats))
    }

    fun clearDraft(style: Style) = showDraft(style, emptyList(), null, 1, Roof.FLAT, false)
}
