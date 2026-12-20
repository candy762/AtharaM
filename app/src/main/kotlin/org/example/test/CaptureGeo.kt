package org.example.test

import androidx.camera.core.ImageProxy
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Geometry for outdoor footprint capture. No Android dependencies except [CaptureEdges.gray].
 *
 * Frames: world = ENU (x east, y north, z up). Device = Android sensor frame held in portrait
 * (x right, y up the screen, z out of the screen). The back camera looks along -z.
 * `R` is the 3x3 row-major device->world matrix from SensorManager.getRotationMatrixFromVector.
 *
 * Method: a tapped pixel is a ray. The ray is turned into world space with R and intersected with the
 * ground plane, which lies [camH] metres below the phone. East/north offsets from the GPS fix give the
 * latitude/longitude. Accuracy falls quickly with distance because a small pitch error moves the hit
 * point a long way along the ground; [cornerErrorM] estimates that.
 */
object CaptureGeo {
    const val M_PER_DEG = 111_320.0
    const val MIN_DEPRESSION_DEG = 3.0   // rays closer to the horizon than this are rejected
    const val MAX_RANGE_M = 40.0         // beyond this the ground hit is too uncertain to keep
    private const val PITCH_ERR_DEG = 1.5 // typical tilt error of the fused rotation vector

    class Ray(val east: Double, val north: Double, val up: Double) {
        val horiz get() = hypot(east, north)
    }

    class Hit(val east: Double, val north: Double, val range: Double, val depressionDeg: Double)

    /** [nx], [ny] are tap coordinates in [-1, 1] (right, up) across the whole camera image. */
    fun worldRay(R: FloatArray, nx: Double, ny: Double, tanHalfH: Double, tanHalfV: Double): Ray {
        val dx = nx * tanHalfH
        val dy = ny * tanHalfV
        val dz = -1.0
        val e = R[0] * dx + R[1] * dy + R[2] * dz
        val n = R[3] * dx + R[4] * dy + R[5] * dz
        val u = R[6] * dx + R[7] * dy + R[8] * dz
        val len = sqrt(e * e + n * n + u * u)
        return Ray(e / len, n / len, u / len)
    }

    /** Where the ray meets the ground [camH] m below the phone, or null if aimed too near the horizon. */
    fun groundHit(ray: Ray, camH: Double): Hit? {
        if (ray.up >= 0.0) return null
        val dep = Math.toDegrees(atan2(-ray.up, ray.horiz))
        if (dep < MIN_DEPRESSION_DEG) return null
        val t = camH / -ray.up
        val e = ray.east * t
        val n = ray.north * t
        val r = hypot(e, n)
        if (r > MAX_RANGE_M) return null
        return Hit(e, n, r, dep)
    }

    /** 1-sigma-ish horizontal error (m) of a ground hit: GPS + range (pitch) + lateral (heading). */
    fun cornerErrorM(hit: Hit, camH: Double, gpsAccM: Double, headingErrDeg: Double): Double {
        val dep = Math.toRadians(hit.depressionDeg)
        val s = sin(dep)
        val rangeErr = hypot(camH / (s * s) * Math.toRadians(PITCH_ERR_DEG), hit.range * 0.07) // 0.07 ~ 10 cm height error / 1.5 m
        val lateral = hit.range * Math.toRadians(headingErrDeg)
        return sqrt(gpsAccM * gpsAccM + rangeErr * rangeErr + lateral * lateral)
    }

    /** Height of a point on a wall above the ground: base tapped first ([baseHit]), then the top ([top] ray). */
    fun heightFromTop(baseHit: Hit, top: Ray, camH: Double): Double? {
        val h = top.horiz
        if (h < 1e-6) return null
        val tanElev = top.up / h
        val height = camH + baseHit.range * tanElev
        return if (height > 0.2) height else null
    }

    fun heightErrorM(baseHit: Hit, top: Ray, camH: Double, baseErrM: Double): Double {
        val tanElev = abs(top.up / max(top.horiz, 1e-6))
        val angular = baseHit.range * (1 + tanElev * tanElev) * Math.toRadians(PITCH_ERR_DEG)
        return hypot(angular, baseErrM * 0.3 * tanElev + camH * 0.07)
    }

    fun offset(lat: Double, lon: Double, east: Double, north: Double): DoubleArray =
        doubleArrayOf(lat + north / M_PER_DEG, lon + east / (M_PER_DEG * cos(Math.toRadians(lat)).coerceAtLeast(0.01)))

    fun distM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val n = (lat2 - lat1) * M_PER_DEG
        val e = (lon2 - lon1) * M_PER_DEG * cos(Math.toRadians((lat1 + lat2) / 2))
        return hypot(e, n)
    }

    /** Projects a ground point (lat/lon at ground level) into normalized screen coords, or null if behind the camera. */
    fun project(R: FloatArray, camLat: Double, camLon: Double, camH: Double, lat: Double, lon: Double,
                tanHalfH: Double, tanHalfV: Double): DoubleArray? {
        val e = (lon - camLon) * M_PER_DEG * cos(Math.toRadians(camLat))
        val n = (lat - camLat) * M_PER_DEG
        val u = -camH
        val dx = R[0] * e + R[3] * n + R[6] * u
        val dy = R[1] * e + R[4] * n + R[7] * u
        val dz = R[2] * e + R[5] * n + R[8] * u
        if (dz >= -0.05) return null
        return doubleArrayOf((dx / -dz) / tanHalfH, (dy / -dz) / tanHalfV)
    }

    // ---------------------------------------------------------------- polygon helpers (local metres)

    /** lat/lon list -> east/north metres around [lat0],[lon0]. */
    fun toLocal(pts: List<DoubleArray>, lat0: Double, lon0: Double): List<DoubleArray> {
        val k = M_PER_DEG * cos(Math.toRadians(lat0))
        return pts.map { doubleArrayOf((it[1] - lon0) * k, (it[0] - lat0) * M_PER_DEG) }
    }

    fun fromLocal(pts: List<DoubleArray>, lat0: Double, lon0: Double): List<DoubleArray> =
        pts.map { offset(lat0, lon0, it[0], it[1]) }

    fun areaM2(local: List<DoubleArray>): Double {
        var s = 0.0
        for (i in local.indices) {
            val a = local[i]; val b = local[(i + 1) % local.size]
            s += a[0] * b[1] - b[0] * a[1]
        }
        return abs(s) / 2
    }

    fun lengthM(local: List<DoubleArray>, closed: Boolean): Double {
        var s = 0.0
        val n = if (closed) local.size else local.size - 1
        for (i in 0 until n) s += hypot(local[(i + 1) % local.size][0] - local[i][0], local[(i + 1) % local.size][1] - local[i][1])
        return s
    }

    /**
     * Squares up a closed polygon (local metres): finds the dominant wall direction, snaps every edge that is
     * within [tolDeg] of it (or of its perpendicular), then rebuilds each corner as the intersection of its two
     * neighbouring edge lines. Edges that don't fit (angled walls, curves) keep their measured line.
     * Needs at least 3 snapped edges, otherwise returns the input unchanged.
     */
    fun squareUp(p: List<DoubleArray>, tolDeg: Double = 15.0): List<DoubleArray> {
        val n = p.size
        if (n < 4) return p
        var sc = 0.0; var ss = 0.0
        for (i in 0 until n) {
            val a = p[i]; val b = p[(i + 1) % n]
            val ang = atan2(b[1] - a[1], b[0] - a[0]); val len = hypot(b[0] - a[0], b[1] - a[1])
            sc += len * cos(4 * ang); ss += len * sin(4 * ang)
        }
        val theta = atan2(ss, sc) / 4
        val tol = Math.toRadians(tolDeg)
        // per edge: line point + unit direction
        val px = DoubleArray(n); val py = DoubleArray(n); val dx = DoubleArray(n); val dy = DoubleArray(n)
        var snapped = 0
        for (i in 0 until n) {
            val a = p[i]; val b = p[(i + 1) % n]
            val ang = atan2(b[1] - a[1], b[0] - a[0])
            var best = ang; var bestDiff = Double.MAX_VALUE
            for (k in 0 until 4) {
                val axis = theta + k * PI / 2
                var d = ang - axis
                while (d > PI) d -= 2 * PI
                while (d < -PI) d += 2 * PI
                if (abs(d) < bestDiff) { bestDiff = abs(d); best = axis }
            }
            val snap = bestDiff <= tol
            val useAng = if (snap) best else ang
            if (snap) snapped++
            px[i] = (a[0] + b[0]) / 2; py[i] = (a[1] + b[1]) / 2
            dx[i] = cos(useAng); dy[i] = sin(useAng)
        }
        if (snapped < 3) return p
        val out = ArrayList<DoubleArray>(n)
        for (i in 0 until n) {
            val j = (i + n - 1) % n // previous edge ends at corner i, edge i starts there
            val cross = dx[j] * dy[i] - dy[j] * dx[i]
            if (abs(cross) < 1e-3) { out.add(p[i]); continue } // collinear: keep the measured corner
            val t = ((px[i] - px[j]) * dy[i] - (py[i] - py[j]) * dx[i]) / cross
            val q = doubleArrayOf(px[j] + t * dx[j], py[j] + t * dy[j])
            // a corner that jumps far from where it was measured means the fit is bad: keep the original
            out.add(if (hypot(q[0] - p[i][0], q[1] - p[i][1]) > 3.0) p[i] else q)
        }
        return out
    }
}

/** Upright grayscale frame ([w] x [h], 0..255) used as input for edge detection. */
class GrayFrame(val g: IntArray, val w: Int, val h: Int)

/** Grayscale downsampling and Canny edge detection of camera frames, in portrait, at low resolution. */
object CaptureEdges {
    /** Takes the Y plane of [img], rotates it upright and downsamples it to [outW] pixels wide. */
    fun gray(img: ImageProxy, outW: Int): GrayFrame {
        val plane = img.planes[0]
        val buf = plane.buffer
        val rs = plane.rowStride
        val ps = plane.pixelStride
        val sw = img.width
        val sh = img.height
        val rot = img.imageInfo.rotationDegrees
        val uw = if (rot % 180 == 0) sw else sh
        val uh = if (rot % 180 == 0) sh else sw
        val pw = outW
        val ph = (outW.toLong() * uh / uw).toInt()
        val g = IntArray(pw * ph)
        for (oy in 0 until ph) {
            val uy = oy * uh / ph
            for (ox in 0 until pw) {
                val ux = ox * uw / pw
                val sx: Int; val sy: Int
                when (rot) {
                    90 -> { sx = uy; sy = sh - 1 - ux }
                    180 -> { sx = sw - 1 - ux; sy = sh - 1 - uy }
                    270 -> { sx = sw - 1 - uy; sy = ux }
                    else -> { sx = ux; sy = uy }
                }
                g[oy * pw + ox] = buf.get(sy * rs + sx * ps).toInt() and 0xFF
            }
        }
        return GrayFrame(g, pw, ph)
    }

    /** Canny: 3x3 Gaussian, Sobel, non-maximum suppression, hysteresis. Thresholds adapt to the frame. */
    fun canny(g: IntArray, w: Int, h: Int): BooleanArray {
        // two 3x3 Gaussian passes (~5x5): sensor grain and fine texture (leaves, pavement) disappear before Sobel
        var b = g.copyOf()
        repeat(2) {
            val src = b
            val dst = src.copyOf()
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                dst[i] = (src[i - w - 1] + 2 * src[i - w] + src[i - w + 1] + 2 * src[i - 1] + 4 * src[i] + 2 * src[i + 1] +
                        src[i + w - 1] + 2 * src[i + w] + src[i + w + 1]) shr 4
            }
            b = dst
        }
        val mag = IntArray(w * h)
        val dir = ByteArray(w * h)
        val hist = IntArray(2048)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val gx = (b[i - w + 1] + 2 * b[i + 1] + b[i + w + 1]) - (b[i - w - 1] + 2 * b[i - 1] + b[i + w - 1])
            val gy = (b[i + w - 1] + 2 * b[i + w] + b[i + w + 1]) - (b[i - w - 1] + 2 * b[i - w] + b[i - w + 1])
            val ax = abs(gx); val ay = abs(gy)
            mag[i] = ax + ay
            dir[i] = when {
                ay * 5 <= ax * 2 -> 0                 // gradient left-right
                ax * 5 <= ay * 2 -> 2                 // gradient up-down
                (gx > 0) == (gy > 0) -> 1             // gradient along \
                else -> 3                             // gradient along /
            }.toByte()
            hist[min(mag[i], 2047)]++
        }
        // high threshold: the top ~4% of gradient values, but never in the noise floor. The floor matters most:
        // on a flat scene (sky, plain wall) a purely relative threshold would turn pure noise into "edges".
        val total = (w - 2) * (h - 2)
        var acc = 0; var hi = 2047
        while (hi > 0 && acc < total * 0.04) { acc += hist[hi]; hi-- }
        val high = max(hi, NOISE_FLOOR)
        val low = high / 2
        // non-maximum suppression
        val nms = IntArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val m = mag[i]
            if (m < low) continue
            val d = dir[i].toInt()
            val a = when (d) { 0 -> mag[i - 1]; 2 -> mag[i - w]; 1 -> mag[i - w - 1]; else -> mag[i - w + 1] }
            val c = when (d) { 0 -> mag[i + 1]; 2 -> mag[i + w]; 1 -> mag[i + w + 1]; else -> mag[i + w - 1] }
            if (m >= a && m >= c) nms[i] = m
        }
        // hysteresis
        val out = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var sp = 0
        for (i in nms.indices) if (nms[i] >= high && !out[i]) {
            out[i] = true; stack[sp++] = i
            while (sp > 0) {
                val c = stack[--sp]
                val cy = c / w; val cx = c % w
                for (dy in -1..1) for (dx in -1..1) {
                    val ny = cy + dy; val nx = cx + dx
                    if (ny < 1 || ny >= h - 1 || nx < 1 || nx >= w - 1) continue
                    val ni = ny * w + nx
                    if (!out[ni] && nms[ni] >= low) { out[ni] = true; stack[sp++] = ni }
                }
            }
        }
        // drop tiny edge fragments: they are grain, leaves and texture, not building lines
        val seen = BooleanArray(w * h)
        val comp = IntArray(w * h)
        for (i in out.indices) if (out[i] && !seen[i]) {
            var n = 0
            seen[i] = true; stack[sp++] = i
            while (sp > 0) {
                val c = stack[--sp]
                comp[n++] = c
                val cy = c / w; val cx = c % w
                for (dy in -1..1) for (dx in -1..1) {
                    val ny = cy + dy; val nx = cx + dx
                    if (ny < 0 || ny >= h || nx < 0 || nx >= w) continue
                    val ni = ny * w + nx
                    if (out[ni] && !seen[ni]) { seen[ni] = true; stack[sp++] = ni }
                }
            }
            if (n < MIN_COMPONENT) for (k in 0 until n) out[comp[k]] = false
        }
        return out
    }

    private const val NOISE_FLOOR = 110     // Sobel |gx|+|gy| ~ a 28-level brightness step
    private const val MIN_COMPONENT = 12    // pixels in a 160 px wide frame
}
