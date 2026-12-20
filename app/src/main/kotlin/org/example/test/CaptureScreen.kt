package org.example.test

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Full-screen outdoor scan. The user walks around and points the camera at buildings; [WireScan] draws the 3D
 * wireframe and [AutoFootprint] finds building outlines on its own, shown live on a mini map. "Review" lists the
 * complete outlines; the ones the user confirms are saved together through [onSaveAll].
 * Nothing from the camera is stored or uploaded: only the resulting coordinates.
 */
@Composable
fun CaptureScreen(nextId: Long, onClose: () -> Unit, onSaveAll: (List<Capture>) -> Unit) {
    val ctx = LocalContext.current
    BackHandler(onBack = onClose)

    // the geometry assumes the phone is held upright, so lock to portrait while scanning
    DisposableEffect(Unit) {
        val act = ctx.findActivity()
        val prev = act?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        act?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose { act?.requestedOrientation = prev }
    }

    fun has(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(has(Manifest.permission.CAMERA) && has(Manifest.permission.ACCESS_FINE_LOCATION)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = it[Manifest.permission.CAMERA] == true && it[Manifest.permission.ACCESS_FINE_LOCATION] == true
    }
    LaunchedEffect(Unit) {
        if (!granted) launcher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION))
    }

    Surface(Modifier.fillMaxSize(), color = Color.Black) {
        if (!granted) {
            Column(Modifier.fillMaxSize().padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                Text("Camera and precise location are needed to scan building footprints.", color = Color.White)
                Spacer(Modifier.height(16.dp))
                Button({ launcher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION)) }) { Text("Allow") }
                TextButton(onClose) { Text("Cancel") }
            }
        } else CaptureBody(nextId, onClose, onSaveAll)
    }
}

@Composable
private fun CaptureBody(nextId: Long, onClose: () -> Unit, onSaveAll: (List<Capture>) -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current

    val pose = remember { PoseTracker(ctx) }
    DisposableEffect(Unit) { pose.start(); onDispose { pose.stop() } }
    // the scan is anchored to where it started, so never carry it over between sessions
    DisposableEffect(Unit) {
        WireScan.clear(); WireScan.paused = false
        onDispose { WireScan.paused = false; WireScan.clear() }
    }

    var camH by remember { mutableDoubleStateOf(1.5) }
    // portrait tan(half-FOV): [horizontal, vertical]; replaced by the real lens values once the camera binds
    var tanHalf by remember { mutableStateOf(doubleArrayOf(tan(Math.toRadians(33.0)) * 0.75, tan(Math.toRadians(33.0)))) }
    var review by remember { mutableStateOf<List<AutoFootprint.Candidate>?>(null) }

    // ---------------------------------------------------------------- camera (analysis only: no picture is shown)
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(owner) {
        val future = ProcessCameraProvider.getInstance(ctx)
        var provider: ProcessCameraProvider? = null
        future.addListener({
            val p = future.get()
            provider = p
            val selAnalysis = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                .build()
            val analysis = ImageAnalysis.Builder().setResolutionSelector(selAnalysis)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            analysis.setAnalyzer(analysisExecutor) { img ->
                try {
                    if (pose.hasFix && pose.accM <= 25.0)
                        WireScan.ingest(img, pose.R.copyOf(), pose.lat, pose.lon, camH, tanHalf[0], tanHalf[1],
                            pose.accM, pose.headingErrDeg)
                } catch (_: Throwable) {
                } finally { img.close() }
            }
            p.unbindAll()
            val cam = p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
            readTanHalfFov(cam)?.let { tanHalf = it }
        }, ContextCompat.getMainExecutor(ctx))
        onDispose { provider?.unbindAll(); analysisExecutor.shutdown() }
    }

    // ---------------------------------------------------------------- UI
    @Suppress("UNUSED_VARIABLE")
    val liveTick = pose.tick   // recompose with the sensors so the counts and hints stay live
    val found = AutoFootprint.candidates
    val complete = found.count { it.complete }
    val partial = found.size - complete
    val hint = when {
        !pose.hasFix -> "Waiting for a GPS fix…"
        pose.accM > 25.0 -> "GPS is too weak (±${pose.accM.toInt()} m). Move to open sky and wait."
        found.isEmpty() -> "Walk around the area and keep the base of building walls in view, within about 20 m."
        else -> "$complete building${if (complete == 1) "" else "s"} found" +
            (if (partial > 0) ", $partial partial (look at another side)" else "") + ". Tap Review when done."
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // the 3:4 camera area (matches the 4:3 sensor image in portrait)
        Box(Modifier.align(Alignment.Center).fillMaxWidth().aspectRatio(3f / 4f)) {
            Canvas(Modifier.fillMaxSize()) {
                pose.tick // redraw whenever the pose updates
                if (pose.hasFix) {
                    // 3D wireframe of the surroundings (white on black), then the detected buildings on top
                    WireScan.draw(this, pose.R, pose.lat, pose.lon, camH, tanHalf[0], tanHalf[1])
                    AutoFootprint.drawOverlay(this, pose.R, pose.lat, pose.lon, camH, tanHalf[0], tanHalf[1])
                }
                val cx = size.width / 2; val cy = size.height / 2
                drawLine(Color.White.copy(alpha = 0.6f), Offset(cx - 14f, cy), Offset(cx + 14f, cy), 2f)
                drawLine(Color.White.copy(alpha = 0.6f), Offset(cx, cy - 14f), Offset(cx, cy + 14f), 2f)
            }
        }

        // top: close, clear, status
        Column(Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().padding(horizontal = 8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClose) { Text("✕ Close", color = Color.White) }
                Spacer(Modifier.weight(1f))
                TextButton({ WireScan.clear() }) { Text("Clear scan", color = Color.White) }
            }
            val gpsOk = pose.hasFix && pose.accM <= 10
            val compassOk = pose.compassAccuracy >= SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM
            Text(
                (if (pose.hasFix) "GPS ±%.0f m".format(pose.accM) else "GPS searching…") +
                    "  ·  Compass ±%.0f°".format(pose.headingErrDeg) +
                    (if (!compassOk) " (wave the phone in a figure 8)" else "") +
                    "  ·  ${WireScan.count} edges",
                color = if (gpsOk && compassOk) Color(0xFFB9F6CA) else Color(0xFFFFD180),
                style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(start = 12.dp),
            )
        }

        // live mini map (north up, centred on the phone)
        MiniMap(pose, Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 84.dp, end = 8.dp))

        // bottom: hint, camera height, review
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(hint, color = Color.White, style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Phone height", color = Color.White, style = MaterialTheme.typography.labelMedium)
                TextButton({ camH = (camH - 0.1).coerceAtLeast(0.8) }) { Text("−", color = Color.White) }
                Text("%.1f m".format(camH), color = Color.White)
                TextButton({ camH = (camH + 0.1).coerceAtMost(2.2) }) { Text("+", color = Color.White) }
            }
            Button(
                onClick = {
                    val list = AutoFootprint.candidates.filter { it.complete }
                    if (list.isNotEmpty()) { WireScan.paused = true; review = list }
                },
                enabled = complete > 0,
            ) { Text("Review ($complete)") }
        }
    }

    review?.let { list ->
        ReviewDialog(
            list = list,
            onDiscard = { c ->
                AutoFootprint.dismiss(listOf(c.id))
                val rest = list.filter { it.id != c.id }
                if (rest.isEmpty()) { WireScan.paused = false; review = null } else review = rest
            },
            onCancel = { WireScan.paused = false; review = null },
            onSave = { chosen ->
                val o = WireScan.origin()
                if (o != null && chosen.isNotEmpty()) {
                    AutoFootprint.dismiss(chosen.map { it.id })
                    onSaveAll(AutoFootprint.toCaptures(chosen, o[0], o[1], nextId))
                }
            },
        )
    }
}

@Composable
private fun ReviewDialog(
    list: List<AutoFootprint.Candidate>,
    onDiscard: (AutoFootprint.Candidate) -> Unit,
    onCancel: () -> Unit,
    onSave: (List<AutoFootprint.Candidate>) -> Unit,
) {
    val unchecked = remember { mutableStateListOf<Int>() }
    val chosen = list.filter { it.id !in unchecked }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Review footprints") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Untick any outline you do not want. Outlines are estimates: unseen sides are assumed rectangular.",
                    style = MaterialTheme.typography.bodySmall)
                list.forEach { c ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = c.id !in unchecked, onCheckedChange = { on ->
                            if (on) unchecked.remove(c.id) else unchecked.add(c.id)
                        })
                        Column(Modifier.weight(1f)) {
                            Text("Building ${c.id} · %.0f m²".format(c.areaM2))
                            Text("%.0f × %.0f m · ±%.1f m".format(c.longM, c.shortM, c.errM) +
                                (c.heightM?.let { " · about %.0f m high".format(it) } ?: ""),
                                style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton({ onDiscard(c) }) { Text("Discard") }
                    }
                    if (c.errM > 5) Text("Accuracy is low. Scan again from closer.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { TextButton({ onSave(chosen) }, enabled = chosen.isNotEmpty()) { Text("Save ${chosen.size}") } },
        dismissButton = { TextButton(onCancel) { Text("Keep scanning") } },
    )
}

/** Plan view, north up, centred on the phone: wall-base evidence, detected buildings and where the camera points. Tap to zoom. */
@Composable
private fun MiniMap(pose: PoseTracker, modifier: Modifier = Modifier) {
    var half by remember { mutableDoubleStateOf(40.0) }   // metres from the centre to the edge
    Box(
        modifier.size(150.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xCC000000))
            .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(10.dp))
            .pointerInput(Unit) { detectTapGestures { half = if (half <= 20.0) 40.0 else if (half <= 40.0) 80.0 else 20.0 } },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            pose.tick
            val p = WireScan.phoneEnu(pose.lat, pose.lon) ?: return@Canvas
            val sc = (size.width / (2 * half)).toFloat()
            val cx = size.width / 2; val cy = size.height / 2
            fun at(e: Double, n: Double) = Offset(cx + ((e - p[0]) * sc).toFloat(), cy - ((n - p[1]) * sc).toFloat())

            val step = if (half > 60.0) 20.0 else 10.0
            var r = step
            while (r < half * 1.42) {
                drawCircle(Color(0x22FFFFFF), (r * sc).toFloat(), Offset(cx, cy), style = Stroke(1f))
                r += step
            }
            val d = AutoFootprint.dots()
            val dots = ArrayList<Offset>(d.size / 2)
            var i = 0
            while (i + 1 < d.size) { dots.add(at(d[i].toDouble(), d[i + 1].toDouble())); i += 2 }
            if (dots.isNotEmpty()) drawPoints(dots, PointMode.Points, Color(0x88FFFFFF), 3f, StrokeCap.Round)

            for (c in AutoFootprint.candidates) {
                val path = Path().apply {
                    c.corners.forEachIndexed { k, q ->
                        val o = at(q[0], q[1])
                        if (k == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y)
                    }
                    close()
                }
                if (c.complete) {
                    drawPath(path, Color(0x55FF7A3D))
                    drawPath(path, Color(0xFFFF7A3D), style = Stroke(2.5f))
                } else {
                    drawPath(path, Color(0xFFBBBBBB), style = Stroke(2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))))
                }
            }

            // phone + view direction (device -z axis in world coordinates)
            val th = atan2((-pose.R[2]).toDouble(), (-pose.R[5]).toDouble())
            val len = 18.dp.toPx()
            fun dir(a: Double) = Offset(cx + (sin(a) * len).toFloat(), cy - (cos(a) * len).toFloat())
            val wedge = Path().apply {
                moveTo(cx, cy)
                val a = dir(th - 0.52); lineTo(a.x, a.y)
                val b = dir(th + 0.52); lineTo(b.x, b.y)
                close()
            }
            drawPath(wedge, Color(0x66FFFFFF))
            drawCircle(Color.White, 4.dp.toPx(), Offset(cx, cy))
        }
        Text("N", color = Color(0xAAFFFFFF), style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 2.dp))
        Text("±%.0f m".format(half), color = Color(0xAAFFFFFF), style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.BottomStart).padding(4.dp))
    }
}

/** tan(half-FOV) for the portrait image from the lens data: [horizontal, vertical], or null if unavailable. */
@OptIn(ExperimentalCamera2Interop::class)
private fun readTanHalfFov(cam: Camera): DoubleArray? = runCatching {
    val info = Camera2CameraInfo.from(cam.cameraInfo)
    val f = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
    val sz = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
    val longSide = maxOf(sz.width, sz.height).toDouble()
    val shortSide = minOf(minOf(sz.width, sz.height).toDouble(), longSide * 0.75) // we use the 4:3 crop
    // portrait: screen vertical = the sensor's long axis, screen horizontal = its short axis
    doubleArrayOf(shortSide / (2 * f), longSide / (2 * f))
}.getOrNull()

/**
 * Smoothed phone pose: orientation from the rotation-vector sensor (EMA on the quaternion), position from GPS
 * (EMA on lat/lon, reset on jumps). Also exposes accuracy estimates for the UI and for CaptureGeo.cornerErrorM.
 */
private class PoseTracker(private val ctx: Context) : SensorEventListener, LocationListener {
    val R = FloatArray(9).also { it[0] = 1f; it[4] = 1f; it[8] = 1f }
    var headingErrDeg by mutableDoubleStateOf(10.0)
    var compassAccuracy by mutableIntStateOf(SensorManager.SENSOR_STATUS_UNRELIABLE)
    var hasFix by mutableStateOf(false)
    var lat by mutableDoubleStateOf(0.0)
    var lon by mutableDoubleStateOf(0.0)
    var accM by mutableDoubleStateOf(Double.NaN)
    var tick by mutableIntStateOf(0)

    private val q = FloatArray(4)
    private var haveQ = false
    private var lastTick = 0L
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val lm = ctx.getSystemService(LocationManager::class.java)

    @android.annotation.SuppressLint("MissingPermission")
    fun start() {
        sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        runCatching {
            lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, this, Looper.getMainLooper())
            lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?.takeIf { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < 20_000_000_000L }
                ?.let { onLocationChanged(it) }
        }
    }

    fun stop() {
        sm?.unregisterListener(this)
        runCatching { lm?.removeUpdates(this) }
    }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        val x = v[0]; val y = v[1]; val z = v[2]
        val w = if (v.size >= 4) v[3] else sqrt((1f - x * x - y * y - z * z).coerceAtLeast(0f))
        var nq = floatArrayOf(x, y, z, w)
        if (haveQ) {
            val dot = q[0] * nq[0] + q[1] * nq[1] + q[2] * nq[2] + q[3] * nq[3]
            if (dot < 0) nq = FloatArray(4) { -nq[it] }
            for (i in 0 until 4) q[i] += 0.25f * (nq[i] - q[i])
        } else { nq.copyInto(q); haveQ = true }
        val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        for (i in 0 until 4) q[i] /= n
        SensorManager.getRotationMatrixFromVector(R, q)
        headingErrDeg = if (v.size >= 5 && v[4] >= 0f) Math.toDegrees(v[4].toDouble()).coerceAtLeast(2.0) else 8.0
        val now = SystemClock.elapsedRealtime()
        if (now - lastTick > 80) { tick++; lastTick = now }
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) { compassAccuracy = accuracy }

    override fun onLocationChanged(loc: Location) {
        if (!loc.hasAccuracy()) return
        val a = loc.accuracy.toDouble()
        if (!hasFix || CaptureGeo.distM(lat, lon, loc.latitude, loc.longitude) > 25.0) {
            lat = loc.latitude; lon = loc.longitude; accM = a; hasFix = true
        } else {
            lat += 0.35 * (loc.latitude - lat); lon += 0.35 * (loc.longitude - lon)
            accM = 0.5 * accM + 0.5 * a
        }
        tick++
    }
}
