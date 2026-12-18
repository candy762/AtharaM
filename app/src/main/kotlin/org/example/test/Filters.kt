package org.example.test

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.SymbolLayer

/**
 * One filter pill. A basemap place (OpenMapTiles poi layer) matches when its `class` or `subclass` is in [tags], or
 * when its lower-cased name contains one of [keywords] (for kinds OSM has no tag for). [keywordScope] limits the
 * name check to places of those classes, so "beach" in a hotel's name doesn't count as a beach. With [needBoth] a
 * place must match a tag AND a keyword (Coffee Shops = cafés whose name says coffee). [pins] are the categories of
 * our own pins (parking points, terminals...) that stay visible while the pill is picked.
 */
class PlaceFilter(
    val label: String,
    val cat: String,   // the pin category (colour) this kind uses
    val tags: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val keywordScope: List<String> = emptyList(),
    val needBoth: Boolean = false,
    val pins: List<String> = emptyList(),
)

object PlaceFilters {
    private val TERMINAL_PINS = listOf("jeepney", "tricycle", "uv", "terminal", "transit")

    val ALL = listOf(
        PlaceFilter("Hotels", "lodging", tags = listOf("hotel")),
        PlaceFilter("Restaurants", "food", tags = listOf("restaurant", "fast_food", "food_court")),
        PlaceFilter("Cafés", "cafe", tags = listOf("cafe")),
        PlaceFilter("Coffee Shops", "coffee", tags = listOf("cafe"), keywords = listOf("coffee", "kape", "espresso", "barista"), needBoth = true),
        PlaceFilter("Bars", "bar", tags = listOf("bar", "pub", "biergarten")),
        PlaceFilter("Bakeries", "bakery", tags = listOf("bakery")),
        PlaceFilter("Tourist Attractions", "attraction", tags = listOf("attraction", "monument", "castle", "viewpoint", "zoo", "theme_park", "amusement_park", "historic")),
        PlaceFilter("Museums", "museum", tags = listOf("museum", "gallery", "art_gallery")),
        PlaceFilter("Beaches", "beach", tags = listOf("beach"), keywords = listOf("beach"),
            keywordScope = listOf("attraction", "park", "beach", "viewpoint", "pitch")),
        PlaceFilter("Parks", "park", tags = listOf("park", "garden", "dog_park", "nature_reserve")),
        PlaceFilter("Shopping Malls", "mall", tags = listOf("mall", "department_store"), keywords = listOf("mall"), keywordScope = listOf("shop")),
        PlaceFilter("Supermarkets", "supermarket", tags = listOf("supermarket", "grocery")),
        PlaceFilter("Convenience Stores", "convenience", tags = listOf("convenience")),
        PlaceFilter("Hospitals", "health", tags = listOf("hospital")),
        PlaceFilter("Pharmacies", "pharmacy", tags = listOf("pharmacy")),
        PlaceFilter("ATMs", "atm", tags = listOf("atm")),
        PlaceFilter("Banks", "bank", tags = listOf("bank")),
        PlaceFilter("Gas Stations", "fuel", tags = listOf("fuel")),
        PlaceFilter("Parking Lots", "parking", tags = listOf("parking"), pins = listOf("parking")),
        PlaceFilter("Airports", "airport", tags = listOf("airport", "aerodrome"), pins = listOf("transit")),
        PlaceFilter("Bus Stations", "transit", tags = listOf("bus_station"), pins = TERMINAL_PINS),
        PlaceFilter("Train Stations", "train", tags = listOf("railway", "station", "subway", "tram_stop"), pins = listOf("transit")),
        PlaceFilter("Ferry Terminals", "ferry", tags = listOf("ferry_terminal"), pins = listOf("transit")),
        PlaceFilter("Car Rentals", "car_rental", tags = listOf("car_rental"), keywords = listOf("car rental", "rent a car", "rent-a-car", "car hire")),
        PlaceFilter("Tourist Information Centers", "info", tags = listOf("information", "tourist_information"),
            keywords = listOf("tourist information", "tourist info", "tourism office", "visitor center", "visitor centre")),
        PlaceFilter("Public Restrooms", "toilets", tags = listOf("toilets", "toilet"),
            keywords = listOf("restroom", "public toilet", "comfort room")),
    )
}

/** Compose-side state of the pill row: the picked pills, in the order they were picked. */
class FilterUi(initial: List<String> = emptyList()) {
    val selected = mutableStateListOf<String>().apply { addAll(initial) }
    fun toggle(label: String) { if (!selected.remove(label)) selected.add(label) }
}

/**
 * Applies the filter to the map. Nothing picked: the map is untouched. Pills picked: only places matching at least
 * one of them stay on the basemap's own place layers. Of our own pin layers (dropped pins, entrances, parking
 * points, transit terminals) dropped pins and entrances always stay; the others stay only if a picked pill owns them.
 */
object PoiFilter {
    var active: List<String> = emptyList()
        private set
    private var original: Map<String, Expression?> = emptyMap()

    private val ALWAYS_HIDDEN_PINS = listOf("jeepney", "tricycle", "uv", "terminal", "transit", "parking")

    private const val CLS = """["coalesce",["get","class"],""]"""
    private const val SUB = """["coalesce",["get","subclass"],""]"""
    // local name + English name, lower-cased, so keywords match either
    private const val NAME = """["downcase",["concat",["to-string",["coalesce",["get","name"],""]]," ",["to-string",["coalesce",["get","name_en"],""]]]]"""

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    private fun lit(list: List<String>) = """["literal",[${list.joinToString(",") { q(it) }}]]"""
    private fun byTag(list: List<String>) = """["any",["in",$CLS,${lit(list)}],["in",$SUB,${lit(list)}]]"""

    private fun matchOf(f: PlaceFilter): String? {
        val tag = if (f.tags.isNotEmpty()) byTag(f.tags) else null
        var kw = if (f.keywords.isNotEmpty()) """["any",${f.keywords.joinToString(",") { """["in",${q(it)},$NAME]""" }}]""" else null
        if (kw != null && f.keywordScope.isNotEmpty()) kw = """["all",${byTag(f.keywordScope)},$kw]"""
        return when {
            tag != null && kw != null -> if (f.needBoth) """["all",$tag,$kw]""" else """["any",$tag,$kw]"""
            else -> tag ?: kw
        }
    }

    private fun ours(): Expression {
        val any = PlaceFilters.ALL.filter { it.label in active }.mapNotNull { matchOf(it) }
        return Expression.raw("""["any",${any.joinToString(",")}]""")
    }

    /** The style's own filter for one place layer, narrowed by the picked pills. Null = no filter at all. */
    fun filterFor(layerId: String): Expression? {
        val o = original[layerId]
        if (active.isEmpty()) return o
        return if (o != null) Expression.all(o, ours()) else ours()
    }

    /** Filter for our own pin layers. */
    fun mainFilter(): Expression {
        if (active.isEmpty()) return Expression.literal(true)
        val keep = PlaceFilters.ALL.filter { it.label in active }.flatMap { it.pins }.toSet()
        val hidden = ALWAYS_HIDDEN_PINS.filter { it !in keep }
        if (hidden.isEmpty()) return Expression.literal(true)
        return Expression.raw("""["!",["in",["coalesce",["get","cat"],""],${lit(hidden)}]]""")
    }

    /** A style (re)loaded: remember the place layers' own filters, then put the current selection back on. */
    fun onStyleLoaded(style: Style) {
        original = PoiPins.layers(style).associate { it.id to it.filter }
        apply(style)
    }

    fun set(style: Style, selected: List<String>) { active = selected.toList(); apply(style) }

    fun apply(style: Style) {
        for (l in PoiPins.layers(style)) l.setFilter(filterFor(l.id) ?: Expression.literal(true))
        for (id in listOf(PinSymbols.LAYER, PinSymbols.LAYER_FULL))
            (style.getLayer(id) as? SymbolLayer)?.setFilter(mainFilter())
    }
}

/** One horizontally scrolling row of pills; picked pills move to the front, in the order they were picked. */
@Composable
fun FilterBar(ui: FilterUi, onChange: () -> Unit, modifier: Modifier = Modifier) {
    val scroll = rememberScrollState()
    LaunchedEffect(ui.selected.size) { scroll.animateScrollTo(0) }   // show the front of the row after a change
    val byLabel = PlaceFilters.ALL.associateBy { it.label }
    val ordered = ui.selected.mapNotNull { byLabel[it] } + PlaceFilters.ALL.filter { it.label !in ui.selected }
    Row(
        modifier.horizontalScroll(scroll).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        ordered.forEach { f ->
            val picked = f.label in ui.selected
            FilterPill(f.label, picked, Color(android.graphics.Color.parseColor(PinCats.COLOR[f.cat] ?: PinCats.DEFAULT))) {
                ui.toggle(f.label); onChange()
            }
        }
    }
}

@Composable
private fun FilterPill(text: String, selected: Boolean, accent: Color, onClick: () -> Unit) {
    val fg = if (selected) Color.White else MaterialTheme.colorScheme.onSurface
    Surface(
        shape = CircleShape,
        color = if (selected) accent else MaterialTheme.colorScheme.surface,
        contentColor = fg,
        shadowElevation = 3.dp,
        border = if (selected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(text, Modifier.clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}
