package org.example.test

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import org.maplibre.android.geometry.LatLng
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private typealias Pt = ScanGeometry.XY

/** One building being scanned: its marked wall bases and any measured heights. */
private class ScanBuilding(val marks: List<Pt>, val heights: List<Double>, val footprint: List<Pt>)

private const val RADAR_RANGE_M = 45.0

/**
 * Radar scan. Stand still, aim the crosshair at the BOTTOM of a wall (where it meets the ground) and press
 * "Mark wall base"; do it for each visible corner of a building in order. Aim at the roof edge and press
 * "Mark roofline" to measure the height. "Finish building" closes the shape. Either turn slowly 360 degrees and
 * mark what you see, or point at one building at a time: the marking is the same.
 *
 * The compass fills the radar's coverage ring as you turn. Everything found is returned as proposals; nothing
 * reaches the map until the owner confirms each one.
 *
 * Depth: [DepthSource] is the hook for ARCore depth on phones that have it. It is not wired yet, so every phone
 * uses the camera angle + phone height estimate.
 */
fun interface DepthSource { fun distanceAhead(): Double? }

@Composable
fun ScanScreen(
    locationProvider: () -> Location?,
    onDone: (origin: LatLng, proposals: List<Proposal>) -> Unit,
    onCancel: () -> Unit,
    depth: DepthSource? = null,
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    BackHandler { onCancel() }

    // ---- camera permission + preview
    var hasCam by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val camLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCam = it }
    LaunchedEffect(Unit) { if (!hasCam) camLauncher.launch(Manifest.permission.CAMERA) }
    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    DisposableEffect(hasCam) {
        var provider: ProcessCameraProvider? = null
        if (hasCam) {
            val f = ProcessCameraProvider.getInstance(ctx)
            f.addListener({
                runCatching {
                    val p = f.get(); provider = p
                    val prev = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    p.unbindAll()
                    p.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, prev)
                }
            }, ContextCompat.getMainExecutor(ctx))
        }
        onDispose { runCatching { provider?.unbindAll() } }
    }

    // ---- GPS: average the first fixes so the origin is steadier than one reading
    val fixes = remember { mutableStateListOf<Location>() }
    LaunchedEffect(Unit) {
        while (true) {
            locationProvider()?.let { l -> if (!l.hasAccuracy() || l.accuracy <= 40f) { fixes.add(l); if (fixes.size > 12) fixes.removeAt(0) } }
            delay(1000)
        }
    }
    val origin: LatLng? = if (fixes.size >= 3) LatLng(fixes.map { it.latitude }.average(), fixes.map { it.longitude }.average()) else null
    val gpsAcc: Float? = fixes.filter { it.hasAccuracy() }.minOfOrNull { it.accuracy }
    val declination = remember(origin) {
        origin?.let { GeomagneticField(it.latitude.toFloat(), it.longitude.toFloat(), 0f, System.currentTimeMillis()).declination.toDouble() } ?: 0.0
    }

    // ---- compass + tilt from the rotation-vector sensor
    var magAz by remember { mutableDoubleStateOf(0.0) }
    var elev by remember { mutableDoubleStateOf(0.0) }
    var sensorAcc by remember { mutableIntStateOf(SensorManager.SENSOR_STATUS_UNRELIABLE) }
    var haveSensor by remember { mutableStateOf(true) }
    val seen = remember { mutableStateListOf<Boolean>().apply { repeat(36) { add(false) } } } // 10-degree bins looked at
    val trueAz = (magAz + declination + 360.0) % 360.0
    DisposableEffect(Unit) {
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val m = FloatArray(9)
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                SensorManager.getRotationMatrixFromVector(m, e.values)
                val a = ScanGeometry.cameraAzimuthDeg(m); val el = ScanGeometry.cameraElevationDeg(m)
                if (abs(a - magAz) > 0.4 || abs(el - elev) > 0.2) { magAz = a; elev = el }
            }
            override fun onAccuracyChanged(s: Sensor?, accuracy: Int) { sensorAcc = accuracy }
        }
        if (rot == null) haveSensor = false else sm.registerListener(l, rot, SensorManager.SENSOR_DELAY_GAME)
        onDispose { sm.unregisterListener(l) }
    }
    LaunchedEffect(trueAz) {
        val bin = ((trueAz / 10.0).toInt()).coerceIn(0, 35)
        if (!seen[bin]) seen[bin] = true
    }
    val compassOk = sensorAcc >= SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM

    // ---- the scan itself
    var camH by remember { mutableDoubleStateOf(1.5) }
    val marks = remember { mutableStateListOf<Pt>() }
    val heights = remember { mutableStateListOf<Double>() }
    val finished = remember { mutableStateListOf<ScanBuilding>() }
    var msg by remember { mutableStateOf<String?>(null) }
    var gpsLockedAcc by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(gpsAcc) { if (gpsAcc != null && (gpsLockedAcc == null || gpsAcc < gpsLockedAcc!!)) gpsLockedAcc = gpsAcc }
    val ready = origin != null && haveSensor

    val liveDist = ScanGeometry.distanceFor(elev, camH)
    val aimable = ScanGeometry.groundPoint(trueAz, elev, camH)

    fun markBase() {
        msg = null
        if (!ready) { msg = "Waiting for GPS and compass."; return }
        val p = depth?.distanceAhead()?.let { d -> Pt(d * sin(Math.toRadians(trueAz)), d * cos(Math.toRadians(trueAz))) } ?: aimable
        if (p == null) {
            msg = if (-elev < ScanGeometry.MIN_DEPRESSION_DEG) "Aim lower: the crosshair must be on the ground at the bottom of the wall."
            else "That is more than ${ScanGeometry.MAX_DIST_M.toInt()} m away. Move closer to the building."
            return
        }
        marks.add(p)
    }

    fun markRoof() {
        msg = null
        val last = marks.lastOrNull() ?: run { msg = "Mark a wall base first, then aim at the roof edge above it."; return }
        if (elev < 3.0) { msg = "Aim at the top edge of the wall (above the horizon)."; return }
        heights.add(ScanGeometry.wallHeight(last.dist, elev, camH).coerceIn(2.0, 200.0))
    }

    fun finishBuilding(): Boolean {
        msg = null
        val fp = ScanGeometry.footprint(marks.toList())
        if (fp == null) { msg = "Mark at least 2 corners about 2 m or more apart."; return false }
        val o = origin ?: return false
        OwnerGeo.validate(fp.map { ScanGeometry.toLatLng(o, it) })?.let { msg = "$it Undo a mark and try again."; return false }
        finished.add(ScanBuilding(marks.toList(), heights.toList(), fp))
        marks.clear(); heights.clear()
        return true
    }

    fun done() {
        if (marks.isNotEmpty() && !finishBuilding()) return
        val o = origin
        if (o == null || finished.isEmpty()) { msg = "Mark and finish at least one building first."; return }
        val out = finished.mapIndexed { i, b ->
            val hm = b.heights.isNotEmpty()
            Proposal(
                id = i + 1,
                corners = b.footprint.map { ScanGeometry.toLatLng(o, it) },
                storeys = if (hm) ScanGeometry.storeysFor(b.heights.average()) else 1,
                heightMeasured = hm,
                confidence = ScanGeometry.confidence(b.marks, hm, gpsLockedAcc, compassOk),
            )
        }
        onDone(o, out)
    }

    // ================================================================ UI
    Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures { } }) { // swallow taps: nothing reaches the map underneath
        if (hasCam) AndroidView({ previewView }, Modifier.fillMaxSize())
        else Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("The scan needs the camera to aim at walls.", color = Color.White)
            Button({ camLauncher.launch(Manifest.permission.CAMERA) }, Modifier.padding(top = 12.dp)) { Text("Allow camera") }
        }

        // crosshair
        Canvas(Modifier.align(Alignment.Center).size(56.dp)) {
            val c = center; val s = Stroke(2.dp.toPx())
            drawCircle(Color.White, radius = size.minDimension / 2 - 6.dp.toPx(), center = c, style = s)
            drawLine(Color.White, Offset(c.x - 14.dp.toPx(), c.y), Offset(c.x + 14.dp.toPx(), c.y), 2.dp.toPx())
            drawLine(Color.White, Offset(c.x, c.y - 14.dp.toPx()), Offset(c.x, c.y + 14.dp.toPx()), 2.dp.toPx())
            drawCircle(Color(0xFFF59E0B), radius = 3.dp.toPx(), center = c)
        }

        // status + live readout (top left)
        Column(
            Modifier.align(Alignment.TopStart).statusBarsPadding().padding(12.dp).widthIn(max = 220.dp)
                .background(Color(0x99000000), androidx.compose.foundation.shape.RoundedCornerShape(10.dp)).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val w = Color.White
            Text(if (origin == null) "GPS: locking… (${fixes.size}/3)" else "GPS: ±${(gpsLockedAcc ?: 0f).toInt()} m locked", color = w, style = MaterialTheme.typography.labelMedium)
            Text(
                if (!haveSensor) "Compass: not available on this phone"
                else if (compassOk) "Compass: good" else "Compass: move the phone in a figure 8",
                color = if (compassOk) w else Color(0xFFFCD34D), style = MaterialTheme.typography.labelMedium,
            )
            Text("Aim ${trueAz.toInt()}° · tilt ${"%.0f".format(elev)}°" + (liveDist?.let { " · ${"%.1f".format(it)} m" } ?: ""), color = w, style = MaterialTheme.typography.labelMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Phone height ${"%.1f".format(camH)} m", color = w, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                TextButton({ camH = (camH - 0.1).coerceAtLeast(1.0) }, contentPadding = PaddingValues(4.dp), modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 1.dp)) { Text("−") }
                TextButton({ camH = (camH + 0.1).coerceAtMost(2.0) }, contentPadding = PaddingValues(4.dp), modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 1.dp)) { Text("+") }
            }
        }

        // radar (top right)
        Canvas(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(12.dp).size(150.dp)) {
            val r = size.minDimension / 2; val c = center; val scale = (r / RADAR_RANGE_M).toFloat()
            drawCircle(Color(0xAA06210F), r, c)
            // 10-degree bins the camera has looked at (turn 360° to fill the ring)
            for (i in 0 until 36) if (seen[i]) drawArc(Color(0x5534D399), i * 10f - 90f, 10f, true, Offset(c.x - r, c.y - r), Size(r * 2, r * 2))
            for (k in 1..3) drawCircle(Color(0x6634D399), r * k / 3f, c, style = Stroke(1.dp.toPx()))
            // current view cone + sweep line
            drawArc(Color(0x6622D3EE), (trueAz - 30).toFloat() - 90f, 60f, true, Offset(c.x - r, c.y - r), Size(r * 2, r * 2))
            val a = Math.toRadians(trueAz)
            drawLine(Color(0xFF22D3EE), c, Offset(c.x + (r * sin(a)).toFloat(), c.y - (r * cos(a)).toFloat()), 2.dp.toPx())
            fun at(p: Pt) = Offset(c.x + p.e.toFloat() * scale, c.y - p.n.toFloat() * scale)
            for (b in finished) {
                val path = Path().apply { b.footprint.forEachIndexed { i, p -> val o = at(p); if (i == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y) }; close() }
                drawPath(path, Color(0x55F59E0B)); drawPath(path, Color(0xFFF59E0B), style = Stroke(1.5.dp.toPx()))
            }
            marks.forEachIndexed { i, p ->
                if (i > 0) drawLine(Color(0xFFFFFFFF), at(marks[i - 1]), at(p), 1.5.dp.toPx())
                drawCircle(Color.White, 3.dp.toPx(), at(p))
            }
            drawCircle(Color(0xFF22D3EE), 4.dp.toPx(), c) // you
        }

        // messages + controls (bottom)
        Column(
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(12.dp).fillMaxWidth()
                .background(Color(0xCC111827), androidx.compose.foundation.shape.RoundedCornerShape(14.dp)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            msg?.let { Text(it, color = Color(0xFFFCA5A5), style = MaterialTheme.typography.bodyMedium) }
            Text(
                "Building ${finished.size + 1} · ${marks.size} corner${if (marks.size == 1) "" else "s"}" +
                    (if (heights.isNotEmpty()) " · height ${"%.0f".format(heights.average())} m" else " · height not measured") +
                    (if (finished.isNotEmpty()) " · ${finished.size} finished" else ""),
                color = Color.White, style = MaterialTheme.typography.labelLarge,
            )
            if (marks.isEmpty() && finished.isEmpty())
                Text("Aim at the bottom of a wall, where it meets the ground, then press Mark wall base. Work along the walls you can see, in order.",
                    color = Color(0xFFD1D5DB), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ markBase() }, Modifier.weight(1f), enabled = ready) { Text("Mark wall base") }
                FilledTonalButton({ markRoof() }, Modifier.weight(1f), enabled = ready && marks.isNotEmpty()) { Text("Mark roofline") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ if (marks.isNotEmpty()) marks.removeAt(marks.lastIndex).also { msg = null } }, enabled = marks.isNotEmpty()) { Text("Undo") }
                OutlinedButton({ finishBuilding() }, enabled = marks.size >= 2) { Text("Finish building") }
                Spacer(Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onCancel) { Text("Cancel", color = Color.White) }
                Button({ done() }, enabled = finished.isNotEmpty() || marks.size >= 2) { Text("Done") }
            }
        }
    }
}
