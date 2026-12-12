package org.example.test

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private val glass = Color.White.copy(alpha = 0.22f)
private val glassBorder = BorderStroke(1.dp, Color.White.copy(alpha = 0.45f))

/** Translucent "glass" controls over the Unity surface. (True backdrop blur over a SurfaceView isn't available; this is tint + border.) */
@Composable
fun GlassOverlay(regions: RegionManager, ready: Boolean, tapInfo: String?, onFly: (Region) -> Unit) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    var installed by remember { mutableStateOf(regions.installed()) }
    var status by remember { mutableStateOf<String?>(null) }
    var category by remember { mutableStateOf("Sights") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            status = "Installing…"
            regions.install({ ctx.contentResolver.openInputStream(uri)!! }).onSuccess { installed = regions.installed(); status = "Installed ${it.name}"; onFly(it) }
                .onFailure { status = "Failed: ${it.message}" }
        }
    }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(12.dp), verticalArrangement = Arrangement.SpaceBetween) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = glass, border = glassBorder, modifier = Modifier.fillMaxWidth()) {
                Text(if (ready) "Search places" else "Loading map…", Modifier.padding(16.dp), color = Color.White)
            }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf("Sights", "Food", "Stays", "Trails")) { c ->
                    FilterChip(selected = c == category, onClick = { category = c }, label = { Text(c) })   // floating markers: next step
                }
            }
        }
        Surface(shape = MaterialTheme.shapes.extraLarge, color = glass, border = glassBorder, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tapInfo ?: "Tap the map to inspect a point", color = Color.White, style = MaterialTheme.typography.titleMedium)
                Text("Offline regions", color = Color.White.copy(alpha = .8f), style = MaterialTheme.typography.labelLarge)
                if (installed.isEmpty()) Text("None installed yet", color = Color.White.copy(alpha = .7f))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(installed) { r -> AssistChip(onClick = { onFly(r) }, label = { Text(r.name) }) } }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { picker.launch(arrayOf("application/zip", "application/octet-stream")) }) { Text("Import pack (.zip)") }
                    status?.let { Text(it, color = Color.White) }
                }
            }
        }
    }
}
