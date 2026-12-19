package org.example.test

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.maplibre.android.geometry.LatLng

/**
 * State of the "Add my business" flow.
 *   TRACE   tap the corners on the map, or stand at a corner and tap "I'm at a corner"
 *   DETAILS name, category, storeys, roof, entrance; the building shows in 3D as a live preview
 */
class CaptureState {
    enum class Step { TRACE, DETAILS }

    var active by mutableStateOf(false)
    var step by mutableStateOf(Step.TRACE)
    val corners = mutableStateListOf<LatLng>()
    var entrance by mutableStateOf<LatLng?>(null)
    var pickingEntrance by mutableStateOf(false)
    var name by mutableStateOf("")
    var category by mutableStateOf(BUSINESS_CATEGORIES.first())
    var storeys by mutableIntStateOf(1)
    var roof by mutableStateOf(Roof.FLAT)
    var editingId by mutableStateOf<Long?>(null)
    var message by mutableStateOf<String?>(null)
    val proposals = mutableStateListOf<Proposal>()   // shapes found by the radar scan, waiting for the owner's decision
    var proposalSel by mutableIntStateOf(0)

    fun begin(edit: OwnerBuilding?) {
        corners.clear(); entrance = null; pickingEntrance = false; message = null; proposals.clear(); proposalSel = 0
        step = Step.TRACE
        editingId = edit?.id
        name = edit?.name ?: ""
        category = edit?.category ?: BUSINESS_CATEGORIES.first()
        storeys = edit?.storeys ?: 1
        roof = edit?.roof ?: Roof.FLAT
        edit?.let { corners.addAll(it.corners); entrance = it.entrance }
        active = true
    }

    fun end() { active = false; proposals.clear(); proposalSel = 0; pickingEntrance = false; message = null; corners.clear(); entrance = null; editingId = null }

    /** A tap on the map while tracing (adds a corner) or while choosing the entrance (snaps to the outline). */
    fun onMapTap(p: LatLng) {
        message = null
        if (proposals.isNotEmpty()) return // reviewing scanned shapes: map taps do nothing
        when {
            step == Step.TRACE -> addCorner(p)
            pickingEntrance -> {
                val (snap, d) = OwnerGeo.snapToOutline(p, corners.toList())
                if (d > 25.0) message = "Tap closer to the building outline."
                else { entrance = snap; pickingEntrance = false }
            }
        }
    }

    fun addCorner(p: LatLng) {
        message = null
        val last = corners.lastOrNull()
        if (last != null && OwnerGeo.distance(last, p) < 0.5) { message = "That corner is almost on top of the last one."; return }
        corners.add(p)
    }
}

/** Instruction strip at the top while capturing. */
@Composable
fun CaptureBanner(s: CaptureState, modifier: Modifier = Modifier) {
    Card(modifier.padding(12.dp).fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Text(
            when {
                s.proposals.isNotEmpty() -> "Review scanned buildings"
                s.step == CaptureState.Step.TRACE -> "1 of 2 · Trace the outline"
                s.pickingEntrance -> "2 of 2 · Tap the map where the entrance is"
                else -> "2 of 2 · Building details"
            },
            Modifier.padding(horizontal = 16.dp, vertical = 10.dp), style = MaterialTheme.typography.titleSmall,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CapturePanel(
    s: CaptureState,
    gpsAccuracyM: Float?,
    onGpsCorner: () -> Unit,
    onScan: () -> Unit,
    onNext: () -> Unit,
    onBack: () -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier.padding(12.dp).fillMaxWidth()) {
        Column(Modifier.padding(16.dp).heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            s.message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }

            if (s.step == CaptureState.Step.TRACE) {
                Text("Tap each corner of the building, in order. Or stand at a corner and tap “I'm at a corner”.",
                    style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${s.corners.size} corner${if (s.corners.size == 1) "" else "s"}" +
                        (gpsAccuracyM?.let { " · GPS ±${it.toInt()} m" } ?: " · GPS not available"),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onGpsCorner, Modifier.weight(1f)) { Text("I'm at a corner") }
                    OutlinedButton({ if (s.corners.isNotEmpty()) s.corners.removeAt(s.corners.lastIndex); s.message = null }, enabled = s.corners.isNotEmpty()) { Text("Undo") }
                    OutlinedButton({ s.corners.clear(); s.message = null }, enabled = s.corners.isNotEmpty()) { Text("Clear") }
                }
                OutlinedButton(onScan, Modifier.fillMaxWidth()) { Text("Scan surroundings (radar)") }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onCancel) { Text("Cancel") }
                    Button(onNext, enabled = s.corners.size >= 3) { Text("Next") }
                }
            } else if (s.pickingEntrance) {
                Text("Tap the map on or near the front wall where people walk in.", style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton({ s.pickingEntrance = false; s.message = null }) { Text("Cancel") }
                }
            } else {
                OutlinedTextField(
                    value = s.name, onValueChange = { s.name = it.take(80) }, singleLine = true,
                    label = { Text("Business name") }, modifier = Modifier.fillMaxWidth(),
                )
                Text("Category", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(BUSINESS_CATEGORIES) { c ->
                        FilterChip(selected = s.category == c, onClick = { s.category = c }, label = { Text(c) })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Storeys", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                    OutlinedButton({ s.storeys = (s.storeys - 1).coerceAtLeast(1) }, enabled = s.storeys > 1) { Text("−") }
                    Text("${s.storeys}", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleMedium)
                    OutlinedButton({ s.storeys = (s.storeys + 1).coerceAtMost(60) }, enabled = s.storeys < 60) { Text("+") }
                }
                Text("Roof", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Roof.values().forEach { r -> FilterChip(selected = s.roof == r, onClick = { s.roof = r }, label = { Text(r.label) }) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (s.entrance == null) "Entrance not set" else "Entrance set", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    if (s.entrance != null) TextButton({ s.entrance = null }) { Text("Remove") }
                    OutlinedButton({ s.pickingEntrance = true; s.message = null }) { Text(if (s.entrance == null) "Set entrance" else "Move") }
                }
                Text("Saved on this phone only · unverified", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onCancel) { Text("Cancel") }
                    TextButton(onBack) { Text("Back") }
                    Button(onSave, enabled = s.name.isNotBlank()) { Text("Save") }
                }
            }
        }
    }
}

/** Card for a tapped owner building. */
@Composable
fun OwnerBuildingCard(b: OwnerBuilding, onEdit: () -> Unit, onDelete: () -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Card(modifier.padding(16.dp).fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(b.name, style = MaterialTheme.typography.titleMedium)
            Text("${b.category} · ${b.storeys} storey${if (b.storeys == 1) "" else "s"} · ${b.roof.label.lowercase()} roof",
                style = MaterialTheme.typography.bodySmall)
            Text(if (b.verified) "Verified business" else "Saved on this phone · unverified",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onEdit) { Text("Edit") }
                TextButton(onDelete) { Text("Delete") }
                TextButton(onClose) { Text("Close") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
/** The owner decides on each building the radar scan proposed. Nothing reaches the map until they confirm it. */
@Composable
fun ProposalReview(
    s: CaptureState,
    onSelect: (Int) -> Unit,
    onMine: (Int) -> Unit,
    onNearby: (Int) -> Unit,
    onDiscard: (Int) -> Unit,
    onDone: () -> Unit,
    onRescan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier.padding(12.dp).fillMaxWidth()) {
        Column(Modifier.padding(16.dp).heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("The scan found ${s.proposals.size} building${if (s.proposals.size == 1) "" else "s"}. Hidden sides are guessed, so check each shape against the map.",
                style = MaterialTheme.typography.bodyMedium)
            s.proposals.forEachIndexed { i, p ->
                val sel = i == s.proposalSel
                Card(
                    colors = CardDefaults.cardColors(containerColor = if (sel) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant),
                    onClick = { onSelect(i) },
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text("Building ${p.id} · ${p.storeys} storey${if (p.storeys == 1) "" else "s"}${if (p.heightMeasured) "" else " (assumed)"} · confidence ${p.confidenceLabel}",
                            style = MaterialTheme.typography.titleSmall)
                        if (sel) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton({ onMine(i) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("This is mine") }
                            TextButton({ onNearby(i) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Add nearby") }
                            TextButton({ onDiscard(i) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Discard") }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onRescan) { Text("Scan again") }
                Button(onDone) { Text("Done") }
            }
        }
    }
}
