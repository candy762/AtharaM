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

/**
 * Stay & Accommodation filter options. A basemap place matches an option when its OpenMapTiles `class` /
 * `subclass` is one of [tags], or (for kinds OSM has no tag for, like "Resorts") its lower-cased name contains
 * one of [keywords]. Names are only checked on places that are accommodation to begin with, see [PoiFilter.SCOPE].
 */
object StayOptions {
    class Option(val label: String, val tags: List<String> = emptyList(), val keywords: List<String> = emptyList())

    val ALL = listOf(
        Option("Hotels", tags = listOf("hotel")),
        Option("Resorts", tags = listOf("resort"), keywords = listOf("resort")),
        Option("Hostels", tags = listOf("hostel"), keywords = listOf("hostel")),
        Option("Motels", tags = listOf("motel"), keywords = listOf("motel")),
        Option("Boutique Hotels", keywords = listOf("boutique")),
        Option("Apartments", tags = listOf("apartment", "apartments"),
            keywords = listOf("apartment", "apartelle", "condotel", "condo")),
        Option("Vacation Rentals", tags = listOf("holiday_home"),
            keywords = listOf("vacation", "holiday home", "rental", "airbnb", "staycation")),
        Option("Homestays", keywords = listOf("homestay", "home stay", "bed and breakfast", "b&b", "bnb")),
        Option("Guesthouses", tags = listOf("guest_house", "guesthouse"),
            keywords = listOf("guesthouse", "guest house", "pension")),
        Option("Villas", tags = listOf("villa"), keywords = listOf("villa")),
        Option("Camping & Glamping", tags = listOf("camp_site", "campsite", "caravan_site", "chalet"),
            keywords = listOf("camp", "glamp", "caravan")),
    )
}

/** Compose-side state of the filter row: the selected option labels, in the order they were picked. */
class FilterUi(initial: List<String> = emptyList()) {
    val selected = mutableStateListOf<String>().apply { addAll(initial) }

    /** "All" with nothing picked, the option's name for one, "<first picked>…" for several. */
    val label: String
        get() = when (selected.size) { 0 -> "All"; 1 -> selected[0]; else -> selected[0] + "…" }

    fun toggle(option: String) { if (!selected.remove(option)) selected.add(option) }
    fun clear() = selected.clear()
}

/**
 * Applies the filter to the map. Nothing picked: the map is untouched. Something picked: only matching
 * accommodation places stay on the basemap's own place layers, and the transport pins (terminals, parking) of our
 * pin layers are hidden; dropped pins and entrances always stay.
 */
object PoiFilter {
    /** The picked option labels (survives a style reload, see [onStyleLoaded]). */
    var active: List<String> = emptyList()
        private set
    private var original: Map<String, Expression?> = emptyMap()

    /** Everything that counts as accommodation. A place outside this list never matches an option. */
    private val SCOPE = listOf("lodging", "hotel", "hostel", "motel", "guest_house", "campsite", "camp_site",
        "caravan_site", "chalet", "apartments", "apartment", "holiday_home", "villa", "resort")
    private val HIDDEN_PINS = listOf("jeepney", "tricycle", "uv", "terminal", "transit", "parking")

    private const val CLS = """["coalesce",["get","class"],""]"""
    private const val SUB = """["coalesce",["get","subclass"],""]"""
    private const val NAME = """["downcase",["to-string",["coalesce",["get","name"],""]]]"""

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    private fun lit(list: List<String>) = """["literal",[${list.joinToString(",") { q(it) }}]]"""

    private fun ours(): Expression {
        val picked = StayOptions.ALL.filter { it.label in active }
        val any = ArrayList<String>()
        for (o in picked) {
            if (o.tags.isNotEmpty()) { any.add("""["in",$SUB,${lit(o.tags)}]"""); any.add("""["in",$CLS,${lit(o.tags)}]""") }
            for (k in o.keywords) any.add("""["in",${q(k)},$NAME]""")
        }
        return Expression.raw("""["all",["in",$CLS,${lit(SCOPE)}],["any",${any.joinToString(",")}]]""")
    }

    /** The style's own filter for one place layer, narrowed by the picked options. Null = no filter at all. */
    fun filterFor(layerId: String): Expression? {
        val o = original[layerId]
        if (active.isEmpty()) return o
        return if (o != null) Expression.all(o, ours()) else ours()
    }

    /** Filter for our own pin layers (dropped pins, entrances, parking, terminals). */
    fun mainFilter(): Expression =
        if (active.isEmpty()) Expression.literal(true)
        else Expression.raw("""["!",["in",["coalesce",["get","cat"],""],${lit(HIDDEN_PINS)}]]""")

    /** A style (re)loaded: remember the place layers' own filters, then put the current selection back on. */
    fun onStyleLoaded(style: Style) {
        original = PoiPins.layers(style).associate { it.id to it.filter }
        apply(style)
    }

    fun set(style: Style, selected: List<String>) { active = selected.toList(); apply(style) }

    fun apply(style: Style) {
        for (l in PoiPins.layers(style)) l.setFilter(filterFor(l.id) ?: Expression.literal(true))
        for (id in listOf(PinSymbols.LAYER, PinSymbols.LAYER_FULL))
            (style.getLayer(id) as? org.maplibre.android.style.layers.SymbolLayer)?.setFilter(mainFilter())
    }
}

private val Royal = Color(0xFF2563EB)

/** "All ▾" pill followed by one pill per Stay & Accommodation option; both the dropdown and the pills toggle. */
@Composable
fun FilterBar(ui: FilterUi, onChange: () -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Row(
        modifier.horizontalScroll(rememberScrollState()).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            FilterPill(ui.label, ui.selected.isNotEmpty(), chevron = true, open = open) { open = true }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(
                    text = { Text("All") },
                    leadingIcon = { Checkbox(checked = ui.selected.isEmpty(), onCheckedChange = null) },
                    onClick = { ui.clear(); onChange() },
                )
                HorizontalDivider()
                Text("Stay & Accommodation", Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                StayOptions.ALL.forEach { o ->
                    DropdownMenuItem(
                        text = { Text(o.label) },
                        leadingIcon = { Checkbox(checked = o.label in ui.selected, onCheckedChange = null) },
                        onClick = { ui.toggle(o.label); onChange() },
                    )
                }
            }
        }
        StayOptions.ALL.forEach { o -> FilterPill(o.label, o.label in ui.selected) { ui.toggle(o.label); onChange() } }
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
