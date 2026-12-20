package org.example.test

import android.graphics.Color as AColor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.VectorSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.tan

/**
 * 3D map pins for the native screen.
 *
 * Native MapLibre cannot draw glTF models, so the pin is built the way the rest of this screen builds
 * 3D (see Infra / the dropped pins): as fill-extrusions. The silhouette comes from the supplied pin image:
 * its outline was measured and is stacked as thin discs (a lathe), tip on the ground, with a flat top and a
 * white centre disc standing in for the hole in the image. Real depth against the 3D buildings, correct
 * under tilt and rotation, tinted per category.
 */
object Pin3D {
    // Outline measured from the pin image, in units of the head radius R. HEIGHT[i] is the height above the tip.
    private val HEIGHT = doubleArrayOf(
        0.0, 0.109, 0.219, 0.328, 0.438, 0.547, 0.656, 0.766, 0.875, 0.984, 1.094, 1.198,
        1.307, 1.417, 1.526, 1.635, 1.745, 1.854, 1.964, 2.073, 2.182, 2.286, 2.396,
    )
    private val RADIUS = doubleArrayOf(
        0.021, 0.151, 0.255, 0.359, 0.448, 0.536, 0.615, 0.688, 0.755, 0.812, 0.865, 0.911,
        0.948, 0.974, 0.990, 1.000, 0.995, 0.979, 0.953, 0.911, 0.854, 0.781, 0.677,
    )
    private const val BODY_COLOR = "#E3E8EC" // light pin body; only the ring around the centre changes colour
    private const val RING_RADIUS = 0.68     // coloured frame (body top radius is ~0.68 R)
    private const val CENTER_RADIUS = 0.34   // white centre (the hole in the image is ~0.56 R)
    private const val LAYER_H = 0.10
    private const val SIDES = 14

    private fun circle(lat: Double, lon: Double, rM: Double): Polygon {
        val dLat = rM / 111_320.0
        val dLon = rM / (111_320.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.01))
        val ring = ArrayList<Point>(SIDES + 1)
        for (k in 0 until SIDES) {
            val a = 2 * PI * k / SIDES
            ring.add(Point.fromLngLat(lon + dLon * cos(a), lat + dLat * sin(a)))
        }
        ring.add(ring[0])
        return Polygon.fromLngLats(listOf(ring))
    }

    private fun part(lat: Double, lon: Double, r: Double, base: Double, top: Double, color: String, id: String): Feature =
        Feature.fromGeometry(circle(lat, lon, r)).also {
            it.addStringProperty("color", color)
            it.addNumberProperty("base", base)
            it.addNumberProperty("top", top)
            it.addStringProperty("pid", id)
        }

    /** Adds one pin standing on (lat, lon); [rM] is the head radius in metres, [ringColor] frames the white centre. */
    fun add(out: MutableList<Feature>, lat: Double, lon: Double, rM: Double, ringColor: String, id: String) {
        val n = HEIGHT.size
        for (i in 0 until n - 1) {
            val r = max(0.05, (RADIUS[i] + RADIUS[i + 1]) / 2) * rM
            // top overshoots a little into the next disc, so no two faces are coplanar (no z-fighting)
            out.add(part(lat, lon, r, HEIGHT[i] * rM, (HEIGHT[i + 1] + 0.03) * rM, BODY_COLOR, id))
        }
        val topH = HEIGHT[n - 1] * rM
        out.add(part(lat, lon, RING_RADIUS * rM, topH, topH + LAYER_H * rM, ringColor, id))
        out.add(part(lat, lon, CENTER_RADIUS * rM, topH + LAYER_H * rM, topH + 2 * LAYER_H * rM, "#FFFFFF", id))
    }

    const val SOURCE = "pins3d-source"
    const val LAYER = "pins3d-layer"

    fun addLayer(style: Style) {
        if (style.getSource(SOURCE) == null)
            style.addSource(GeoJsonSource(SOURCE, FeatureCollection.fromFeatures(emptyList<Feature>())))
        if (style.getLayer(LAYER) != null) return
        style.addLayer(
            FillExtrusionLayer(LAYER, SOURCE).withProperties(
                fillExtrusionColor(Expression.toColor(Expression.get("color"))),
                fillExtrusionBase(Expression.get("base")),
                fillExtrusionHeight(Expression.get("top")),
                fillExtrusionOpacity(1f),
            )
        )
    }
}

/**
 * Live OSM detail (Overpass) + 3D pins for basemap POIs, entrances and parking points.
 * Flat layers (footprints, paths, parking areas) from zoom 16; pins from zoom 15 (POIs) / 16 (OSM points).
 */
object Detail {
    private const val DETAIL_SOURCE = "osm-detail-source"
    private const val MIN_ZOOM_POI = 15.0
    private const val MIN_ZOOM_OSM = 16.0
    private const val TILE_Z = 16
    private const val MAX_FEATURES = 30_000
    private const val RETRY_MS = 20_000L
    private const val MAX_POI_PINS = 140
    private val ENDPOINTS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
    )

    private data class PinSpec(val key: String, val lat: Double, val lon: Double, val cat: String,
                               val name: String = "", val scale: Float = 1f, val prio: Float = 50f)

    // ---- state (touched on the main thread only)
    private var job: Job? = null
    private var dirty = false
    private var latestZoom = 16.0
    private var epIdx = 0
    private var poiPins: List<PinSpec> = emptyList()
    private var userPins: List<PinSpec> = emptyList()
    private var transitPins: List<PinSpec> = emptyList()
    private val osmPins = LinkedHashMap<String, PinSpec>()
    private val osmFlat = LinkedHashMap<String, Feature>()
    private val tileState = HashMap<String, Long>() // key -> 0 = done, else time of last failure
    private var detailVersion = 0
    private var pushedDetailVersion = -1
    private var pushedStyle: Style? = null
    private var pushedPinsKey = ""

    /** The full OSM footprint feature for a key shown in the overlay (property "fkey"), or null if it was evicted. */
    fun osmFootprint(key: String): Feature? = osmFlat[key]

    // ---------------------------------------------------------------- style
    fun addLayers(style: Style) {
        // 1. the style's own POI layers keep their collision/zoom rules; they just show the category pins
        PoiPins.restyle(style) // (PinSymbols.add registers the pin images below)

        // 2. flat detail layers, under the building extrusions
        if (style.getSource(DETAIL_SOURCE) == null)
            style.addSource(GeoJsonSource(DETAIL_SOURCE, FeatureCollection.fromFeatures(emptyList<Feature>())))
        val below = style.layers.firstOrNull { it is org.maplibre.android.style.layers.FillExtrusionLayer && it.id.contains("building") }?.id
        fun put(l: org.maplibre.android.style.layers.Layer) {
            if (style.getLayer(l.id) != null) return
            l.minZoom = MIN_ZOOM_OSM.toFloat()
            if (below != null) style.addLayerBelow(l, below) else style.addLayer(l)
        }
        fun kind(k: String) = Expression.eq(Expression.get("kind"), Expression.literal(k))
        val isSteps = Expression.eq(Expression.get("highway"), Expression.literal("steps"))
        fun zw(a: Float, b: Float) = Expression.interpolate(
            Expression.linear(), Expression.zoom(), Expression.stop(16, a), Expression.stop(20, b))

        put(FillLayer("osm-parking-fill", DETAIL_SOURCE).withProperties(
            fillColor(AColor.parseColor("#4c6ef5")), fillOpacity(0.30f)).also { it.setFilter(kind("parking")) })
        put(LineLayer("osm-parking-line", DETAIL_SOURCE).withProperties(
            lineColor(AColor.parseColor("#364fc7")), lineWidth(zw(1f, 2.5f))).also { it.setFilter(kind("parking")) })
        put(FillLayer("osm-footprint-fill", DETAIL_SOURCE).withProperties(
            fillColor(AColor.parseColor("#f08c00")), fillOpacity(0.16f)).also { it.setFilter(kind("building")) })
        put(LineLayer("osm-footprint-line", DETAIL_SOURCE).withProperties(
            lineColor(AColor.parseColor("#e8590c")), lineWidth(zw(1.2f, 3f)),
            lineJoin(Property.LINE_JOIN_ROUND)).also { it.setFilter(kind("building")) })
        put(LineLayer("osm-path-casing", DETAIL_SOURCE).withProperties(
            lineColor(AColor.WHITE), lineOpacity(0.9f), lineWidth(zw(3f, 8f)),
            lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND)).also { it.setFilter(kind("path")) })
        put(LineLayer("osm-path", DETAIL_SOURCE).withProperties(
            lineColor(AColor.parseColor("#e03131")), lineWidth(zw(1.5f, 4f)),
            lineDasharray(arrayOf(2f, 1.4f))).also {
            it.setFilter(Expression.all(kind("path"), Expression.not(isSteps))) })
        put(LineLayer("osm-steps", DETAIL_SOURCE).withProperties(
            lineColor(AColor.parseColor("#862e9c")), lineWidth(zw(2f, 5f)),
            lineDasharray(arrayOf(0.6f, 0.6f))).also {
            it.setFilter(Expression.all(kind("path"), isSteps)) })

        // 3. image pins (shaded 3D look, category glyph) on top of everything
        PinSymbols.add(style)
        PinAnim.add(style)                 // select overlay for the image pins
        PoiFilter.onStyleLoaded(style)     // re-applies the picked category pills after a style (re)load
        pushedStyle = null // force data to be pushed into the (new) sources on the next refresh
    }

    /** Pins the user dropped (long-press). Drawn with the same 3D style, red frame; ids are "drop:<id>". */
    fun setUserPins(pins: List<Pin>) {
        userPins = pins.map { PinSpec("drop:${it.id}", it.lat, it.lon, "drop", it.title, 1.15f, 0f) }
    }

    /** Jeepney / tricycle / UV / terminal pins (see Transit). Pid is "transit:<osm id>"; prio 5 = never thinned out for POIs. */
    fun setTransitPins(list: List<Transit.Terminal>) {
        transitPins = list.map { PinSpec("transit:${it.id}", it.lat, it.lon, it.type.cat, it.name, 1.15f, 5f) }
    }

    // ---------------------------------------------------------------- refresh loop
    /** Cheap to call often: runs at most one refresh at a time and re-runs once if asked again meanwhile. */
    fun request(scope: CoroutineScope, map: MapLibreMap, zoom: Double) {
        latestZoom = zoom
        if (job?.isActive == true) { dirty = true; return }
        job = scope.launch {
            do { dirty = false; runCatching { runOnce(map) } } while (dirty)
        }
    }

    private suspend fun runOnce(map: MapLibreMap) {
        val style = map.style ?: return
        val z = latestZoom
        poiPins = emptyList() // place pins now come from the style's own POI layers (see PoiPins)
        push(style, z)

        if (z < MIN_ZOOM_OSM) return
        val c = map.cameraPosition.target ?: return
        val (cx, cy) = tileOf(c.longitude, c.latitude)
        val now = System.currentTimeMillis()
        val wanted = ArrayList<Pair<Int, Int>>()
        for (dx in -1..1) for (dy in -1..1) {
            val key = "$TILE_Z/${cx + dx}/${cy + dy}"
            val st = tileState[key]
            if (st == 0L || (st != null && now - st < RETRY_MS)) continue
            wanted.add(Pair(cx + dx, cy + dy))
        }
        wanted.sortBy { abs(it.first - cx) + abs(it.second - cy) }
        for ((tx, ty) in wanted) {
            val key = "$TILE_Z/$tx/$ty"
            val parsed = withContext(Dispatchers.IO) { runCatching { fetchTile(tx, ty) }.getOrNull() }
            if (parsed == null) { tileState[key] = System.currentTimeMillis(); continue }
            tileState[key] = 0L
            for (f in parsed.flat) osmFlat[f.first] = f.second
            for (p in parsed.pins) osmPins[p.key] = p
            detailVersion++
            if (osmFlat.size + osmPins.size > MAX_FEATURES) { osmFlat.clear(); osmPins.clear(); tileState.clear() }
            push(style, latestZoom)
            if (dirty) return // the camera moved again: restart with the new view
            delay(50)
        }
    }

    private fun push(style: Style, zoom: Double) {
        if (pushedStyle !== style || pushedDetailVersion != detailVersion) {
            style.getSourceAs<GeoJsonSource>(DETAIL_SOURCE)
                ?.setGeoJson(FeatureCollection.fromFeatures(osmFlat.values.toList()))
            pushedDetailVersion = detailVersion
        }
        val all = ArrayList<PinSpec>(poiPins)
        all.addAll(userPins)
        all.addAll(transitPins)
        if (zoom >= 18.0) all.addAll(osmPins.values) // entrances / parking points only when close
        val key = "${all.size}:${all.sumOf { (it.key + it.name).hashCode().toLong() }}"
        if (pushedStyle !== style || key != pushedPinsKey) {
            val out = ArrayList<Feature>(all.size)
            for (p in all) out.add(Feature.fromGeometry(Point.fromLngLat(p.lon, p.lat)).also {
                it.addStringProperty("cat", p.cat)
                it.addStringProperty("name", p.name)
                it.addStringProperty("color", PinCats.COLOR[p.cat] ?: PinCats.DEFAULT)
                it.addStringProperty("pid", p.key)
                it.addNumberProperty("sc", p.scale)
                it.addNumberProperty("prio", p.prio) // lower = placed first when pins crowd each other
            })
            style.getSourceAs<GeoJsonSource>(PinSymbols.SOURCE)?.setGeoJson(FeatureCollection.fromFeatures(out))
            pushedPinsKey = key
        }
        pushedStyle = style
    }

    // ---------------------------------------------------------------- basemap POIs -> pins
    private fun poiCat(cls: String, sub: String): String {
        val k = "$cls $sub"
        fun has(vararg w: String) = w.any { k.contains(it) }
        return when {
            has("parking") -> "parking"
            has("lodging", "hotel", "hostel", "motel", "guest_house") -> "lodging"
            has("restaurant", "fast_food", "cafe", "food", "bakery", "ice_cream") -> "food"
            has("bar", "pub", "beer", "alcohol", "nightclub", "cocktail") -> "bar"
            has("shop", "grocery", "mall", "store", "market", "clothing", "jewel", "florist", "books") -> "shop"
            has("park", "playground", "garden", "pitch", "sport", "stadium", "swim", "golf", "fitness") -> "park"
            has("hospital", "pharmacy", "doctor", "dentist", "clinic", "veterin") -> "health"
            has("bus", "rail", "subway", "tram", "ferry", "station", "airport", "aerialway") -> "transit"
            has("school", "college", "university", "library", "kindergarten") -> "school"
            has("bank", "atm", "post", "townhall", "police", "fire", "court", "government") -> "civic"
            else -> "other"
        }
    }

    /** How many place pins may exist at a zoom: only the most important when zoomed out, all of them up close. */
    private fun poiLimit(zoom: Double) = when {
        zoom < 16.0 -> 12
        zoom < 17.0 -> 22
        zoom < 18.0 -> 36
        zoom < 19.0 -> 70
        else -> MAX_POI_PINS
    }

    private fun queryPoiPins(map: MapLibreMap, style: Style): List<PinSpec> {
        val src = style.layers.filterIsInstance<FillExtrusionLayer>()
            .firstOrNull { it.id.contains("building") }?.sourceId ?: "openmaptiles"
        val vs = style.getSourceAs<VectorSource>(src) ?: return emptyList()
        val feats = runCatching { vs.querySourceFeatures(arrayOf("poi"), null) }.getOrNull() ?: return emptyList()
        val b = map.projection.visibleRegion.latLngBounds
        val pad = 0.0005
        val c = map.cameraPosition.target ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<Pair<Double, PinSpec>>()
        for (f in feats) {
            val g = f.geometry() as? Point ?: continue
            val lat = g.latitude(); val lon = g.longitude()
            if (lat !in (b.latitudeSouth - pad)..(b.latitudeNorth + pad)) continue
            if (lon !in (b.longitudeWest - pad)..(b.longitudeEast + pad)) continue
            val cls = f.getStringProperty("class") ?: ""
            val sub = f.getStringProperty("subclass") ?: ""
            val name = f.getStringProperty("name") ?: ""
            val key = "poi:%.5f:%.5f:%s".format(lat, lon, name)
            if (!seen.add(key)) continue // the same POI comes back once per tile that contains it
            val d = (lat - c.latitude) * (lat - c.latitude) + (lon - c.longitude) * (lon - c.longitude)
            val rank = f.getNumberProperty("rank")?.toFloat() ?: 50f // OpenMapTiles: lower = more important
            // most important first; distance to the screen centre only breaks ties
            out.add(Pair((10f + rank) + d * 1000.0, PinSpec(key, lat, lon, poiCat(cls, sub), name, 1f, 10f + rank)))
        }
        return out.sortedBy { it.first }.take(poiLimit(latestZoom)).map { it.second }
    }

    // ---------------------------------------------------------------- Overpass
    private class Parsed(val flat: List<Pair<String, Feature>>, val pins: List<PinSpec>)

    private fun tileOf(lon: Double, lat: Double): Pair<Int, Int> {
        val n = 2.0.pow(TILE_Z)
        val s = sin(Math.toRadians(lat))
        return Pair(floor((lon + 180) / 360 * n).toInt(), floor((0.5 - ln((1 + s) / (1 - s)) / (4 * PI)) * n).toInt())
    }

    private fun tileBBox(x: Int, y: Int): DoubleArray { // south, west, north, east
        val n = 2.0.pow(TILE_Z)
        fun lon(k: Int) = k / n * 360 - 180
        fun lat(k: Int) = Math.toDegrees(atan(sinh(PI * (1 - 2 * k / n))))
        return doubleArrayOf(lat(y + 1), lon(x), lat(y), lon(x + 1))
    }

    private fun query(bb: DoubleArray): String {
        val b = "(%.6f,%.6f,%.6f,%.6f)".format(java.util.Locale.US, bb[0], bb[1], bb[2], bb[3])
        return "[out:json][timeout:25];(" +
            "way[\"building\"]$b;relation[\"building\"][\"type\"=\"multipolygon\"]$b;" +
            "node[\"entrance\"]$b;node[\"barrier\"=\"entrance\"]$b;node[\"amenity\"=\"parking_entrance\"]$b;" +
            "way[\"highway\"~\"^(footway|path|pedestrian|steps|corridor|living_street|track)$\"]$b;" +
            "way[\"amenity\"=\"parking\"]$b;relation[\"amenity\"=\"parking\"][\"type\"=\"multipolygon\"]$b;" +
            "node[\"amenity\"=\"parking\"]$b;" +
            ");out geom;"
    }

    private fun fetchTile(tx: Int, ty: Int): Parsed {
        val body = "data=" + URLEncoder.encode(query(tileBBox(tx, ty)), "UTF-8")
        var last: Exception = IllegalStateException("no endpoint")
        for (a in 0 until ENDPOINTS.size * 2) {
            val ep = (epIdx + a) % ENDPOINTS.size
            val c = URL(ENDPOINTS[ep]).openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"; c.doOutput = true
                c.connectTimeout = 10_000; c.readTimeout = 30_000
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                c.setRequestProperty("User-Agent", "org.example.test-maplibre-demo/1.0")
                c.outputStream.use { it.write(body.toByteArray()) }
                val code = c.responseCode
                if (code == 429 || code >= 500) { last = IllegalStateException("Overpass HTTP $code"); Thread.sleep(700L * (a + 1)); continue }
                if (code != 200) throw IllegalStateException("Overpass HTTP $code")
                val json = JSONObject(c.inputStream.bufferedReader().readText())
                epIdx = ep
                return parse(json.getJSONArray("elements"))
            } catch (e: Exception) { last = e } finally { c.disconnect() }
        }
        throw last
    }

    private fun parse(elements: JSONArray): Parsed {
        val flat = ArrayList<Pair<String, Feature>>()
        val pins = ArrayList<PinSpec>()
        for (i in 0 until elements.length()) {
            val el = elements.getJSONObject(i)
            val type = el.getString("type")
            val id = type.substring(0, 1) + el.getLong("id")
            val tags = el.optJSONObject("tags") ?: JSONObject()
            if (type == "node") {
                val lat = el.getDouble("lat"); val lon = el.getDouble("lon")
                val ent = tags.optString("entrance", "")
                when {
                    ent.isNotEmpty() || tags.optString("barrier") == "entrance" ->
                        pins.add(PinSpec(id, lat, lon, entranceCat(ent.ifEmpty { "yes" }), "", 0.7f, 200f))
                    tags.optString("amenity") == "parking_entrance" ->
                        pins.add(PinSpec(id, lat, lon, "entrance_parking", "", 0.7f, 200f))
                    tags.optString("amenity") == "parking" ->
                        pins.add(PinSpec(id, lat, lon, "parking", tags.optString("name", ""), 0.8f, 150f))
                }
                continue
            }
            val kind = when {
                tags.has("building") -> "building"
                tags.optString("amenity") == "parking" -> "parking"
                else -> "path"
            }
            fun withProps(f: Feature, key: String): Feature = f.also {
                it.addStringProperty("kind", kind)
                it.addStringProperty("highway", tags.optString("highway", ""))
                it.addStringProperty("fkey", key)                          // key into osmFlat (used by the footprint editor)
                it.addStringProperty("name", tags.optString("name", ""))
                it.addStringProperty("levels", tags.optString("building:levels", ""))
            }
            if (type == "way") {
                val g = el.optJSONArray("geometry") ?: continue
                val pts = ring(g)
                if (kind == "path") {
                    if (pts.size >= 2) flat.add(Pair("$id#0", withProps(Feature.fromGeometry(LineString.fromLngLats(pts)), "$id#0")))
                } else if (isClosed(pts)) {
                    flat.add(Pair("$id#0", withProps(Feature.fromGeometry(Polygon.fromLngLats(listOf(pts))), "$id#0")))
                }
            } else if (type == "relation") {
                val members = el.optJSONArray("members") ?: continue
                val outers = ArrayList<List<Point>>(); val inners = ArrayList<List<Point>>()
                for (m in 0 until members.length()) {
                    val mem = members.getJSONObject(m)
                    if (mem.optString("type") != "way") continue
                    val g = mem.optJSONArray("geometry") ?: continue
                    if (mem.optString("role") == "inner") inners.add(ring(g)) else outers.add(ring(g))
                }
                val outerRings = stitch(outers); val innerRings = stitch(inners)
                outerRings.forEachIndexed { idx, o ->
                    val holes = innerRings.filter { inRing(it[0], o) }
                    flat.add(Pair("$id#$idx", withProps(Feature.fromGeometry(Polygon.fromLngLats(listOf(o) + holes)), "$id#$idx")))
                }
            }
        }
        return Parsed(flat, pins)
    }

    private fun entranceCat(v: String) =
        if (v == "main" || v == "service" || v == "emergency" || v == "exit") "entrance_$v" else "entrance_yes"

    private fun ring(g: JSONArray): List<Point> =
        (0 until g.length()).map { val p = g.getJSONObject(it); Point.fromLngLat(p.getDouble("lon"), p.getDouble("lat")) }

    private fun same(a: Point, b: Point) = a.longitude() == b.longitude() && a.latitude() == b.latitude()
    private fun isClosed(r: List<Point>) = r.size > 3 && same(r.first(), r.last())

    private fun stitch(ways: List<List<Point>>): List<List<Point>> {
        val open = ways.map { it.toMutableList() }.toMutableList()
        val rings = ArrayList<List<Point>>()
        while (open.isNotEmpty()) {
            var cur: MutableList<Point> = open.removeAt(open.size - 1)
            while (!isClosed(cur)) {
                val end = cur.last()
                var i = open.indexOfFirst { same(it.first(), end) }
                var rev = false
                if (i < 0) { i = open.indexOfFirst { same(it.last(), end) }; rev = i >= 0 }
                if (i < 0) break
                val nx = open.removeAt(i)
                if (rev) nx.reverse()
                cur = (cur + nx.drop(1)).toMutableList()
            }
            if (isClosed(cur)) rings.add(cur)
        }
        return rings
    }

    private fun inRing(pt: Point, ring: List<Point>): Boolean {
        var c = false
        var j = ring.size - 1
        for (i in ring.indices) {
            val xi = ring[i].longitude(); val yi = ring[i].latitude()
            val xj = ring[j].longitude(); val yj = ring[j].latitude()
            if ((yi > pt.latitude()) != (yj > pt.latitude()) &&
                pt.longitude() < (xj - xi) * (pt.latitude() - yi) / (yj - yi) + xi) c = !c
            j = i
        }
        return c
    }
}
