package org.example.test

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AColor
import android.graphics.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.MultiPolygon
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh

/**
 * Building outline ("footprint") under a dropped pin, auto-detected from aerial imagery.
 *
 * Pipeline (see FOOTPRINTS.md): fetch a 3x3 mosaic of imagery tiles around the pin -> run a promptable segmentation
 * model (SAM family, ONNX, on device) with the pin as the click point -> take the mask component under the pin ->
 * trace its outline, simplify it and snap it to right angles -> convert to lon/lat and store it on the [Pin].
 * Stored outlines are always drawn (flat fill + line) under the pin symbols.
 *
 * Not compiled or run on a device yet. Nothing here touches the network unless a pin is dropped / moved or
 * "Detect outline" is tapped, and nothing runs until the two model files exist (see [ready]).
 */
object Footprints {
    // ------------------------------------------------------------------ settings (tune here)
    /** Imagery tiles, XYZ. Override per device with `offline/imagery.txt` (one line, same {z}/{x}/{y} template). */
    const val DEFAULT_IMAGERY =
        "https://services.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"
    private const val ZOOMS_TRIED = "19,18" // sharpest first; falls back when a tile is missing
    private const val TILE = 256
    private const val GRID = 3                          // 3x3 tiles = 768 px square around the pin
    private const val MODEL_PX = 1024                   // SAM input size
    private const val SIMPLIFY_PX = 2.5                 // Douglas-Peucker tolerance, mosaic pixels
    private const val SNAP_RAD = 0.35                   // edges within ~20 degrees of the building axes are snapped to them
    private const val MIN_AREA_M2 = 12.0
    private const val MAX_AREA_M2 = 30000.0
    private const val MAX_SEED_SEARCH_PX = 12           // pin just outside the mask (on a wall): look this far for it
    const val SETUP_HINT = "Outline detector not set up: put sam_encoder.onnx and sam_decoder.onnx in app/src/main/assets/models/ (see FOOTPRINTS.md)."

    sealed class Outcome {
        class Ok(val ring: List<DoubleArray>) : Outcome() // open ring of [lon, lat]
        class Fail(val msg: String) : Outcome()
    }

    // ------------------------------------------------------------------ model files
    // Order: files pushed by adb (override), then the copies of the models bundled in the APK (assets/models/).
    private const val ASSET_DIR = "models"
    private fun modelDirs(ctx: Context): List<File> = listOfNotNull(
        File(ctx.filesDir, "offline/models"),
        ctx.getExternalFilesDir(null)?.let { File(it, "offline/models") }, // adb push works here without root
    )
    private fun hasAsset(ctx: Context, name: String) =
        runCatching { ctx.assets.list(ASSET_DIR)?.contains(name) == true }.getOrDefault(false)

    /** The model file to load; a bundled model is copied out of the APK once (again if the APK ships a different size). */
    private fun find(ctx: Context, name: String): File? {
        modelDirs(ctx).map { File(it, name) }.firstOrNull { it.isFile }?.let { return it }
        if (!hasAsset(ctx, name)) return null
        val dest = File(ctx.filesDir, "bundled-models/$name")
        val size = runCatching { ctx.assets.openFd("$ASSET_DIR/$name").use { it.length } }.getOrDefault(-1L)
        if (!dest.isFile || (size >= 0 && dest.length() != size)) {
            runCatching {
                dest.parentFile?.mkdirs()
                val tmp = File(dest.path + ".tmp")
                ctx.assets.open("$ASSET_DIR/$name").use { i -> tmp.outputStream().use { i.copyTo(it) } }
                dest.delete(); tmp.renameTo(dest)
            }
        }
        return dest.takeIf { it.isFile }
    }

    private fun available(ctx: Context, name: String) = modelDirs(ctx).any { File(it, name).isFile } || hasAsset(ctx, name)

    fun ready(ctx: Context) = available(ctx, "sam_encoder.onnx") && available(ctx, "sam_decoder.onnx")

    private fun imageryTemplate(ctx: Context): String {
        val f = modelDirs(ctx).map { File(it.parentFile, "imagery.txt") }.firstOrNull { it.isFile }
        return runCatching { f?.readText()?.trim() }.getOrNull()?.takeIf { it.contains("{z}") } ?: DEFAULT_IMAGERY
    }

    // ------------------------------------------------------------------ Web Mercator helpers
    private fun worldPx(lat: Double, lon: Double, z: Int): Pair<Double, Double> {
        val n = TILE * 2.0.pow(z)
        val s = sin(Math.toRadians(lat))
        return Pair((lon + 180.0) / 360.0 * n, (0.5 - ln((1 + s) / (1 - s)) / (4 * PI)) * n)
    }
    private fun lonLat(x: Double, y: Double, z: Int): DoubleArray {
        val n = TILE * 2.0.pow(z)
        return doubleArrayOf(x / n * 360.0 - 180.0, Math.toDegrees(atan(sinh(PI * (1 - 2 * y / n)))))
    }

    // ------------------------------------------------------------------ imagery
    private class Mosaic(val bmp: Bitmap, val z: Int, val originX: Double, val originY: Double,
                         val seedX: Double, val seedY: Double)

    private const val MAX_CACHE_BYTES = 300L * 1024 * 1024
    private fun cacheRoot(ctx: Context) = File(ctx.filesDir, "imagery-cache")

    /** Tiles are cached on the phone (per imagery source), so an area that was outlined once works offline afterwards. */
    private suspend fun fetchTile(ctx: Context, template: String, z: Int, x: Int, y: Int): Bitmap? = withContext(Dispatchers.IO) {
        val f = File(cacheRoot(ctx), "${template.hashCode().toUInt().toString(16)}/$z/$x/$y.tile")
        if (f.isFile) {
            val hit = BitmapFactory.decodeFile(f.absolutePath)
            if (hit != null) { f.setLastModified(System.currentTimeMillis()); return@withContext hit }
            f.delete()
        }
        val url = template.replace("{z}", "$z").replace("{x}", "$x").replace("{y}", "$y")
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", "org.example.test-maplibre-demo/1.0")
        c.connectTimeout = 8000; c.readTimeout = 8000
        try {
            if (c.responseCode != 200) return@withContext null
            val bytes = c.inputStream.use { it.readBytes() }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
            runCatching {
                f.parentFile?.mkdirs()
                val tmp = File(f.path + ".tmp"); tmp.writeBytes(bytes); f.delete(); tmp.renameTo(f)
            }
            bmp
        } catch (e: Exception) { null } finally { c.disconnect() }
    }

    /** Keeps the tile cache under [MAX_CACHE_BYTES] by deleting the least recently used tiles. */
    private fun pruneCache(ctx: Context) {
        val files = cacheRoot(ctx).walkTopDown().filter { it.isFile }.toList()
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            total -= f.length(); f.delete()
            if (total <= MAX_CACHE_BYTES * 8 / 10) break
        }
    }

    private suspend fun fetchMosaic(ctx: Context, lat: Double, lon: Double): Mosaic? {
        val template = imageryTemplate(ctx)
        for (z in ZOOMS_TRIED.split(",").map { it.toInt() }) {
            val (px, py) = worldPx(lat, lon, z)
            val cx = floor(px / TILE).toInt(); val cy = floor(py / TILE).toInt()
            val half = GRID / 2
            val tiles = coroutineScope {
                (0 until GRID * GRID).map { i ->
                    async { fetchTile(ctx, template, z, cx - half + i % GRID, cy - half + i / GRID) }
                }.awaitAll()
            }
            if (tiles.any { it == null }) continue
            val size = TILE * GRID
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            tiles.forEachIndexed { i, t ->
                val x = (i % GRID) * TILE; val y = (i / GRID) * TILE
                canvas.drawBitmap(t!!, null, Rect(x, y, x + TILE, y + TILE), null) // also handles 512 px "@2x" tiles
                t.recycle()
            }
            val ox = (cx - half) * TILE.toDouble(); val oy = (cy - half) * TILE.toDouble()
            return Mosaic(bmp, z, ox, oy, px - ox, py - oy)
        }
        return null
    }

    // ------------------------------------------------------------------ segmentation (SAM, ONNX Runtime)
    private val lock = Mutex()
    private var env: OrtEnvironment? = null
    private var encoder: OrtSession? = null
    private var decoder: OrtSession? = null

    private fun sessions(ctx: Context): Pair<OrtSession, OrtSession> {
        val e = env ?: OrtEnvironment.getEnvironment().also { env = it }
        val enc = encoder ?: e.createSession(find(ctx, "sam_encoder.onnx")!!.absolutePath, OrtSession.SessionOptions()).also { encoder = it }
        val dec = decoder ?: e.createSession(find(ctx, "sam_decoder.onnx")!!.absolutePath, OrtSession.SessionOptions()).also { decoder = it }
        return Pair(enc, dec)
    }

    /** Mask (true = building) of the object under ([sx],[sy]) in the mosaic bitmap. The mosaic is square. */
    @Suppress("UNCHECKED_CAST")
    private fun segment(ctx: Context, mosaic: Bitmap, sx: Double, sy: Double): Array<BooleanArray> {
        val (enc, dec) = sessions(ctx)
        val e = env!!
        val side = mosaic.width
        // SAM preprocessing: square mosaic -> 1024 px, ImageNet-style mean/std, CHW
        val scaled = Bitmap.createScaledBitmap(mosaic, MODEL_PX, MODEL_PX, true)
        val px = IntArray(MODEL_PX * MODEL_PX)
        scaled.getPixels(px, 0, MODEL_PX, 0, 0, MODEL_PX, MODEL_PX)
        if (scaled !== mosaic) scaled.recycle()
        val plane = MODEL_PX * MODEL_PX
        val data = FloatArray(3 * plane)
        for (i in px.indices) {
            val c = px[i]
            data[i] = (((c shr 16) and 255) - 123.675f) / 58.395f
            data[plane + i] = (((c shr 8) and 255) - 116.28f) / 57.12f
            data[2 * plane + i] = ((c and 255) - 103.53f) / 57.375f
        }
        val k = MODEL_PX.toFloat() / side
        val toClose = ArrayList<OnnxTensor>()
        try {
            val img = OnnxTensor.createTensor(e, FloatBuffer.wrap(data), longArrayOf(1, 3, MODEL_PX.toLong(), MODEL_PX.toLong()))
            toClose += img
            return enc.run(mapOf(enc.inputNames.first() to img)).use { eo ->
                val emb = eo[0] as OnnxTensor
                val dn = dec.inputNames
                val feeds = HashMap<String, OnnxTensor>()
                feeds[if ("image_embeddings" in dn) "image_embeddings" else dn.first()] = emb
                fun put(name: String, t: OnnxTensor) { toClose += t; if (name in dn) feeds[name] = t else t.close() }
                // one positive click + the padding point SAM's decoder expects when no box is given
                put("point_coords", OnnxTensor.createTensor(e, FloatBuffer.wrap(floatArrayOf((sx * k).toFloat(), (sy * k).toFloat(), 0f, 0f)), longArrayOf(1, 2, 2)))
                put("point_labels", OnnxTensor.createTensor(e, FloatBuffer.wrap(floatArrayOf(1f, -1f)), longArrayOf(1, 2)))
                put("mask_input", OnnxTensor.createTensor(e, FloatBuffer.wrap(FloatArray(256 * 256)), longArrayOf(1, 1, 256, 256)))
                put("has_mask_input", OnnxTensor.createTensor(e, FloatBuffer.wrap(floatArrayOf(0f)), longArrayOf(1)))
                put("orig_im_size", OnnxTensor.createTensor(e, FloatBuffer.wrap(floatArrayOf(side.toFloat(), side.toFloat())), longArrayOf(2)))
                dec.run(feeds).use { dr ->
                    val masks = (dr[0].value as Array<Array<Array<FloatArray>>>)[0] // [N][H][W] logits
                    var best = 0
                    if (dr.size() > 1) {
                        val iou = (dr[1].value as Array<FloatArray>)[0]
                        for (i in iou.indices) if (iou[i] > iou[best]) best = i
                    }
                    val m = masks[best]
                    Array(m.size) { y -> BooleanArray(m[y].size) { x -> m[y][x] > 0f } }
                }
            }
        } finally { toClose.forEach { runCatching { it.close() } } }
    }

    // ------------------------------------------------------------------ mask -> polygon
    /** The 4-connected region of [mask] containing the seed (or the nearest mask pixel within a few px). */
    private fun component(mask: Array<BooleanArray>, sx: Int, sy: Int): Array<BooleanArray>? {
        val h = mask.size; val w = mask[0].size
        var seedX = -1; var seedY = -1
        search@ for (r in 0..MAX_SEED_SEARCH_PX) {
            for (dy in -r..r) for (dx in -r..r) {
                if (maxOf(abs(dx), abs(dy)) != r) continue
                val x = sx + dx; val y = sy + dy
                if (x in 0 until w && y in 0 until h && mask[y][x]) { seedX = x; seedY = y; break@search }
            }
        }
        if (seedX < 0) return null
        val comp = Array(h) { BooleanArray(w) }
        val stack = ArrayDeque<Int>()
        stack.add(seedY * w + seedX); comp[seedY][seedX] = true
        while (stack.isNotEmpty()) {
            val p = stack.removeLast(); val x = p % w; val y = p / w
            for (d in 0 until 4) {
                val nx = x + intArrayOf(1, 0, -1, 0)[d]; val ny = y + intArrayOf(0, 1, 0, -1)[d]
                if (nx in 0 until w && ny in 0 until h && mask[ny][nx] && !comp[ny][nx]) { comp[ny][nx] = true; stack.add(ny * w + nx) }
            }
        }
        return comp
    }

    /** Outer outline as pixel-corner vertices (only where the direction changes), walking the pixel edges with the region on the right. */
    private fun trace(comp: Array<BooleanArray>): List<DoubleArray> {
        val h = comp.size; val w = comp[0].size
        fun inside(x: Int, y: Int) = x in 0 until w && y in 0 until h && comp[y][x]
        var sx = -1; var sy = -1
        loop@ for (y in 0 until h) for (x in 0 until w) if (comp[y][x]) { sx = x; sy = y; break@loop }
        if (sx < 0) return emptyList()
        val dxs = intArrayOf(1, 0, -1, 0); val dys = intArrayOf(0, 1, 0, -1)
        val lox = intArrayOf(0, 0, -1, -1); val loy = intArrayOf(-1, 0, 0, -1) // pixel ahead-left of a corner, per heading E,S,W,N
        val rox = intArrayOf(0, -1, -1, 0); val roy = intArrayOf(0, 0, -1, -1) // pixel ahead-right
        var cx = sx; var cy = sy; var d = 0
        val out = ArrayList<DoubleArray>(); out.add(doubleArrayOf(cx.toDouble(), cy.toDouble()))
        var guard = 4L * w * h
        while (guard-- > 0) {
            cx += dxs[d]; cy += dys[d]
            val l = inside(cx + lox[d], cy + loy[d]); val r = inside(cx + rox[d], cy + roy[d])
            val nd = if (l) (d + 3) % 4 else if (r) d else (d + 1) % 4
            if (nd != d) out.add(doubleArrayOf(cx.toDouble(), cy.toDouble()))
            d = nd
            if (cx == sx && cy == sy && d == 0) break
        }
        if (out.size > 1 && out.last()[0] == out[0][0] && out.last()[1] == out[0][1]) out.removeAt(out.size - 1)
        return out
    }

    private fun distToLine(p: DoubleArray, a: DoubleArray, b: DoubleArray): Double {
        val dx = b[0] - a[0]; val dy = b[1] - a[1]; val l = hypot(dx, dy)
        return if (l == 0.0) hypot(p[0] - a[0], p[1] - a[1]) else abs((p[0] - a[0]) * dy - (p[1] - a[1]) * dx) / l
    }

    /** Douglas-Peucker on a closed ring: split at the vertex farthest from vertex 0, simplify both halves. */
    private fun simplify(pts: List<DoubleArray>, eps: Double): List<DoubleArray> {
        val n = pts.size
        if (n < 4) return pts
        fun seg(a: Int, b: Int): List<DoubleArray> {
            if (b <= a + 1) return listOf(pts[a % n])
            var best = -1.0; var bi = -1
            for (i in a + 1 until b) {
                val dd = distToLine(pts[i % n], pts[a % n], pts[b % n])
                if (dd > best) { best = dd; bi = i }
            }
            return if (best > eps) seg(a, bi) + seg(bi, b) else listOf(pts[a % n])
        }
        var far = 0; var fd = -1.0
        for (i in 1 until n) { val dd = hypot(pts[i][0] - pts[0][0], pts[i][1] - pts[0][1]); if (dd > fd) { fd = dd; far = i } }
        return seg(0, far) + seg(far, n)
    }

    /** Snap edges that are within ~20 degrees of the building's own axes to those axes; corners = intersections of neighbouring edge lines. */
    private fun regularize(p: List<DoubleArray>): List<DoubleArray> {
        val n = p.size
        if (n < 4) return p
        var sx = 0.0; var sy = 0.0
        for (i in 0 until n) {
            val a = p[i]; val b = p[(i + 1) % n]
            val l = hypot(b[0] - a[0], b[1] - a[1]); val ang = atan2(b[1] - a[1], b[0] - a[0])
            sx += l * cos(4 * ang); sy += l * sin(4 * ang)   // length-weighted dominant angle, modulo 90 degrees
        }
        val theta = atan2(sy, sx) / 4
        val lines = Array(n) { i ->
            val a = p[i]; val b = p[(i + 1) % n]
            val dx = b[0] - a[0]; val dy = b[1] - a[1]
            val rel = atan2(dy, dx) - theta
            val k = (rel / (PI / 2)).roundToInt()
            val res = rel - k * PI / 2
            val ux: Double; val uy: Double
            if (abs(res) < SNAP_RAD) { ux = cos(theta + k * PI / 2); uy = sin(theta + k * PI / 2) }
            else { val l = hypot(dx, dy).let { if (it == 0.0) 1.0 else it }; ux = dx / l; uy = dy / l }
            doubleArrayOf((a[0] + b[0]) / 2, (a[1] + b[1]) / 2, ux, uy) // point on the line + direction
        }
        return List(n) { i ->
            val m1 = lines[(i - 1 + n) % n]; val m2 = lines[i]
            val cr = m1[2] * m2[3] - m1[3] * m2[2]
            if (abs(cr) < 1e-3) return@List p[i]
            val t = ((m2[0] - m1[0]) * m2[3] - (m2[1] - m1[1]) * m2[2]) / cr
            val x = m1[0] + t * m1[2]; val y = m1[1] + t * m1[3]
            if (hypot(x - p[i][0], y - p[i][1]) <= 6.0) doubleArrayOf(x, y) else p[i]
        }
    }

    private fun areaPx(r: List<DoubleArray>): Double {
        var s = 0.0
        for (i in r.indices) { val a = r[i]; val b = r[(i + 1) % r.size]; s += a[0] * b[1] - b[0] * a[1] }
        return abs(s) / 2
    }

    // ------------------------------------------------------------------ public API
    /** Detects the building outline under ([lat],[lon]). Slow (network + a few seconds of inference): call from a coroutine. */
    suspend fun detect(ctx: Context, lat: Double, lon: Double): Outcome {
        if (!ready(ctx)) return Outcome.Fail(SETUP_HINT)
        val mosaic = runCatching { fetchMosaic(ctx, lat, lon) }.getOrNull()
            ?: return Outcome.Fail("Couldn't load aerial imagery here (offline, or no imagery at this spot).")
        withContext(Dispatchers.IO) { runCatching { pruneCache(ctx) } }
        return try {
            val mask = lock.withLock { withContext(Dispatchers.Default) { segment(ctx, mosaic.bmp, mosaic.seedX, mosaic.seedY) } }
            withContext(Dispatchers.Default) { toOutcome(mask, mosaic, lat) }
        } catch (t: Throwable) {
            Outcome.Fail("Outline detection failed: ${t.message ?: t.javaClass.simpleName}")
        } finally { mosaic.bmp.recycle() }
    }

    private fun toOutcome(mask: Array<BooleanArray>, m: Mosaic, lat: Double): Outcome {
        val comp = component(mask, m.seedX.toInt(), m.seedY.toInt()) ?: return Outcome.Fail("No building found under this pin.")
        val h = comp.size; val w = comp[0].size
        for (x in 0 until w) if (comp[0][x] || comp[h - 1][x]) return Outcome.Fail("The shape runs off the imagery: probably not a single building.")
        for (y in 0 until h) if (comp[y][0] || comp[y][w - 1]) return Outcome.Fail("The shape runs off the imagery: probably not a single building.")
        val ring = regularize(simplify(trace(comp), SIMPLIFY_PX))
        if (ring.size < 3) return Outcome.Fail("Couldn't trace an outline here.")
        val mPerPx = 156543.03392 * cos(Math.toRadians(lat)) / 2.0.pow(m.z)
        val area = areaPx(ring) * mPerPx * mPerPx
        if (area < MIN_AREA_M2) return Outcome.Fail("The detected shape is too small to be a building.")
        if (area > MAX_AREA_M2) return Outcome.Fail("The detected shape is too large to be one building.")
        return Outcome.Ok(ring.map { lonLat(m.originX + it[0], m.originY + it[1], m.z) })
    }

    // ------------------------------------------------------------------ storage + geometry helpers
    fun encode(ring: List<DoubleArray>): String =
        ring.joinToString(";") { String.format(Locale.US, "%.6f,%.6f", it[0], it[1]) }

    fun decode(s: String): List<DoubleArray> = if (s.isBlank()) emptyList() else runCatching {
        s.split(";").map { v -> v.split(",").let { doubleArrayOf(it[0].toDouble(), it[1].toDouble()) } }
    }.getOrDefault(emptyList())

    private fun ringContains(r: List<DoubleArray>, lat: Double, lon: Double): Boolean {
        if (r.size < 3) return false
        var inside = false
        var j = r.size - 1
        for (i in r.indices) {
            val xi = r[i][0]; val yi = r[i][1]; val xj = r[j][0]; val yj = r[j][1]
            if ((yi > lat) != (yj > lat) && lon < (xj - xi) * (lat - yi) / (yj - yi) + xi) inside = !inside
            j = i
        }
        return inside
    }

    /** Ray casting; used to tell whether a moved pin is still on its building. */
    fun contains(outline: String, lat: Double, lon: Double) = ringContains(decode(outline), lat, lon)

    // ------------------------------------------------------------------ existing building data (no model needed)
    class Existing(val ring: List<DoubleArray>, val src: String) // src: "osm" | "overture" | "basemap"

    /**
     * The building polygon the map already has under a point: OSM detail overlay first (full geometry), then the
     * Overture "suggested" buildings, then the basemap's own building layer (its tiles can cut a building at a tile edge).
     * Reads what is rendered, so the point must be on screen; call on the main thread. Null when there is nothing there.
     */
    fun existingAt(map: MapLibreMap, lat: Double, lon: Double, viewW: Int, viewH: Int): Existing? {
        val st = map.style ?: return null
        val pt = map.projection.toScreenLocation(LatLng(lat, lon))
        if (pt.x < 0 || pt.y < 0 || pt.x > viewW || pt.y > viewH) return null
        val basemap = st.layers.filterIsInstance<FillExtrusionLayer>().filter { it.id.contains("building") }.map { it.id to "basemap" }
        for ((id, src) in listOf("osm-footprint-fill" to "osm", "suggested-fill" to "overture") + basemap) {
            if (st.getLayer(id) == null) continue
            for (f in map.queryRenderedFeatures(pt, id)) {
                val ring = ringAround(f.geometry(), lat, lon) ?: continue
                return Existing(ring, src)
            }
        }
        return null
    }

    private fun ringAround(g: org.maplibre.geojson.Geometry?, lat: Double, lon: Double): List<DoubleArray>? {
        val polys: List<Polygon> = when (g) { is Polygon -> listOf(g); is MultiPolygon -> g.polygons(); else -> return null }
        val rings = polys.mapNotNull { p ->
            p.outer()?.coordinates()?.map { doubleArrayOf(it.longitude(), it.latitude()) }
        }.map { r -> if (r.size > 1 && r.first()[0] == r.last()[0] && r.first()[1] == r.last()[1]) r.dropLast(1) else r }
            .filter { it.size >= 3 }
        return rings.firstOrNull { ringContains(it, lat, lon) } ?: rings.firstOrNull()
    }

    // ------------------------------------------------------------------ map layers (always visible)
    private const val SOURCE = "pin-footprint-source"
    private const val FILL = "pin-footprint-fill"
    private const val LINE = "pin-footprint-line"

    /** Call after the pin symbol layers exist (Detail.addLayers): the outline sits just under the pins. */
    fun addLayers(style: Style) {
        if (style.getSource(SOURCE) == null)
            style.addSource(GeoJsonSource(SOURCE, FeatureCollection.fromFeatures(emptyList<Feature>())))
        fun put(l: org.maplibre.android.style.layers.Layer) {
            if (style.getLayer(l.id) != null) return
            if (style.getLayer(PinSymbols.LAYER) != null) style.addLayerBelow(l, PinSymbols.LAYER) else style.addLayer(l)
        }
        put(FillLayer(FILL, SOURCE).withProperties(fillColor(AColor.parseColor("#12b886")), fillOpacity(0.22f)))
        put(LineLayer(LINE, SOURCE).withProperties(
            lineColor(AColor.parseColor("#0b7a5a")),
            lineWidth(Expression.interpolate(Expression.linear(), Expression.zoom(),
                Expression.stop(14, 1.2f), Expression.stop(20, 3.5f))),
            lineJoin(Property.LINE_JOIN_ROUND)))
    }

    fun render(style: Style, pins: List<Pin>) {
        val feats = pins.mapNotNull { p ->
            val ring = decode(p.outline)
            if (ring.size < 3) return@mapNotNull null
            val pts = (ring + listOf(ring.first())).map { Point.fromLngLat(it[0], it[1]) }
            Feature.fromGeometry(Polygon.fromLngLats(listOf(pts))).also { it.addStringProperty("pid", "drop:${p.id}") }
        }
        style.getSourceAs<GeoJsonSource>(SOURCE)?.setGeoJson(FeatureCollection.fromFeatures(feats))
    }
}
