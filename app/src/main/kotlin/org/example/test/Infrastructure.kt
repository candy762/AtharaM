package org.example.test

import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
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
 * Real 3D infrastructure for the native map.
 *
 * MapLibre Native can only draw extruded polygons (no glTF), so every shape here is built from
 * thin extruded slices that follow the real geometry:
 *  - bridges: smoothed deck following the real road/rail line, parapets, round piers, arch ribs
 *  - tunnels: arched portals (stacked slices -> true semi-circle), cover slab
 *  - stairs: one block per tread along the real footpath
 *  - props: trees (cone/dome canopy), cars and kiosks with rounded bodies
 *
 * Source data = the vector tiles already on screen (OpenMapTiles `transportation`: brunnel, class,
 * subclass). Generation is pure Kotlin; call [Infra.generate] off the main thread.
 */
object Infra {
    const val SOURCE = "infra-source"
    const val LAYER = "infra-3d"

    // ------------------------------------------------------------------ style
    fun addLayer(style: Style) {
        if (style.getSource(SOURCE) == null)
            style.addSource(GeoJsonSource(SOURCE, FeatureCollection.fromFeatures(emptyList<Feature>())))
        if (style.getLayer(LAYER) != null) return
        val layer = FillExtrusionLayer(LAYER, SOURCE)
        layer.minZoom = 14f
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
    class Raw(val kind: String, val cls: String, val layer: Int, val pts: List<DoubleArray>)

    /** Reads bridge / tunnel / steps lines from the vector tiles currently loaded. Call on the main thread. */
    fun queryRaw(map: MapLibreMap, style: Style): List<Raw> {
        val src = style.layers.filterIsInstance<FillExtrusionLayer>()
            .firstOrNull { it.id.contains("building") }?.sourceId ?: "openmaptiles"
        val vs = style.getSourceAs<org.maplibre.android.style.sources.VectorSource>(src) ?: return emptyList()
        val feats = runCatching { vs.querySourceFeatures(arrayOf("transportation"), null) }
            .getOrNull() ?: return emptyList()

        val b: LatLngBounds = map.projection.visibleRegion.latLngBounds
        val out = ArrayList<Raw>()
        for (f in feats) {
            val g = f.geometry() ?: continue
            val lines: List<List<Point>> = when (g) {
                is LineString -> listOf(g.coordinates())
                is org.maplibre.geojson.MultiLineString -> g.coordinates()
                else -> continue
            }
            val brunnel = f.getStringProperty("brunnel") ?: ""
            val cls = f.getStringProperty("class") ?: ""
            val sub = f.getStringProperty("subclass") ?: ""
            val kind = when {
                sub == "steps" || cls == "steps" -> "steps"
                brunnel == "bridge" -> "bridge"
                brunnel == "tunnel" -> "tunnel"
                else -> continue
            }
            val layer = runCatching { f.getNumberProperty("layer")?.toInt() ?: 1 }.getOrDefault(1)
            for (l in lines) {
                if (l.size < 2) continue
                // keep only lines that touch the viewport (+ margin) so the work stays bounded
                val pad = 0.002
                val hit = l.any {
                    it.latitude() in (b.latitudeSouth - pad)..(b.latitudeNorth + pad) &&
                        it.longitude() in (b.longitudeWest - pad)..(b.longitudeEast + pad)
                }
                if (hit) out.add(Raw(kind, cls, layer, l.map { doubleArrayOf(it.longitude(), it.latitude()) }))
            }
        }
        return out
    }

    // ------------------------------------------------------------------ generation (background thread)
    private const val TILE_Z = 14 // OpenFreeMap / OpenMapTiles maxzoom

    private fun tileFrac(lon: Double, lat: Double): DoubleArray {
        val n = 2.0.pow(TILE_Z)
        val x = (lon + 180.0) / 360.0 * n
        val r = Math.toRadians(lat)
        val y = (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * n
        return doubleArrayOf(x - floor(x), y - floor(y))
    }

    /** True if this vertex sits on a tile edge, i.e. the line was clipped there, not really ended. */
    private fun onTileEdge(p: DoubleArray): Boolean {
        val f = tileFrac(p[0], p[1]); val e = 0.002
        return f[0] < e || f[0] > 1 - e || f[1] < e || f[1] > 1 - e
    }

    /** Joins the pieces a tile split apart, so a bridge is one continuous line again. */
    private fun mergeLines(raws: List<Raw>): List<Raw> {
        fun key(p: DoubleArray) = "${(p[0] * 1e6).roundToInt()},${(p[1] * 1e6).roundToInt()}"
        val result = ArrayList<Raw>()
        for (group in raws.groupBy { "${it.kind}|${it.cls}|${it.layer}" }.values) {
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
            val g = group.first()
            for (p in parts) result.add(Raw(g.kind, g.cls, g.layer, p))
        }
        return result
    }

    fun generate(raw: List<Raw>, maxFeatures: Int = 6000): FeatureCollection {
        val out = ArrayList<Feature>()
        for (r in mergeLines(raw)) {
            if (out.size >= maxFeatures) break
            val ref = r.pts[r.pts.size / 2]
            val frame = Frame(ref[0], ref[1])
            val local = r.pts.map { frame.toLocal(it[0], it[1]) }
            when (r.kind) {
                "bridge" -> bridge(frame, local, r, onTileEdge(r.pts.first()), onTileEdge(r.pts.last()), out)
                "tunnel" -> tunnel(frame, local, r, onTileEdge(r.pts.first()), onTileEdge(r.pts.last()), out)
                "steps" -> stairs(frame, local, out)
            }
        }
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
    /** Chaikin corner cutting: turns a polyline into a smooth curve (what makes ramps and decks curved, not angular). */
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

    /** Resamples to roughly [step] metre spacing and returns cumulative distance along the way. */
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

    /** Ribbon between lateral offsets [offA]..[offB] (metres, +left) along p[i0..i1]. */
    private fun ribbon(p: List<DoubleArray>, i0: Int, i1: Int, offA: Double, offB: Double): List<DoubleArray> {
        val left = ArrayList<DoubleArray>(); val right = ArrayList<DoubleArray>()
        for (i in i0..i1) {
            val d = dirAt(p, i); val nx = -d[1]; val ny = d[0]
            left.add(doubleArrayOf(p[i][0] + nx * offB, p[i][1] + ny * offB))
            right.add(doubleArrayOf(p[i][0] + nx * offA, p[i][1] + ny * offA))
        }
        return left + right.reversed()
    }

    /** Circle / disc polygon with [n] segments - round piers, tree canopies, domes. */
    private fun disc(cx: Double, cy: Double, r: Double, n: Int = 16): List<DoubleArray> =
        (0 until n).map { val a = 2 * PI * it / n; doubleArrayOf(cx + r * cos(a), cy + r * sin(a)) }

    private fun smoothstep(t: Double): Double { val c = t.coerceIn(0.0, 1.0); return c * c * (3 - 2 * c) }

    // ------------------------------------------------------------------ bridges
    private fun bridge(fr: Frame, raw: List<DoubleArray>, r: Raw, startOpen: Boolean, endOpen: Boolean, out: MutableList<Feature>) {
        val (pts, dist) = resample(smooth(raw), 3.0)
        if (pts.size < 3) return
        val total = dist.last()
        val major = r.cls in setOf("motorway", "trunk", "primary", "rail")
        val halfW = when (r.cls) { "motorway", "trunk" -> 7.0; "primary", "secondary" -> 5.0; "rail" -> 3.0
            "path", "pedestrian", "track" -> 1.6; else -> 3.5 }
        val clearance = (if (major) 7.0 else 5.0) + (r.layer - 1).coerceAtLeast(0) * 4.0
        val deckT = if (major) 1.1 else 0.7
        val ramp = min(total * 0.3, 28.0)

        // deck height profile: ramps up at real ends, stays level over open (clipped) ends
        fun h(i: Int): Double {
            val d = dist[i]
            val up = if (startOpen) 1.0 else smoothstep(d / ramp)
            val dn = if (endOpen) 1.0 else smoothstep((total - d) / ramp)
            return clearance * min(up, dn)
        }
        val surface = if (r.cls == "rail") "#6D6A66" else "#8C8F94"
        for (i in 0 until pts.size - 1) {
            val hi = max(h(i), h(i + 1)); val lo = min(h(i), h(i + 1))
            val a = ribbon(pts, i, i + 1, -halfW, halfW)
            feature(fr, a, max(0.0, lo - deckT), hi + 0.05, surface, "deck")?.let(out::add)
            // parapets on both sides, built from the same curve
            val wall = max(0.35, if (major) 1.0 else 0.9)
            feature(fr, ribbon(pts, i, i + 1, halfW - 0.3, halfW), hi + 0.05, hi + wall, "#C9CCD1", "parapet")?.let(out::add)
            feature(fr, ribbon(pts, i, i + 1, -halfW, -halfW + 0.3), hi + 0.05, hi + wall, "#C9CCD1", "parapet")?.let(out::add)
        }
        // round piers every ~14 m wherever the deck is meaningfully above ground
        var k = 0
        while (k < pts.size) {
            val hh = h(k)
            if (hh > 2.5 && k % 5 == 2) {
                val d = dirAt(pts, k); val nx = -d[1]; val ny = d[0]
                val offs = if (halfW > 4.5) listOf(-halfW * 0.55, halfW * 0.55) else listOf(0.0)
                for (o in offs) feature(fr, disc(pts[k][0] + nx * o, pts[k][1] + ny * o, if (major) 0.9 else 0.6, 12),
                    0.0, hh - deckT, "#B7B3AC", "pier")?.let(out::add)
            }
            k++
        }
        // arch ribs under longer spans: a real curve, built from slices rising to the crown
        if (total > 45.0 && r.cls != "path") {
            val archH = min(clearance * 0.9, total * 0.12)
            for (i in 0 until pts.size - 1) {
                val t = ((dist[i] + dist[i + 1]) / 2.0) / total
                val rib = archH * 4.0 * t * (1.0 - t)       // 0 at the ends, archH at the middle
                val yTop = h(i) - deckT - archH + rib        // deck bottom minus the rise remaining
                if (rib < 0.2) continue
                for (side in listOf(-1.0, 1.0)) {
                    val o = side * (halfW - 0.8)
                    feature(fr, ribbon(pts, i, i + 1, o - 0.4, o + 0.4), max(0.0, yTop - 0.7), yTop, "#A9A59E", "arch")?.let(out::add)
                }
                // spandrel columns joining arch and deck every few metres
                if (i % 4 == 0 && yTop < h(i) - deckT - 0.5) for (side in listOf(-1.0, 1.0)) {
                    val d = dirAt(pts, i); val nx = -d[1]; val ny = d[0]; val o = side * (halfW - 0.8)
                    feature(fr, disc(pts[i][0] + nx * o, pts[i][1] + ny * o, 0.3, 8), yTop, h(i) - deckT, "#A9A59E", "column")?.let(out::add)
                }
            }
        }
    }

    // ------------------------------------------------------------------ tunnels
    private fun tunnel(fr: Frame, raw: List<DoubleArray>, r: Raw, startOpen: Boolean, endOpen: Boolean, out: MutableList<Feature>) {
        val (pts, dist) = resample(smooth(raw), 3.0)
        if (pts.size < 3) return
        val total = dist.last()
        val R = when (r.cls) { "motorway", "trunk" -> 6.0; "rail" -> 4.2; "path", "pedestrian" -> 2.2; else -> 4.0 }
        val wall = 0.9
        val portalLen = min(14.0, total / 2.0)
        // low cover slab over the buried road so the tunnel reads on the surface
        for (i in 0 until pts.size - 1)
            feature(fr, ribbon(pts, i, i + 1, -R - wall, R + wall), 0.0, 0.25, "#5A5E66", "cover")?.let(out::add)

        fun portal(from: Int, to: Int) {
            // arch: stack slices from the springline up; each slice leaves an opening of semicircle width
            val springline = R * 0.6
            val steps = 10
            for (i in from until to) {
                // posts (vertical sides)
                for (side in listOf(-1.0, 1.0)) {
                    feature(fr, ribbon(pts, i, i + 1, if (side < 0) -R - wall else R, if (side < 0) -R else R + wall),
                        0.0, springline, "#9A9791", "portal")?.let(out::add)
                }
                // curved roof: slice k covers lateral band from the opening's edge to the outer wall
                for (k in 0 until steps) {
                    val z0 = springline + (R * 0.9) * k / steps
                    val z1 = springline + (R * 0.9) * (k + 1) / steps
                    val zc = springline + (R * 0.9) * (k + 0.5) / steps
                    val open = R * sqrt((1.0 - ((zc - springline) / (R * 0.9)).pow(2)).coerceAtLeast(0.0))
                    if (open < 0.15) {
                        feature(fr, ribbon(pts, i, i + 1, -R - wall, R + wall), z0, z1, "#9A9791", "portal")?.let(out::add)
                    } else {
                        feature(fr, ribbon(pts, i, i + 1, -R - wall, -open), z0, z1, "#9A9791", "portal")?.let(out::add)
                        feature(fr, ribbon(pts, i, i + 1, open, R + wall), z0, z1, "#9A9791", "portal")?.let(out::add)
                    }
                }
            }
        }
        // find vertex indices covering the first / last portalLen metres
        fun lastIdx(maxD: Double) = dist.indexOfFirst { it >= maxD }.let { if (it < 1) 1 else it }
        fun firstIdx(minD: Double) = dist.indexOfFirst { it >= minD }.let { if (it < 0) pts.size - 1 else it }
        if (!startOpen) portal(0, lastIdx(portalLen))
        if (!endOpen) portal(firstIdx(total - portalLen), pts.size - 1)
    }

    // ------------------------------------------------------------------ stairs
    private fun stairs(fr: Frame, raw: List<DoubleArray>, out: MutableList<Feature>) {
        val tread = 0.32; val rise = 0.17; val half = 1.0
        val (pts, dist) = resample(raw, tread)
        if (pts.size < 3 || dist.last() < 1.0) return
        val n = min(pts.size - 1, 60) // a flight is rarely longer than ~60 treads
        // side stringers (low walls) following the flight
        for (i in 0 until n) {
            val top = (i + 1) * rise
            feature(fr, ribbon(pts, i, i + 1, -half, half), 0.0, top, "#B9B4AA", "tread")?.let(out::add)
            feature(fr, ribbon(pts, i, i + 1, half, half + 0.15), 0.0, top + 0.9, "#8E8A82", "stringer")?.let(out::add)
            feature(fr, ribbon(pts, i, i + 1, -half - 0.15, -half), 0.0, top + 0.9, "#8E8A82", "stringer")?.let(out::add)
        }
    }

    // ------------------------------------------------------------------ props (curved, not boxy)
    /** A tree: tapered trunk + canopy built as stacked discs whose radius follows a dome/cone profile. */
    fun tree(fr: Frame, x: Double, y: Double, scale: Double, out: MutableList<Feature>) {
        val s = scale
        feature(fr, disc(x, y, 0.28 * s, 10), 0.0, 2.6 * s, "#6B4F3A", "trunk")?.let(out::add)
        val layers = 9
        for (k in 0 until layers) {
            val t = k.toDouble() / layers
            val radius = 2.3 * s * sqrt((1.0 - t * t).coerceAtLeast(0.0)) // sphere-ish dome
            if (radius < 0.15) continue
            feature(fr, disc(x, y, radius, 14), (2.4 + 5.6 * t) * s, (2.4 + 5.6 * (t + 1.0 / layers)) * s,
                if (k % 2 == 0) "#3F7D3A" else "#468C40", "canopy")?.let(out::add)
        }
    }

    /** A car: rounded bonnet/roof via stepped slices, cabin narrower than body, round wheels. */
    fun car(fr: Frame, x: Double, y: Double, headingDeg: Double, color: String, out: MutableList<Feature>) {
        val a = Math.toRadians(headingDeg)
        // local car axes: forward = (sin a, cos a), right = (cos a, -sin a)
        fun at(f: Double, r: Double) = doubleArrayOf(x + sin(a) * f + cos(a) * r, y + cos(a) * f - sin(a) * r)
        fun rect(f0: Double, f1: Double, r0: Double, r1: Double) = listOf(at(f0, r0), at(f1, r0), at(f1, r1), at(f0, r1))
        // body: chamfered nose and tail (3 stacked slices narrowing in length)
        feature(fr, rect(-1.9, 1.9, -0.88, 0.88), 0.3, 0.7, color, "body")?.let(out::add)
        feature(fr, rect(-1.75, 1.7, -0.84, 0.84), 0.7, 0.92, color, "body")?.let(out::add)
        feature(fr, rect(-1.45, 1.2, -0.78, 0.78), 0.92, 1.05, color, "body")?.let(out::add)
        // glasshouse: tapered in 3 steps so the roofline is curved
        feature(fr, rect(-1.0, 0.8, -0.74, 0.74), 1.05, 1.25, "#2B3A4A", "glass")?.let(out::add)
        feature(fr, rect(-0.85, 0.55, -0.7, 0.7), 1.25, 1.42, "#2B3A4A", "glass")?.let(out::add)
        feature(fr, rect(-0.6, 0.3, -0.62, 0.62), 1.42, 1.5, color, "roof")?.let(out::add)
        for (f in listOf(-1.25, 1.2)) for (s in listOf(-0.9, 0.9)) {
            val c = at(f, s)
            feature(fr, disc(c[0], c[1], 0.34, 10), 0.0, 0.62, "#1E1E1E", "wheel")?.let(out::add)
        }
    }

    /** A kiosk: walls, a round-cornered canopy (stepped octagon) and a serving window. */
    fun kiosk(fr: Frame, x: Double, y: Double, out: MutableList<Feature>) {
        feature(fr, disc(x, y, 1.9, 8), 0.0, 2.5, "#D7CFC0", "wall")?.let(out::add)
        feature(fr, disc(x, y, 2.5, 8), 2.5, 2.7, "#B5483E", "canopy")?.let(out::add)
        feature(fr, disc(x, y, 1.7, 8), 2.7, 2.9, "#B5483E", "canopy")?.let(out::add)
        feature(fr, disc(x, y, 0.9, 8), 2.9, 3.1, "#B5483E", "canopy")?.let(out::add)
    }

    /** A handful of props scattered around [lat],[lon] so the native map shows curved objects like the web GLB demo. */
    fun demoProps(lat: Double, lon: Double, seed: Int = 42): FeatureCollection {
        val fr = Frame(lon, lat)
        val out = ArrayList<Feature>()
        var s = seed
        fun rnd(): Double { s = (s * 1103515245 + 12345) and 0x7fffffff; return s / 2147483647.0 }
        for (i in 0 until 40) {
            val ang = rnd() * 2 * PI; val rad = sqrt(rnd()) * 260.0
            val x = rad * cos(ang); val y = rad * sin(ang)
            when (i % 3) {
                0 -> kiosk(fr, x, y, out)
                1 -> tree(fr, x, y, 0.8 + rnd() * 0.5, out)
                else -> car(fr, x, y, rnd() * 360.0, listOf("#C0392B", "#2E86C1", "#F4D03F", "#ECF0F1")[(rnd() * 4).toInt().coerceIn(0, 3)], out)
            }
        }
        return FeatureCollection.fromFeatures(out)
    }
}
