package org.example.test

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression

/** A refinement pill shown while its group is selected. A place matches it by tag or by a keyword in its name. */
class FilterOption(val label: String, val tags: List<String> = emptyList(), val keywords: List<String> = emptyList())

/**
 * One entry of the "All" dropdown. [classes] are the OpenMapTiles poi `class` / `subclass` values that belong to it.
 * [options] are the pills that appear next to the "All" pill while the group is selected (none yet for most groups).
 * Names are only checked on places that are in the group's [classes] to begin with.
 */
class FilterGroup(val label: String, val classes: List<String>, val options: List<FilterOption> = emptyList())

object FilterGroups {
    val ALL = listOf(
        FilterGroup("Stay & Accommodation",
            classes = listOf("lodging", "hotel", "hostel", "motel", "guest_house", "campsite", "camp_site",
                "caravan_site", "chalet", "apartments", "apartment", "holiday_home", "villa", "resort"),
            options = listOf(
                FilterOption("Hotels", tags = listOf("hotel")),
                FilterOption("Resorts", tags = listOf("resort"), keywords = listOf("resort")),
                FilterOption("Motels", tags = listOf("motel"), keywords = listOf("motel")),
                FilterOption("Boutique Hotels", keywords = listOf("boutique")),
                FilterOption("Apartments", tags = listOf("apartment", "apartments"),
                    keywords = listOf("apartment", "apartelle", "condotel", "condo")),
                FilterOption("Vacation Rentals", tags = listOf("holiday_home"),
                    keywords = listOf("vacation", "holiday home", "rental", "airbnb", "staycation")),
                FilterOption("Homestays", keywords = listOf("homestay", "home stay", "bed and breakfast", "b&b", "bnb")),
                FilterOption("Guesthouses", tags = listOf("guest_house", "guesthouse"),
                    keywords = listOf("guesthouse", "guest house", "pension")),
                FilterOption("Villas", tags = listOf("villa"), keywords = listOf("villa")),
                FilterOption("Camping & Glamping", tags = listOf("camp_site", "campsite", "caravan_site", "chalet"),
                    keywords = listOf("camp", "glamp", "caravan")),
            )),
        FilterGroup("Food & Dining",
            listOf("restaurant", "fast_food", "food", "bakery", "ice_cream", "food_court")),
        FilterGroup("Cafés & Drinks",
            listOf("cafe", "bar", "pub", "beer", "biergarten")),
        FilterGroup("Attractions & Sightseeing",
            listOf("attraction", "museum", "gallery", "art_gallery", "artwork", "monument", "castle", "viewpoint",
                "historic", "place_of_worship", "zoo")),
        FilterGroup("Nature & Outdoors",
            listOf("park", "garden", "dog_park", "picnic_site", "nature_reserve", "beach", "peak")),
        FilterGroup("Shopping",
            listOf("shop", "grocery", "department_store", "clothing_store", "jewelry", "florist", "convenience",
                "supermarket", "marketplace", "mall", "furniture", "bicycle", "butcher", "hardware", "mobile_phone",
                "optician", "bookstore", "gift")),
        FilterGroup("Activities & Experiences",
            listOf("playground", "pitch", "stadium", "swimming", "golf", "sports_centre", "fitness_centre",
                "amusement_park", "theme_park", "zoo")),
        FilterGroup("Transportation",
            listOf("bus", "railway", "subway", "tram_stop", "ferry_terminal", "airport", "aerialway", "harbor",
                "bus_station", "bus_stop", "station", "parking", "bicycle_parking")),
        FilterGroup("Essential Services",
            listOf("hospital", "pharmacy", "doctor", "dentist", "veterinary", "clinic", "bank", "atm", "post",
                "town_hall", "police", "fire_station", "courthouse", "embassy", "government", "school", "college",
                "university", "library", "kindergarten")),
        FilterGroup("Nightlife & Entertainment",
            listOf("nightclub", "bar", "pub", "cinema", "theatre", "casino", "karaoke")),
    )
}

/** Compose-side state of the filter row: picked groups and picked refinement pills, each in the order picked. */
class FilterUi(initialGroups: List<String> = emptyList(), initialOptions: List<String> = emptyList()) {
    val groups = mutableStateListOf<String>().apply { addAll(initialGroups) }
    val options = mutableStateListOf<String>().apply { addAll(initialOptions) }

    /** "All" with nothing picked, the group's name for one, "<first picked>…" for several. */
    val label: String
        get() = when (groups.size) { 0 -> "All"; 1 -> groups[0]; else -> groups[0] + "…" }

    /** Pills to show: the options of every picked group, in the order the groups were picked. */
    val visibleOptions: List<FilterOption>
        get() = groups.flatMap { g -> FilterGroups.ALL.firstOrNull { it.label == g }?.options ?: emptyList() }

    fun toggleGroup(group: String) {
        if (groups.remove(group)) {   // its pills disappear, so their picks must stop filtering too
            val gone = FilterGroups.ALL.firstOrNull { it.label == group }?.options?.map { it.label } ?: emptyList()
            options.removeAll(gone.toSet())
        } else groups.add(group)
    }
    fun toggleOption(option: String) { if (!options.remove(option)) options.add(option) }
    fun clear() { groups.clear(); options.clear() }
}

/**
 * Applies the filter to the map. Nothing picked: the map is untouched. Groups picked: only places of those groups
 * stay on the basemap's own place layers (a group with picked pills is narrowed to those pills). Of our own pin
 * layers the transport pins (terminals, parking) are hidden unless Transportation is picked; dropped pins and
 * entrances always stay.
 */
object PoiFilter {
    var groups: List<String> = emptyList()
        private set
    var options: List<String> = emptyList()
        private set
    private var original: Map<String, Expression?> = emptyMap()

    private val HIDDEN_PINS = listOf("jeepney", "tricycle", "uv", "terminal", "transit", "parking")

    private const val CLS = """["coalesce",["get","class"],""]"""
    private const val SUB = """["coalesce",["get","subclass"],""]"""
    private const val NAME = """["downcase",["to-string",["coalesce",["get","name"],""]]]"""

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    private fun lit(list: List<String>) = """["literal",[${list.joinToString(",") { q(it) }}]]"""
    private fun byTag(list: List<String>) = """["any",["in",$CLS,${lit(list)}],["in",$SUB,${lit(list)}]]"""

    private fun ours(): Expression {
        val any = ArrayList<String>()
        for (g in FilterGroups.ALL.filter { it.label in groups }) {
            val picked = g.options.filter { it.label in options }
            if (picked.isEmpty()) { any.add(byTag(g.classes)); continue }
            val opt = ArrayList<String>()
            for (o in picked) {
                if (o.tags.isNotEmpty()) opt.add(byTag(o.tags))
                for (k in o.keywords) opt.add("""["in",${q(k)},$NAME]""")
            }
            any.add("""["all",${byTag(g.classes)},["any",${opt.joinToString(",")}]]""")
        }
        return Expression.raw("""["any",${any.joinToString(",")}]""")
    }

    /** The style's own filter for one place layer, narrowed by the picked groups. Null = no filter at all. */
    fun filterFor(layerId: String): Expression? {
        val o = original[layerId]
        if (groups.isEmpty()) return o
        return if (o != null) Expression.all(o, ours()) else ours()
    }

    /** Filter for our own pin layers (dropped pins, entrances, parking, terminals). */
    fun mainFilter(): Expression =
        if (groups.isEmpty() || "Transportation" in groups) Expression.literal(true)
        else Expression.raw("""["!",["in",["coalesce",["get","cat"],""],${lit(HIDDEN_PINS)}]]""")

    /** A style (re)loaded: remember the place layers' own filters, then put the current selection back on. */
    fun onStyleLoaded(style: Style) {
        original = PoiPins.layers(style).associate { it.id to it.filter }
        apply(style)
    }

    fun set(style: Style, groups: List<String>, options: List<String>) {
        this.groups = groups.toList(); this.options = options.toList(); apply(style)
    }

    fun apply(style: Style) {
        for (l in PoiPins.layers(style)) l.setFilter(filterFor(l.id) ?: Expression.literal(true))
        for (id in listOf(PinSymbols.LAYER, PinSymbols.LAYER_FULL))
            (style.getLayer(id) as? org.maplibre.android.style.layers.SymbolLayer)?.setFilter(mainFilter())
    }
}

private val Royal = Color(0xFF2563EB)

/** "All ▾" pill (dropdown of the groups), then the pills of every picked group that has any. */
@Composable
fun FilterBar(ui: FilterUi, onChange: () -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Row(
        modifier.horizontalScroll(rememberScrollState()).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            FilterPill(ui.label, ui.groups.isNotEmpty(), chevron = true, open = open) { open = true }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(
                    text = { Text("All") },
                    leadingIcon = { Checkbox(checked = ui.groups.isEmpty(), onCheckedChange = null) },
                    onClick = { ui.clear(); onChange() },
                )
                HorizontalDivider()
                FilterGroups.ALL.forEach { g ->
                    DropdownMenuItem(
                        text = { Text(g.label) },
                        leadingIcon = { Checkbox(checked = g.label in ui.groups, onCheckedChange = null) },
                        onClick = { ui.toggleGroup(g.label); onChange() },
                    )
                }
            }
        }
        ui.visibleOptions.forEach { o ->
            FilterPill(o.label, o.label in ui.options) { ui.toggleOption(o.label); onChange() }
        }
    }
}

@Composable
private fun FilterPill(text: String, selected: Boolean, chevron: Boolean = false, open: Boolean = false, onClick: () -> Unit) {
    val fg = if (selected) Color.White else MaterialTheme.colorScheme.onSurface
    Surface(
        shape = CircleShape,
        color = if (selected) Royal else MaterialTheme.colorScheme.surface,
        contentColor = fg,
        shadowElevation = 3.dp,
        border = if (selected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            Modifier.clickable(onClick = onClick).padding(start = 14.dp, end = if (chevron) 8.dp else 14.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            if (chevron) { Spacer(Modifier.width(2.dp)); Chevron(fg, open) }
        }
    }
}

@Composable
private fun Chevron(color: Color, open: Boolean) {
    Canvas(Modifier.size(18.dp).rotate(if (open) 180f else 0f)) {
        val w = size.width; val h = size.height
        val p = Path().apply { moveTo(w * 0.25f, h * 0.40f); lineTo(w * 0.5f, h * 0.65f); lineTo(w * 0.75f, h * 0.40f) }
        drawPath(p, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
