package org.example.test

import android.content.Context
import android.graphics.Color as AColor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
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
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/**
 * Public-transport terminals of the Philippines (jeepney, tricycle, UV Express, other terminals).
 *
 *  - Terminals come live from OpenStreetMap (Overpass), per z14 tile around the camera.
 *  - Each terminal's lot is SHADED on the map in a colour per vehicle type. If OSM only has a point,
 *    a small approximate lot is drawn instead (lighter shading).
 *  - Each terminal gets a PIN (same 3D pin pipeline as the rest of the app, see Detail.setTransitPins).
 *  - Tapping a pin loads the route relations that pass the terminal (OSM `type=route`, route=share_taxi|bus|minibus)
 *    and draws them as route lines. Tricycles have no fixed routes in the Philippines (they serve a franchise
 *    zone), so for them a dashed service-zone circle is drawn instead.
 */
object Transit {
    enum class Type(val cat: String, val label: String, val color: String) {
        JEEPNEY("jeepney", "Jeepney terminal", "#F59F00"),
        TRICYCLE("tricycle", "Tricycle terminal", "#12B886"),
        UV("uv", "UV Express terminal", "#7950F2"),
        TERMINAL("terminal", "Public transport terminal", "#E64980"),
    }

    class Terminal(
        val id: String, val name: String, val type: Type,
        val lat: Double, val lon: Double,
        val lot: List<Point>,          // closed ring
        val approx: Boolean,           // true when OSM only had a point
        val operator: String,
    )

    class Route(
        val key: String, val ref: String, val name: String, val from: String, val to: String,
        val color: String, val lines: List<List<Point>>, val stops: List<Point>,
    )

    // ---- tuning
    private const val TILE_Z = 14
    private const val MIN_ZOOM_FETCH = 14.0
    private const val RETRY_MS = 20_000L
    private const val POINT_LOT_RADIUS_M = 22.0      // lot drawn around terminals mapped only as a point
    private const val ROUTE_SEARCH_RADIUS_M = 120    // routes that have a stop / road within this of the terminal
    private const val TRICYCLE_ZONE_RADIUS_M = 1000.0
    private const val MAX_ROUTES = 14
    private val ROUTE_COLORS = listOf(
        "#E03131", "#1971C2", "#2F9E44", "#AE3EC9", "#F76707", "#0C8599",
        "#C2255C", "#5F3DC4", "#66A80F", "#D9480F", "#1098AD", "#9C36B5",
    )
    private val ENDPOINTS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
    )

    // ---- layer / source ids
    private const val LOTS_SRC = "transit-lots-source"
    private const val ROUTE_SRC = "transit-route-source"
    private const val LOT_FILL = "transit-lot-fill"
    private const val LOT_LINE = "transit-lot-line"
    private const val LOT_SEL = "transit-lot-selected"
    private const val ZONE_FILL = "transit-zone-fill"
    private const val ZONE_LINE = "transit-zone-line"
    private const val ROUTE_CASING = "transit-route-casing"
    private const val ROUTE_LINE = "transit-route-line"
    private const val ROUTE_STOPS = "transit-route-stops"

    // ---- state (main thread only)
    private val terminals = LinkedHashMap<String, Terminal>()
    private val tileState = HashMap<String, Long>() // 0 = done, else time of last failure
    private var pushedStyle: Style? = null
    private var pushedCount = -1
    private var epIdx = 0
    private var routeJob: Job? = null
    private var activeRoutes: List<Route> = emptyList()

    fun all(): List<Terminal> = terminals.values.toList()
    fun byId(id: String): Terminal? = terminals[id]

    // =====================================================================================  style
    /** Call AFTER Detail.addLayers / Infra.addLayer / ensureBuildingGround so the ordering below is right. */
    fun addLayers(style: Style) {
        pushedStyle = null
        if (style.getSource(LOTS_SRC) == null)
            style.addSource(GeoJsonSource(LOTS_SRC, FeatureCollection.fromFeatures(emptyList<Feature>())))
        if (style.getSource(ROUTE_SRC) == null)
            style.addSource(GeoJsonSource(ROUTE_SRC, FeatureCollection.fromFeatures(emptyList<Feature>())))

        fun kind(k: String) = Expression.eq(Expression.get("kind"), Expression.literal(k))
        fun zw(a: Float, b: Float) = Expression.interpolate(
            Expression.linear(), Expression.zoom(), Expression.stop(14, a), Expression.stop(20, b))
        val color = Expression.toColor(Expression.get("color"))

        // Lots are flat, so (like the OSM footprints) they sit UNDER the building extrusions.
        val below = style.layers.firstOrNull { it is FillExtrusionLayer && it.id.contains("building") }?.id
        fun putFlat(l: org.maplibre.android.style.layers.Layer) {
            if (style.getLayer(l.id) != null) return
            l.minZoom = 14f
            if (below != null) style.addLayerBelow(l, below) else style.addLayer(l)
        }
        putFlat(FillLayer(LOT_FILL, LOTS_SRC).withProperties(
            fillColor(color),
            fillOpacity(Expression.switchCase(
                Expression.eq(Expression.get("approx"), Expression.literal(true)),
                Expression.literal(0.38f), Expression.literal(0.62f))),
        ))
        putFlat(LineLayer(LOT_LINE, LOTS_SRC).withProperties(
            lineColor(color), lineWidth(zw(1.6f, 3.2f)), lineOpacity(1f),
            lineJoin(Property.LINE_JOIN_ROUND),
        ))
        putFlat(LineLayer(LOT_SEL, LOTS_SRC).withProperties(
            lineColor(AColor.WHITE), lineWidth(zw(4f, 8f)), lineJoin(Property.LINE_JOIN_ROUND),
        ).also { it.setFilter(Expression.eq(Expression.get("tid"), Expression.literal(""))) })

        // Route overlays sit ABOVE the 3D road slabs (so they stay visible) but under the pins.
        val abovePins = PinSymbols.LAYER
        fun putTop(l: org.maplibre.android.style.layers.Layer) {
            if (style.getLayer(l.id) != null) return
            if (style.getLayer(abovePins) != null) style.addLayerBelow(l, abovePins) else style.addLayer(l)
        }
        putTop(FillLayer(ZONE_FILL, ROUTE_SRC).withProperties(
            fillColor(color), fillOpacity(0.14f),
        ).also { it.setFilter(kind("zone")) })
        putTop(LineLayer(ZONE_LINE, ROUTE_SRC).withProperties(
            lineColor(color), lineWidth(2.5f), lineDasharray(arrayOf(2f, 2f)),
        ).also { it.setFilter(kind("zone")) })
        val dim = Expression.switchCase(
            Expression.eq(Expression.get("dim"), Expression.literal(true)),
            Expression.literal(0.22f), Expression.literal(1f))
        putTop(LineLayer(ROUTE_CASING, ROUTE_SRC).withProperties(
            lineColor(AColor.WHITE), lineWidth(zw(6f, 11f)), lineOpacity(dim),
            lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND),
        ).also { it.setFilter(kind("route")) })
        putTop(LineLayer(ROUTE_LINE, ROUTE_SRC).withProperties(
            lineColor(color), lineWidth(zw(3.4f, 7f)), lineOpacity(dim),
            lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND),
        ).also { it.setFilter(kind("route")) })
        putTop(CircleLayer(ROUTE_STOPS, ROUTE_SRC).withProperties(
            circleColor(AColor.WHITE), circleRadius(zw(2.5f, 5f)),
            circleStrokeColor(color), circleStrokeWidth(2f), circleOpacity(dim), circleStrokeOpacity(dim),
        ).also { it.minZoom = 15f; it.setFilter(kind("stop")) })
    }

    /** Pushes the shaded lots into the map when terminals or the style changed. Cheap otherwise. */
    fun pushLots(style: Style) {
        if (pushedStyle === style && pushedCount == terminals.size) return
        val fs = ArrayList<Feature>(terminals.size)
        for (t in terminals.values) {
            fs.add(Feature.fromGeometry(Polygon.fromLngLats(listOf(t.lot))).also {
                it.addStringProperty("tid", t.id)
                it.addStringProperty("color", t.type.color)
                it.addBooleanProperty("approx", t.approx)
            })
        }
        style.getSourceAs<GeoJsonSource>(LOTS_SRC)?.setGeoJson(FeatureCollection.fromFeatures(fs))
        pushedStyle = style; pushedCount = terminals.size
    }

    // =====================================================================================  terminals
    private var job: Job? = null
    private var dirty = false

    // ---- bundled data (assets/map/transit/transit_ph.json, made by tools/fetch_ph_transit.py)
    private val bundled = HashMap<String, List<Route>>() // terminal id -> its routes, grouped and coloured
    var hasBundle = false; private set
    private const val BUNDLE_ASSET = "map/transit/transit_ph.json"

    private class Bundle(val terminals: List<Terminal>, val routes: Map<String, List<Route>>)

    /** Loads the bundled file if the app ships one. Returns true when terminals are now available offline. */
    suspend fun loadBundle(context: Context): Boolean {
        if (hasBundle) return true
        val b = withContext(Dispatchers.IO) { runCatching { parseBundle(context) }.getOrNull() } ?: return false
        for (t in b.terminals) terminals[t.id] = t
        bundled.putAll(b.routes)
        hasBundle = terminals.isNotEmpty()
        pushedCount = -1
        return hasBundle
    }

    private fun pairs(a: JSONArray): List<Point> =
        (0 until a.length()).map { val p = a.getJSONArray(it); Point.fromLngLat(p.getDouble(0), p.getDouble(1)) }

    private fun parseBundle(context: Context): Bundle? {
        val text = try { context.assets.open(BUNDLE_ASSET).bufferedReader().use { it.readText() } }
            catch (e: java.io.IOException) { return null }
        val root = JSONObject(text)
        class Raw(val ref: String, val name: String, val from: String, val to: String, val lines: List<List<Point>>, val stops: List<Point>)
        val raw = HashMap<String, Raw>()
        val rs = root.optJSONArray("routes") ?: JSONArray()
        for (i in 0 until rs.length()) {
            val o = rs.getJSONObject(i)
            val ls = o.getJSONArray("lines"); val st = o.optJSONArray("stops") ?: JSONArray()
            raw[o.getString("id")] = Raw(o.optString("ref"), o.optString("name"), o.optString("from"), o.optString("to"),
                (0 until ls.length()).map { pairs(ls.getJSONArray(it)) }, pairs(st))
        }
        val terms = ArrayList<Terminal>(); val routes = HashMap<String, List<Route>>()
        val ts = root.getJSONArray("terminals")
        for (i in 0 until ts.length()) {
            val o = ts.getJSONObject(i)
            val type = Type.values().firstOrNull { it.cat == o.optString("type") } ?: Type.TERMINAL
            val lat = o.getDouble("lat"); val lon = o.getDouble("lon")
            val lotArr = o.optJSONArray("lot")
            val name = o.optString("name").ifBlank { type.label }
            val id = o.getString("id")
            terms.add(Terminal(id, name, type, lat, lon,
                if (lotArr != null) pairs(lotArr) else circle(lat, lon, POINT_LOT_RADIUS_M, 20),
                lotArr == null, o.optString("operator")))
            // both directions / variants of one ref become one chip
            val ids = o.optJSONArray("routes") ?: continue
            val groups = LinkedHashMap<String, MutableList<Raw>>()
            for (k in 0 until ids.length()) {
                val r = raw[ids.getString(k)] ?: continue
                groups.getOrPut(r.ref.ifBlank { r.name }.ifBlank { ids.getString(k) }) { ArrayList() }.add(r)
            }
            routes[id] = groups.entries.mapIndexed { idx, (key, rs2) ->
                Route(key, rs2.first().ref, rs2.firstNotNullOfOrNull { it.name.ifBlank { null } } ?: "",
                    rs2.firstNotNullOfOrNull { it.from.ifBlank { null } } ?: "",
                    rs2.firstNotNullOfOrNull { it.to.ifBlank { null } } ?: "",
                    ROUTE_COLORS[idx % ROUTE_COLORS.size], rs2.flatMap { it.lines }, rs2.flatMap { it.stops })
            }
        }
        return Bundle(terms, routes)
    }

    /**
     * Loads terminals around the camera in its own job, so camera moves never cancel a download
     * (they just ask for one more pass). Lots and pins are pushed after every tile that arrives.
     */
    fun request(scope: CoroutineScope, map: MapLibreMap, ui: TransitUi) {
        if (job?.isActive == true) { dirty = true; return }
        job = scope.launch {
            do {
                dirty = false
                try { runOnce(scope, map, ui) } catch (e: CancellationException) { throw e } catch (ignored: Exception) {}
            } while (dirty)
        }
    }

    private suspend fun runOnce(scope: CoroutineScope, map: MapLibreMap, ui: TransitUi) {
        val style = map.style ?: return
        pushLots(style)                       // re-fills the lots after a style reload
        Detail.setTransitPins(all())
        val z = map.cameraPosition.zoom
        if (z < MIN_ZOOM_FETCH) { ui.status = "Zoom in to see jeepney & tricycle terminals"; return }
        if (hasBundle) { // offline data: nothing to download
            Detail.request(scope, map, z)
            val bb = map.projection.visibleRegion.latLngBounds
            val n = terminals.values.count { bb.contains(LatLng(it.lat, it.lon)) }
            ui.status = if (n > 0) "$n terminal${if (n == 1) "" else "s"} in view" else "No terminals in the bundled data here"
            return
        }
        val c = map.cameraPosition.target ?: return
        val (cx, cy) = tileOf(c.longitude, c.latitude)
        val now = System.currentTimeMillis()
        val wanted = ArrayList<Pair<Int, Int>>()
        for (dx in -1..1) for (dy in -1..1) {
            val st = tileState["$TILE_Z/${cx + dx}/${cy + dy}"]
            if (st == 0L || (st != null && now - st < RETRY_MS)) continue
            wanted.add(Pair(cx + dx, cy + dy))
        }
        wanted.sortBy { kotlin.math.abs(it.first - cx) + kotlin.math.abs(it.second - cy) } // centre tile first
        var failed = false
        if (wanted.isNotEmpty()) ui.status = "Looking for terminals…"
        for ((tx, ty) in wanted) {
            val key = "$TILE_Z/$tx/$ty"
            val res = withContext(Dispatchers.IO) { runCatching { fetchTerminals(tileBBox(tx, ty)) } }
            val list = res.getOrNull()
            if (list == null) { tileState[key] = System.currentTimeMillis(); failed = true; continue }
            tileState[key] = 0L
            for (term in list) terminals[term.id] = term
            pushLots(style)
            Detail.setTransitPins(all())
            Detail.request(scope, map, map.cameraPosition.zoom)
            if (dirty) return // camera moved: start over with the new view
        }
        val bounds = map.projection.visibleRegion.latLngBounds
        val n = terminals.values.count { bounds.contains(LatLng(it.lat, it.lon)) }
        ui.status = when {
            n > 0 -> "$n terminal${if (n == 1) "" else "s"} in view"
            failed -> "Couldn't load terminal data (check your connection)"
            else -> "No terminals are mapped in OpenStreetMap here"
        }
    }

    private fun terminalQuery(bb: DoubleArray): String {
        val b = "(%.6f,%.6f,%.6f,%.6f)".format(java.util.Locale.US, bb[0], bb[1], bb[2], bb[3])
        // anything whose NAME says jeepney / tricycle / UV / terminal, whatever amenity it carries
        // (buildings and airport terminals are excluded)
        val names = "tricycle|trike|TODA|jeep|PUJ|UV Express|UV Exp|terminal"
        return "[out:json][timeout:25];(" +
            "nwr[\"amenity\"=\"bus_station\"]$b;" +
            "nwr[\"public_transport\"=\"station\"][\"bus\"=\"yes\"]$b;" +
            "nwr[\"public_transport\"=\"station\"][\"share_taxi\"=\"yes\"]$b;" +
            "nwr[\"public_transport\"=\"station\"][\"minibus\"=\"yes\"]$b;" +
            "nwr[\"amenity\"=\"taxi\"]$b;" +
            "nwr[\"name\"~\"$names\",i][!\"building\"][!\"aeroway\"][!\"shop\"]$b;" +
            ");out geom;"
    }

    private fun classify(tags: JSONObject): Type {
        val text = listOf("name", "name:en", "operator", "description", "taxi", "vehicle", "network", "note")
            .joinToString(" ") { tags.optString(it, "") }.lowercase()
        return when {
            Regex("tricycle|trike|\\btoda\\b|pedicab|padyak").containsMatchIn(text) -> Type.TRICYCLE
            Regex("uv express|\\buv\\b|\\bfx\\b|\\bvan\\b").containsMatchIn(text) -> Type.UV
            Regex("jeep|\\bpuj\\b|\\bpuv\\b").containsMatchIn(text) -> Type.JEEPNEY
            // a bare amenity=taxi (no tricycle/jeep/UV wording) is shown as a generic terminal
            else -> Type.TERMINAL
        }
    }

    private fun fetchTerminals(bb: DoubleArray): List<Terminal> {
        val els = overpass(terminalQuery(bb)).getJSONArray("elements")
        val out = ArrayList<Terminal>()
        for (i in 0 until els.length()) {
            val el = els.getJSONObject(i)
            val tags = el.optJSONObject("tags") ?: JSONObject()
            val kind = el.getString("type")
            val id = kind.substring(0, 1) + el.getLong("id")
            var ring: List<Point>? = null
            val center: Point = when (kind) {
                "node" -> Point.fromLngLat(el.getDouble("lon"), el.getDouble("lat"))
                "way" -> {
                    val pts = el.optJSONArray("geometry")?.let { points(it) } ?: continue
                    if (pts.isEmpty()) continue
                    if (pts.size >= 4 && same(pts.first(), pts.last())) ring = pts
                    centroid(pts)
                }
                "relation" -> {
                    val mem = el.optJSONArray("members") ?: continue
                    val all = ArrayList<Point>()
                    for (m in 0 until mem.length()) {
                        val g = mem.getJSONObject(m).optJSONArray("geometry") ?: continue
                        val pts = points(g); all.addAll(pts)
                        if (ring == null && pts.size >= 4 && same(pts.first(), pts.last())) ring = pts
                    }
                    if (all.isEmpty()) continue
                    centroid(all)
                }
                else -> continue
            }
            out.add(build(id, tags, classify(tags), center, ring))
        }
        return out
    }

    private fun build(id: String, tags: JSONObject, type: Type, c: Point, ring: List<Point>?): Terminal {
        val name = tags.optString("name", "").ifBlank { tags.optString("name:en", "") }.ifBlank { type.label }
        val lot = ring ?: circle(c.latitude(), c.longitude(), POINT_LOT_RADIUS_M, 20)
        return Terminal(id, name, type, c.latitude(), c.longitude(), lot, ring == null,
            tags.optString("operator", ""))
    }

    // =====================================================================================  routes
    private fun routeQuery(t: Terminal): String {
        val around = "(around:$ROUTE_SEARCH_RADIUS_M,%.6f,%.6f)".format(java.util.Locale.US, t.lat, t.lon)
        val filt = "[\"type\"=\"route\"][\"route\"~\"^(share_taxi|bus|minibus|trolleybus)\$\"]"
        return "[out:json][timeout:25];(node$around;way$around;)->.near;" +
            "(rel(bn.near)$filt;rel(bw.near)$filt;);out geom;"
    }

    private fun fetchRoutes(t: Terminal): List<Route> {
        val els = overpass(routeQuery(t)).getJSONArray("elements")
        val grouped = LinkedHashMap<String, MutableList<JSONObject>>()
        for (i in 0 until els.length()) {
            val el = els.getJSONObject(i)
            if (el.getString("type") != "relation") continue
            val tags = el.optJSONObject("tags") ?: continue
            val key = tags.optString("ref", "").ifBlank { tags.optString("name", "") }.ifBlank { "r${el.getLong("id")}" }
            grouped.getOrPut(key) { ArrayList() }.add(el)
        }
        val routes = ArrayList<Route>()
        for ((key, rels) in grouped) {
            val lines = ArrayList<List<Point>>(); val stops = ArrayList<Point>()
            var name = ""; var from = ""; var to = ""; var ref = ""
            for (rel in rels) {
                val tags = rel.optJSONObject("tags") ?: JSONObject()
                if (name.isEmpty()) name = tags.optString("name", "")
                if (from.isEmpty()) from = tags.optString("from", "")
                if (to.isEmpty()) to = tags.optString("to", "")
                if (ref.isEmpty()) ref = tags.optString("ref", "")
                val mem = rel.optJSONArray("members") ?: continue
                for (m in 0 until mem.length()) {
                    val o = mem.getJSONObject(m)
                    when (o.optString("type")) {
                        "way" -> o.optJSONArray("geometry")?.let { g ->
                            val pts = points(g); if (pts.size >= 2) lines.add(pts) }
                        "node" -> if (o.has("lat") && o.optString("role").let { it.startsWith("stop") || it.startsWith("platform") })
                            stops.add(Point.fromLngLat(o.getDouble("lon"), o.getDouble("lat")))
                    }
                }
            }
            if (lines.isEmpty()) continue
            routes.add(Route(key, ref, name, from, to, ROUTE_COLORS[routes.size % ROUTE_COLORS.size], lines, stops))
            if (routes.size >= MAX_ROUTES) break
        }
        return routes
    }

    // =====================================================================================  selection
    /** A terminal pin was tapped: highlight its lot and show where its vehicles go. */
    fun select(scope: CoroutineScope, map: MapLibreMap, ui: TransitUi, id: String, padBottomPx: Int) {
        val t = terminals[id] ?: return
        val style = map.style ?: return
        routeJob?.cancel()
        ui.terminal = t; ui.routes = emptyList(); ui.focus = null; ui.error = null; ui.distM = null
        (style.getLayer(LOT_SEL) as? LineLayer)?.setFilter(Expression.eq(Expression.get("tid"), Expression.literal(t.id)))

        if (t.type == Type.TRICYCLE) { // no fixed routes: show the service zone
            ui.loading = false
            val zone = circle(t.lat, t.lon, TRICYCLE_ZONE_RADIUS_M, 64)
            val f = Feature.fromGeometry(Polygon.fromLngLats(listOf(zone))).also {
                it.addStringProperty("kind", "zone"); it.addStringProperty("color", t.type.color)
            }
            style.getSourceAs<GeoJsonSource>(ROUTE_SRC)?.setGeoJson(FeatureCollection.fromFeatures(listOf(f)))
            activeRoutes = emptyList()
            fit(map, zone.map { LatLng(it.latitude(), it.longitude()) }, padBottomPx)
            return
        }

        if (hasBundle) { // routes were exported with the terminals: instant, no network
            val routes = bundled[t.id] ?: emptyList()
            ui.loading = false; ui.routes = routes; activeRoutes = routes
            drawRoutes(map, routes, null)
            val pts = routes.flatMap { r -> r.lines.flatMap { it } }.map { LatLng(it.latitude(), it.longitude()) }
            if (pts.size >= 2) fit(map, pts + LatLng(t.lat, t.lon), padBottomPx)
            return
        }
        ui.loading = true
        style.getSourceAs<GeoJsonSource>(ROUTE_SRC)?.setGeoJson(FeatureCollection.fromFeatures(emptyList<Feature>()))
        routeJob = scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { fetchRoutes(t) } }
            res.onSuccess { routes ->
                ui.loading = false; ui.routes = routes; activeRoutes = routes
                drawRoutes(map, routes, null)
                val pts = routes.flatMap { r -> r.lines.flatMap { it } }.map { LatLng(it.latitude(), it.longitude()) }
                if (pts.size >= 2) fit(map, pts + LatLng(t.lat, t.lon), padBottomPx)
            }.onFailure {
                if (it is CancellationException) throw it
                ui.loading = false; ui.error = "Couldn't load routes. Check your connection and try again."
            }
        }
    }

    /**
     * Finds the terminal of one of [types] that is closest to the CENTRE OF THE SCREEN (the camera target, not the
     * user's GPS position), flies there and opens it like a pin tap. If a terminal is already open, that one is
     * skipped, so pressing again walks outwards to the next nearest. Returns false (and says why in the status label)
     * when nothing suitable is loaded.
     */
    fun nearest(scope: CoroutineScope, map: MapLibreMap, ui: TransitUi, types: Set<Type>, label: String, padBottomPx: Int): Boolean {
        val c = map.cameraPosition.target ?: return false
        val skip = ui.terminal?.id
        var best: Terminal? = null; var bestD = Double.MAX_VALUE
        for (t in terminals.values) {
            if (t.type !in types || t.id == skip) continue
            val d = distM(c.latitude, c.longitude, t.lat, t.lon)
            if (d < bestD) { bestD = d; best = t }
        }
        val t = best
        if (t == null) {
            ui.status = if (!hasBundle && map.cameraPosition.zoom < MIN_ZOOM_FETCH) "Zoom in to a town first, then try again"
                        else "No $label terminals found near this part of the map"
            return false
        }
        map.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(t.lat, t.lon), maxOf(map.cameraPosition.zoom, 16.5)), 700)
        select(scope, map, ui, t.id, padBottomPx)
        ui.distM = bestD.toInt()
        return true
    }

    private fun distM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dx = (lon2 - lon1) * 111_320.0 * cos(Math.toRadians((lat1 + lat2) / 2))
        val dy = (lat2 - lat1) * 110_574.0
        return kotlin.math.hypot(dx, dy)
    }

    /** Highlights one route (others dim). Pass null to show all equally. */
    fun focus(map: MapLibreMap, ui: TransitUi, key: String?) {
        ui.focus = key
        drawRoutes(map, activeRoutes, key)
    }

    fun zoomToRoutes(map: MapLibreMap, ui: TransitUi, padBottomPx: Int) {
        val t = ui.terminal ?: return
        val src = ui.routes.filter { ui.focus == null || it.key == ui.focus }
        val pts = src.flatMap { r -> r.lines.flatMap { it } }.map { LatLng(it.latitude(), it.longitude()) }
        if (pts.size >= 2) fit(map, pts + LatLng(t.lat, t.lon), padBottomPx)
        else if (t.type == Type.TRICYCLE) fit(map, circle(t.lat, t.lon, TRICYCLE_ZONE_RADIUS_M, 16).map { LatLng(it.latitude(), it.longitude()) }, padBottomPx)
    }

    fun clear(map: MapLibreMap, ui: TransitUi) {
        routeJob?.cancel(); activeRoutes = emptyList()
        ui.terminal = null; ui.routes = emptyList(); ui.focus = null; ui.loading = false; ui.error = null; ui.distM = null
        val style = map.style ?: return
        style.getSourceAs<GeoJsonSource>(ROUTE_SRC)?.setGeoJson(FeatureCollection.fromFeatures(emptyList<Feature>()))
        (style.getLayer(LOT_SEL) as? LineLayer)?.setFilter(Expression.eq(Expression.get("tid"), Expression.literal("")))
    }

    private fun drawRoutes(map: MapLibreMap, routes: List<Route>, focusKey: String?) {
        val style = map.style ?: return
        val fs = ArrayList<Feature>()
        for (r in routes) {
            val dim = focusKey != null && r.key != focusKey
            fun tag(f: Feature, kind: String) = f.also {
                it.addStringProperty("kind", kind); it.addStringProperty("color", r.color)
                it.addBooleanProperty("dim", dim)
            }
            for (l in r.lines) fs.add(tag(Feature.fromGeometry(LineString.fromLngLats(l)), "route"))
            for (s in r.stops) fs.add(tag(Feature.fromGeometry(s), "stop"))
        }
        style.getSourceAs<GeoJsonSource>(ROUTE_SRC)?.setGeoJson(FeatureCollection.fromFeatures(fs))
    }

    private fun fit(map: MapLibreMap, pts: List<LatLng>, padBottomPx: Int) {
        if (pts.size < 2) return
        val b = LatLngBounds.Builder().includes(pts).build()
        val side = 96; val top = 260 // px; top clears the search bar, bottom clears the info card
        map.animateCamera(CameraUpdateFactory.newLatLngBounds(b, side, top, side, padBottomPx), 900)
    }

    // =====================================================================================  helpers
    private fun overpass(query: String): JSONObject {
        val body = "data=" + URLEncoder.encode(query, "UTF-8")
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
                return json
            } catch (e: Exception) { last = e } finally { c.disconnect() }
        }
        throw last
    }

    private fun points(g: JSONArray): List<Point> =
        (0 until g.length()).mapNotNull {
            val p = g.optJSONObject(it) ?: return@mapNotNull null // relation members can hold null gaps
            Point.fromLngLat(p.getDouble("lon"), p.getDouble("lat"))
        }

    private fun same(a: Point, b: Point) = a.longitude() == b.longitude() && a.latitude() == b.latitude()

    private fun centroid(p: List<Point>): Point {
        var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE; var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
        for (q in p) { minX = minOf(minX, q.longitude()); maxX = maxOf(maxX, q.longitude()); minY = minOf(minY, q.latitude()); maxY = maxOf(maxY, q.latitude()) }
        return Point.fromLngLat((minX + maxX) / 2, (minY + maxY) / 2)
    }

    /** Closed ring approximating a circle of [rM] metres. */
    private fun circle(lat: Double, lon: Double, rM: Double, sides: Int): List<Point> {
        val dLat = rM / 111_320.0
        val dLon = rM / (111_320.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.01))
        val ring = ArrayList<Point>(sides + 1)
        for (k in 0 until sides) {
            val a = 2 * PI * k / sides
            ring.add(Point.fromLngLat(lon + dLon * cos(a), lat + dLat * sin(a)))
        }
        ring.add(ring[0])
        return ring
    }

    private fun tileOf(lon: Double, lat: Double): Pair<Int, Int> {
        val n = 2.0.pow(TILE_Z)
        val s = sin(Math.toRadians(lat))
        return Pair(floor((lon + 180) / 360 * n).toInt(), floor((0.5 - ln((1 + s) / (1 - s)) / (4 * PI)) * n).toInt())
    }

    private fun tileBBox(x: Int, y: Int): DoubleArray { // south, west, north, east
        val n = 2.0.pow(TILE_Z)
        fun lon(k: Int) = k / n * 360 - 180
        fun lat(k: Int) = Math.toDegrees(kotlin.math.atan(kotlin.math.sinh(PI * (1 - 2 * k / n))))
        return doubleArrayOf(lat(y + 1), lon(x), lat(y), lon(x + 1))
    }
}
