package org.example.test

import android.graphics.Color
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*

/**
 * The one place that defines how buildings are displayed on the native map.
 *
 *  GEOMETRY   Every footprint is extruded to its real height (`render_height`), starting at `render_min_height`
 *             so building parts / overhangs float correctly. Footprints flagged `hide_3d` are left flat.
 *             Buildings never switch off at street zoom (maxZoom 24).
 *  COLOUR     Solid and opaque, never see-through. Colour is a cool gray that deepens with height, so a
 *             skyline reads as layers (low houses lightest, towers darkest) and stays inside the slate/off-white
 *             palette of [MapPalette]. Edit [TONES] to retune.
 *  SHADING    Vertical gradient on the walls (darker at the base, lighter toward the roof) + a soft contact
 *             shadow on the ground around each footprint, scaled by zoom.
 *  LOW ZOOM   Below [EXTRUDE_ZOOM] the style's 2D footprint layer is shown as flat filled shapes in the lightest tone.
 *  SAFETY     A flat gray underlay under the extrusions hides the ground if a roof triangle fails to draw.
 *  INDOOR     Layer ids are stable ([GROUND], [SHADOW]); Indoor mode hides every layer whose id contains "building".
 */
object Buildings {
    const val GROUND = "building-ground-fill"
    const val SHADOW = "building-contact-shadow"
    const val EXTRUDE_ZOOM = 14f

    /** Height in metres -> wall/roof colour. Linearly interpolated between stops. */
    private val TONES = listOf(
        0 to "#DDE2E8",    // sheds, small houses
        20 to "#D3D8DE",   // typical 3-6 storeys (the previous flat colour)
        60 to "#C6CED7",   // mid-rise
        150 to "#B4BEC9",  // towers
    )
    private const val FLAT_2D = "#DDE2E8"   // low-zoom footprints
    private const val UNDERLAY = "#A9B3BD"  // roof-glitch safety net, darker than every tone
    private const val SHADOW_COLOR = "#1B2230"
    private const val SHADOW_OPACITY = 0.18f

    private fun isBuilding(id: String) = id.contains("building")

    /** Height (read from feature property [prop], metres) -> wall/roof colour. Shared with owner-traced buildings. */
    fun heightTone(prop: String = "render_height"): Expression {
        val stops = TONES.map { (m, hex) -> Expression.stop(m, Expression.color(Color.parseColor(hex))) }
        return Expression.interpolate(
            Expression.linear(),
            Expression.coalesce(Expression.toNumber(Expression.get(prop)), Expression.literal(0)),
            *stops.toTypedArray(),
        )
    }

    // ---- hiding imported buildings that an owner has re-traced

    private val originalFilters = HashMap<String, Expression?>()

    private fun currentFilter(l: org.maplibre.android.style.layers.Layer): Expression? = when (l) {
        is FillLayer -> l.filter
        is FillExtrusionLayer -> l.filter
        is LineLayer -> l.filter
        else -> null
    }

    private fun applyFilter(l: org.maplibre.android.style.layers.Layer, f: Expression) {
        when (l) {
            is FillLayer -> l.setFilter(f)
            is FillExtrusionLayer -> l.setFilter(f)
            is LineLayer -> l.setFilter(f)
            else -> {}
        }
    }

    /**
     * Hides every imported building that lies fully inside one of [zones] (each zone = an owner-traced footprint,
     * grown a little). Applies to the 3D blocks, the 2D footprints, the safety underlay and the contact shadow, so
     * nothing of the old shape is left. Call after every layer above exists. Needs the style `within` expression;
     * if the renderer rejects it, the imported buildings simply stay visible.
     */
    fun hideWithin(style: Style, zones: List<List<org.maplibre.android.geometry.LatLng>>) {
        val within = if (zones.isEmpty()) null else {
            val polys = zones.joinToString(",") { z ->
                val ring = (z + z.first()).joinToString(",") { "[${it.longitude},${it.latitude}]" }
                "[[${ring}]]"
            }
            Expression.raw("[\"!\",[\"within\",{\"type\":\"MultiPolygon\",\"coordinates\":[${polys}]}]]")
        }
        for (l in style.layers) {
            if (!isBuilding(l.id) || (l !is FillLayer && l !is FillExtrusionLayer && l !is LineLayer)) continue
            if (!originalFilters.containsKey(l.id)) originalFilters[l.id] = currentFilter(l)
            val orig = originalFilters[l.id]
            val f = when {
                within == null -> orig ?: Expression.literal(true)
                orig == null -> within
                else -> Expression.all(orig, within)
            }
            runCatching { applyFilter(l, f) }
        }
    }

    /** Call once per style load, right after the style loads (before MapPalette / pins). */
    fun apply(style: Style) {
        originalFilters.clear()
        ensureExtrusions(style)

        // 2D footprints: flat, solid, no outline, visible at every zoom
        style.layers.filterIsInstance<FillLayer>().filter { isBuilding(it.id) && it.id != GROUND }.forEach {
            it.maxZoom = 24f
            it.setProperties(
                fillColor(Color.parseColor(FLAT_2D)),
                fillOutlineColor(Color.parseColor(FLAT_2D)),
                fillOpacity(1f),
            )
        }

        // 3D blocks
        style.layers.filterIsInstance<FillExtrusionLayer>().filter { isBuilding(it.id) }.forEach {
            it.maxZoom = 24f
            it.setProperties(
                fillExtrusionColor(heightTone()),
                fillExtrusionHeight(Expression.coalesce(Expression.toNumber(Expression.get("render_height")), Expression.literal(0))),
                fillExtrusionBase(Expression.coalesce(Expression.toNumber(Expression.get("render_min_height")), Expression.literal(0))),
                fillExtrusionOpacity(1f),
                fillExtrusionVerticalGradient(true),
            )
        }

        ensureContactShadow(style)
    }

    /** Adds extruded buildings if the style has an OpenMapTiles source but no 3D layer yet. */
    private fun ensureExtrusions(style: Style) {
        if (style.getSource("openmaptiles") == null) return
        if (style.layers.any { it is FillExtrusionLayer && isBuilding(it.id) }) return
        style.addLayer(FillExtrusionLayer("buildings-3d", "openmaptiles").withSourceLayer("building").also { it.minZoom = EXTRUDE_ZOOM })
    }

    private fun firstExtrusion(style: Style) =
        style.layers.firstOrNull { it is FillExtrusionLayer && isBuilding(it.id) } as? FillExtrusionLayer

    /**
     * Flat gray fill under the extrusions: if a roof fails to draw, gray shows instead of the map beneath.
     * Call LAST (after Detail / Infra / Transit layers are added) so it sits directly under the extrusions.
     */
    fun addUnderlay(style: Style) {
        if (style.getSource("openmaptiles") == null || style.getLayer(GROUND) != null) return
        val ext = firstExtrusion(style) ?: return
        val fill = FillLayer(GROUND, "openmaptiles").withSourceLayer("building")
        fill.minZoom = EXTRUDE_ZOOM
        fill.setProperties(fillColor(Color.parseColor(UNDERLAY)), fillOpacity(1f), fillAntialias(false))
        runCatching { ext.filter?.let { fill.setFilter(it) } }
        style.addLayerBelow(fill, ext.id)
    }

    /** Soft blurred halo around each footprint at ground level (cheap ambient occlusion). */
    private fun ensureContactShadow(style: Style) {
        if (style.getSource("openmaptiles") == null || style.getLayer(SHADOW) != null) return
        val ext = firstExtrusion(style) ?: return
        val shadow = LineLayer(SHADOW, "openmaptiles").withSourceLayer("building").withProperties(
            lineColor(Color.parseColor(SHADOW_COLOR)),
            lineOpacity(SHADOW_OPACITY),
            lineBlur(6f),
            lineJoin(Property.LINE_JOIN_ROUND), // mitre joins draw black spikes at corners
            lineCap(Property.LINE_CAP_ROUND),
            lineWidth(Expression.interpolate(Expression.linear(), Expression.zoom(),
                Expression.stop(15, 3f), Expression.stop(19, 14f))),
        )
        runCatching { ext.filter?.let { shadow.setFilter(it) } }
        style.addLayerBelow(shadow, ext.id)
    }
}
