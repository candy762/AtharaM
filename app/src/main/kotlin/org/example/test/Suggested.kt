package org.example.test

import android.content.Context
import android.graphics.Color as AColor
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.VectorSource
import java.io.File
import java.io.IOException

/**
 * "Suggested buildings": footprints that Overture lists (Microsoft / Google / Esri detections) but OpenStreetMap
 * does not have yet. The tiles are built in CI by scripts/build_missing_buildings.py into
 * assets/map/data/missing-buildings.pmtiles. Native MapLibre reads PMTiles from a real file, so the asset is
 * copied once to filesDir/suggested/ (again whenever its size changes, e.g. a new CI build).
 *
 * Tile properties: src (dataset), score 0..1 (detector confidence + 0.15 per extra dataset), n (datasets), conf, h, floors.
 * No data in the APK -> no layer, nothing else changes.
 */
object Suggested {
    private const val ASSET = "map/data/missing-buildings.pmtiles"
    private const val SOURCE = "suggested-source"
    private const val SOURCE_LAYER = "missing_buildings"
    private const val FILL = "suggested-fill"
    private const val LINE = "suggested-line"
    private const val MIN_ZOOM = 15f

    /** Area the shipped tiles cover [west, south, east, north], from missing-buildings.meta.json; null = unknown. */
    @Volatile private var coverage: DoubleArray? = null

    /** True when ([lat],[lon]) lies inside the shipped tiles' area. Unknown coverage counts as not covered. */
    fun covers(lat: Double, lon: Double): Boolean =
        coverage?.let { lon >= it[0] && lat >= it[1] && lon <= it[2] && lat <= it[3] } ?: false

    private fun readCoverage(ctx: Context) {
        coverage = try {
            val j = org.json.JSONObject(ctx.assets.open("map/data/missing-buildings.meta.json").bufferedReader().use { it.readText() })
            j.getJSONArray("bbox").let { a -> DoubleArray(4) { a.getDouble(it) } }
        } catch (e: Exception) { null }
    }

    /** Call off the main thread. Returns the extracted file, or null when the APK ships no data. */
    fun prepare(ctx: Context): File? {
        readCoverage(ctx)
        val size = try { ctx.assets.openFd(ASSET).use { it.length } } catch (e: IOException) { return null }
        val dir = File(ctx.filesDir, "suggested").apply { mkdirs() }
        val dest = File(dir, "missing-buildings.pmtiles")
        if (dest.isFile && dest.length() == size) return dest
        return try {
            val tmp = File(dir, "missing-buildings.tmp")
            ctx.assets.open(ASSET).use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (dest.exists()) dest.delete()
            if (tmp.renameTo(dest)) dest else null
        } catch (e: IOException) { null }
    }

    /** Id of the suggested building at this point ("" if none), so a business can be linked to it. */
    fun buildingAt(map: MapLibreMap, latLng: LatLng): String {
        val st = map.style ?: return ""
        if (st.getLayer(FILL) == null) return ""
        val f = map.queryRenderedFeatures(map.projection.toScreenLocation(latLng), FILL).firstOrNull() ?: return ""
        return f.getStringProperty("id") ?: ""
    }

    fun addLayers(style: org.maplibre.android.maps.Style, file: File?) {
        if (file == null) return
        if (style.getSource(SOURCE) == null)
            style.addSource(VectorSource(SOURCE, "pmtiles://file://${file.absolutePath}"))

        fun c(hex: String) = Expression.color(AColor.parseColor(hex))
        val byDataset = Expression.match(
            Expression.get("src"), c("#6741d9"),
            Expression.stop("Google Open Buildings", c("#0c8599")),
            Expression.stop("Microsoft ML Buildings", c("#9c36b5")),
            Expression.stop("Esri Community Maps", c("#c2255c")),
        )
        // fainter when fewer datasets agree or the detector was unsure
        val opacity = Expression.interpolate(
            Expression.linear(),
            Expression.toNumber(Expression.coalesce(Expression.get("score"), Expression.literal(0.5f))),
            Expression.stop(0.3f, 0.10f), Expression.stop(1.0f, 0.35f),
        )
        val below = style.layers.firstOrNull { it is FillExtrusionLayer && it.id.contains("building") }?.id
        fun put(l: org.maplibre.android.style.layers.Layer) {
            if (style.getLayer(l.id) != null) return
            l.minZoom = MIN_ZOOM
            if (below != null) style.addLayerBelow(l, below) else style.addLayer(l)
        }
        put(FillLayer(FILL, SOURCE).withSourceLayer(SOURCE_LAYER).withProperties(
            fillColor(byDataset), fillOpacity(opacity)))
        put(LineLayer(LINE, SOURCE).withSourceLayer(SOURCE_LAYER).withProperties(
            lineColor(byDataset), lineJoin(Property.LINE_JOIN_ROUND), lineDasharray(arrayOf(2f, 1.5f)),
            lineWidth(Expression.interpolate(Expression.linear(), Expression.zoom(),
                Expression.stop(15, 0.6f), Expression.stop(20, 2.5f)))))
    }
}
