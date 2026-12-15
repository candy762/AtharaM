package org.example.test

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Camera
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.core.graphics.ColorUtils
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection

/** Category -> colour of the pin's centre disc (and of its label). */
object PinCats {
    val COLOR = linkedMapOf(
        "lodging" to "#E91E8C", "food" to "#F57C00", "bar" to "#D81B60", "shop" to "#5C6BC0",
        "parking" to "#1E88E5", "park" to "#43A047", "health" to "#E53935", "transit" to "#00897B",
        "school" to "#FB8C00", "civic" to "#546E7A", "other" to "#78909C",
        "entrance_main" to "#2F9E44", "entrance_service" to "#F59F00", "entrance_emergency" to "#E03131",
        "entrance_exit" to "#868E96", "entrance_yes" to "#1971C2", "entrance_parking" to "#364FC7",
        "drop" to "#E53935",
        // Philippine public-transport terminals (colours match the lot shading, see Transit.Type)
        "jeepney" to "#F59F00", "tricycle" to "#12B886", "uv" to "#7950F2", "terminal" to "#E64980",
    )
    fun glyph(cat: String) = when {
        cat.startsWith("entrance") -> "entrance"
        else -> cat
    }
}

/**
 * The reference look: a light teardrop pin with a coloured centre disc carrying a white category glyph.
 * Native MapLibre can't tilt a textured model, so the "3D" is baked into the image (body gradient,
 * bevel highlight, domed centre disc, drop shadow) and the pin always faces the camera.
 * Drawn once per category at runtime (no PNG assets). 3x resolution, registered with density 480.
 */
object PinImages {
    private const val W = 102
    private const val H = 128

    private fun paint(color: Int, style: Paint.Style = Paint.Style.FILL, width: Float = 0f) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; this.style = style; strokeWidth = width
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    private fun teardrop(cx: Float, cy: Float, r: Float, tipY: Float): Path {
        val a = Math.toRadians(125.0)
        val px = (r * Math.cos(a)).toFloat(); val py = (r * Math.sin(a)).toFloat()
        val p1x = cx + px; val p2x = cx - px; val py1 = cy + py
        return Path().apply {
            moveTo(p1x, py1)
            arcTo(RectF(cx - r, cy - r, cx + r, cy + r), 125f, 290f) // round head, ends at (p2x, py1)
            quadTo(p2x - 2f, tipY - 20f, cx, tipY)
            quadTo(p1x + 2f, tipY - 20f, p1x, py1)
            close()
        }
    }

    fun make(color: Int, glyph: String): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        bmp.density = 480 // pixel ratio 3 -> drawn ~34 x 43 dp
        val c = Canvas(bmp)
        val cx = W / 2f; val cy = 46f; val r = 40f; val tipY = 121f
        val body = teardrop(cx, cy, r, tipY)

        // ground shadow under the tip
        c.drawOval(RectF(cx - 20f, tipY - 4f, cx + 20f, tipY + 6f),
            paint(0x70000000).apply { maskFilter = BlurMaskFilter(4f, BlurMaskFilter.Blur.NORMAL) })

        // light body: soft top-left to bottom-right gradient
        c.drawPath(body, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(cx - r, cy - r, cx + r * 0.9f, tipY,
                intArrayOf(0xFFFFFFFF.toInt(), 0xFFF2F5F7.toInt(), 0xFFC4CDD4.toInt()),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        })
        c.drawPath(body, paint(0xFFA9B4BD.toInt(), Paint.Style.STROKE, 2.2f)) // crisp rim
        // bevel: bright highlight along the upper-left edge, faint shade along the lower-right
        c.drawArc(RectF(cx - r + 4f, cy - r + 4f, cx + r - 4f, cy + r - 4f), 195f, 75f, false,
            paint(0xE6FFFFFF.toInt(), Paint.Style.STROKE, 3.2f))
        c.drawArc(RectF(cx - r + 3f, cy - r + 3f, cx + r - 3f, cy + r - 3f), 15f, 70f, false,
            paint(0x33000000, Paint.Style.STROKE, 3f))

        // centre disc: domed (lit from the top-left), with a soft drop shadow and a white ring
        val dr = 29f
        c.drawCircle(cx, cy + 2.5f, dr + 1.5f,
            paint(0x55000000).apply { maskFilter = BlurMaskFilter(3.5f, BlurMaskFilter.Blur.NORMAL) })
        c.drawCircle(cx, cy, dr, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(cx - dr * 0.35f, cy - dr * 0.45f, dr * 1.6f,
                intArrayOf(ColorUtils.blendARGB(color, Color.WHITE, 0.38f), color, ColorUtils.blendARGB(color, Color.BLACK, 0.28f)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        })
        c.drawCircle(cx, cy, dr, paint(0xFFFFFFFF.toInt(), Paint.Style.STROKE, 2.4f))

        drawGlyph(c, glyph, cx, cy, color)
        return bmp
    }

    const val PAD_TOP = 26 // extra transparent rows above a tilted frame (the head swings up and out)

    /**
     * A perspective-tilted copy of a pin image, hinged at the tip so the pin stays planted on its spot.
     * [rx] leans it back/forward, [ry] turns it sideways (degrees), [lift] raises the head a few px.
     * Same width, [PAD_TOP] rows taller, same bottom edge, so it replaces the flat pin one-to-one
     * when anchored at the bottom.
     */
    fun tilted(src: Bitmap, rx: Float, ry: Float, lift: Float): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height + PAD_TOP, Bitmap.Config.ARGB_8888)
        out.density = src.density
        val cam = Camera()
        cam.setLocation(0f, 0f, -14f) // softer perspective than the default
        cam.rotateX(rx); cam.rotateY(ry)
        val m = Matrix()
        cam.getMatrix(m)
        val px = src.width / 2f; val py = 121f // the tip
        m.preTranslate(-px, -py)
        m.postTranslate(px, py + PAD_TOP - lift)
        Canvas(out).drawBitmap(src, m, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        return out
    }

    // ---- white glyphs, drawn inside a ~28 x 28 box centred on the disc
    private fun drawGlyph(c: Canvas, kind: String, cx: Float, cy: Float, bg: Int) {
        val f = paint(Color.WHITE)
        val s = paint(Color.WHITE, Paint.Style.STROKE, 3.2f)
        val thin = paint(Color.WHITE, Paint.Style.STROKE, 2.4f)
        c.save(); c.translate(cx, cy)
        // jeepney / tricycle use the supplied icons (tools/icons, see PinIcons); the vector drawings below are the fallback
        if ((kind == "jeepney" || kind == "tricycle") && PinIcons.draw(c, kind, 20f)) { c.restore(); return }
        when (kind) {
            "lodging" -> { // bed
                c.drawRoundRect(-17f, -11f, -13.5f, 10f, 1.5f, 1.5f, f)
                c.drawRoundRect(-17f, 2f, 17f, 8.5f, 1.5f, 1.5f, f)
                c.drawRoundRect(-12f, -5f, -3f, 0.5f, 2f, 2f, f)
                c.drawRoundRect(-1f, -4f, 17f, 0.5f, 2f, 2f, f)
            }
            "food" -> { // fork + knife
                for (x in floatArrayOf(-9f, -6f, -3f)) c.drawLine(x, -12f, x, -3f, thin)
                c.drawLine(-9f, -3f, -3f, -3f, thin)
                c.drawLine(-6f, -3f, -6f, 13f, s)
                c.drawRoundRect(5f, -12f, 10f, 3f, 2.5f, 2.5f, f)
                c.drawLine(7.5f, 1f, 7.5f, 13f, s)
            }
            "bar" -> { // cocktail glass
                c.drawPath(Path().apply { moveTo(-13f, -11f); lineTo(13f, -11f); lineTo(0f, 3f); close() }, f)
                c.drawLine(0f, 3f, 0f, 12f, s)
                c.drawLine(-7f, 12f, 7f, 12f, s)
            }
            "shop" -> { // shopping bag
                c.drawRoundRect(-12f, -4f, 12f, 12f, 3f, 3f, f)
                c.drawArc(RectF(-6f, -12f, 6f, 1f), 180f, 180f, false, s)
            }
            "parking" -> {
                val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE; textSize = 34f; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
                c.drawText("P", 0f, 12f, tp)
            }
            "park" -> { // tree
                c.drawCircle(0f, -4f, 10f, f)
                c.drawRect(-2f, 3f, 2f, 13f, f)
            }
            "health" -> { // cross
                c.drawRoundRect(-3.5f, -13f, 3.5f, 13f, 1.5f, 1.5f, f)
                c.drawRoundRect(-13f, -3.5f, 13f, 3.5f, 1.5f, 1.5f, f)
            }
            "transit" -> { // bus
                c.drawRoundRect(-12f, -12f, 12f, 9f, 4f, 4f, f)
                c.drawRect(-8f, -8f, 8f, -1f, paint(bg))
                c.drawCircle(-7f, 12f, 3f, f); c.drawCircle(7f, 12f, 3f, f)
            }
            "school" -> { // mortarboard
                c.drawPath(Path().apply { moveTo(0f, -12f); lineTo(15f, -5f); lineTo(0f, 2f); lineTo(-15f, -5f); close() }, f)
                c.drawPath(Path().apply { moveTo(-8f, 0f); lineTo(-8f, 6f); quadTo(0f, 13f, 8f, 6f); lineTo(8f, 0f) }, thin)
                c.drawLine(13f, -4f, 13f, 6f, thin)
            }
            "civic" -> { // building with columns
                c.drawPath(Path().apply { moveTo(-14f, -4f); lineTo(0f, -13f); lineTo(14f, -4f); close() }, f)
                for (x in floatArrayOf(-10f, -2f, 6f)) c.drawRect(x, -1f, x + 4f, 9f, f)
                c.drawRect(-14f, 10f, 14f, 13f, f)
            }
            "entrance" -> { // door with an arrow going in
                c.drawRoundRect(RectF(-1f, -13f, 13f, 13f), 2f, 2f, thin)
                c.drawLine(-15f, 0f, 3f, 0f, s)
                c.drawPath(Path().apply { moveTo(-3f, -6f); lineTo(3f, 0f); lineTo(-3f, 6f) }, s)
            }
            "jeepney" -> { // long jeepney body, window strip, two wheels
                c.drawRoundRect(-15f, -9f, 15f, 6f, 4f, 4f, f)
                val w = paint(bg)
                c.drawRect(-11f, -5.5f, -4.5f, 0f, w); c.drawRect(-2.5f, -5.5f, 4f, 0f, w); c.drawRect(6f, -5.5f, 12f, 0f, w)
                c.drawCircle(-8f, 9f, 3.6f, f); c.drawCircle(8f, 9f, 3.6f, f)
            }
            "uv" -> { // van with a sloped nose
                c.drawPath(Path().apply { moveTo(-14f, 6f); lineTo(-14f, -9f); lineTo(5f, -9f); lineTo(14f, -1f); lineTo(14f, 6f); close() }, f)
                val w = paint(bg)
                c.drawRect(-10f, -6f, -3f, -1f, w); c.drawRect(-1f, -6f, 4.5f, -1f, w)
                c.drawCircle(-7f, 9f, 3.6f, f); c.drawCircle(8f, 9f, 3.6f, f)
            }
            "tricycle" -> { // motorbike with a sidecar
                c.drawCircle(-11f, 8f, 4f, thin); c.drawCircle(0f, 8f, 4f, thin)
                c.drawLine(-11f, 8f, -7f, -4f, thin); c.drawLine(-7f, -4f, -11f, -7f, thin)
                c.drawLine(-7f, -4f, 0f, 8f, thin)
                c.drawRoundRect(3f, -5f, 15f, 5f, 3f, 3f, f)
                c.drawCircle(11f, 8f, 3.2f, f)
            }
            "terminal" -> { // bus front: reads as "terminal"
                c.drawRoundRect(-12f, -12f, 12f, 9f, 4f, 4f, f)
                c.drawRect(-8f, -8f, 8f, -1f, paint(bg))
                c.drawCircle(-7f, 12f, 3f, f); c.drawCircle(7f, 12f, 3f, f)
            }
            "drop" -> { c.drawCircle(0f, 0f, 7f, f) }
            else -> { c.drawCircle(0f, 0f, 6f, f) }
        }
        c.restore()
    }
}

/** The symbol layer that shows the pins (POIs, entrances, parking points, dropped pins). */
object PinSymbols {
    const val SOURCE = "pinimg-source"
    const val LAYER = "pinimg-layer"            // dropped pins, entrances, parking points (zoom 15-19)
    const val LAYER_FULL = "pinimg-layer-full"  // same, overlap allowed from zoom 19
    private const val FULL_ZOOM = 19f

    /** The basemap's own label font, so the glyphs exist in the style's font server. */
    fun font(style: Style): Array<String> = runCatching {
        style.layers.filterIsInstance<SymbolLayer>().firstOrNull { it.sourceLayer == "poi" }?.textFont?.value
    }.getOrNull() ?: arrayOf("Noto Sans Regular")

    /** Pin symbol layer; [image] picks the icon (by category for the main layer, by animation frame for the selected pin). */
    fun makeLayer(id: String, source: String, image: Expression, font: Array<String>, overlap: Boolean = true): SymbolLayer =
        SymbolLayer(id, source).withProperties(
            iconImage(image),
            iconAnchor(Property.ICON_ANCHOR_BOTTOM),
            iconAllowOverlap(overlap),
            iconIgnorePlacement(false),   // pins block labels, so labels no longer print over neighbouring pins
            iconPadding(3f),
            textPadding(2f),
            symbolSortKey(Expression.get("prio")), // dropped pins win a crowded spot
            iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_VIEWPORT),
            iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_VIEWPORT),
            iconSize(Expression.product(Expression.get("sc"), sizeBase())),
            textField(Expression.get("name")),
            textFont(font),
            textSize(11.5f),
            textMaxWidth(8f),
            textAnchor(Property.TEXT_ANCHOR_TOP),
            textOffset(arrayOf(0f, 0.15f)),
            textOptional(true),
            textColor(Expression.toColor(Expression.get("color"))),
            textHaloColor(Color.WHITE),
            textHaloWidth(1.6f),
        )

    /** On-screen size by zoom, shared by every pin layer so a tilted pin matches the one it replaces. */
    fun sizeBase(): Expression = Expression.interpolate(Expression.linear(), Expression.zoom(),
        Expression.stop(14, 0.55f), Expression.stop(19, 0.9f))

    fun add(style: Style) {
        PinCats.COLOR.forEach { (cat, hex) ->
            style.addImage("pin-$cat", PinImages.make(Color.parseColor(hex), PinCats.glyph(cat)))
        }
        if (style.getSource(SOURCE) == null)
            style.addSource(GeoJsonSource(SOURCE, FeatureCollection.fromFeatures(emptyList<Feature>())))
        if (style.getLayer(LAYER) != null) return
        val image = Expression.concat(Expression.literal("pin-"), Expression.get("cat"))
        // zoomed out, pins that would collide are thinned out (lowest priority first); from zoom 19 all show
        style.addLayer(makeLayer(LAYER, SOURCE, image, font(style), overlap = false).also {
            it.minZoom = 15f; it.maxZoom = FULL_ZOOM })
        style.addLayer(makeLayer(LAYER_FULL, SOURCE, image, font(style), overlap = true).also {
            it.minZoom = FULL_ZOOM })
    }
}

/**
 * The basemap's own POI layers (icon + name, with the style's collision rules and zoom thresholds) are kept.
 * Only their picture and label colour change: the sprite icon becomes the category pin, the name takes the
 * category colour. Density is therefore whatever the map style decides, not something we thin out ourselves.
 */
object PoiPins {
    /** OpenMapTiles poi `class` values per pin category (each value in exactly one category). */
    val CLASSES: Map<String, List<String>> = linkedMapOf(
        "lodging" to listOf("lodging", "hotel", "hostel", "motel", "guest_house"),
        "food" to listOf("restaurant", "fast_food", "cafe", "food", "bakery", "ice_cream", "food_court"),
        "bar" to listOf("bar", "pub", "beer", "alcohol_shop", "nightclub", "biergarten"),
        "shop" to listOf("shop", "grocery", "department_store", "clothing_store", "jewelry", "florist", "convenience",
            "supermarket", "marketplace", "mall", "furniture", "bicycle", "butcher", "hardware", "mobile_phone",
            "optician", "bookstore", "gift"),
        "parking" to listOf("parking", "bicycle_parking"),
        "park" to listOf("park", "playground", "garden", "pitch", "stadium", "swimming", "golf", "sports_centre",
            "fitness_centre", "dog_park", "zoo", "campsite", "picnic_site"),
        "health" to listOf("hospital", "pharmacy", "doctor", "dentist", "veterinary", "clinic"),
        "transit" to listOf("bus", "railway", "subway", "tram_stop", "ferry_terminal", "airport", "aerialway", "harbor",
            "bus_station", "bus_stop", "station"),
        "school" to listOf("school", "college", "university", "library", "kindergarten"),
        "civic" to listOf("bank", "atm", "post", "town_hall", "police", "fire_station", "courthouse", "embassy", "government"),
    )

    fun layers(style: Style): List<SymbolLayer> =
        style.layers.filterIsInstance<SymbolLayer>().filter { it.sourceLayer == "poi" }

    /** Category of a POI feature (Kotlin side, used when a pin is tapped). */
    fun cat(cls: String?): String = CLASSES.entries.firstOrNull { cls in it.value }?.key ?: "other"

    private fun byClass(map: (String) -> String): Expression {
        val v = ArrayList<Expression>()
        for ((cat, list) in CLASSES) for (c in list) { v.add(Expression.literal(c)); v.add(Expression.literal(map(cat))) }
        v.add(Expression.literal(map("other")))
        return Expression.match(Expression.get("class"), *v.toTypedArray())
    }

    fun restyle(style: Style) {
        val image = byClass { "pin-$it" }
        val color = Expression.toColor(byClass { PinCats.COLOR[it] ?: "#78909C" })
        for (l in layers(style)) l.setProperties(
            iconImage(image),
            iconAnchor(Property.ICON_ANCHOR_BOTTOM), // the tip sits on the place; the name stays just below it
            iconSize(PinSymbols.sizeBase()),
            textColor(color),
            textHaloColor(Color.WHITE),
            textHaloWidth(1.6f),
        )
    }
}
