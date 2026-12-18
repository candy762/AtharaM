package org.example.test

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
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

/** Category -> colour of the pin (body gradient hue, glyph ink and label). */
object PinCats {
    /** Default pin colour (royal blue: light cyan -> royal gradient). Used for "other" and as the fallback. */
    const val DEFAULT = "#2563EB"
    val COLOR = linkedMapOf(
        "lodging" to "#E91E8C", "food" to "#F57C00", "bar" to "#D81B60", "shop" to "#5C6BC0",
        "parking" to "#1E88E5", "park" to "#43A047", "health" to "#E53935", "transit" to "#00897B",
        "school" to "#FB8C00", "civic" to "#546E7A", "other" to DEFAULT,
        // one pin per filter pill
        "cafe" to "#8D5524", "coffee" to "#B0652D", "bakery" to "#D9A441", "attraction" to "#AB47BC",
        "museum" to "#5E35B1", "beach" to "#00ACC1", "mall" to "#3F51B5", "supermarket" to "#2E7D32",
        "convenience" to "#FF7043", "pharmacy" to "#26A69A", "atm" to "#827717", "bank" to "#00695C",
        "fuel" to "#F4511E", "airport" to "#0277BD", "train" to "#7B5EA7", "ferry" to "#00838F",
        "car_rental" to "#3D5A80", "info" to "#039BE5", "toilets" to "#6D4C41",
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
 * Modern minimalist pin: rounded teardrop with a vertical gradient (default: light cyan -> royal blue; every other
 * category keeps its own hue, graded the same way), a clean white centre disc carrying the category glyph in the
 * category's ink colour, and a soft elevation shadow. Drawn once per category at runtime (no PNG assets) at 3x
 * (density 480): 40 x 48 dp at icon-size 1.0, which [PinSymbols.sizeBase] scales for the zoom level.
 *
 * Selected state: [makeSelected] bakes a scale-up and a blue highlight ring into the frame, so the map keeps full
 * control of placement and the tip stays planted on its spot.
 */
object PinImages {
    private const val W = 120
    private const val H = 144
    private const val CX = 60f
    private const val CY = 52f        // centre of the round head
    private const val R = 46f         // head radius
    private const val TIP_Y = 132f    // 12 px of room under the tip for the shadow
    private const val DISC_R = 29f

    /** Selected frames: same tip-to-bottom margin as the normal pin, extra room on the sides/top for scale + ring. */
    private const val SEL_PAD_X = 22
    private const val SEL_PAD_TOP = 28
    const val SEL_SCALE = 1.16f

    private class Tones(val top: Int, val mid: Int, val bottom: Int, val ink: Int)

    private fun tones(color: Int): Tones =
        if (color == Color.parseColor(PinCats.DEFAULT))
            Tones(0xFF7DE8FF.toInt(), 0xFF2F8CFF.toInt(), 0xFF1B3FD0.toInt(), 0xFF1D4ED8.toInt()) // light cyan -> royal blue
        else Tones(
            ColorUtils.blendARGB(color, Color.WHITE, 0.45f), color,
            ColorUtils.blendARGB(color, Color.BLACK, 0.32f), ColorUtils.blendARGB(color, Color.BLACK, 0.15f))

    private fun paint(color: Int, style: Paint.Style = Paint.Style.FILL, width: Float = 0f) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; this.style = style; strokeWidth = width
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    /** Round head, sides that leave the circle tangentially, and a softly rounded tip. */
    private fun teardrop(): Path {
        val a = Math.toRadians(125.0)
        val px = (R * Math.cos(a)).toFloat(); val py = (R * Math.sin(a)).toFloat()
        val lx = CX + px; val rx = CX - px; val y = CY + py   // lower-left / lower-right tangent points
        return Path().apply {
            moveTo(lx, y)
            arcTo(RectF(CX - R, CY - R, CX + R, CY + R), 125f, 290f)  // ends at (rx, y)
            cubicTo(rx - 14.7f, y + 10.3f, CX + 5f, TIP_Y - 4f, CX, TIP_Y)
            cubicTo(CX - 5f, TIP_Y - 4f, lx + 14.7f, y + 10.3f, lx, y)
            close()
        }
    }

    private fun drawPin(c: Canvas, color: Int, glyph: String) {
        val t = tones(color)
        val body = teardrop()

        // elevation: tight contact shadow at the tip + soft ambient shadow below the body
        c.drawOval(RectF(CX - 15f, TIP_Y - 3f, CX + 15f, TIP_Y + 5f),
            paint(0x59101828).apply { maskFilter = BlurMaskFilter(3.5f, BlurMaskFilter.Blur.NORMAL) })
        c.save(); c.translate(0f, 5f)
        c.drawPath(body, paint(ColorUtils.setAlphaComponent(t.bottom, 0x66)).apply {
            maskFilter = BlurMaskFilter(7f, BlurMaskFilter.Blur.NORMAL) })
        c.restore()

        // body: light top -> deep bottom
        c.drawPath(body, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(CX, CY - R, CX, TIP_Y, intArrayOf(t.top, t.mid, t.bottom),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP) })
        // soft sheen, upper left of the head
        c.save(); c.clipPath(body)
        c.drawCircle(CX - R * 0.35f, CY - R * 0.55f, R * 0.95f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(CX - R * 0.35f, CY - R * 0.55f, R * 0.95f, 0x59FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP) })
        c.restore()
        c.drawPath(body, paint(ColorUtils.setAlphaComponent(t.bottom, 0x99), Paint.Style.STROKE, 1.6f)) // crisp edge

        // centre disc: clean white, barely-there lift
        c.drawCircle(CX, CY + 2f, DISC_R, paint(ColorUtils.setAlphaComponent(t.bottom, 0x55)).apply {
            maskFilter = BlurMaskFilter(3f, BlurMaskFilter.Blur.NORMAL) })
        c.drawCircle(CX, CY, DISC_R, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(CX, CY - DISC_R, CX, CY + DISC_R, 0xFFFFFFFF.toInt(), 0xFFEDF2F7.toInt(), Shader.TileMode.CLAMP) })

        drawGlyph(c, glyph, CX, CY, Color.WHITE, t.ink)
    }

    fun make(color: Int, glyph: String): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        bmp.density = 480 // pixel ratio 3 -> 40 x 48 dp
        drawPin(Canvas(bmp), color, glyph)
        return bmp
    }

    /**
     * One frame of the select animation. [t] 0 = resting pin, 1 = fully selected (scaled up by [SEL_SCALE] with the
     * highlight ring); values slightly above 1 (spring overshoot) enlarge it a touch more. Scaled about the tip,
     * and the bottom edge matches [make], so anchoring at the bottom keeps the tip on the place.
     */
    fun makeSelected(color: Int, glyph: String, t: Float): Bitmap {
        val bmp = Bitmap.createBitmap(W + 2 * SEL_PAD_X, H + SEL_PAD_TOP, Bitmap.Config.ARGB_8888)
        bmp.density = 480
        val c = Canvas(bmp)
        c.translate(SEL_PAD_X.toFloat(), SEL_PAD_TOP.toFloat())
        c.scale(1f + (SEL_SCALE - 1f) * t, 1f + (SEL_SCALE - 1f) * t, CX, TIP_Y)
        val tn = tones(color)
        val a = t.coerceIn(0f, 1f)
        fun al(col: Int, max: Int) = ColorUtils.setAlphaComponent(col, (max * a).toInt())
        val body = teardrop()
        // highlight ring: a soft outer glow + a brighter inner band hugging the silhouette, and a ring on the ground
        c.drawOval(RectF(CX - 25f, TIP_Y - 6f, CX + 25f, TIP_Y + 6f), paint(al(tn.mid, 0x99), Paint.Style.STROKE, 2.5f))
        c.drawPath(body, paint(al(tn.mid, 0x2E), Paint.Style.STROKE, 18f))
        c.drawPath(body, paint(al(tn.top, 0x80), Paint.Style.STROKE, 8f))
        drawPin(c, color, glyph)
        return bmp
    }

    // ---- glyphs in the category ink colour, drawn inside a ~28 x 28 box centred on the white disc
    private fun drawGlyph(c: Canvas, kind: String, cx: Float, cy: Float, bg: Int, fg: Int) {
        val f = paint(fg)
        val s = paint(fg, Paint.Style.STROKE, 3.2f)
        val thin = paint(fg, Paint.Style.STROKE, 2.4f)
        c.save(); c.translate(cx, cy)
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
                    color = fg; textSize = 34f; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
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
            "cafe" -> { // cup on a saucer, steam
                c.drawPath(Path().apply { moveTo(-10f, -4f); lineTo(8f, -4f); lineTo(8f, 2f); quadTo(8f, 9f, -1f, 9f); quadTo(-10f, 9f, -10f, 2f); close() }, f)
                c.drawArc(RectF(4f, -2f, 13f, 6f), -90f, 180f, false, thin)
                c.drawRoundRect(-13f, 10.5f, 11f, 13f, 1.2f, 1.2f, f)
                c.drawPath(Path().apply { moveTo(-5f, -6.5f); quadTo(-3f, -9f, -5f, -12f) }, thin)
                c.drawPath(Path().apply { moveTo(1f, -6.5f); quadTo(3f, -9f, 1f, -12f) }, thin)
            }
            "coffee" -> { // takeaway cup: lid, sleeve
                c.drawPath(Path().apply { moveTo(-8f, -4f); lineTo(8f, -4f); lineTo(6f, 12f); lineTo(-6f, 12f); close() }, f)
                c.drawRoundRect(-10f, -9f, 10f, -4f, 1.5f, 1.5f, f)
                c.drawRoundRect(-3f, -12.5f, 3f, -9f, 1f, 1f, f)
                c.drawRect(-7.4f, 1f, 7.4f, 6f, paint(bg))
            }
            "bakery" -> { // loaf with scores
                c.drawRoundRect(-13f, -6f, 13f, 10f, 8f, 8f, f)
                val sc = paint(bg, Paint.Style.STROKE, 2.2f)
                for (x in floatArrayOf(-6f, 0f, 6f)) c.drawLine(x - 1.5f, -3f, x + 1.5f, 5f, sc)
            }
            "attraction" -> { // star
                c.drawPath(Path().apply {
                    for (i in 0 until 10) {
                        val r = if (i % 2 == 0) 13.5f else 5.8f
                        val a = Math.toRadians(-90.0 + i * 36.0)
                        val x = (r * Math.cos(a)).toFloat(); val y = (r * Math.sin(a)).toFloat() + 0.8f
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                    close() }, f)
            }
            "museum" -> { // dome, columns, base
                c.drawArc(RectF(-9f, -12f, 9f, 6f), 180f, 180f, true, f)
                for (x in floatArrayOf(-8f, -1.5f, 5f)) c.drawRect(x, -1f, x + 3f, 8f, f)
                c.drawRect(-12f, 9f, 12f, 12.5f, f)
            }
            "beach" -> { // umbrella
                c.drawArc(RectF(-13f, -13f, 13f, 5f), 180f, 180f, true, f)
                c.drawLine(0f, -4f, 0f, 12f, s)
                c.drawLine(-9f, 12.5f, 9f, 12.5f, thin)
            }
            "mall" -> { // storefront with awning
                c.drawPath(Path().apply { moveTo(-13f, -4f); lineTo(-10f, -12f); lineTo(10f, -12f); lineTo(13f, -4f); close() }, f)
                c.drawRect(-11f, -2f, 11f, 12f, f)
                c.drawRect(-3f, 4f, 3f, 12f, paint(bg))
            }
            "supermarket" -> { // cart
                c.drawPath(Path().apply { moveTo(-14f, -11f); lineTo(-9f, -11f); lineTo(-8f, -5f) }, thin)
                c.drawPath(Path().apply { moveTo(-8f, -5f); lineTo(12f, -5f); lineTo(10f, 3f); lineTo(-6f, 3f); close() }, f)
                c.drawCircle(-3f, 9f, 2.6f, f); c.drawCircle(8f, 9f, 2.6f, f)
            }
            "convenience" -> { // basket
                c.drawArc(RectF(-7f, -13f, 7f, 1f), 180f, 180f, false, s)
                c.drawPath(Path().apply { moveTo(-13f, -3f); lineTo(13f, -3f); lineTo(10f, 11f); lineTo(-10f, 11f); close() }, f)
                val sl = paint(bg, Paint.Style.STROKE, 1.8f)
                c.drawLine(-3.5f, 1f, -3.5f, 8f, sl); c.drawLine(3.5f, 1f, 3.5f, 8f, sl)
            }
            "pharmacy" -> { // capsule
                c.save(); c.rotate(-40f)
                c.drawRoundRect(-13f, -6f, 13f, 6f, 6f, 6f, f)
                c.drawLine(0f, -6f, 0f, 6f, paint(bg, Paint.Style.STROKE, 2.4f))
                c.restore()
            }
            "atm" -> { // card
                c.drawRoundRect(-14f, -9f, 14f, 9f, 3f, 3f, f)
                c.drawRect(-14f, -4.5f, 14f, -0.5f, paint(bg))
                c.drawRoundRect(-10f, 3f, -3f, 6f, 1f, 1f, paint(bg))
            }
            "bank" -> { // pediment, columns, steps
                c.drawPath(Path().apply { moveTo(-14f, -5f); lineTo(0f, -13f); lineTo(14f, -5f); close() }, f)
                for (x in floatArrayOf(-10f, -2f, 6f)) c.drawRect(x, -2f, x + 4f, 7f, f)
                c.drawRect(-14f, 8.5f, 14f, 11f, f); c.drawRect(-12f, 11f, 12f, 13f, f)
            }
            "fuel" -> { // pump with hose
                c.drawRoundRect(-10f, -12f, 4f, 10f, 2f, 2f, f)
                c.drawRect(-7f, -9f, 1f, -3.5f, paint(bg))
                c.drawRect(-12f, 10f, 6f, 13f, f)
                c.drawPath(Path().apply { moveTo(4f, -6f); lineTo(9f, -6f); lineTo(9f, 6f) }, thin)
                c.drawCircle(9f, 8f, 2.2f, f)
            }
            "airport" -> { // plane
                c.drawPath(Path().apply { moveTo(0f, -2f); lineTo(-14f, 6f); lineTo(-14f, 9f); lineTo(0f, 3f); lineTo(14f, 9f); lineTo(14f, 6f); close() }, f)
                c.drawRoundRect(-2.5f, -13f, 2.5f, 13f, 2.5f, 2.5f, f)
                c.drawPath(Path().apply { moveTo(0f, 8f); lineTo(-6f, 13f); lineTo(6f, 13f); close() }, f)
            }
            "train" -> { // train front on rails
                c.drawRoundRect(-10f, -12f, 10f, 8f, 4f, 4f, f)
                c.drawRect(-7f, -8f, 7f, -2f, paint(bg))
                c.drawCircle(-5f, 3.2f, 1.7f, paint(bg)); c.drawCircle(5f, 3.2f, 1.7f, paint(bg))
                c.drawLine(-7f, 9f, -11f, 13f, thin); c.drawLine(7f, 9f, 11f, 13f, thin)
            }
            "ferry" -> { // boat
                c.drawPath(Path().apply { moveTo(-14f, 2f); lineTo(14f, 2f); lineTo(9f, 11f); lineTo(-9f, 11f); close() }, f)
                c.drawRoundRect(-7f, -5f, 7f, 1f, 1.5f, 1.5f, f)
                c.drawRect(-2f, -11f, 2f, -5f, f)
            }
            "car_rental" -> { // car, side view
                c.drawRoundRect(-14f, -1f, 14f, 8f, 3f, 3f, f)
                c.drawPath(Path().apply { moveTo(-9f, -1f); lineTo(-6f, -8f); lineTo(6f, -8f); lineTo(10f, -1f); close() }, f)
                val w = paint(bg)
                c.drawPath(Path().apply { moveTo(-6.5f, -1.8f); lineTo(-4.5f, -6.5f); lineTo(-0.8f, -6.5f); lineTo(-0.8f, -1.8f); close() }, w)
                c.drawPath(Path().apply { moveTo(0.8f, -1.8f); lineTo(0.8f, -6.5f); lineTo(4.6f, -6.5f); lineTo(7f, -1.8f); close() }, w)
                c.drawCircle(-8f, 9f, 4.6f, w); c.drawCircle(8f, 9f, 4.6f, w)
                c.drawCircle(-8f, 9f, 3.2f, f); c.drawCircle(8f, 9f, 3.2f, f)
            }
            "info" -> { // "i"
                c.drawCircle(0f, -9f, 2.9f, f)
                c.drawRoundRect(-2.6f, -4f, 2.6f, 12f, 1.5f, 1.5f, f)
            }
            "toilets" -> { // two figures
                c.drawCircle(-6.5f, -9.5f, 3f, f)
                c.drawRoundRect(-10.5f, -5f, -2.5f, 4f, 2f, 2f, f)
                c.drawRect(-9.5f, 4f, -7.3f, 12f, f); c.drawRect(-5.7f, 4f, -3.5f, 12f, f)
                c.drawCircle(6.5f, -9.5f, 3f, f)
                c.drawPath(Path().apply { moveTo(6.5f, -6f); lineTo(11.5f, 5f); lineTo(1.5f, 5f); close() }, f)
                c.drawRect(4.7f, 5f, 6.1f, 12f, f); c.drawRect(6.9f, 5f, 8.3f, 12f, f)
                c.drawLine(0f, -12f, 0f, 12f, paint(fg and 0x00FFFFFF or 0x55000000, Paint.Style.STROKE, 1.4f))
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

    /** On-screen size by zoom, shared by every pin layer so the selected pin matches the one it replaces. */
    fun sizeBase(): Expression = Expression.interpolate(Expression.linear(), Expression.zoom(),
        Expression.stop(14, 0.8f), Expression.stop(19, 1f))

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
        "lodging" to listOf("lodging", "hotel", "hostel", "motel", "guest_house", "bed_and_breakfast", "dormitory",
            "alpine_hut", "campsite", "camp_site", "caravan_site", "chalet", "apartments", "apartment", "holiday_home",
            "villa", "resort"),
        "food" to listOf("restaurant", "fast_food", "food", "food_court", "ice_cream"),
        "cafe" to listOf("cafe"),            // becomes "coffee" when the name says so, see [cat]
        "bakery" to listOf("bakery"),
        "bar" to listOf("bar", "pub", "beer", "alcohol_shop", "nightclub", "biergarten"),
        "attraction" to listOf("attraction", "monument", "castle", "viewpoint", "historic", "zoo", "theme_park",
            "amusement_park", "artwork"),
        "museum" to listOf("museum", "gallery", "art_gallery"),
        "beach" to listOf("beach"),
        "park" to listOf("park", "playground", "garden", "pitch", "stadium", "swimming", "golf", "sports_centre",
            "fitness_centre", "dog_park", "picnic_site", "nature_reserve"),
        "mall" to listOf("mall", "department_store"),
        "supermarket" to listOf("supermarket", "grocery", "marketplace"),
        "convenience" to listOf("convenience"),
        "shop" to listOf("shop", "clothing_store", "jewelry", "florist", "furniture", "bicycle", "butcher", "hardware",
            "mobile_phone", "optician", "bookstore", "gift"),
        "health" to listOf("hospital", "doctor", "dentist", "veterinary", "clinic"),
        "pharmacy" to listOf("pharmacy"),
        "atm" to listOf("atm"),
        "bank" to listOf("bank"),
        "civic" to listOf("post", "town_hall", "police", "fire_station", "courthouse", "embassy", "government"),
        "school" to listOf("school", "college", "university", "library", "kindergarten"),
        "fuel" to listOf("fuel"),
        "parking" to listOf("parking", "bicycle_parking"),
        "airport" to listOf("airport", "aerodrome"),
        "transit" to listOf("bus", "bus_station", "bus_stop", "aerialway"),
        "train" to listOf("railway", "subway", "tram_stop", "station"),
        "ferry" to listOf("ferry_terminal", "harbor"),
        "car_rental" to listOf("car_rental"),
        "info" to listOf("information", "tourist_information"),
        "toilets" to listOf("toilets", "toilet"),
    )

    /** A café whose name says coffee gets the takeaway-cup pin. */
    private val COFFEE_WORDS = listOf("coffee", "kape", "espresso", "barista")

    fun layers(style: Style): List<SymbolLayer> =
        style.layers.filterIsInstance<SymbolLayer>().filter { it.sourceLayer == "poi" }

    /** Category of a POI feature (Kotlin side, used when a pin is tapped). */
    fun cat(cls: String?, name: String? = null): String {
        val base = CLASSES.entries.firstOrNull { cls in it.value }?.key ?: "other"
        return if (base == "cafe" && name != null && COFFEE_WORDS.any { name.contains(it, ignoreCase = true) }) "coffee" else base
    }

    /** Pin category per style feature: by `class`, with the coffee-shop override by name. */
    private fun catExpr(map: (String) -> String): Expression {
        val words = COFFEE_WORDS.joinToString(",") { """["in","$it",["downcase",["to-string",["coalesce",["get","name"],""]]]]""" }
        val coffee = Expression.raw("""["all",["==",["get","class"],"cafe"],["any",$words]]""")
        return Expression.switchCase(coffee, Expression.literal(map("coffee")), byClass(map))
    }

    private fun byClass(map: (String) -> String): Expression {
        val v = ArrayList<Expression>()
        for ((cat, list) in CLASSES) for (c in list) { v.add(Expression.literal(c)); v.add(Expression.literal(map(cat))) }
        v.add(Expression.literal(map("other")))
        return Expression.match(Expression.get("class"), *v.toTypedArray())
    }

    fun restyle(style: Style) {
        val image = catExpr { "pin-$it" }
        val color = Expression.toColor(catExpr { PinCats.COLOR[it] ?: PinCats.DEFAULT })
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
