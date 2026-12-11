package org.example.test

import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import kotlin.math.cos

/** One box of a custom model, in metres relative to the model's origin (x = east, y = north, z = up). */
data class ModelPart(
    val x: Double, val y: Double, val w: Double, val d: Double,
    val z0: Double, val z1: Double, val color: String,
)

/** A custom 3D model = a set of extruded boxes. Define your own and place them in a venue. */
class Model3D(val name: String, val parts: List<ModelPart>) {
    companion object {
        fun desk(color: String = "#8D6E63") = Model3D("desk", buildList {
            add(ModelPart(0.0, 0.0, 1.6, 0.8, 0.70, 0.76, color))                       // top
            for (lx in listOf(0.0, 1.5)) for (ly in listOf(0.0, 0.7))
                add(ModelPart(lx, ly, 0.1, 0.1, 0.0, 0.72, "#5D4037"))                    // legs
        })

        fun pyramid(tiers: Int = 4, color: String = "#FFB300") = Model3D("pyramid", (0 until tiers).map {
            val size = 4.0 - it * 0.9
            val off = (4.0 - size) / 2
            ModelPart(off, off, size, size, it * 0.6, (it + 1) * 0.6, color)              // stacked tiers
        })
    }
}

data class IndoorVenue(
    val name: String,
    val origin: LatLng,
    val levels: List<Int>,
    val collection: FeatureCollection,
)

object Indoor {
    const val SOURCE = "indoor-source"
    const val LAYER = "indoor-layer"
    const val LEVEL_HEIGHT = 4.0 // metres per floor

    /** Add the (empty) indoor source + layer. Call once per style load, before the pins layer. */
    fun addLayers(style: Style) {
        style.addSource(GeoJsonSource(SOURCE, FeatureCollection.fromFeatures(emptyList<Feature>())))
        style.addLayer(
            FillExtrusionLayer(LAYER, SOURCE).withProperties(
                fillExtrusionColor(Expression.toColor(Expression.get("color"))),
                fillExtrusionBase(Expression.get("base")),
                fillExtrusionHeight(Expression.get("top")),
                fillExtrusionOpacity(1f),
            )
        )
    }

    /**
     * Show/hide the venue and pick the floor. Floors up to [level] are drawn so the selected
     * floor is the top one. Outdoor building extrusions are hidden while indoor mode is on,
     * otherwise they would cover the interior.
     */
    fun apply(style: Style, enabled: Boolean, level: Int, venue: IndoorVenue?) {
        val data = if (enabled && venue != null) venue.collection
        else FeatureCollection.fromFeatures(emptyList<Feature>())
        style.getSourceAs<GeoJsonSource>(SOURCE)?.setGeoJson(data)
        style.getLayerAs<FillExtrusionLayer>(LAYER)
            ?.setFilter(Expression.lte(Expression.get("level"), Expression.literal(level)))
        style.layers
            .filter { (it is FillExtrusionLayer && it.id.contains("building")) || it.id == "building-contact-shadow" || it.id == Infra.LAYER }
            .forEach { it.setProperties(visibility(if (enabled) Property.NONE else Property.VISIBLE)) }
    }

    /** Demo venue: 30 x 20 m, 3 floors, perimeter + a divider wall with a door, and some models. */
    fun demoVenue(origin: LatLng): IndoorVenue {
        val levels = listOf(0, 1, 2)
        val features = mutableListOf<Feature>()
        for (lv in levels) {
            val base = lv * LEVEL_HEIGHT
            val wallBase = base + 0.3
            val wallTop = base + 3.5
            fun box(x: Double, y: Double, w: Double, d: Double, z0: Double, z1: Double, color: String, kind: String) =
                features.add(boxFeature(origin, x, y, w, d, z0, z1, color, lv, kind))

            box(0.0, 0.0, 30.0, 20.0, base, wallBase, "#9E9E9E", "floor")                // slab
            box(0.0, 0.0, 30.0, 0.3, wallBase, wallTop, "#EEEEEE", "wall")               // south
            box(0.0, 19.7, 30.0, 0.3, wallBase, wallTop, "#EEEEEE", "wall")              // north
            box(0.0, 0.3, 0.3, 19.4, wallBase, wallTop, "#EEEEEE", "wall")               // west (between N/S walls: no overlap = no z-fighting)
            box(29.7, 0.3, 0.3, 19.4, wallBase, wallTop, "#EEEEEE", "wall")              // east
            box(14.85, 0.3, 0.3, 7.0, wallBase, wallTop, "#EEEEEE", "wall")              // divider (door gap 7.3-13)
            box(14.85, 13.0, 0.3, 6.7, wallBase, wallTop, "#EEEEEE", "wall")

            val models = when (lv) {
                0 -> listOf(Triple(Model3D.desk(), 4.0, 4.0), Triple(Model3D.desk(), 4.0, 12.0))
                1 -> listOf(Triple(Model3D.pyramid(), 22.0, 8.0))
                else -> listOf(Triple(Model3D.desk("#546E7A"), 20.0, 6.0), Triple(Model3D.desk("#546E7A"), 20.0, 13.0))
            }
            for ((m, mx, my) in models) for (p in m.parts)
                box(mx + p.x, my + p.y, p.w, p.d, wallBase + p.z0, wallBase + p.z1, p.color, "model")
        }
        return IndoorVenue("Demo venue", origin, levels, FeatureCollection.fromFeatures(features))
    }

    private fun boxFeature(
        o: LatLng, x: Double, y: Double, w: Double, d: Double,
        z0: Double, z1: Double, color: String, level: Int, kind: String,
    ): Feature {
        val mLat = 111_320.0
        val mLon = 111_320.0 * cos(Math.toRadians(o.latitude)).coerceAtLeast(0.01)
        fun p(dx: Double, dy: Double) = Point.fromLngLat(o.longitude + dx / mLon, o.latitude + dy / mLat)
        val a = p(x, y)
        val ring = listOf(a, p(x + w, y), p(x + w, y + d), p(x, y + d), a)
        return Feature.fromGeometry(Polygon.fromLngLats(listOf(ring))).also {
            it.addNumberProperty("level", level)
            it.addNumberProperty("base", z0)
            it.addNumberProperty("top", z1)
            it.addStringProperty("color", color)
            it.addStringProperty("kind", kind)
        }
    }
}
