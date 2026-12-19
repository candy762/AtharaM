package org.example.test

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.VectorSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.Point

/**
 * One always-visible filter pill. A place matches it when its OpenMapTiles poi `class` / `subclass` is in [tags]
 * (optionally narrowed by its name, see [nameRequired] / [nameExcluded]), or when its name contains a [keywords] entry.
 * [icon] is shown before the label on the pill. [ownPins] are the `cat` values of our own pin layers that stay visible while this pill is picked.
 */
class FilterOption(
    val label: String,
    val icon: ImageVector,
    val tags: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val nameRequired: List<String> = emptyList(),
    val nameExcluded: List<String> = emptyList(),
    val ownPins: List<String> = emptyList(),
) {
    /** Dropped pins have no category, only a title: match it by whole words, the way names are matched on the map. */
    fun matchesTitle(title: String): Boolean {
        val t = title.lowercase()
        fun has(term: String) = Regex("\\b" + Regex.escape(term.replace('_', ' ').lowercase())).containsMatchIn(t)
        if (nameExcluded.any { has(it) }) return false
        if (nameRequired.isNotEmpty()) return tags.isNotEmpty() && nameRequired.any { has(it) }
        return tags.any { has(it) } || keywords.any { has(it) }
    }
}

object FilterOptions {
    private val COFFEE = listOf("coffee", "kape", "kapé", "kapihan", "espresso", "barista", "roaster", "starbucks", "dunkin")

    val ALL = listOf(
        FilterOption("Hotels", Icons.Rounded.Hotel, tags = listOf("hotel", "motel", "resort")),
        FilterOption("Restaurants", Icons.Rounded.Restaurant, tags = listOf("restaurant", "fast_food", "food_court")),
        FilterOption("Cafés", Icons.Rounded.LocalCafe, tags = listOf("cafe"), keywords = COFFEE),
        FilterOption("Bars", Icons.Rounded.LocalBar, tags = listOf("bar", "pub", "beer", "biergarten", "nightclub")),
        FilterOption("Bakeries", Icons.Rounded.BakeryDining, tags = listOf("bakery"), keywords = listOf("bakery", "panaderia", "bakeshop")),
        FilterOption("Tourist Attractions", Icons.Rounded.Attractions, tags = listOf("attraction", "viewpoint", "monument", "castle", "ruins", "zoo",
            "theme_park", "aquarium", "artwork", "memorial", "landmark")),
        FilterOption("Museums", Icons.Rounded.Museum, tags = listOf("museum", "gallery", "art_gallery")),
        FilterOption("Beaches", Icons.Rounded.BeachAccess, tags = listOf("beach"), keywords = listOf("beach")),
        FilterOption("Parks", Icons.Rounded.Park, tags = listOf("park", "playground", "garden", "dog_park", "nature_reserve", "picnic_site")),
        FilterOption("Shopping Malls", Icons.Rounded.LocalMall, tags = listOf("mall", "department_store"), keywords = listOf("mall")),
        FilterOption("Supermarkets", Icons.Rounded.LocalGroceryStore, tags = listOf("supermarket", "grocery"), keywords = listOf("supermarket")),
        FilterOption("Convenience Stores", Icons.Rounded.Storefront, tags = listOf("convenience"),
            keywords = listOf("7-eleven", "7 eleven", "ministop", "familymart", "family mart", "convenience")),
        FilterOption("Hospitals", Icons.Rounded.LocalHospital, tags = listOf("hospital", "clinic"), keywords = listOf("hospital")),
        FilterOption("Pharmacies", Icons.Rounded.LocalPharmacy, tags = listOf("pharmacy", "chemist"),
            keywords = listOf("pharmacy", "botika", "drugstore", "mercury drug")),
        FilterOption("ATMs", Icons.Rounded.Atm, tags = listOf("atm")),
        FilterOption("Gas Stations", Icons.Rounded.LocalGasStation, tags = listOf("fuel", "gas", "gas_station"),
            keywords = listOf("petron", "shell", "caltex", "gas station")),
        FilterOption("Parking Areas", Icons.Rounded.LocalParking, tags = listOf("parking"), ownPins = listOf("parking")),
        FilterOption("Airports", Icons.Rounded.Flight, tags = listOf("airport", "aerodrome"), keywords = listOf("airport"),
            ownPins = listOf("transit", "terminal")),
        FilterOption("Bus Terminals", Icons.Rounded.DirectionsBus, tags = listOf("bus_station"), keywords = listOf("bus terminal", "bus station"),
            ownPins = listOf("transit", "terminal", "jeepney", "tricycle", "uv")),
        FilterOption("Train Stations", Icons.Rounded.Train, tags = listOf("railway", "subway", "tram_stop", "station"),
            ownPins = listOf("transit", "terminal")),
        FilterOption("Ferry Terminals", Icons.Rounded.DirectionsBoat, tags = listOf("ferry_terminal"), keywords = listOf("ferry"),
            ownPins = listOf("transit", "terminal")),
        FilterOption("Car Rentals", Icons.Rounded.CarRental, tags = listOf("car_rental"), keywords = listOf("car rental", "rent a car")),
        FilterOption("Public Restrooms", Icons.Rounded.Wc, tags = listOf("toilets", "toilet"),
            keywords = listOf("restroom", "comfort room", "public toilet")),
        FilterOption("Tourist Information Centers", Icons.Rounded.Info, tags = listOf("information", "tourist_information"),
            keywords = listOf("tourist information", "visitor center", "visitor centre", "tourism office")),
    )
}

/** Compose-side state of the pill row: the picked pills, in the order picked. */
class FilterUi(initialOptions: List<String> = emptyList()) {
    val options = mutableStateListOf<String>().apply { addAll(initialOptions) }

    fun toggleOption(option: String) { if (!options.remove(option)) options.add(option) }
    fun clear() { options.clear() }
}

/**
 * Applies the filter to the map. Nothing picked: the map is untouched. Pills picked: only places matching at least
 * one picked pill stay on the basemap's own place layers. Of our own pin layers the transport pins (terminals,
 * parking) are hidden unless a picked pill lists them in [FilterOption.ownPins]; dropped pins and entrances always stay.
 */
object PoiFilter {
    var options: List<String> = emptyList()
        private set
    private var original: Map<String, Expression?> = emptyMap()
    private var originalMinZoom: Map<String, Float> = emptyMap()

    private val HIDDEN_PINS = listOf("jeepney", "tricycle", "uv", "terminal", "transit", "parking")

    private const val CLS = """["coalesce",["get","class"],""]"""
    private const val SUB = """["coalesce",["get","subclass"],""]"""
    // local name + English name, lower-cased, so keywords match either
    private const val NAME = """["downcase",["concat",["to-string",["coalesce",["get","name"],""]]," ",["to-string",["coalesce",["get","name_en"],""]]]]"""

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    private fun lit(list: List<String>) = """["literal",[${list.joinToString(",") { q(it) }}]]"""
    private fun byTag(list: List<String>) = """["any",["in",$CLS,${lit(list)}],["in",$SUB,${lit(list)}]]"""
    private fun nameHas(list: List<String>) = """["any",${list.joinToString(",") { """["in",${q(it)},$NAME]""" }}]"""

    private fun selected(): List<FilterOption> = FilterOptions.ALL.filter { it.label in options }

    private fun ours(): Expression {
        val any = ArrayList<String>()
        for (o in selected()) {
            if (o.tags.isNotEmpty()) {
                val parts = arrayListOf(byTag(o.tags))
                if (o.nameRequired.isNotEmpty()) parts.add(nameHas(o.nameRequired))
                if (o.nameExcluded.isNotEmpty()) parts.add("""["!",${nameHas(o.nameExcluded)}]""")
                any.add(if (parts.size == 1) parts[0] else """["all",${parts.joinToString(",")}]""")
            }
            if (o.keywords.isNotEmpty()) any.add(nameHas(o.keywords))
        }
        return Expression.raw("""["any",${any.joinToString(",")}]""")
    }

    /**
     * The closest place to [center] that matches the picked pills, among the places currently loaded on the map
     * (the vector tiles in memory), or null when nothing matches or nothing is picked.
     */
    fun nearest(style: Style, center: LatLng): Feature? {
        if (options.isEmpty()) return null
        val expr = ours()
        val cosLat = Math.cos(Math.toRadians(center.latitude))
        var best: Feature? = null
        var bestD = Double.MAX_VALUE
        for (src in PoiPins.layers(style).map { it.sourceId }.distinct()) {
            val vs = style.getSourceAs<VectorSource>(src) ?: continue
            for (f in vs.querySourceFeatures(arrayOf("poi"), expr)) {
                val g = f.geometry() as? Point ?: continue
                val dx = (g.longitude() - center.longitude) * cosLat
                val dy = g.latitude() - center.latitude
                val d = dx * dx + dy * dy
                if (d < bestD) { bestD = d; best = f }
            }
        }
        return best
    }

    /** True when a dropped pin's [title] matches at least one picked pill. */
    fun matchesPin(title: String): Boolean = selected().any { it.matchesTitle(title) }

    /** Squared flat-earth distance between two points, only for comparing which is closer. */
    fun distSq(center: LatLng, lat: Double, lon: Double): Double {
        val dx = (lon - center.longitude) * Math.cos(Math.toRadians(center.latitude))
        val dy = lat - center.latitude
        return dx * dx + dy * dy
    }

    /** The style's own filter for one place layer, narrowed by the picked pills. Null = no filter at all. */
    fun filterFor(layerId: String): Expression? {
        val o = original[layerId]
        if (options.isEmpty()) return o
        return if (o != null) Expression.all(o, ours()) else ours()
    }

    /** Filter for our own pin layers (dropped pins, entrances, parking, terminals). */
    fun mainFilter(): Expression {
        if (options.isEmpty()) return Expression.literal(true)
        val shown = selected().flatMap { it.ownPins }.toSet()
        val hidden = HIDDEN_PINS.filter { it !in shown }
        if (hidden.isEmpty()) return Expression.literal(true)
        return Expression.raw("""["!",["in",["coalesce",["get","cat"],""],${lit(hidden)}]]""")
    }

    /** A style (re)loaded: remember the place layers' own filters, then put the current selection back on. */
    fun onStyleLoaded(style: Style) {
        original = PoiPins.layers(style).associate { it.id to it.filter }
        originalMinZoom = PoiPins.layers(style).associate { it.id to it.minZoom }
        apply(style)
    }

    fun set(style: Style, options: List<String>) {
        this.options = options.toList(); apply(style)
    }

    fun apply(style: Style) {
        val filtered = options.isNotEmpty()
        for (l in PoiPins.layers(style)) {
            l.setFilter(filterFor(l.id) ?: Expression.literal(true))
            // Filtered: every matching place keeps its pin at any zoom the tiles have it (no zoom threshold, no
            // collision thinning; names are dropped before pins are). Unfiltered: the style's own thinning, but
            // names yield before pins do and pins reserve less room, so zooming out thins them gradually.
            originalMinZoom[l.id]?.let { z -> l.minZoom = if (filtered) 0f else z }
            l.setProperties(
                PropertyFactory.iconAllowOverlap(filtered),
                PropertyFactory.textOptional(true),
                PropertyFactory.iconPadding(if (filtered) 0f else 1f),
            )
        }
        for (id in listOf(PinSymbols.LAYER, PinSymbols.LAYER_FULL)) {
            val l = style.getLayer(id) as? SymbolLayer ?: continue
            l.setFilter(mainFilter())
            if (id == PinSymbols.LAYER) {   // the zoom 15-19 layer: no thinning, and starting earlier, while filtered
                l.minZoom = if (filtered) PinSymbols.FILTER_MIN_ZOOM else PinSymbols.MIN_ZOOM
                l.setProperties(PropertyFactory.iconAllowOverlap(filtered))
            }
        }
    }
}

private val Royal = Color(0xFF2563EB)

/**
 * Always-visible, horizontally scrolling row of multi-select category pills. Picked pills slide to the front, and the
 * row fades out at an edge that has more to scroll.
 */
@Composable
fun FilterBar(ui: FilterUi, onChange: () -> Unit, modifier: Modifier = Modifier) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // picked pills first (in the order picked), then the rest in their fixed order
    val picked = ui.options.mapNotNull { l -> FilterOptions.ALL.firstOrNull { it.label == l } }
    val ordered = picked + FilterOptions.ALL.filter { it.label !in ui.options }
    LazyRow(
        state = list,
        modifier = modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val w = 24.dp.toPx()
                if (list.canScrollBackward) drawRect(
                    Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = w),
                    size = Size(w, size.height), blendMode = BlendMode.DstIn,
                )
                if (list.canScrollForward) drawRect(
                    Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - w, endX = size.width),
                    topLeft = Offset(size.width - w, 0f), size = Size(w, size.height), blendMode = BlendMode.DstIn,
                )
            },
        contentPadding = PaddingValues(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(ordered, key = { it.label }) { o ->
            FilterPill(o.label, o.icon, o.label in ui.options, Modifier.animateItem()) {
                ui.toggleOption(o.label)
                scope.launch { list.animateScrollToItem(0) } // picked pills are moved to the front: show them
                onChange()
            }
        }
    }
}

@Composable
private fun FilterPill(text: String, icon: ImageVector, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val fg = if (selected) Color.White else Color(0xFF1F2937)
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = if (selected) Royal else Color(0xFFEDEFF2), // light gray tint
        contentColor = fg,
        shadowElevation = 0.dp,
    ) {
        Row(
            Modifier.clickable(onClick = onClick).padding(start = 10.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp)) // tinted by contentColor, like the text
            Spacer(Modifier.width(6.dp))
            Text(text, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}
