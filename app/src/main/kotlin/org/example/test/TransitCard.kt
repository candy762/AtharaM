package org.example.test

import android.graphics.Color as AColor
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** UI state of the transit info card; written by [Transit], read by [TransitCard]. */
class TransitUi {
    var terminal by mutableStateOf<Transit.Terminal?>(null)
    var routes by mutableStateOf<List<Transit.Route>>(emptyList())
    var focus by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var distM by mutableStateOf<Int?>(null) // set when the terminal was opened via the "nearest" buttons
    var status by mutableStateOf("")   // small label on the map: what the terminal search is doing / found
}

internal fun colorOf(hex: String) = Color(AColor.parseColor(hex))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransitCard(
    ui: TransitUi,
    onFocus: (String?) -> Unit,
    onZoom: () -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = ui.terminal ?: return
    Card(modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // header: coloured dot (same colour as the lot shading) + name + type
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(14.dp).clip(CircleShape).background(colorOf(t.type.color)))
                Column(Modifier.weight(1f)) {
                    Text(t.name, style = MaterialTheme.typography.titleMedium, maxLines = 2)
                    val sub = buildString {
                        append(t.type.label)
                        if (t.operator.isNotBlank()) append(" · ").append(t.operator)
                        if (t.approx) append(" · lot area approximate")
                        ui.distM?.let { d -> append(" · ").append(if (d < 1000) "$d m" else "%.1f km".format(d / 1000.0)).append(" from map centre") }
                    }
                    Text(sub, style = MaterialTheme.typography.bodySmall)
                }
            }

            when {
                ui.loading -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("Finding routes…", style = MaterialTheme.typography.bodyMedium)
                }

                ui.error != null -> {
                    Text(ui.error!!, style = MaterialTheme.typography.bodyMedium)
                    TextButton(onRetry) { Text("Retry") }
                }

                t.type == Transit.Type.TRICYCLE -> Text(
                    "Tricycles don't run fixed routes. The dashed area is the approximate zone (about 1 km) " +
                        "this terminal serves; the real franchise zone is set by the local government.",
                    style = MaterialTheme.typography.bodyMedium,
                )

                ui.routes.isEmpty() -> Text(
                    "No routes are mapped in OpenStreetMap for this terminal yet.",
                    style = MaterialTheme.typography.bodyMedium,
                )

                else -> {
                    Text("${ui.routes.size} route${if (ui.routes.size == 1) "" else "s"} from here",
                        style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ui.routes.forEach { r ->
                            FilterChip(
                                selected = ui.focus == r.key,
                                onClick = { onFocus(if (ui.focus == r.key) null else r.key) },
                                label = { Text(r.ref.ifBlank { r.name.ifBlank { "Route" } }, maxLines = 1) },
                                leadingIcon = { Box(Modifier.size(10.dp).clip(CircleShape).background(colorOf(r.color))) },
                            )
                        }
                    }
                    ui.routes.firstOrNull { it.key == ui.focus }?.let { r ->
                        val dest = listOf(r.from, r.to).filter { it.isNotBlank() }.joinToString("  →  ")
                        Text(
                            listOf(r.name, dest).filter { it.isNotBlank() }.joinToString("\n").ifBlank { "No name or endpoints tagged" },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (!ui.loading && ui.error == null && (ui.routes.isNotEmpty() || t.type == Transit.Type.TRICYCLE))
                    TextButton(onZoom) { Text("Show all") }
                TextButton(onClose) { Text("Close") }
            }
        }
    }
}

/** "Nearest jeepney" / "Nearest tricycle" shortcuts. They measure from the middle of the screen, not from GPS. */
@Composable
fun TransitFinder(onJeepney: () -> Unit, onTricycle: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = onJeepney) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(colorOf(Transit.Type.JEEPNEY.color)))
            Text("  Nearest jeepney")
        }
        FilledTonalButton(onClick = onTricycle) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(colorOf(Transit.Type.TRICYCLE.color)))
            Text("  Nearest tricycle")
        }
    }
}
