package org.example.test

import android.graphics.Color
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.BackgroundLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.layers.SymbolLayer

/**
 * Map palette (applied on top of the OpenFreeMap "Liberty" style, matching layers by id / source-layer):
 *  - slate blue: major highways and arterials (motorway, trunk, primary) and national roads (OSM secondary), with a darker slate casing
 *  - white with light-gray borders: secondary and local streets
 *  - light cyan: rivers, creeks and water bodies
 *  - mint / pale sage: parks, green spaces, vegetation
 *  - cool off-white / very light gray: urban background and land blocks
 * Buildings keep their own style (solid light gray #D3D8DE, see MainActivity).
 */
object MapPalette {
    private val BACKGROUND = Color.parseColor("#F4F6F8")  // cool off-white
    private val BLOCK = Color.parseColor("#ECEFF3")       // land blocks (residential, commercial, ...)
    private val PARKING = Color.parseColor("#E3E7EC")
    private val MINT = Color.parseColor("#CBE8D3")        // parks / vegetation
    private val WATER = Color.parseColor("#B6EBF3")       // light cyan
    private val WATERWAY = Color.parseColor("#8EDCE9")    // rivers / creeks (slightly deeper so thin lines read)
    private val WATER_LABEL = Color.parseColor("#2F8FA6")
    private val SLATE = Color.parseColor("#53708F")       // highways / arterials
    private val SLATE_CASING = Color.parseColor("#3B5571")
    private val LOCAL = Color.WHITE                       // secondary + local streets
    private val LOCAL_CASING = Color.parseColor("#C9D1D9") // light gray border
    private val PATH = Color.parseColor("#CDD4DB")
    private val RAIL = Color.parseColor("#B9C5D1")

    private fun has(k: String, vararg w: String) = w.any { k.contains(it) }

    /** Slate for class "secondary", the normal white / gray-border street color for everything else in the same layer. */
    private fun secondaryOnly(casing: Boolean): Expression =
        Expression.match(
            Expression.get("class"),
            Expression.literal("secondary"), Expression.color(if (casing) SLATE_CASING else SLATE),
            Expression.color(if (casing) LOCAL_CASING else LOCAL),
        )

    fun apply(style: Style) {
        val base = style.layers.filterIsInstance<org.maplibre.android.style.layers.FillExtrusionLayer>()
            .firstOrNull { it.id.contains("building") }?.sourceId ?: "openmaptiles"
        for (l in style.layers) {
            when (l) {
                is BackgroundLayer -> l.setProperties(backgroundColor(BACKGROUND))
                is FillLayer -> {
                    if (l.sourceId != base) continue
                    val k = (l.id + " " + l.sourceLayer).lowercase()
                    val color = when {
                        has(k, "water") -> WATER
                        has(k, "parking") -> PARKING
                        has(k, "park", "grass", "wood", "forest", "scrub", "garden", "pitch", "golf",
                            "wetland", "recreation", "playground", "cemetery", "meadow", "farm") -> MINT
                        has(k, "landuse") -> BLOCK
                        else -> null
                    }
                    if (color != null) l.setProperties(fillColor(color), fillOutlineColor(color), fillOpacity(1f))
                }
                is LineLayer -> {
                    if (l.sourceId != base) continue
                    val k = (l.id + " " + l.sourceLayer).lowercase()
                    val casing = k.contains("casing")
                    // Liberty draws secondary + tertiary in ONE layer ("road_secondary_tertiary"): split them by class
                    var mixedSecondary = false
                    val color = when {
                        has(k, "waterway") -> WATERWAY
                        has(k, "water") && !has(k, "transport") -> WATERWAY
                        !has(k, "transportation", "road", "bridge", "tunnel", "highway") -> null
                        has(k, "motorway", "trunk", "primary") -> if (casing) SLATE_CASING else SLATE
                        // national roads = OSM "secondary": same slate as the major roads
                        has(k, "secondary") && has(k, "tertiary") -> { mixedSecondary = true; null }
                        has(k, "secondary") -> if (casing) SLATE_CASING else SLATE
                        has(k, "rail", "transit", "subway") -> RAIL
                        has(k, "path", "pedestrian", "footway", "steps") -> if (casing) null else PATH
                        else -> if (casing) LOCAL_CASING else LOCAL   // secondary, tertiary, minor, service, ...
                    }
                    if (color != null) l.setProperties(lineColor(color))
                    else if (mixedSecondary) l.setProperties(lineColor(secondaryOnly(casing)))
                }
                is SymbolLayer -> {
                    if (l.sourceId == base && has((l.id + " " + l.sourceLayer).lowercase(), "water_name", "waterway"))
                        l.setProperties(textColor(WATER_LABEL))
                }
                else -> {}
            }
        }
    }
}
