package org.example.test

import android.graphics.RectF
import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.Geometry
import org.locationtech.jts.geom.GeometryFactory
import org.locationtech.jts.simplify.DouglasPeuckerSimplifier
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.geojson.MultiPolygon
import org.maplibre.geojson.Polygon
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * Fits a saved outline to the buildings the map already has (OSM detail, Overture suggested, basemap):
 *  - most of the outline lies on one existing building  -> it becomes that building's exact shape ([Kind.SNAPPED]);
 *  - it only partly overlaps existing buildings          -> the overlapping part is cut off ([Kind.CLIPPED]);
 *  - it touches none                                     -> kept as drawn ([Kind.UNCHANGED]).
 * Other pins' outlines are deliberately ignored. Reads what is rendered, so call on the main thread with the outline on screen.
 */
object FootprintFit {
    enum class Kind { UNCHANGED, SNAPPED, CLIPPED, NOT_CHECKED }

    /** [ring] open ring of [lon, lat]; [src] "osm" | "overture" | "basemap" when snapped, else "". [note] is set when something went wrong. */
    class Result(val ring: List<DoubleArray>, val src: String, val kind: Kind, val note: String? = null)

    /** Share of the drawn outline that must lie on one existing building for it to snap to that building. */
    private const val SNAP_SHARE = 0.5
    /** Overlap smaller than this (m2) is treated as touching edges, not overlap. */
    private const val MIN_OVERLAP_M2 = 0.5
    private const val MIN_AREA_M2 = 12.0
    private const val SIMPLIFY_M = 0.25

    private val gf = GeometryFactory()
    private class Cand(val ring: List<DoubleArray>, val src: String, val geom: Geometry)

    fun fit(map: MapLibreMap?, ring: List<DoubleArray>, pinLat: Double, pinLon: Double, viewW: Int, viewH: Int): Result {
        fun skip(note: String?) = Result(ring, "", Kind.NOT_CHECKED, note)
        if (map == null || ring.size < 3) return skip(null)
        val st = map.style ?: return skip(null)

        // the outline's box on screen; the query only sees what is drawn
        val pts = ring.map { map.projection.toScreenLocation(LatLng(it[1], it[0])) }
        val minX = pts.minOf { it.x }; val maxX = pts.maxOf { it.x }
        val minY = pts.minOf { it.y }; val maxY = pts.maxOf { it.y }
        val fullyOnScreen = minX >= 0 && minY >= 0 && maxX <= viewW && maxY <= viewH
        val rect = RectF(max(0f, minX) - 6f, max(0f, minY) - 6f, min(viewW.toFloat(), maxX) + 6f, min(viewH.toFloat(), maxY) + 6f)
        if (rect.width() <= 0f || rect.height() <= 0f) return skip("The outline is off screen, so it couldn't be matched to nearby buildings. Zoom to it and save again.")

        val lat0 = ring[0][1]; val lon0 = ring[0][0]
        val kx = 111320.0 * cos(Math.toRadians(lat0)); val ky = 110540.0
        fun toGeom(r: List<DoubleArray>): Geometry? = runCatching {
            if (r.size < 3) return@runCatching null
            val c = r.map { Coordinate((it[0] - lon0) * kx, (it[1] - lat0) * ky) }
            val g = gf.createPolygon((c + c.first()).toTypedArray())
            if (g.isValid) g else g.buffer(0.0)
        }.getOrNull()

        val u = toGeom(ring) ?: return skip(null)
        val ua = u.area
        if (ua <= 0.0) return skip(null)

        // existing buildings under the outline, in priority order (a copy of one building in several layers is harmless)
        val basemap = st.layers.filterIsInstance<FillExtrusionLayer>().filter { it.id.contains("building") }.map { it.id to "basemap" }
        val cands = ArrayList<Cand>()
        for ((id, src) in listOf("osm-footprint-fill" to "osm", "suggested-fill" to "overture") + basemap) {
            if (st.getLayer(id) == null) continue
            for (f in map.queryRenderedFeatures(rect, id)) {
                val polys: List<Polygon> = when (val g = f.geometry()) { is Polygon -> listOf(g); is MultiPolygon -> g.polygons(); else -> continue }
                for (p in polys) {
                    val r = p.outer()?.coordinates()?.map { doubleArrayOf(it.longitude(), it.latitude()) } ?: continue
                    val open = if (r.size > 1 && r.first()[0] == r.last()[0] && r.first()[1] == r.last()[1]) r.dropLast(1) else r
                    val g = toGeom(open) ?: continue
                    if (g.envelopeInternal.intersects(u.envelopeInternal)) cands += Cand(open, src, g)
                }
            }
        }
        val offNote = if (fullyOnScreen) null else "Part of the outline is off screen, so it may overlap a building that wasn't checked. Zoom out a little and save again."
        if (cands.isEmpty()) return Result(ring, "", Kind.UNCHANGED, offNote)

        // 1) most of it on one building: become that building
        var best: Cand? = null; var bestShare = 0.0
        val overlapping = ArrayList<Cand>()
        for (c in cands) {
            val a = runCatching { u.intersection(c.geom).area }.getOrDefault(0.0)
            if (a >= MIN_OVERLAP_M2) overlapping += c
            val share = a / ua
            if (share > bestShare) { bestShare = share; best = c }
        }
        if (best != null && bestShare >= SNAP_SHARE) return Result(best.ring, best.src, Kind.SNAPPED, offNote)
        if (overlapping.isEmpty()) return Result(ring, "", Kind.UNCHANGED, offNote)

        // 2) otherwise cut every overlapped building out of the outline
        var diff: Geometry = u
        for (c in overlapping) diff = runCatching { diff.difference(c.geom) }.getOrDefault(diff)
        val parts = (0 until diff.numGeometries).map { diff.getGeometryN(it) }.filterIsInstance<org.locationtech.jts.geom.Polygon>()
        val pin = gf.createPoint(Coordinate((pinLon - lon0) * kx, (pinLat - lat0) * ky))
        val keep = parts.firstOrNull { it.contains(pin) } ?: parts.maxByOrNull { it.area }
        if (keep == null || keep.area < MIN_AREA_M2) return Result(ring, "", Kind.UNCHANGED, "Nothing is left of this outline once the existing buildings are cut out of it.")
        val simple = DouglasPeuckerSimplifier.simplify(keep, SIMPLIFY_M) as? org.locationtech.jts.geom.Polygon ?: keep
        val outer = simple.exteriorRing.coordinates.dropLast(1)
        if (outer.size < 3) return Result(ring, "", Kind.UNCHANGED, null)
        val out = outer.map { doubleArrayOf(it.x / kx + lon0, it.y / ky + lat0) }
        return Result(out, "", Kind.CLIPPED, offNote)
    }
}
