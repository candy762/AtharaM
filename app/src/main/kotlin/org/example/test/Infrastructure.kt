package org.example.test

import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.VectorSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.MultiLineString
import org.maplibre.geojson.MultiPolygon
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Real 3D infrastructure for the native map, built from the vector tiles already on screen.
 *
 * MapLibre Native draws extruded polygons only, so every shape is a set of thin extruded slices that
 * follow the real geometry (smoothed with Chaikin so curves stay curved):
 *  - roads: carriageway + raised curbs + sidewalks (gaps at junctions so sidewalks never cross a road)
 *  - railways: ballast bed + two rails; platforms: raised slabs with an edge stripe
 *  - bridges: curved deck, parapets, solid ramps held by retaining walls, round piers, arch ribs
 *  - tunnels: semicircular portals, wing retaining walls, surface cover
 *  - stairs: one block per tread with stringers
 * Generation is pure Kotlin: call [Infra.generate] off the main thread.
 */
object Infra {
    const val SOURCE = "infra-source"
    const val LAYER = "infra-3d"
    const val MIN_ZOOM = 15.0

    // ------------------------------------------------------------------ style
    fun addLayer(style: Style) {
        if (style.getSource(SOURCE) == null)
            style.addSource(GeoJsonSource(SOURCE, FeatureCollection.fromFeatures(emptyList<Feature>())))
        if (style.getLayer(LAYER) != null) return
        val layer = FillExtrusionLayer(LAYER, SOURCE)
        layer.minZoom = MIN_ZOOM.toFloat()
        layer.setProperties(
            fillExtrusionColor(Expression.toColor(Expression.get("color"))),
            fillExtrusionBase(Expression.get("base")),
            fillExtrusionHeight(Expression.get("top")),
            fillExtrusionOpacity(1f),
            fillExtrusionVerticalGradient(true),
        )
        style.addLayer(layer)
    }

    // ------------------------------------------------------------------ query real data (main thread)
    class Raw(val kind: String, val cls: String, val sub: String, val layer: Int, val pts: List<DoubleArray>)

    private val ROAD_CLASSES = setOf(
        "motorway", "trunk", "primary", "secondary", "tertiary", "minor", "service", "busway",
        "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link",
    )
    private val BRIDGEABLE = ROAD_CLASSES + setOf("rail", "transit", "path", "pedestrian", "track")

    /** Reads roads, rails, platforms, bridges, tunnels and steps from the loaded tiles. Main thread only. */
    fun queryRaw(map: MapLibreMap, style: Style): List<Raw> {
        val src = style.layers.filterIsInstance<FillExtrusionLayer>()
            .firstOrNull { it.id.contains("building") }?.sourceId ?: "openmaptiles"
        val vs = style.getSourceAs<VectorSource>(src) ?: return emptyList()
        val feats = runCatching { vs.querySourceFeatures(arrayOf("transportation"), null) }
            .getOrNull() ?: return emptyList()

        val b: LatLngBounds = map.projection.visibleRegion.latLngBounds
        val pad = 0.002
        fun near(l: List<Point>) = l.any {
            it.latitude() in (b.latitudeSouth - pad)..(b.latitudeNorth + pad) &&
                it.longitude() in (b.longitudeWest - pad)..(b.longitudeEast + pad)
        }
        val out = ArrayList<Raw>()
        for (f in feats) {
            val g = f.geometry() ?: continue
            val brunnel = f.getStringProperty("brunnel") ?: ""
            val cls = f.getStringProperty("class") ?: ""
            val sub = f.getStringProperty("subclass") ?: ""
            val layer = runCatching { f.getNumberProperty("layer")?.toInt() ?: 1 }.getOrDefault(1)
            val isPlatform = sub == "platform" || cls == "platform"

            // polygons: platforms and pedestrian plazas
            val rings: List<List<Point>>? = when (g) {
                is Polygon -> listOf(g.coordinates().firstOrNull() ?: emptyList())
                is MultiPolygon -> g.coordinates().mapNotNull { it.firstOrNull() }
                else -> null
            }
            if (rings != null) {
                val kind = when {
                    isPlatform -> "platformArea"
                    cls == "pedestrian" || sub == "pedestrian" -> "plaza"
                    else -> continue
                }
                for (ring in rings) if (ring.size >= 4 && near(ring))
                    out.add(Raw(kind, cls, sub, layer, ring.map { doubleArrayOf(it.longitude(), it.latitude()) }))
                continue
            }

            val lines: List<List<Point>> = when (g) {
                is LineString -> listOf(g.coordinates())
                is MultiLineString -> g.coordinates()
                else -> continue
            }
            val kind = when {
                sub == "steps" || cls == "steps" -> "steps"
                brunnel == "bridge" && cls in BRIDGEABLE -> "bridge"
                brunnel == "tunnel" && cls in BRIDGEABLE -> "tunnel"
                isPlatform -> "platform"
                cls == "rail" || cls == "transit" -> "rail"
                cls in ROAD_CLASSES -> "road"
                else -> continue
            }
            for (l in lines) if (l.size >= 2 && near(l))
                out.add(Raw(kind, cls, sub, layer, l.map { doubleArrayOf(it.longitude(), it.latitude()) }))
        }
        return out
    }

    // ------------------------------------------------------------------ tile-edge handling
    private const val TILE_Z = 14 // OpenMapTiles maxzoom

    private fun tileFrac(lon: Double, lat: Double): DoubleArray {
        val n = 2.0.pow(TILE_Z)
        val x = (lon + 180.0) / 360.0 * n
        val r = Math.toRadians(lat)
        val y = (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * n
        return doubleArrayOf(x - floor(x), y - floor(y))
    }

    /** True if this vertex sits on a tile edge, i.e. the line was clipped there rather than really ending. */
    private fun onTileEdge(p: DoubleArray): Boolean {
        val f = tileFrac(p[0], p[1]); val e = 0.002
        return f[0] < e || f[0] > 1 - e || f[1] < e || f[1] > 1 - e
    }

    /** Joins the pieces a tile split apart, so one bridge/railway is one continuous line again. */
    private fun mergeLines(raws: List<Raw>): List<Raw> {
        fun key(p: DoubleArray) = "${(p[0] * 1e6).roundToInt()},${(p[1] * 1e6).roundToInt()}"
        val result = ArrayList<Raw>()
        for (group in raws.groupBy { "${it.kind}|${it.cls}|${it.sub}|${it.layer}" }.values) {
            val g = group.first()
            if (group.size > 150) { group.forEach { result.add(it) }; continue }
            val parts = group.map { ArrayList(it.pts) }.toMutableList()
            var merged = true
            while (merged) {
                merged = false
                search@ for (i in parts.indices) {
                    for (j in parts.indices) {
                        if (i == j) continue
                        val a = parts[i]; val c = parts[j]
                        if (key(a.last()) == key(c.first())) { a.addAll(c.drop(1)) }
                        else if (key(a.last()) == key(c.last())) { a.addAll(c.reversed().drop(1)) }
                        else if (key(a.first()) == key(c.last())) { c.addAll(a.drop(1)); parts[i] = c }
                        else continue
                        parts.removeAt(j)
                        merged = true
                        break@search
                    }
                }
            }
            for (p in parts) result.add(Raw(g.kind, g.cls, g.sub, g.layer, p))
        }
        return result
    }

    // ------------------------------------------------------------------ generation (background thread)
    private fun roadRank(cls: String) = when (cls.removeSuffix("_link")) {
        "motorway" -> 0; "trunk" -> 1; "primary" -> 2; "secondary" -> 3; "tertiary" -> 4; "minor" -> 5; else -> 6
    }

    fun generate(raw: List<Raw>, zoom: Double, maxFeatures: Int = 14000): FeatureCollection {
        if (raw.isEmpty()) return FeatureCollection.fromFeatures(emptyList<Feature>())
        val fr = Frame(raw.sumOf { it.pts[0][0] } / raw.size, raw.sumOf { it.pts[0][1] } / raw.size)
        val out = ArrayList<Feature>()
        fun room() = out.size < maxFeatures
        fun loc(r: Raw) = r.pts.map { fr.toLocal(it[0], it[1]) }

        // structures first (they matter most), so the feature cap only ever trims minor roads
        for (r in mergeLines(raw.filter { it.kind == "bridge" })) if (room())
            bridge(fr, loc(r), r, onTileEdge(r.pts.first()), onTileEdge(r.pts.last()), out)
        for (r in mergeLines(raw.filter { it.kind == "tunnel" })) if (room())
            tunnel(fr, loc(r), r, onTileEdge(r.pts.first()), onTileEdge(r.pts.last()), out)
        for (r in mergeLines(raw.filter { it.kind == "rail" })) if (room()) rail(fr, loc(r), r, out)
        for (r in mergeLines(raw.filter { it.kind == "platform" })) if (room()) platformLine(fr, loc(r), out)
        for (r in raw.filter { it.kind == "platformArea" }) if (room())
            feature(fr, loc(r).dropLast(1), 0.0, 1.0, "#CFCAC2", "platform")?.let(out::add)
        for (r in raw.filter { it.kind == "steps" }) if (room()) stairs(fr, loc(r), out)
        if (zoom >= 16.0) for (r in raw.filter { it.kind == "plaza" }) if (room())
            feature(fr, loc(r).dropLast(1), 0.0, 0.12, "#E3DFD6", "plaza")?.let(out::add)

        // roads: major classes from zoom 15, minor streets + curbs + sidewalks from zoom 16
        val roads = raw.filter { it.kind == "road" }
            .filter { zoom >= 16.0 || roadRank(it.cls) <= 4 }
            .sortedBy { roadRank(it.cls) }
        val jc = if (zoom >= 16.0) Junctions(roads.map { loc(it) }, roads.map { onTileEdge(it.pts.first()) to onTileEdge(it.pts.last()) }) else null
        for (r in roads) if (room()) road(fr, loc(r), r, zoom, jc, out)
        return FeatureCollection.fromFeatures(out)
    }

    // ------------------------------------------------------------------ local metric frame
    class Frame(val lon0: Double, val lat0: Double) {
        private val mLat = 111_320.0
        private val mLon = 111_320.0 * cos(Math.toRadians(lat0)).coerceAtLeast(0.01)
        fun toLocal(lon: Double, lat: Double) = doubleArrayOf((lon - lon0) * mLon, (lat - lat0) * mLat)
        fun toPoint(x: Double, y: Double) = Point.fromLngLat(lon0 + x / mLon, lat0 + y / mLat)
    }

    private fun feature(frame: Frame, ring: List<DoubleArray>, base: Double, top: Double, color: String, kind: String): Feature? {
        if (ring.size < 3 || top <= base) return null
        val pts = ring.map { frame.toPoint(it[0], it[1]) }.toMutableList()
        pts.add(pts.first())
        return Feature.fromGeometry(Polygon.fromLngLats(listOf(pts))).also {
            it.addNumberProperty("base", base)
            it.addNumberProperty("top", top)
            it.addStringProperty("color", color)
            it.addStringProperty("kind", kind)
        }
    }

    // ------------------------------------------------------------------ geometry helpers
    /** Chaikin corner cutting: turns a polyline into a smooth curve. */
    private fun smooth(p: List<DoubleArray>, rounds: Int = 2): List<DoubleArray> {
        var cur = p
        repeat(rounds) {
            if (cur.size < 3) return cur
            val n = ArrayList<DoubleArray>()
            n.add(cur.first())
            for (i in 0 until cur.size - 1) {
                val a = cur[i]; val b = cur[i + 1]
                n.add(doubleArrayOf(a[0] * 0.75 + b[0] * 0.25, a[1] * 0.75 + b[1] * 0.25))
                n.add(doubleArrayOf(a[0] * 0.25 + b[0] * 0.75, a[1] * 0.25 + b[1] * 0.75))
            }
            n.add(cur.last())
            cur = n
        }
        return cur
    }

    /** Resamples to roughly [step] metre spacing; also returns cumulative distance along the line. */
    private fun resample(p: List<DoubleArray>, step: Double): Pair<List<DoubleArray>, List<Double>> {
        val pts = ArrayList<DoubleArray>(); val dist = ArrayList<Double>()
        var acc = 0.0
        pts.add(p.first()); dist.add(0.0)
        for (i in 0 until p.size - 1) {
            val a = p[i]; val b = p[i + 1]
            val len = hypot(b[0] - a[0], b[1] - a[1])
            if (len < 1e-6) continue
            val n = max(1, (len / step).roundToInt())
            for (k in 1..n) {
                val t = k.toDouble() / n
                pts.add(doubleArrayOf(a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t))
                dist.add(acc + len * t)
            }
            acc += len
        }
        return pts to dist
    }

    /** Unit direction at vertex i (averaged between neighbouring segments -> smooth mitres). */
    private fun dirAt(p: List<DoubleArray>, i: Int): DoubleArray {
        val a = p[max(0, i - 1)]; val b = p[min(p.size - 1, i + 1)]
        val dx = b[0] - a[0]; val dy = b[1] - a[1]
        val l = hypot(dx, dy).coerceAtLeast(1e-9)
        return doubleArrayOf(dx / l, dy / l)
    }

    /** Ribbon between lateral offsets [offA]..[offB] (metres, +left, offA < offB) along p[i0..i1]. */
    private fun ribbon(p: List<DoubleArray>, i0: Int, i1: Int, offA: Double, offB: Double): List<DoubleArray> {
        val left = ArrayList<DoubleArray>(); val right = ArrayList<DoubleArray>()
        for (i in i0..i1) {
            val d = dirAt(p, i); val nx = -d[1]; val ny = d[0]
            left.add(doubleArrayOf(p[i][0] + nx * offB, p[i][1] + ny * offB))
            right.add(doubleArrayOf(p[i][0] + nx * offA, p[i][1] + ny * offA))
        }
        return left + right.reversed()
    }

    /**
     * A long ribbon cut into polygons of [chunk] segments (keeps extrusion triangulation safe on bends).
     * Segments flagged in [skip] are left out, which is how sidewalks stop short of junctions.
     */
    private fun strip(
        fr: Frame, pts: List<DoubleArray>, offA: Double, offB: Double, base: Double, top: Double,
        color: String, kind: String, out: MutableList<Feature>, chunk: Int = 6, skip: BooleanArray? = null,
    ) {
        fun emit(a: Int, b: Int) { feature(fr, ribbon(pts, a, b, offA, offB), base, top, color, kind)?.let(out::add) }
        var run = -1
        for (i in 0 until pts.size - 1) {
            val masked = skip != null && (skip[i] || skip[i + 1])
            if (masked) { if (run >= 0) { emit(run, i); run = -1 }; continue }
            if (run < 0) run = i
            if (i + 1 - run >= chunk) { emit(run, i + 1); run = -1 }
        }
        if (run >= 0 && run < pts.size - 1) emit(run, pts.size - 1)
    }

    private fun disc(cx: Double, cy: Double, r: Double, n: Int = 16): List<DoubleArray> =
        (0 until n).map { val a = 2 * PI * it / n; doubleArrayOf(cx + r * cos(a), cy + r * sin(a)) }

    private fun smoothstep(t: Double): Double { val c = t.coerceIn(0.0, 1.0); return c * c * (3 - 2 * c) }

    // ------------------------------------------------------------------ junctions (where sidewalks must stop)
    private class Junctions(lines: List<List<DoubleArray>>, edges: List<Pair<Boolean, Boolean>>) {
        private val cell = 8.0
        private val grid = HashMap<Long, MutableList<DoubleArray>>()
        private fun k(cx: Int, cy: Int) = cx.toLong() * 4_000_000L + cy.toLong()

        init {
            val verts = HashMap<Long, MutableList<DoubleArray>>()
            for ((li, l) in lines.withIndex()) for (p in l)
                verts.getOrPut(k(floor(p[0] / cell).toInt(), floor(p[1] / cell).toInt())) { ArrayList() }
                    .add(doubleArrayOf(p[0], p[1], li.toDouble()))
            // a real junction = a line END (not a tile cut) with another line's vertex within 4 m
            for ((li, l) in lines.withIndex()) {
                val ends = ArrayList<DoubleArray>()
                if (!edges[li].first) ends.add(l.first())
                if (!edges[li].second) ends.add(l.last())
                for (e in ends) {
                    val cx = floor(e[0] / cell).toInt(); val cy = floor(e[1] / cell).toInt()
                    var hit = false
                    for (dx in -1..1) for (dy in -1..1) {
                        val list = verts[k(cx + dx, cy + dy)] ?: continue
                        for (v in list)
                            if (v[2].toInt() != li && hypot(v[0] - e[0], v[1] - e[1]) < 4.0) hit = true
                    }
                    if (hit) grid.getOrPut(k(cx, cy)) { ArrayList() }.add(e)
                }
            }
        }

        fun near(p: DoubleArray, radius: Double = 6.5): Boolean {
            val cx = floor(p[0] / cell).toInt(); val cy = floor(p[1] / cell).toInt()
            for (dx in -1..1) for (dy in -1..1) {
                val list = grid[k(cx + dx, cy + dy)] ?: continue
                for (c in list) if (hypot(c[0] - p[0], c[1] - p[1]) < radius) return true
            }
            return false
        }
    }

    // ------------------------------------------------------------------ roads: carriageway, curbs, sidewalks
    private fun roadHalfWidth(cls: String) = when (cls.removeSuffix("_link")) {
        "motorway" -> 6.0; "trunk" -> 5.5; "primary" -> 4.5; "secondary" -> 4.0; "tertiary" -> 3.4
        "minor" -> 3.0; "busway" -> 3.0; else -> 2.4
    }

    private fun road(fr: Frame, raw: List<DoubleArray>, r: Raw, zoom: Double, jc: Junctions?, out: MutableList<Feature>) {
        if (raw.size < 2) return
        val pts = resample(smooth(raw, 1), 4.0).first
        if (pts.size < 2) return
        val hw = roadHalfWidth(r.cls)
        strip(fr, pts, -hw, hw, 0.0, 0.06, "#9C9FA6", "road", out)
        val walk = zoom >= 16.0 && roadRank(r.cls) in 2..5 && !r.cls.endsWith("_link")
        if (!walk) return
        val skip = BooleanArray(pts.size) { jc?.near(pts[it]) ?: false }
        strip(fr, pts, hw, hw + 0.25, 0.0, 0.17, "#C9C9C4", "curb", out, 4, skip)          // raised curb
        strip(fr, pts, hw + 0.25, hw + 2.35, 0.0, 0.15, "#DEDBD4", "sidewalk", out, 4, skip) // sidewalk
        strip(fr, pts, -hw - 0.25, -hw, 0.0, 0.17, "#C9C9C4", "curb", out, 4, skip)
        strip(fr, pts, -hw - 2.35, -hw - 0.25, 0.0, 0.15, "#DEDBD4", "sidewalk", out, 4, skip)
    }

    // ------------------------------------------------------------------ railways + platforms
    private fun rail(fr: Frame, raw: List<DoubleArray>, r: Raw, out: MutableList<Feature>) {
        if (raw.size < 2) return
        val pts = resample(smooth(raw, 1), 4.0).first
        if (pts.size < 2) return
        val tram = r.sub == "tram"
        if (!tram) strip(fr, pts, -1.8, 1.8, 0.0, 0.3, "#8A847B", "ballast", out, 8) // ballast bed
        for (side in listOf(-1.0, 1.0)) {
            val o = side * 0.72
            strip(fr, pts, o - 0.08, o + 0.08, 0.0, if (tram) 0.12 else 0.5, "#4A4D52", "rail", out, 8)
        }
    }

    private fun platformLine(fr: Frame, raw: List<DoubleArray>, out: MutableList<Feature>) {
        if (raw.size < 2) return
        val pts = resample(smooth(raw, 1), 4.0).first
        if (pts.size < 2) return
        strip(fr, pts, -1.6, 1.6, 0.0, 1.0, "#CFCAC2", "platform", out, 8)
        strip(fr, pts, -1.6, -1.3, 1.0, 1.04, "#E4C84A", "edge", out, 8) // tactile edge stripe
        strip(fr, pts, 1.3, 1.6, 1.0, 1.04, "#E4C84A", "edge", out, 8)
    }

    // ------------------------------------------------------------------ bridges
    private fun bridge(fr: Frame, raw: List<DoubleArray>, r: Raw, startOpen: Boolean, endOpen: Boolean, out: MutableList<Feature>) {
        if (raw.size < 2) return
        val (pts, dist) = resample(smooth(raw), 3.0)
        if (pts.size < 3) return
        val total = dist.last()
        val base = r.cls.removeSuffix("_link")
        val major = base in setOf("motorway", "trunk", "primary", "rail")
        val halfW = when (base) { "motorway" -> 7.0; "trunk" -> 6.5; "primary" -> 5.0; "secondary" -> 4.5; "rail", "transit" -> 3.0
            "path", "pedestrian", "track" -> 1.6; else -> 3.5 }
        val clearance = (if (major) 7.0 else 5.0) + (r.layer - 1).coerceAtLeast(0) * 4.0
        val deckT = if (major) 1.1 else 0.7
        val ramp = min(total * 0.3, 28.0)

        // deck height: ramps up at real ends, stays level where a tile edge clipped the line
        fun h(i: Int): Double {
            val d = dist[i]
            val up = if (startOpen) 1.0 else smoothstep(d / ramp)
            val dn = if (endOpen) 1.0 else smoothstep((total - d) / ramp)
            return clearance * min(up, dn)
        }
        // solid embankment ramp: filled to the ground and held by retaining walls
        fun solid(i: Int) = (!startOpen && dist[i] < ramp) || (!endOpen && total - dist[i] < ramp)

        val surface = if (base == "rail" || base == "transit") "#6D6A66" else "#8C8F94"
        for (i in 0 until pts.size - 1) {
            val hi = max(h(i), h(i + 1)); val lo = min(h(i), h(i + 1))
            val isSolid = solid(i) && solid(i + 1)
            feature(fr, ribbon(pts, i, i + 1, -halfW, halfW), if (isSolid) 0.0 else max(0.0, lo - deckT), hi + 0.05, surface, "deck")?.let(out::add)
            val wall = if (major) 1.0 else 0.9
            feature(fr, ribbon(pts, i, i + 1, halfW - 0.3, halfW), hi + 0.05, hi + wall, "#C9CCD1", "parapet")?.let(out::add)
            feature(fr, ribbon(pts, i, i + 1, -halfW, -halfW + 0.3), hi + 0.05, hi + wall, "#C9CCD1", "parapet")?.let(out::add)
            if (isSolid && hi > 0.6) { // retaining walls along the ramp, as tall as the road they hold up
                feature(fr, ribbon(pts, i, i + 1, halfW, halfW + 0.6), 0.0, hi + 0.05, "#A8A49C", "retaining")?.let(out::add)
                feature(fr, ribbon(pts, i, i + 1, -halfW - 0.6, -halfW), 0.0, hi + 0.05, "#A8A49C", "retaining")?.let(out::add)
            }
            if (base == "rail" && hi > 0.1) { // track on the deck
                feature(fr, ribbon(pts, i, i + 1, -1.6, 1.6), hi + 0.05, hi + 0.3, "#8A847B", "ballast")?.let(out::add)
                for (side in listOf(-1.0, 1.0))
                    feature(fr, ribbon(pts, i, i + 1, side * 0.72 - 0.08, side * 0.72 + 0.08), hi + 0.3, hi + 0.5, "#4A4D52", "rail")?.let(out::add)
            }
        }
        // round piers every ~15 m wherever the deck stands clear of the ground
        for (k in pts.indices) {
            val hh = h(k)
            if (hh > 2.5 && !solid(k) && k % 5 == 2) {
                val d = dirAt(pts, k); val nx = -d[1]; val ny = d[0]
                val offs = if (halfW > 4.5) listOf(-halfW * 0.55, halfW * 0.55) else listOf(0.0)
                for (o in offs) feature(fr, disc(pts[k][0] + nx * o, pts[k][1] + ny * o, if (major) 0.9 else 0.6, 12),
                    0.0, hh - deckT, "#B7B3AC", "pier")?.let(out::add)
            }
        }
        // arch ribs under longer spans: a real curve built from slices rising to the crown
        if (total > 45.0 && base != "path") {
            val archH = min(clearance * 0.9, total * 0.12)
            for (i in 0 until pts.size - 1) {
                if (solid(i)) continue
                val t = ((dist[i] + dist[i + 1]) / 2.0) / total
                val rib = archH * 4.0 * t * (1.0 - t)
                val yTop = h(i) - deckT - archH + rib
                if (rib < 0.2) continue
                for (side in listOf(-1.0, 1.0)) {
                    val o = side * (halfW - 0.8)
                    feature(fr, ribbon(pts, i, i + 1, o - 0.4, o + 0.4), max(0.0, yTop - 0.7), yTop, "#A9A59E", "arch")?.let(out::add)
                }
                if (i % 4 == 0 && yTop < h(i) - deckT - 0.5) for (side in listOf(-1.0, 1.0)) {
                    val d = dirAt(pts, i); val nx = -d[1]; val ny = d[0]; val o = side * (halfW - 0.8)
                    feature(fr, disc(pts[i][0] + nx * o, pts[i][1] + ny * o, 0.3, 8), yTop, h(i) - deckT, "#A9A59E", "column")?.let(out::add)
                }
            }
        }
    }

    // ------------------------------------------------------------------ tunnels
    private fun tunnel(fr: Frame, raw: List<DoubleArray>, r: Raw, startOpen: Boolean, endOpen: Boolean, out: MutableList<Feature>) {
        if (raw.size < 2) return
        val (pts, dist) = resample(smooth(raw), 3.0)
        if (pts.size < 3) return
        val total = dist.last()
        val R = when (r.cls.removeSuffix("_link")) { "motorway", "trunk" -> 6.0; "rail", "transit" -> 4.2; "path", "pedestrian" -> 2.2; else -> 4.0 }
        val wall = 0.9
        val portalLen = min(14.0, total / 2.0)
        for (i in 0 until pts.size - 1) // low cover slab so the buried road still reads on the surface
            feature(fr, ribbon(pts, i, i + 1, -R - wall, R + wall), 0.0, 0.25, "#5A5E66", "cover")?.let(out::add)

        fun portal(from: Int, to: Int) {
            val spring = R * 0.6; val steps = 10
            for (i in from until to) {
                feature(fr, ribbon(pts, i, i + 1, -R - wall, -R), 0.0, spring, "#9A9791", "portal")?.let(out::add)
                feature(fr, ribbon(pts, i, i + 1, R, R + wall), 0.0, spring, "#9A9791", "portal")?.let(out::add)
                for (k in 0 until steps) { // curved roof: each slice leaves a semicircular opening
                    val z0 = spring + (R * 0.9) * k / steps
                    val z1 = spring + (R * 0.9) * (k + 1) / steps
                    val zc = spring + (R * 0.9) * (k + 0.5) / steps
                    val open = R * sqrt((1.0 - ((zc - spring) / (R * 0.9)).pow(2)).coerceAtLeast(0.0))
                    if (open < 0.15) {
                        feature(fr, ribbon(pts, i, i + 1, -R - wall, R + wall), z0, z1, "#9A9791", "portal")?.let(out::add)
                    } else {
                        feature(fr, ribbon(pts, i, i + 1, -R - wall, -open), z0, z1, "#9A9791", "portal")?.let(out::add)
                        feature(fr, ribbon(pts, i, i + 1, open, R + wall), z0, z1, "#9A9791", "portal")?.let(out::add)
                    }
                }
            }
        }
        // wing retaining walls: the open cutting leading into the portal, walls tapering down to ground
        fun wings(atStart: Boolean) {
            val a = if (atStart) pts[0] else pts[pts.size - 1]
            val b = if (atStart) pts[1] else pts[pts.size - 2]
            val l = hypot(a[0] - b[0], a[1] - b[1]).coerceAtLeast(1e-9)
            val ux = (a[0] - b[0]) / l; val uy = (a[1] - b[1]) / l
            val ext = (0..4).map { doubleArrayOf(a[0] + ux * 3.0 * it, a[1] + uy * 3.0 * it) }
            for (i in 0 until ext.size - 1) {
                val ht = 3.6 * (1.0 - (i + 0.5) / 4.0)
                feature(fr, ribbon(ext, i, i + 1, R + wall, R + wall + 0.6), 0.0, ht, "#A8A49C", "retaining")?.let(out::add)
                feature(fr, ribbon(ext, i, i + 1, -R - wall - 0.6, -R - wall), 0.0, ht, "#A8A49C", "retaining")?.let(out::add)
            }
        }
        fun lastIdx(maxD: Double) = dist.indexOfFirst { it >= maxD }.let { if (it < 1) 1 else it }
        fun firstIdx(minD: Double) = dist.indexOfFirst { it >= minD }.let { if (it < 0) pts.size - 1 else it }
        if (!startOpen) { portal(0, lastIdx(portalLen)); wings(true) }
        if (!endOpen) { portal(min(firstIdx(total - portalLen), pts.size - 2), pts.size - 1); wings(false) }
    }

    // ------------------------------------------------------------------ stairs
    private fun stairs(fr: Frame, raw: List<DoubleArray>, out: MutableList<Feature>) {
        val tread = 0.32; val rise = 0.17; val half = 1.0
        if (raw.size < 2) return
        val (pts, dist) = resample(raw, tread)
        if (pts.size < 3 || dist.last() < 1.0) return
        val n = min(pts.size - 1, 60)
        for (i in 0 until n) {
            val top = (i + 1) * rise
            feature(fr, ribbon(pts, i, i + 1, -half, half), 0.0, top, "#B9B4AA", "tread")?.let(out::add)
            feature(fr, ribbon(pts, i, i + 1, half, half + 0.15), 0.0, top + 0.9, "#8E8A82", "stringer")?.let(out::add)
            feature(fr, ribbon(pts, i, i + 1, -half - 0.15, -half), 0.0, top + 0.9, "#8E8A82", "stringer")?.let(out::add)
        }
    }
}
