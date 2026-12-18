package org.example.test

import android.graphics.Color
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import kotlin.math.PI
import kotlin.math.sin

/**
 * Select animation for the image pins: the tapped pin scales up slightly (spring overshoot, hinged at its tip so it
 * stays planted on its spot) while a blue highlight ring fades in, and stays that way until it is tapped again or
 * the empty map is tapped. Frames are pre-rendered per selection and swapped on a one-feature overlay layer, so the
 * map keeps full control of placement. Taps do nothing else for now.
 */
object PinAnim {
    private const val SRC = "pinsel-source"
    private const val LAYER = "pinsel-layer"
    private const val FRAMES = 12
    private const val FRAME_MS = 22L

    private var job: Job? = null
    private var gen = 0
    private var selectedPid: String? = null
    private var names: List<String> = emptyList()
    private var selFeature: Feature? = null

    /** Called from Detail.addLayers whenever a style (re)loads. */
    fun add(style: Style) {
        selectedPid = null; names = emptyList(); selFeature = null; savedFilters = emptyMap()
        if (style.getSource(SRC) == null)
            style.addSource(GeoJsonSource(SRC, FeatureCollection.fromFeatures(emptyList<Feature>())))
        if (style.getLayer(LAYER) == null)
            style.addLayer(PinSymbols.makeLayer(LAYER, SRC, Expression.get("img"), PinSymbols.font(style)))
    }

    /** Layer ids a tap should hit: our pins, the selected overlay, and the style's own place (POI) pins. */
    fun tapLayers(style: Style): Array<String> =
        (listOf(PinSymbols.LAYER, PinSymbols.LAYER_FULL, LAYER) + PoiPins.layers(style).map { it.id }).toTypedArray()

    /** A tapped feature from any pin layer -> the common pin shape (pid, cat, name, color, sc). Null if it isn't a pin. */
    fun normalize(f: Feature?): Feature? {
        f ?: return null
        if (f.getStringProperty("pid") != null) return f
        val cls = f.getStringProperty("class") ?: return null       // a place (POI) pin of the basemap
        val g = f.geometry() as? Point ?: return null
        val name = f.getStringProperty("name") ?: ""
        val cat = PoiPins.cat(cls)
        val id = f.id()
        return Feature.fromGeometry(Point.fromLngLat(g.longitude(), g.latitude())).also {
            it.addStringProperty("pid", "poi:" + (id ?: name))
            it.addStringProperty("cat", cat)
            it.addStringProperty("name", name)
            it.addStringProperty("color", PinCats.COLOR[cat] ?: PinCats.DEFAULT)
            it.addNumberProperty("sc", 1f)
            if (id != null) it.addStringProperty("poiid", id) else it.addStringProperty("poiname", name)
        }
    }

    /** [f] is the tapped pin feature, or null for a tap on empty map. */
    fun onTap(scope: CoroutineScope, map: MapLibreMap, tapped: Feature?) {
        val style = map.style ?: return
        val f = normalize(tapped)
        val pid = f?.getStringProperty("pid")
        if (pid != null && pid == selectedPid) { job?.cancel(); job = scope.launch { release(style) }; return }
        if (pid == null && selectedPid == null) return
        job?.cancel()
        job = scope.launch {
            if (selectedPid != null) release(style)
            if (f != null && pid != null) select(style, f, pid)
        }
    }

    private fun easeOutBack(t: Float): Float {
        val c1 = 1.70158f; val c3 = c1 + 1f; val u = t - 1f
        return 1f + c3 * u * u * u + c1 * u * u
    }

    // the style's own place pins are hidden one at a time while their selected copy is shown
    private var savedFilters: Map<String, Expression?> = emptyMap()

    private fun hideBasemapPin(style: Style, f: Feature) {
        val hide = f.getStringProperty("poiid")?.let { Expression.neq(Expression.toString(Expression.id()), Expression.literal(it)) }
            ?: f.getStringProperty("poiname")?.let { Expression.neq(Expression.get("name"), Expression.literal(it)) }
            ?: return
        val layers = PoiPins.layers(style)
        savedFilters = layers.associate { it.id to it.filter }
        for (l in layers) { val o = l.filter; l.setFilter(if (o != null) Expression.all(o, hide) else hide) }
    }

    private fun restoreBasemapPins(style: Style) {
        for (l in PoiPins.layers(style)) if (savedFilters.containsKey(l.id)) l.setFilter(savedFilters[l.id] ?: Expression.literal(true))
        savedFilters = emptyMap()
    }

    private fun mainLayers(style: Style) =
        listOf(PinSymbols.LAYER, PinSymbols.LAYER_FULL).mapNotNull { style.getLayer(it) as? SymbolLayer }

    private fun show(style: Style, base: Feature, img: String) {
        val g = base.geometry() as? Point ?: return
        val f = Feature.fromGeometry(Point.fromLngLat(g.longitude(), g.latitude()))
        for (k in listOf("name", "color", "pid")) f.addStringProperty(k, base.getStringProperty(k) ?: "")
        f.addNumberProperty("sc", base.getNumberProperty("sc") ?: 1f)
        f.addStringProperty("img", img)
        style.getSourceAs<GeoJsonSource>(SRC)?.setGeoJson(f)
    }

    private suspend fun select(style: Style, f: Feature, pid: String) {
        val cat = f.getStringProperty("cat") ?: "other"
        val color = Color.parseColor(PinCats.COLOR[cat] ?: PinCats.DEFAULT)
        val g = ++gen
        val frames = withContext(Dispatchers.Default) {
            (0 until FRAMES).map { i ->   // scale-up with a small spring overshoot; the ring fades in alongside
                PinImages.makeSelected(color, PinCats.glyph(cat), easeOutBack(i / (FRAMES - 1f)))
            }
        }
        val list = frames.mapIndexed { i, b -> "pinsel-$g-$i".also { n -> style.addImage(n, b) } }
        names = list; selFeature = f; selectedPid = pid
        mainLayers(style).forEach { it.setFilter(Expression.neq(Expression.get("pid"), Expression.literal(pid))) }
        hideBasemapPin(style, f)
        for (n in list) { show(style, f, n); delay(FRAME_MS) }
        // the last frame stays on screen until the pin is tapped again or the empty map is tapped
    }

    private suspend fun release(style: Style) {
        val f = selFeature
        if (f != null) for (n in names.reversed()) { show(style, f, n); delay(FRAME_MS - 6) }
        style.getSourceAs<GeoJsonSource>(SRC)?.setGeoJson(FeatureCollection.fromFeatures(emptyList<Feature>()))
        mainLayers(style).forEach { it.setFilter(Expression.literal(true)) }
        restoreBasemapPins(style)
        names.forEach { runCatching { style.removeImage(it) } }
        names = emptyList(); selFeature = null; selectedPid = null
    }
}
