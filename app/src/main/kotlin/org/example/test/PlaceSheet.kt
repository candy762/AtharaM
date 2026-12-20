package org.example.test

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AColor
import android.graphics.PointF
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.geojson.Feature
import org.maplibre.geojson.Point
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** What the sheet shows about a selected pin. [cat] is the pin category (see PinCats). */
data class PlaceInfo(val pid: String, val name: String, val cat: String, val lat: Double, val lon: Double)

/** Plain-language wording for pin categories (no technical terms). */
object PlaceLabels {
    fun label(cat: String): String = when (cat) {
        "lodging" -> "Place to stay"
        "food" -> "Food & drink"
        "bar" -> "Bar"
        "shop" -> "Shop"
        "parking" -> "Parking"
        "park" -> "Park"
        "health" -> "Health & medical"
        "transit" -> "Transport"
        "school" -> "School"
        "civic" -> "Public service"
        "drop" -> "Your pin"
        "entrance_main" -> "Main entrance"
        "entrance_service" -> "Service entrance"
        "entrance_emergency" -> "Emergency entrance"
        "entrance_exit" -> "Exit"
        "entrance_parking" -> "Parking entrance"
        else -> if (cat.startsWith("entrance")) "Entrance" else "Place"
    }

    fun blurb(cat: String): String = when (cat) {
        "lodging" -> "A place to stay overnight."
        "food" -> "Somewhere to eat or have a drink."
        "bar" -> "A place for drinks and socialising."
        "shop" -> "A place to shop."
        "parking" -> "A place to leave your vehicle."
        "park" -> "An outdoor place to relax."
        "health" -> "Medical care or a pharmacy."
        "transit" -> "A place to catch a ride."
        "school" -> "A place for learning."
        "civic" -> "An office or public service."
        "drop" -> "A pin you placed on the map."
        else -> if (cat.startsWith("entrance")) "A way in or out of a building or area." else "A place on the map."
    }
}

/** Sheet height: about as tall as a phone keyboard. */
object PlaceSheetSpec {
    fun heightDp(screenHeightDp: Int): Float = (screenHeightDp * 0.38f).coerceIn(300f, 360f)
}

/** The common pin feature (see PinAnim.normalize) -> sheet info. Null for transit terminals (they keep their own card). */
fun placeInfoOf(f: Feature?): PlaceInfo? {
    f ?: return null
    val pid = f.getStringProperty("pid") ?: return null
    if (pid.startsWith("transit:")) return null
    val g = f.geometry() as? Point ?: return null
    val cat = f.getStringProperty("cat") ?: "other"
    val name = f.getStringProperty("name")?.takeIf { it.isNotBlank() } ?: PlaceLabels.label(cat)
    return PlaceInfo(pid, name, cat, g.latitude(), g.longitude())
}

/** Nudge the map so the selected pin stays visible above the sheet. */
fun revealAbove(map: MapLibreMap, lat: Double, lon: Double, sheetPx: Float, viewH: Float) {
    val p = map.projection.toScreenLocation(LatLng(lat, lon))
    if (p.y > viewH - sheetPx - 120f) {
        val target = (viewH - sheetPx) * 0.55f
        val centre = map.cameraPosition.target ?: return
        val c = map.projection.toScreenLocation(centre)
        // move the camera centre down by the amount the pin has to rise (MapLibre has no scrollBy)
        val moved = map.projection.fromScreenLocation(PointF(c.x, c.y + (p.y - target)))
        map.easeCamera(CameraUpdateFactory.newLatLng(moved), 400)
    }
}

private fun distanceText(m: Float): String =
    if (m < 1000f) "${(m / 10f).toInt().coerceAtLeast(1) * 10} m away" else "%.1f km away".format(Locale.US, m / 1000f)

/**
 * Light bottom sheet about the selected pin: a picture (a photo when the place has one, otherwise a category
 * illustration), the name, what kind of place it is and how far away. Fixed height, rounded top corners, an X at the
 * top right. [onRemove] is only given for pins the user dropped.
 */
@Composable
fun PlaceSheet(
    info: PlaceInfo,
    distanceM: Float?,
    onClose: () -> Unit,
    onRemove: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val tint = Color(AColor.parseColor(PinCats.COLOR[info.cat] ?: PinCats.DEFAULT))
    val ink = Color(0xFF1B2430)
    val sheetH = PlaceSheetSpec.heightDp(LocalConfiguration.current.screenHeightDp).dp
    val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    val art = remember(info.cat) {
        PinImages.illustration(AColor.parseColor(PinCats.COLOR[info.cat] ?: PinCats.DEFAULT), PinCats.glyph(info.cat), 252).asImageBitmap()
    }
    val photo by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, info.pid) {
        value = withContext(Dispatchers.IO) { PlacePhoto.find(info.name, info.lat, info.lon, info.cat)?.asImageBitmap() }
    }

    Surface(
        modifier = modifier.fillMaxWidth().height(sheetH + nav),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        color = Color.White,
        contentColor = ink,
        shadowElevation = 12.dp,
    ) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                // picture
                Box(
                    Modifier.fillMaxWidth().height(128.dp).background(tint.copy(alpha = 0.18f)),
                    contentAlignment = Alignment.Center,
                ) {
                    val p = photo
                    if (p != null) Image(p, contentDescription = info.name, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else Image(art, contentDescription = null, modifier = Modifier.size(84.dp))
                }
                // basic information
                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                        .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 12.dp + nav),
                ) {
                    Text(info.name, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.clip(RoundedCornerShape(8.dp)).background(tint.copy(alpha = 0.14f)).padding(horizontal = 10.dp, vertical = 4.dp)) {
                            Text(PlaceLabels.label(info.cat), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = lerp(tint, Color.Black, 0.35f))
                        }
                        if (distanceM != null) Text("   " + distanceText(distanceM), fontSize = 14.sp, color = Color(0xFF5B6675))
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(PlaceLabels.blurb(info.cat), fontSize = 15.sp, color = Color(0xFF3A4452))
                    if (onRemove != null) TextButton(onClick = onRemove, contentPadding = PaddingValues(0.dp)) { Text("Remove this pin") }
                }
            }
            // X: close the sheet (and un-select the pin)
            Box(
                Modifier.align(Alignment.TopEnd).padding(12.dp).size(36.dp).clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.92f)).clickable(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Default.Close, contentDescription = "Close", tint = ink, modifier = Modifier.size(20.dp)) }
        }
    }
}

/**
 * Best-effort photo for a place: looks the place up on OpenStreetMap (Overpass) by name near the pin and uses its
 * `image` or `wikimedia_commons` tag when it has one. Needs internet; returns null when there is no photo or no
 * connection, and the sheet then shows the category illustration instead.
 */
object PlacePhoto {
    private val ENDPOINTS = listOf("https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter")
    private const val UA = "org.example.test-maplibre-demo/1.0"
    private val cache = HashMap<String, Bitmap?>()

    fun find(name: String, lat: Double, lon: Double, cat: String): Bitmap? {
        if (name.isBlank() || cat == "drop" || cat.startsWith("entrance") || name == PlaceLabels.label(cat)) return null
        val key = "$name|" + "%.4f|%.4f".format(Locale.US, lat, lon)
        synchronized(cache) { if (cache.containsKey(key)) return cache[key] }
        return try {
            val bmp = photoUrl(name, lat, lon)?.let(::download)
            synchronized(cache) { cache[key] = bmp }   // only a completed lookup is remembered (a failed one may retry)
            bmp
        } catch (e: Exception) { null }
    }

    private fun photoUrl(name: String, lat: Double, lon: Double): String? {
        val esc = name.replace("\\", "\\\\").replace("\"", "\\\"")
        val query = "[out:json][timeout:10];nwr(around:80,%.6f,%.6f)[\"name\"=\"%s\"];out tags 5;".format(Locale.US, lat, lon, esc)
        val body = "data=" + URLEncoder.encode(query, "UTF-8")
        var last: Exception = IllegalStateException("no endpoint")
        for (ep in ENDPOINTS) {
            val c = URL(ep).openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"; c.doOutput = true
                c.connectTimeout = 8_000; c.readTimeout = 15_000
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                c.setRequestProperty("User-Agent", UA)
                c.outputStream.use { it.write(body.toByteArray()) }
                if (c.responseCode != 200) { last = IllegalStateException("Overpass HTTP ${c.responseCode}"); continue }
                val els = JSONObject(c.inputStream.bufferedReader().readText()).optJSONArray("elements") ?: return null
                for (i in 0 until els.length()) {
                    val tags = els.getJSONObject(i).optJSONObject("tags") ?: continue
                    val commons = tags.optString("wikimedia_commons")
                    val image = tags.optString("image")
                    when {
                        commons.startsWith("File:") -> return commonsUrl(commons.removePrefix("File:"))
                        image.contains("commons.wikimedia.org/wiki/File:") -> return commonsUrl(image.substringAfter("/wiki/File:"))
                        image.startsWith("https://") -> return image
                    }
                }
                return null
            } catch (e: Exception) { last = e } finally { c.disconnect() }
        }
        throw last
    }

    private fun commonsUrl(file: String) =
        "https://commons.wikimedia.org/wiki/Special:FilePath/" +
            URLEncoder.encode(file.replace(' ', '_'), "UTF-8").replace("+", "%20") + "?width=720"

    private fun download(url: String): Bitmap? {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8_000; c.readTimeout = 15_000; c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", UA)
            if (c.responseCode != 200) return null
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            c.inputStream.use { s ->
                while (true) {
                    val n = s.read(buf); if (n <= 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 6_000_000) return null   // too large to be worth it
                }
            }
            val bytes = out.toByteArray()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 1100) sample *= 2
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } finally { c.disconnect() }
    }
}
