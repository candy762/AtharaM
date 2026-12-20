package org.example.test

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Finds building footprints on its own from the camera scan.
 *
 * [WireScan] reports "wall base" points: in each image column, the highest edge that lies on the ground, accepted
 * only when edges rise above it (a wall) to at least 2.5 m. They are binned in 0.5 m world cells; a cell counts once
 * it has been seen in several different frames. Cells that touch (gaps up to 2 m) form one cluster = one building. Each
 * cluster becomes the smallest oriented rectangle around its points, so two visible walls give the whole rectangle.
 * A cluster that is too thin (one wall seen so far) stays "partial" and cannot be saved until more of it is seen.
 * Heights are the median roofline height of the cluster. Everything is in the world-fixed ENU frame of [WireScan].
 */
object AutoFootprint {
    /** [corners] = 4 ENU (east, north) points, counter-clockwise. */
    class Candidate(
        val id: Int, val corners: List<DoubleArray>, val complete: Boolean,
        val areaM2: Double, val longM: Double, val shortM: Double,
        val heightM: Double?, val errM: Double, val cells: Int, val cx: Double, val cy: Double,
    )

    private class P(val e: Double, val n: Double, val top: Double, val range: Double, val ix: Int, val iy: Int)

    private const val CELL = 0.5
    private const val MIN_FRAMES = 4          // a cell must be seen in this many different frames
    private const val MIN_CLUSTER_CELLS = 10
    private const val LINK = 4                // cells: gaps up to 2 m stay in one building
    private const val CAP = 25_000
    private const val SIDE_TOL_M = 0.6       // a point this close to a rectangle side counts as lying on it
    private const val MIN_SHORT_M = 3.0
    private const val MIN_LONG_M = 4.0
    private const val MAX_AREA_M2 = 6000.0
    private val ORANGE = Color(0xFFFF7A3D)

    private val lock = Any()
    private val cells = HashMap<Long, DoubleArray>()   // sumE, sumN, samples, sumTop, sumRange, lastFrame, frames
    private val hidden = ArrayList<DoubleArray>()      // cx, cy, radius: discarded or saved areas
    private var prev: List<Candidate> = emptyList()
    private var nextId = 1
    private var frame = 0
    private var lastUpdate = 0L

    @Volatile var candidates: List<Candidate> = emptyList()
        private set

    private fun key(ix: Int, iy: Int): Long = (ix.toLong() shl 32) xor (iy.toLong() and 0xFFFFFFFFL)

    fun clearAll() = synchronized(lock) {
        cells.clear(); hidden.clear(); prev = emptyList(); candidates = emptyList(); nextId = 1; frame = 0; lastUpdate = 0L
    }

    fun beginFrame() { synchronized(lock) { frame++ } }

    fun addBase(e: Double, n: Double, topH: Double, range: Double) {
        synchronized(lock) {
            val k = key(floor(e / CELL).toInt(), floor(n / CELL).toInt())
            var c = cells[k]
            if (c == null) {
                if (cells.size >= CAP) return
                c = DoubleArray(7); cells[k] = c
            }
            c[0] += e; c[1] += n; c[2] += 1.0; c[3] += topH; c[4] += range
            if (c[5] != frame.toDouble()) { c[5] = frame.toDouble(); c[6] += 1.0 }
        }
    }

    /** Wall-base cells that count as evidence (for the mini map): flat east,north pairs. */
    fun dots(maxPairs: Int = 3000): FloatArray {
        synchronized(lock) {
            val out = FloatArray(min(cells.size, maxPairs) * 2)
            var i = 0
            for (c in cells.values) {
                if (c[6] < 2.0) continue
                if (i + 2 > out.size) break
                out[i++] = (c[0] / c[2]).toFloat(); out[i++] = (c[1] / c[2]).toFloat()
            }
            return out.copyOf(i)
        }
    }

    /** Hides these candidates for good (the user discarded or saved them). */
    fun dismiss(ids: Collection<Int>) {
        synchronized(lock) {
            for (c in candidates) if (c.id in ids) hidden.add(doubleArrayOf(c.cx, c.cy, max(c.longM, c.shortM) / 2 + 3.0))
            candidates = candidates.filter { it.id !in ids }
            prev = prev.filter { it.id !in ids }
        }
    }

    fun toCaptures(sel: List<Candidate>, originLat: Double, originLon: Double, startId: Long): List<Capture> {
        val now = System.currentTimeMillis()
        return sel.mapIndexed { i, c ->
            Capture(
                id = startId + i, name = "Building ${startId + i}", kind = CaptureKind.BUILDING,
                pts = c.corners.map { CaptureGeo.offset(originLat, originLon, it[0], it[1]) },
                heightM = c.heightM, heightErrM = null, accuracyM = c.errM, squared = true, createdAt = now,
            )
        }
    }

    // ------------------------------------------------------------------------------------ detection

    /** At most once a second: re-clusters the evidence and publishes [candidates]. */
    fun maybeUpdate(camH: Double, gpsAccM: Double, headingErrDeg: Double) {
        val now = System.currentTimeMillis()
        val pts = ArrayList<P>()
        synchronized(lock) {
            if (now - lastUpdate < 1000) return
            lastUpdate = now
            for ((k, c) in cells) if (c[6] >= MIN_FRAMES)
                pts.add(P(c[0] / c[2], c[1] / c[2], c[3] / c[2], c[4] / c[2], (k shr 32).toInt(), k.toInt()))
        }

        val at = HashMap<Long, Int>()
        for (i in pts.indices) at[key(pts[i].ix, pts[i].iy)] = i
        val seen = BooleanArray(pts.size)
        val found = ArrayList<Candidate>()
        val queue = IntArray(pts.size)
        for (s in pts.indices) {
            if (seen[s]) continue
            var qh = 0; var qt = 0
            queue[qt++] = s; seen[s] = true
            while (qh < qt) {
                val p = pts[queue[qh++]]
                for (dx in -LINK..LINK) for (dy in -LINK..LINK) {
                    val j = at[key(p.ix + dx, p.iy + dy)] ?: continue
                    if (!seen[j]) { seen[j] = true; queue[qt++] = j }
                }
            }
            if (qt < MIN_CLUSTER_CELLS) continue
            val members = (0 until qt).map { pts[queue[it]] }
            rectangle(members, camH, gpsAccM, headingErrDeg)?.let { found.add(it) }
        }

        synchronized(lock) {
            val used = BooleanArray(prev.size)
            val out = ArrayList<Candidate>()
            for (c in found.sortedByDescending { it.areaM2 }) {
                if (hidden.any { hypot(c.cx - it[0], c.cy - it[1]) < it[2] }) continue
                var best = -1; var bd = 5.0
                for (i in prev.indices) if (!used[i]) {
                    val d = hypot(c.cx - prev[i].cx, c.cy - prev[i].cy)
                    if (d < bd) { bd = d; best = i }
                }
                val id = if (best >= 0) { used[best] = true; prev[best].id } else nextId++
                out.add(Candidate(id, c.corners, c.complete, c.areaM2, c.longM, c.shortM, c.heightM, c.errM, c.cells, c.cx, c.cy))
            }
            prev = out
            candidates = out
        }
    }

    /** Smallest oriented rectangle around the cluster's points. */
    private fun rectangle(m: List<P>, camH: Double, gpsAccM: Double, headingErrDeg: Double): Candidate? {
        val h = hull(m.map { doubleArrayOf(it.e, it.n) })
        if (h.size < 3) return null
        // Candidate angles = the hull's edge directions. The winner is the rectangle whose sides the wall-base points
        // actually lie on (so an L of two visible walls is completed along the walls, not along the diagonal);
        // the smallest area breaks ties.
        var bestArea = Double.MAX_VALUE
        var bestScore = -1.0
        var bc = 1.0; var bs = 0.0
        var bu0 = 0.0; var bu1 = 0.0; var bv0 = 0.0; var bv1 = 0.0
        for (i in h.indices) {
            val a = h[i]; val b = h[(i + 1) % h.size]
            val ang = atan2(b[1] - a[1], b[0] - a[0])
            val c = cos(ang); val s = sin(ang)
            var u0 = Double.MAX_VALUE; var u1 = -Double.MAX_VALUE; var v0 = Double.MAX_VALUE; var v1 = -Double.MAX_VALUE
            for (p in h) {
                val u = p[0] * c + p[1] * s; val v = -p[0] * s + p[1] * c
                u0 = min(u0, u); u1 = max(u1, u); v0 = min(v0, v); v1 = max(v1, v)
            }
            val area = (u1 - u0) * (v1 - v0)
            var on = 0
            for (q in m) {
                val u = q.e * c + q.n * s; val v = -q.e * s + q.n * c
                if (min(min(u - u0, u1 - u), min(v - v0, v1 - v)) <= SIDE_TOL_M) on++
            }
            val score = on.toDouble() / m.size
            if (score > bestScore + 0.02 || (score >= bestScore - 0.02 && area < bestArea)) {
                bestScore = max(score, bestScore); bestArea = area; bc = c; bs = s; bu0 = u0; bu1 = u1; bv0 = v0; bv1 = v1
            }
        }
        fun back(u: Double, v: Double) = doubleArrayOf(u * bc - v * bs, u * bs + v * bc)
        val corners = listOf(back(bu0, bv0), back(bu1, bv0), back(bu1, bv1), back(bu0, bv1))
        val w = bu1 - bu0; val d = bv1 - bv0
        val longM = max(w, d); val shortM = min(w, d)
        val cx = corners.sumOf { it[0] } / 4; val cy = corners.sumOf { it[1] } / 4
        val tops = m.map { it.top }.sorted()
        val height = tops[tops.size / 2].coerceIn(2.5, 80.0)
        val range = m.sumOf { it.range } / m.size
        val err = CaptureGeo.cornerErrorM(
            CaptureGeo.Hit(0.0, 0.0, range, Math.toDegrees(atan2(camH, range))), camH, gpsAccM, headingErrDeg)
        val complete = shortM >= MIN_SHORT_M && longM >= MIN_LONG_M && bestArea <= MAX_AREA_M2
        return Candidate(0, corners, complete, bestArea, longM, shortM, height, err, m.size, cx, cy)
    }

    /** Convex hull, counter-clockwise (Andrew's monotone chain). */
    private fun hull(pts: List<DoubleArray>): List<DoubleArray> {
        val p = pts.sortedWith(compareBy<DoubleArray>({ it[0] }, { it[1] }))
        if (p.size < 3) return p
        fun cross(o: DoubleArray, a: DoubleArray, b: DoubleArray) = (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
        val h = ArrayList<DoubleArray>()
        for (q in p) {
            while (h.size >= 2 && cross(h[h.size - 2], h[h.size - 1], q) <= 0) h.removeAt(h.size - 1)
            h.add(q)
        }
        val lower = h.size + 1
        for (i in p.size - 2 downTo 0) {
            val q = p[i]
            while (h.size >= lower && cross(h[h.size - 2], h[h.size - 1], q) <= 0) h.removeAt(h.size - 1)
            h.add(q)
        }
        h.removeAt(h.size - 1)
        return h
    }

    // ------------------------------------------------------------------------------------ camera overlay

    /** Draws detected buildings as boxes on the ground of the wireframe view: solid orange = complete, grey = partial. */
    fun drawOverlay(scope: DrawScope, R: FloatArray, lat: Double, lon: Double, camH: Double, tanH: Double, tanV: Double) {
        val list = candidates
        if (list.isEmpty()) return
        val p = WireScan.phoneEnu(lat, lon) ?: return
        val w = scope.size.width; val hgt = scope.size.height
        val sc = FloatArray(4)
        val solid = ArrayList<Offset>(); val faint = ArrayList<Offset>()
        for (c in list) {
            val dst = if (c.complete) solid else faint
            val tops = if (c.complete && c.heightM != null) listOf(0.0, c.heightM) else listOf(0.0)
            for (z in tops) for (i in 0 until 4) {
                val a = c.corners[i]; val b = c.corners[(i + 1) % 4]
                if (WireScan.line(R, p[0], p[1], camH, a[0], a[1], z, b[0], b[1], z, tanH, tanV, w, hgt, sc) >= 0) {
                    dst.add(Offset(sc[0], sc[1])); dst.add(Offset(sc[2], sc[3]))
                }
            }
            if (tops.size == 2) for (i in 0 until 4) {
                val a = c.corners[i]
                if (WireScan.line(R, p[0], p[1], camH, a[0], a[1], 0.0, a[0], a[1], tops[1], tanH, tanV, w, hgt, sc) >= 0) {
                    dst.add(Offset(sc[0], sc[1])); dst.add(Offset(sc[2], sc[3]))
                }
            }
        }
        if (faint.isNotEmpty()) scope.drawPoints(faint, PointMode.Lines, Color(0xFFBBBBBB).copy(alpha = 0.7f), 3f, StrokeCap.Round)
        if (solid.isNotEmpty()) scope.drawPoints(solid, PointMode.Lines, ORANGE, 5f, StrokeCap.Round)
    }
}
