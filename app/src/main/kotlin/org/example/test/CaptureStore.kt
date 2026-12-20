package org.example.test

import android.content.Context
import android.graphics.RectF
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
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import java.io.File

/** What a captured shape is. [closed] shapes are polygons; paths are open lines. */
enum class CaptureKind(val label: String, val closed: Boolean, val color: String) {
    BUILDING("Building", true, "#ff7a3d"),
    PARKING("Parking", true, "#4c8bf5"),
    PATH("Path", false, "#1fa37a"),
    OTHER("Other", true, "#a855f7");

    companion object { fun of(s: String?) = entries.firstOrNull { it.name == s } ?: OTHER }
}

/**
 * One user-captured footprint or path. [pts] are {lat, lon} at ground level.
 * [accuracyM] is the mean estimated horizontal error of the corners (see CaptureGeo.cornerErrorM).
 */
data class Capture(
    val id: Long,
    val name: String,
    val kind: CaptureKind,
    val pts: List<DoubleArray>,
    val heightM: Double?,
    val heightErrM: Double?,
    val accuracyM: Double,
    val squared: Boolean,
    val createdAt: Long,
)

object CaptureStore {
    private const val FILE = "user_captures.json"

    fun load(ctx: Context): List<Capture> = runCatching {
        val f = File(ctx.filesDir, FILE)
        if (!f.exists()) return emptyList()
        val arr = JSONArray(f.readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val p = o.getJSONArray("pts")
            Capture(
                id = o.getLong("id"), name = o.optString("name"), kind = CaptureKind.of(o.optString("kind")),
                pts = (0 until p.length()).map { j -> p.getJSONArray(j).let { doubleArrayOf(it.getDouble(0), it.getDouble(1)) } },
                heightM = if (o.has("h")) o.getDouble("h") else null,
                heightErrM = if (o.has("he")) o.getDouble("he") else null,
                accuracyM = o.optDouble("acc", 5.0), squared = o.optBoolean("sq"), createdAt = o.optLong("t"),
            )
        }
    }.getOrDefault(emptyList())

    fun save(ctx: Context, list: List<Capture>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { c ->
                arr.put(JSONObject().apply {
                    put("id", c.id); put("name", c.name); put("kind", c.kind.name)
                    put("pts", JSONArray(c.pts.map { JSONArray(listOf(it[0], it[1])) }))
                    c.heightM?.let { put("h", it) }; c.heightErrM?.let { put("he", it) }
                    put("acc", c.accuracyM); put("sq", c.squared); put("t", c.createdAt)
                })
            }
            File(ctx.filesDir, FILE).writeText(arr.toString())
        }
    }

    /**
     * GeoJSON for the map layers and for upload/export. Properties: id, name, kind, color, acc (m), [h] (m),
     * source="camera". No camera images are ever part of this.
     */
    fun toGeoJson(list: List<Capture>): String {
        val feats = JSONArray()
        list.forEach { c ->
            val ll = c.pts.map { JSONArray(listOf(it[1], it[0])) }  // GeoJSON is [lon, lat]
            val geom = if (c.kind.closed && c.pts.size >= 3) {
                JSONObject().put("type", "Polygon").put("coordinates", JSONArray().put(JSONArray(ll + ll.first())))
            } else JSONObject().put("type", "LineString").put("coordinates", JSONArray(ll))
            val props = JSONObject().put("id", c.id).put("name", c.name).put("kind", c.kind.name)
                .put("color", c.kind.color).put("acc", c.accuracyM).put("source", "camera")
            c.heightM?.let { props.put("h", it) }
            feats.put(JSONObject().put("type", "Feature").put("geometry", geom).put("properties", props))
        }
        return JSONObject().put("type", "FeatureCollection").put("features", feats).toString()
    }
}

/** Map layers that draw captured shapes above the basemap and the OSM overlay. */
object UserCaptures {
    const val SOURCE = "user-captures"
    const val FILL = "user-captures-fill"
    const val LINE = "user-captures-line"
    const val EXTRUDE = "user-captures-3d"

    fun addLayers(style: Style) {
        if (style.getSource(SOURCE) != null) return
        style.addSource(GeoJsonSource(SOURCE, FeatureCollection.fromFeatures(emptyList<Feature>())))
        val isPoly = Expression.eq(Expression.geometryType(), Expression.literal("Polygon"))
        val color = Expression.toColor(Expression.get("color"))
        style.addLayer(FillLayer(FILL, SOURCE).withProperties(
            fillColor(color), fillOpacity(0.35f),
        ).also { it.setFilter(isPoly) })
        style.addLayer(FillExtrusionLayer(EXTRUDE, SOURCE).withProperties(
            fillExtrusionColor(color), fillExtrusionBase(0f),
            fillExtrusionHeight(Expression.get("h")), fillExtrusionOpacity(0.85f),
        ).also { it.setFilter(Expression.all(isPoly, Expression.has("h"))) })
        style.addLayer(LineLayer(LINE, SOURCE).withProperties(
            lineColor(color), lineWidth(3f), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND),
        ))
    }

    fun update(style: Style, list: List<Capture>) {
        style.getSourceAs<GeoJsonSource>(SOURCE)?.setGeoJson(FeatureCollection.fromJson(CaptureStore.toGeoJson(list)))
    }

    /** Id of the captured shape under a screen point, or null. */
    fun hitId(map: MapLibreMap, x: Float, y: Float): Long? {
        val r = 18f
        return map.queryRenderedFeatures(RectF(x - r, y - r, x + r, y + r), FILL, LINE, EXTRUDE)
            .firstNotNullOfOrNull { f -> f.getNumberProperty("id")?.toLong() }
    }
}
