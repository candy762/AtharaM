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

    /**
     * [ring] open ring of [lon, lat]; [src] "osm" | "overture" | "basemap" when snapped, else "".
     * [seen]: which independent sources show a building where the drawn outline is (see [seenLabel]); "" = not checked.
     * [notes]: plain-language warnings for the save dialog (they never block).
     */
    class Result(val ring: List<DoubleArray>, val src: String, val kind: Kind, val notes: List<String> = emptyList(), val seen: String = "")

    /** Share of the drawn outline that must lie on one existing building for it to snap to that building. */
    private const val SNAP_SHARE = 0.5
    /** Overlap smaller than this (m2) is treated as touching edges, not overlap. */
    private const val MIN_OVERLAP_M2 = 0.5
    private const val MIN_AREA_M2 = 12.0
    private const val SIMPLIFY_M = 0.25

    private val gf = GeometryFactory()
    /** [letters]: O OpenStreetMap, G Google, M Microsoft, E Esri, X another dataset. */
    private class Cand(val ring: List<DoubleArray>, val src: String, val geom: Geometry, val letters: String)

    private const val ORDER = "OGMEX"
    /** A source agrees when its building covers at least this share of the smaller of the two shapes. */
    private const val AGREE_SHARE = 0.5

    private fun names(letters: String) = letters.map {
        when (it) { 'O' -> "OpenStreetMap"; 'G' -> "Google"; 'M' -> "Microsoft"; 'E' -> "Esri"; else -> "another dataset" }
    }.joinToString(", ")

    private fun lettersOf(src: String, srcs: String?): String = when {
        !srcs.isNullOrEmpty() -> srcs
        src.contains("google", true) -> "G"; src.contains("microsoft", true) -> "M"
        src.contains("esri", true) -> "E"; else -> "X"
    }

    /** Card text for a stored [Pin.outlineSeen] ("" when it was never checked). */
    fun seenLabel(seen: String): String {
        if (seen.isEmpty()) return ""
        val limited = seen.endsWith("*")
        val letters = seen.trimEnd('*').replace("-", "")
        val level = when { limited && letters.length < 2 -> "Limited check"; letters.length >= 2 -> "High"; letters.length == 1 -> "Medium"; else -> "Low" }
        return "Cross-check: $level · " + if (letters.isEmpty()) "no map data shows a building here" else "seen in " + names(letters) +
            if (limited) " (Google/Microsoft data not loaded here)" else ""
    }

    private fun agreementNote(seen: String): String? {
        val limited = seen.endsWith("*")
        val letters = seen.trimEnd('*').replace("-", "")
        return when {
            limited -> if (letters.isEmpty()) "No OpenStreetMap building here, and Google/Microsoft data isn't loaded for this area, so it couldn't be cross-checked." else null
            letters.isEmpty() -> "No building at this spot appears in OpenStreetMap, Google or Microsoft data. It may be new, or it may not exist: their imagery can be years old."
            letters.length == 1 -> "Only ${names(letters)} lists a building here. A second source would make it more reliable."
            else -> null
        }
    }

    fun fit(map: MapLibreMap?, ring: List<DoubleArray>, pinLat: Double, pinLon: Double, viewW: Int, viewH: Int): Result {
        fun skip(note: String?) = Result(ring, "", Kind.NOT_CHECKED, listOfNotNull(note))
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
                val letters = if (src == "overture") lettersOf(f.getStringProperty("src") ?: "", f.getStringProperty("srcs")) else "O" // the basemap is OSM-derived: one OSM vote, not two
                val polys: List<Polygon> = when (val g = f.geometry()) { is Polygon -> listOf(g); is MultiPolygon -> g.polygons(); else -> continue }
                for (p in polys) {
                    val r = p.outer()?.coordinates()?.map { doubleArrayOf(it.longitude(), it.latitude()) } ?: continue
                    val open = if (r.size > 1 && r.first()[0] == r.last()[0] && r.first()[1] == r.last()[1]) r.dropLast(1) else r
                    val g = toGeom(open) ?: continue
                    if (g.envelopeInternal.intersects(u.envelopeInternal)) cands += Cand(open, src, g, letters)
                }
            }
        }
        val offNote = if (fullyOnScreen) null else "Part of the outline is off screen, so it may overlap a building that wasn't checked. Zoom out a little and save again."

        // how much of each existing building lies on the drawn outline (computed once, used for agreement and snapping)
        val hits = cands.map { c -> c to runCatching { u.intersection(c.geom).area }.getOrDefault(0.0) }

        // cross-check: which independent sources show a building where the outline was drawn (judged on the outline as drawn)
        val covered = st.getLayer("suggested-fill") != null && Suggested.covers(lat0, lon0)
        val agreeing = hits.filter { (c, a) -> a > 0 && a / min(ua, c.geom.area) >= AGREE_SHARE }.flatMap { it.first.letters.toList() }.toSet()
        val found = ORDER.filter { it in agreeing }
        val seen = (if (found.isEmpty()) "-" else found) + (if (covered) "" else "*")
        val notes = ArrayList<String>().apply { offNote?.let { add(it) }; agreementNote(seen)?.let { add(it) } }

        if (cands.isEmpty()) return Result(ring, "", Kind.UNCHANGED, notes, seen)

        // 1) most of it on one building: become that building
        var best: Cand? = null; var bestShare = 0.0
        val overlapping = ArrayList<Cand>()
        for ((c, a) in hits) {
            if (a >= MIN_OVERLAP_M2) overlapping += c
            val share = a / ua
            if (share > bestShare) { bestShare = share; best = c }
        }
        if (best != null && bestShare >= SNAP_SHARE) return Result(best.ring, best.src, Kind.SNAPPED, notes, seen)
        if (overlapping.isEmpty()) return Result(ring, "", Kind.UNCHANGED, notes, seen)

        // 2) otherwise cut every overlapped building out of the outline
        var diff: Geometry = u
        for (c in overlapping) diff = runCatching { diff.difference(c.geom) }.getOrDefault(diff)
        val parts = (0 until diff.numGeometries).map { diff.getGeometryN(it) }.filterIsInstance<org.locationtech.jts.geom.Polygon>()
        val pin = gf.createPoint(Coordinate((pinLon - lon0) * kx, (pinLat - lat0) * ky))
        val keep = parts.firstOrNull { it.contains(pin) } ?: parts.maxByOrNull { it.area }
        if (keep == null || keep.area < MIN_AREA_M2) return Result(ring, "", Kind.UNCHANGED, notes + "Nothing is left of this outline once the existing buildings are cut out of it.", seen)
        val simple = DouglasPeuckerSimplifier.simplify(keep, SIMPLIFY_M) as? org.locationtech.jts.geom.Polygon ?: keep
        val outer = simple.exteriorRing.coordinates.dropLast(1)
        if (outer.size < 3) return Result(ring, "", Kind.UNCHANGED, notes, seen)
        val out = outer.map { doubleArrayOf(it.x / kx + lon0, it.y / ky + lat0) }
        return Result(out, "", Kind.CLIPPED, notes, seen)
    }
}
