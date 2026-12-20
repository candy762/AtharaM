package org.example.test

import androidx.camera.core.ImageProxy
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Live 3D wireframe of the surroundings, built from the camera only (no depth sensor).
 *
 * 1. Canny edges of each frame are traced into chains and simplified into straight line segments.
 * 2. Every segment end is lifted to 3D with the same model as the footprint capture: pixels below the horizon
 *    hit the ground plane; for a pixel above it, the wall is assumed to stand at the distance of the highest
 *    ground edge in the same image column (the wall base). Depth is `min(ground range, wall range)`.
 * 3. Segments are kept in a world-fixed ENU frame (x east, y north, z up from the ground, metres, origin = first
 *    GPS fix) and de-duplicated, so turning around builds up a 360 degree scan. Drawn as white lines on black,
 *    with a ground grid for scale.
 *
 * Depth is inferred, not measured: expect it to be rough beyond ~15 m and wrong for non-vertical surfaces.
 */
object WireScan {
    const val IN_W = 160
    private const val CAP = 9000            // segments kept (oldest overwritten)
    private const val CELL = 0.4            // dedupe cell, metres
    private const val MIN_RANGE = 1.5       // closer than this is not trusted
    private const val MAX_SEG_M = 30.0
    private const val PER_FRAME = 600
    private const val MIN_CHAIN = 10            // edge pixels in a traced chain (shorter = noise)
    private const val MIN_SEG_PX = 8.0          // shortest straight piece worth lifting to 3D
    private const val MIN_SEG_M = 1.2           // shortest world segment kept
    private const val CONFIRM_CELL = 1.0        // metres: a line must reappear in the same cell ...
    private const val CONFIRM_HITS = 3          // ... in this many frames before it is drawn
    private const val PENDING_CAP = 4000
    private const val COS_MAX_TURN = 0.99863f   // cos(3 deg): frames taken while turning faster are skipped
    private const val NEAR = 0.1
    private const val GRID_STEP = 2.0
    private const val GRID_HALF = 30.0

    private val lock = Any()
    private val data = FloatArray(CAP * 6)  // ax ay az bx by bz
    private val keys = LongArray(CAP)
    private val index = HashMap<Long, Int>()
    private var head = 0
    private val pending = HashMap<Long, FloatArray>()   // candidate segments (6 coords + hit count)
    private var lastPose: FloatArray? = null
    private var originLat = Double.NaN
    private var originLon = Double.NaN

    @Volatile var count = 0
        private set

    /** While true, camera frames are ignored (used while the review dialog is open). */
    @Volatile var paused = false

    fun clear() {
        synchronized(lock) {
            index.clear(); pending.clear(); lastPose = null; head = 0; count = 0; originLat = Double.NaN; originLon = Double.NaN
        }
        AutoFootprint.clearAll()
    }

    /** lat/lon of the world origin (first GPS fix of this scan), or null before the first frame. */
    fun origin(): DoubleArray? = synchronized(lock) { if (originLat.isNaN()) null else doubleArrayOf(originLat, originLon) }

    /** The phone's position in the scan's ENU frame, or null before the first frame. */
    fun phoneEnu(lat: Double, lon: Double): DoubleArray? = synchronized(lock) { if (originLat.isNaN()) null else enu(lat, lon) }

    private fun enu(lat: Double, lon: Double): DoubleArray = doubleArrayOf(
        (lon - originLon) * CaptureGeo.M_PER_DEG * cos(Math.toRadians(originLat)),
        (lat - originLat) * CaptureGeo.M_PER_DEG,
    )

    // ------------------------------------------------------------------------------------ analysis

    /** Called on the analysis thread for every camera frame. [R] is a copy of the device->world matrix. */
    fun ingest(img: ImageProxy, R: FloatArray, lat: Double, lon: Double, camH: Double, tanH: Double, tanV: Double,
               gpsAccM: Double, headingErrDeg: Double) {
        if (paused) return
        // Skip frames taken while the phone turns quickly: motion blur and sensor lag smear edges into noise.
        val pose = floatArrayOf(-R[2], -R[5], -R[8], R[0], R[3], R[6])      // forward + right axes in the world
        val prev = lastPose
        lastPose = pose
        if (prev != null) {
            val cf = (pose[0] * prev[0] + pose[1] * prev[1] + pose[2] * prev[2]).coerceIn(-1f, 1f)
            val cr = (pose[3] * prev[3] + pose[4] * prev[4] + pose[5] * prev[5]).coerceIn(-1f, 1f)
            if (min(cf, cr) < COS_MAX_TURN) return
        }
        val frame = CaptureEdges.gray(img, IN_W)
        val pw = frame.w; val ph = frame.h
        val edge = CaptureEdges.canny(frame.g, pw, ph)

        val p = synchronized(lock) {
            if (originLat.isNaN()) { originLat = lat; originLon = lon }
            enu(lat, lon)
        }
        val pe = p[0]; val pn = p[1]

        fun nx(x: Int) = (x + 0.5) / pw * 2.0 - 1.0
        fun ny(y: Int) = 1.0 - (y + 0.5) / ph * 2.0

        // wall distance per column = the highest edge that lies on the ground (where a wall meets the floor)
        val raw = DoubleArray(pw) { Double.NaN }
        val rawY = IntArray(pw) { -1 }          // row of that base edge
        val rawTop = IntArray(pw) { -1 }        // topmost edge row in the column (the roofline, if it is a building)
        val baseOk = BooleanArray(pw)           // edges rise above the base: it looks like a wall, not bare ground
        for (x in 0 until pw) {
            var topY = -1
            for (y in 0 until ph) {
                if (!edge[y * pw + x]) continue
                if (topY < 0) topY = y
                val hit = CaptureGeo.groundHit(CaptureGeo.worldRay(R, nx(x), ny(y), tanH, tanV), camH) ?: continue
                if (hit.range >= MIN_RANGE) {
                    raw[x] = hit.range; rawY[x] = y; rawTop[x] = topY
                    var above = 0
                    for (yy in topY until y) if (edge[yy * pw + x]) above++
                    baseOk[x] = above >= 3
                }
                break
            }
        }
        val med = DoubleArray(pw) { Double.NaN }
        val buf = DoubleArray(5)
        for (x in 0 until pw) {
            var k = 0
            for (d in -2..2) { val xx = x + d; if (xx in 0 until pw && !raw[xx].isNaN()) buf[k++] = raw[xx] }
            if (k >= 2) { java.util.Arrays.sort(buf, 0, k); med[x] = buf[k / 2] }
        }
        // wall bases for the automatic footprint finder: world ground points + roofline height
        AutoFootprint.beginFrame()
        for (x in 0 until pw) {
            if (!baseOk[x] || med[x].isNaN() || raw[x].isNaN()) continue
            val rb = CaptureGeo.worldRay(R, nx(x), ny(rawY[x]), tanH, tanV)
            val rt = CaptureGeo.worldRay(R, nx(x), ny(rawTop[x]), tanH, tanV)
            if (rb.horiz < 1e-4 || rt.horiz < 1e-4) continue
            val r = med[x]
            val top = camH + r * rt.up / rt.horiz
            if (top < 2.5 || top > 120.0) continue
            AutoFootprint.addBase(pe + rb.east / rb.horiz * r, pn + rb.north / rb.horiz * r, top, r)
        }
        AutoFootprint.maybeUpdate(camH, gpsAccM, headingErrDeg)

        val wall = med.copyOf()
        for (x in 0 until pw) if (med[x].isNaN()) {
            for (d in 1..12) {
                val l = x - d; val r = x + d
                if (l >= 0 && !med[l].isNaN()) { wall[x] = med[l]; break }
                if (r < pw && !med[r].isNaN()) { wall[x] = med[r]; break }
            }
        }

        /** pixel -> (east, north, up) metres relative to the phone, or null if no usable depth. */
        fun lift(x: Int, y: Int): DoubleArray? {
            val ray = CaptureGeo.worldRay(R, nx(x), ny(y), tanH, tanV)
            val h = ray.horiz
            if (h < 1e-4) return null
            var r = Double.POSITIVE_INFINITY
            if (ray.up < 0) r = h * camH / -ray.up
            if (!wall[x].isNaN()) r = min(r, wall[x])
            if (r.isInfinite() || r > CaptureGeo.MAX_RANGE_M || r < MIN_RANGE) return null
            return doubleArrayOf(ray.east / h * r, ray.north / h * r, ray.up / h * r)
        }

        val out = ArrayList<FloatArray>()
        val vis = BooleanArray(pw * ph)
        val xs = IntArray(pw * ph)
        val ys = IntArray(pw * ph)
        loop@ for (sy in 0 until ph) for (sx in 0 until pw) {
            if (out.size >= PER_FRAME) break@loop
            val s0 = sy * pw + sx
            if (!edge[s0] || vis[s0]) continue
            var n = 0
            var cx = sx; var cy = sy
            vis[s0] = true; xs[n] = cx; ys[n] = cy; n++
            while (true) {
                var nxt = -1
                search@ for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val qx = cx + dx; val qy = cy + dy
                    if (qx < 0 || qy < 0 || qx >= pw || qy >= ph) continue
                    val qi = qy * pw + qx
                    if (edge[qi] && !vis[qi]) { nxt = qi; break@search }
                }
                if (nxt < 0) break
                vis[nxt] = true; cx = nxt % pw; cy = nxt / pw
                xs[n] = cx; ys[n] = cy; n++
            }
            if (n < MIN_CHAIN) continue
            val v = simplify(xs, ys, n, 2.0)
            for (i in 0 until v.size - 1) {
                val a = v[i]; val b = v[i + 1]
                if (hypot((xs[b] - xs[a]).toDouble(), (ys[b] - ys[a]).toDouble()) < MIN_SEG_PX) continue
                val pa = lift(xs[a], ys[a]) ?: continue
                val pb = lift(xs[b], ys[b]) ?: continue
                val ra = hypot(pa[0], pa[1]); val rb = hypot(pb[0], pb[1])
                if (abs(ra - rb) > 0.35 * max(ra, rb)) continue          // depth jump: an occluding edge, not a surface
                if (hypot(hypot(pb[0] - pa[0], pb[1] - pa[1]), pb[2] - pa[2]) > MAX_SEG_M) continue
                val seg = snapSegment(
                    pe + pa[0], pn + pa[1], camH + pa[2],
                    pe + pb[0], pn + pb[1], camH + pb[2],
                ) ?: continue
                out.add(seg)
            }
        }
        if (out.isEmpty()) return
        synchronized(lock) { for (s in out) add(s) }
    }

    /**
     * Architecture is made of vertical and horizontal lines. A segment is kept only if it is (nearly) vertical or
     * (nearly) horizontal in the world, long enough, and above ground; it is then snapped exactly vertical/horizontal.
     * Diagonal junk from foliage, shadows and texture is dropped here.
     */
    private fun snapSegment(ae: Double, an: Double, az: Double, be: Double, bn: Double, bz: Double): FloatArray? {
        val dz = bz - az
        val len = hypot(hypot(be - ae, bn - an), dz)
        if (len < MIN_SEG_M) return null
        return when {
            abs(dz) > 0.9 * len -> {                         // vertical: both ends share one ground point
                if (max(az, bz) < 0.3 || min(az, bz) > 150.0) return null
                val e = (ae + be) / 2; val n = (an + bn) / 2
                floatArrayOf(e.toFloat(), n.toFloat(), az.toFloat(), e.toFloat(), n.toFloat(), bz.toFloat())
            }
            abs(dz) < 0.12 * len -> {                        // horizontal: one height
                val z = (az + bz) / 2
                if (z < -0.3 || z > 150.0) return null
                floatArrayOf(ae.toFloat(), an.toFloat(), z.toFloat(), be.toFloat(), bn.toFloat(), z.toFloat())
            }
            else -> null
        }
    }

    private fun keyOf(s: FloatArray, cell: Double): Long {
        val mx = (s[0] + s[3]) / 2.0; val my = (s[1] + s[4]) / 2.0; val mz = (s[2] + s[5]) / 2.0
        val de = (s[3] - s[0]).toDouble(); val dn = (s[4] - s[1]).toDouble(); val dz = (s[5] - s[2]).toDouble()
        val len = hypot(hypot(de, dn), dz)
        val ori = if (abs(dz) > 0.7 * len) 4L else {
            var a = atan2(dn, de); if (a < 0) a += PI
            min(3L, (a / (PI / 4)).toLong())
        }
        return (floor(mx / cell).toLong() * 73856093L) xor (floor(my / cell).toLong() * 19349663L) xor
            (floor(mz / cell).toLong() * 83492791L) xor (ori * 2654435761L)
    }

    /** A new segment is only a candidate; it is drawn after it was seen again in [CONFIRM_HITS] frames. */
    private fun add(s: FloatArray) {
        if (index.containsKey(keyOf(s, CELL))) return
        val pk = keyOf(s, CONFIRM_CELL)
        val p = pending[pk]
        if (p == null) {
            if (pending.size >= PENDING_CAP) pending.clear()
            pending[pk] = floatArrayOf(s[0], s[1], s[2], s[3], s[4], s[5], 1f)
            return
        }
        // same line seen again: average it in (flip the ends if they came in the other order)
        val d = (p[3] - p[0]) * (s[3] - s[0]) + (p[4] - p[1]) * (s[4] - s[1]) + (p[5] - p[2]) * (s[5] - s[2])
        val t = if (d < 0) floatArrayOf(s[3], s[4], s[5], s[0], s[1], s[2]) else s
        val n = p[6]
        for (i in 0 until 6) p[i] = (p[i] * n + t[i]) / (n + 1f)
        p[6] = n + 1f
        if (p[6] >= CONFIRM_HITS) {
            pending.remove(pk)
            commit(p.copyOf(6))
        }
    }

    private fun commit(s: FloatArray) {
        val key = keyOf(s, CELL)
        if (index.containsKey(key)) return
        val slot = head
        if (count == CAP) index.remove(keys[slot]) else count++
        head = (head + 1) % CAP
        keys[slot] = key
        index[key] = slot
        System.arraycopy(s, 0, data, slot * 6, 6)
    }

    /** Douglas-Peucker: indices of the chain points that keep it within [eps] pixels of a straight polyline. */
    private fun simplify(xs: IntArray, ys: IntArray, n: Int, eps: Double): List<Int> {
        val keep = BooleanArray(n)
        keep[0] = true; keep[n - 1] = true
        val stack = ArrayList<IntArray>()
        stack.add(intArrayOf(0, n - 1))
        while (stack.isNotEmpty()) {
            val range = stack.removeAt(stack.size - 1)
            val a = range[0]; val b = range[1]
            if (b <= a + 1) continue
            val dx = (xs[b] - xs[a]).toDouble(); val dy = (ys[b] - ys[a]).toDouble()
            val len = hypot(dx, dy)
            var md = -1.0; var mi = -1
            for (i in a + 1 until b) {
                val d = if (len < 1e-9) hypot((xs[i] - xs[a]).toDouble(), (ys[i] - ys[a]).toDouble())
                else abs(dy * (xs[i] - xs[a]) - dx * (ys[i] - ys[a])) / len
                if (d > md) { md = d; mi = i }
            }
            if (md > eps && mi > 0) {
                keep[mi] = true
                stack.add(intArrayOf(a, mi)); stack.add(intArrayOf(mi, b))
            }
        }
        return (0 until n).filter { keep[it] }
    }

    // ------------------------------------------------------------------------------------ drawing

    /** White wireframe + ground grid on black, seen from the current pose. */
    fun draw(scope: DrawScope, R: FloatArray, lat: Double, lon: Double, camH: Double, tanH: Double, tanV: Double) {
        val w = scope.size.width; val h = scope.size.height
        val near = ArrayList<Offset>(); val mid = ArrayList<Offset>(); val far = ArrayList<Offset>()
        val grid = ArrayList<Offset>(); val gridMajor = ArrayList<Offset>()
        val sc = FloatArray(4)

        synchronized(lock) {
            if (originLat.isNaN()) return
            val p = enu(lat, lon)
            val pe = p[0]; val pn = p[1]

            // ground grid (world-fixed), every 2 m, brighter every 10 m
            val k0e = floor((pe - GRID_HALF) / GRID_STEP).toInt(); val k1e = ceil((pe + GRID_HALF) / GRID_STEP).toInt()
            val k0n = floor((pn - GRID_HALF) / GRID_STEP).toInt(); val k1n = ceil((pn + GRID_HALF) / GRID_STEP).toInt()
            for (k in k0e..k1e) {
                val e = k * GRID_STEP
                if (line(R, pe, pn, camH, e, pn - GRID_HALF, 0.0, e, pn + GRID_HALF, 0.0, tanH, tanV, w, h, sc) >= 0)
                    (if (k % 5 == 0) gridMajor else grid).apply { add(Offset(sc[0], sc[1])); add(Offset(sc[2], sc[3])) }
            }
            for (k in k0n..k1n) {
                val n = k * GRID_STEP
                if (line(R, pe, pn, camH, pe - GRID_HALF, n, 0.0, pe + GRID_HALF, n, 0.0, tanH, tanV, w, h, sc) >= 0)
                    (if (k % 5 == 0) gridMajor else grid).apply { add(Offset(sc[0], sc[1])); add(Offset(sc[2], sc[3])) }
            }

            for (i in 0 until count) {
                val o = i * 6
                val d = line(R, pe, pn, camH,
                    data[o].toDouble(), data[o + 1].toDouble(), data[o + 2].toDouble(),
                    data[o + 3].toDouble(), data[o + 4].toDouble(), data[o + 5].toDouble(),
                    tanH, tanV, w, h, sc)
                if (d < 0) continue
                val band = if (d < 10.0) near else if (d < 22.0) mid else far
                band.add(Offset(sc[0], sc[1])); band.add(Offset(sc[2], sc[3]))
            }
        }

        fun lines(pts: List<Offset>, alpha: Float, width: Float) {
            if (pts.isNotEmpty()) scope.drawPoints(pts, PointMode.Lines, Color.White.copy(alpha = alpha), width, StrokeCap.Round)
        }
        lines(grid, 0.14f, 1f)
        lines(gridMajor, 0.30f, 1.5f)
        lines(far, 0.35f, 1f)
        lines(mid, 0.65f, 1.5f)
        lines(near, 1f, 2f)
    }

    /**
     * Projects a world segment (ENU, z up from the ground) into pixels, clipped to the near plane.
     * Fills [out] = x0,y0,x1,y1 and returns the mean depth in metres, or -1 if it is behind the camera.
     */
    internal fun line(R: FloatArray, pe: Double, pn: Double, camH: Double,
                     ae: Double, an: Double, au: Double, be: Double, bn: Double, bu: Double,
                     tanH: Double, tanV: Double, w: Float, h: Float, out: FloatArray): Double {
        val ea = ae - pe; val na = an - pn; val ua = au - camH
        val eb = be - pe; val nb = bn - pn; val ub = bu - camH
        var ax = R[0] * ea + R[3] * na + R[6] * ua
        var ay = R[1] * ea + R[4] * na + R[7] * ua
        var az = -(R[2] * ea + R[5] * na + R[8] * ua)   // depth, forward is positive
        var bx = R[0] * eb + R[3] * nb + R[6] * ub
        var by = R[1] * eb + R[4] * nb + R[7] * ub
        var bz = -(R[2] * eb + R[5] * nb + R[8] * ub)
        if (az < NEAR && bz < NEAR) return -1.0
        if (az < NEAR) {
            val t = (NEAR - az) / (bz - az)
            ax += t * (bx - ax); ay += t * (by - ay); az = NEAR
        } else if (bz < NEAR) {
            val t = (NEAR - bz) / (az - bz)
            bx += t * (ax - bx); by += t * (ay - by); bz = NEAR
        }
        out[0] = (((ax / az / tanH) + 1) / 2 * w).toFloat()
        out[1] = ((1 - (ay / az / tanV)) / 2 * h).toFloat()
        out[2] = (((bx / bz / tanH) + 1) / 2 * w).toFloat()
        out[3] = ((1 - (by / bz / tanV)) / 2 * h).toFloat()
        return (az + bz) / 2
    }
}
