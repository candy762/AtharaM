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
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt
import kotlin.math.tan

private enum class ViewMode(val label: String) { COLOR("Color"), MONO("Mono"), EDGES("Edges") }
private enum class Step { CORNERS, HEIGHT_BASE, HEIGHT_TOP }
private data class Corner(val lat: Double, val lon: Double, val errM: Double)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Full-screen outdoor capture. The user stands outside, taps each wall/ground corner in the camera view, and
 * optionally measures height. Each tap is converted to latitude/longitude from GPS + the phone's orientation
 * (see [CaptureGeo]). Nothing from the camera is stored or uploaded: only the resulting coordinates.
 */
@Composable
fun CaptureScreen(nextId: Long, onClose: () -> Unit, onSave: (Capture) -> Unit) {
    val ctx = LocalContext.current
    BackHandler(onBack = onClose)

    // the geometry assumes the phone is held upright, so lock to portrait while capturing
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
                Text("Camera and precise location are needed to capture footprints.", color = Color.White)
                Spacer(Modifier.height(16.dp))
                Button({ launcher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION)) }) { Text("Allow") }
                TextButton(onClose) { Text("Cancel") }
            }
        } else CaptureBody(nextId, onClose, onSave)
    }
}

@Composable
private fun CaptureBody(nextId: Long, onClose: () -> Unit, onSave: (Capture) -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current

    val pose = remember { PoseTracker(ctx) }
    DisposableEffect(Unit) { pose.start(); onDispose { pose.stop() } }

    var mode by remember { mutableStateOf(ViewMode.COLOR) }
    val modeRef = remember { AtomicReference(ViewMode.COLOR) }
    val overlay = remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(mode) { modeRef.set(mode); if (mode == ViewMode.COLOR) overlay.value = null }

    var camH by remember { mutableDoubleStateOf(1.5) }
    // portrait tan(half-FOV): [horizontal, vertical]; replaced by the real lens values once the camera binds
    var tanHalf by remember { mutableStateOf(doubleArrayOf(tan(Math.toRadians(33.0)) * 0.75, tan(Math.toRadians(33.0)))) }

    val corners = remember { mutableStateListOf<Corner>() }
    var step by remember { mutableStateOf(Step.CORNERS) }
    var baseHit by remember { mutableStateOf<CaptureGeo.Hit?>(null) }
    var baseErr by remember { mutableDoubleStateOf(0.0) }
    var height by remember { mutableStateOf<Double?>(null) }
    var heightErr by remember { mutableStateOf<Double?>(null) }
    var hint by remember { mutableStateOf("Aim at where a wall meets the ground and tap each corner.") }
    var showSave by remember { mutableStateOf(false) }
    var kind by remember { mutableStateOf(CaptureKind.BUILDING) }

    // ---------------------------------------------------------------- camera
    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(owner) {
        val future = ProcessCameraProvider.getInstance(ctx)
        var provider: ProcessCameraProvider? = null
        future.addListener({
            val p = future.get()
            provider = p
            val sel43 = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()
            val selAnalysis = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                .build()
            val preview = Preview.Builder().setResolutionSelector(sel43).build()
                .also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analysis = ImageAnalysis.Builder().setResolutionSelector(selAnalysis)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            analysis.setAnalyzer(analysisExecutor) { img ->
                try {
                    val m = modeRef.get()
                    if (m == ViewMode.COLOR) { if (overlay.value != null) overlay.value = null }
                    else overlay.value = CaptureEdges.render(img, edges = m == ViewMode.EDGES).asImageBitmap()
                } catch (_: Throwable) {
                } finally { img.close() }
            }
            p.unbindAll()
            val cam = p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            readTanHalfFov(cam)?.let { tanHalf = it }
        }, ContextCompat.getMainExecutor(ctx))
        onDispose { provider?.unbindAll(); analysisExecutor.shutdown() }
    }

    // ---------------------------------------------------------------- tap -> coordinates
    val onTap: (Double, Double) -> Unit = tap@{ nx, ny ->
        if (!pose.hasFix) { hint = "Waiting for a GPS fix…"; return@tap }
        val acc = pose.accM
        if (acc > 25.0) { hint = "GPS is too weak (±${acc.toInt()} m). Move to open sky and wait."; return@tap }
        val ray = CaptureGeo.worldRay(pose.R.copyOf(), nx, ny, tanHalf[0], tanHalf[1])
        when (step) {
            Step.CORNERS, Step.HEIGHT_BASE -> {
                val hit = CaptureGeo.groundHit(ray, camH)
                if (hit == null) {
                    hint = "Tap a spot on the ground: at least ${CaptureGeo.MIN_DEPRESSION_DEG.toInt()}° below the horizon " +
                        "and within ${CaptureGeo.MAX_RANGE_M.toInt()} m."
                    return@tap
                }
                val err = CaptureGeo.cornerErrorM(hit, camH, acc, pose.headingErrDeg)
                if (step == Step.CORNERS) {
                    val ll = CaptureGeo.offset(pose.lat, pose.lon, hit.east, hit.north)
                    corners.add(Corner(ll[0], ll[1], err))
                    hint = "Corner ${corners.size} placed, %.0f m away (±%.1f m).".format(hit.range, err) +
                        if (err > 5) " Get closer for better accuracy." else ""
                } else {
                    baseHit = hit; baseErr = err; step = Step.HEIGHT_TOP
                    hint = "Now tap the roofline straight above that point."
                }
            }
            Step.HEIGHT_TOP -> {
                val bh = baseHit
                val hgt = if (bh == null) null else CaptureGeo.heightFromTop(bh, ray, camH)
                if (bh == null || hgt == null) { hint = "Tap higher, on the roofline above the point you marked."; return@tap }
                height = hgt
                heightErr = CaptureGeo.heightErrorM(bh, ray, camH, baseErr)
                step = Step.CORNERS
                hint = "Height %.1f m (±%.1f m). Keep tapping corners or Finish.".format(hgt, heightErr)
            }
        }
    }
    val currentOnTap by rememberUpdatedState(onTap)

    // ---------------------------------------------------------------- UI
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // the 3:4 camera area (matches the 4:3 sensor image in portrait)
        Box(Modifier.align(Alignment.Center).fillMaxWidth().aspectRatio(3f / 4f)) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            overlay.value?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) }
            Canvas(Modifier.fillMaxSize()) {
                pose.tick // redraw whenever the pose updates
                val w = size.width; val h = size.height
                // crosshair
                val cx = w / 2; val cy = h / 2
                drawLine(Color.White.copy(alpha = 0.8f), Offset(cx - 18f, cy), Offset(cx + 18f, cy), 2f)
                drawLine(Color.White.copy(alpha = 0.8f), Offset(cx, cy - 18f), Offset(cx, cy + 18f), 2f)
                if (pose.hasFix && corners.isNotEmpty()) {
                    val screen = corners.map { c ->
                        CaptureGeo.project(pose.R, pose.lat, pose.lon, camH, c.lat, c.lon, tanHalf[0], tanHalf[1])
                            ?.let { Offset(((it[0] + 1) / 2 * w).toFloat(), ((1 - it[1]) / 2 * h).toFloat()) }
                    }
                    val col = Color(android.graphics.Color.parseColor(kind.color))
                    for (i in 0 until screen.size - 1) {
                        val a = screen[i]; val b = screen[i + 1]
                        if (a != null && b != null) drawLine(col, a, b, 5f)
                    }
                    if (kind.closed && screen.size >= 3) {
                        val a = screen.last(); val b = screen.first()
                        if (a != null && b != null) drawLine(col, a, b, 4f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f)))
                    }
                    screen.forEach { s -> if (s != null) { drawCircle(Color.White, 11f, s); drawCircle(col, 7f, s) } }
                }
            }
            // taps
            Box(Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures { off ->
                    val nx = off.x / size.width * 2.0 - 1.0
                    val ny = 1.0 - off.y / size.height * 2.0
                    currentOnTap(nx, ny)
                }
            })
        }

        // top: close, view modes, status
        Column(Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().padding(horizontal = 8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClose) { Text("✕ Close", color = Color.White) }
                Spacer(Modifier.weight(1f))
                ViewMode.entries.forEach { m ->
                    FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.label) },
                        modifier = Modifier.padding(start = 6.dp))
                }
            }
            val gpsOk = pose.hasFix && pose.accM <= 10
            val compassOk = pose.compassAccuracy >= SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM
            Text(
                (if (pose.hasFix) "GPS ±%.0f m".format(pose.accM) else "GPS searching…") +
                    "  ·  Compass ±%.0f°".format(pose.headingErrDeg) +
                    (if (!compassOk) " (wave the phone in a figure 8)" else ""),
                color = if (gpsOk && compassOk) Color(0xFFB9F6CA) else Color(0xFFFFD180),
                style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(start = 12.dp),
            )
        }

        // bottom: hint, camera height, actions
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(hint, color = Color.White, style = MaterialTheme.typography.bodyMedium)
            height?.let {
                Text("Height %.1f m (±%.1f m)".format(it, heightErr ?: 0.0), color = Color(0xFFFFCC80),
                    style = MaterialTheme.typography.labelLarge)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Phone height", color = Color.White, style = MaterialTheme.typography.labelMedium)
                TextButton({ camH = (camH - 0.1).coerceAtLeast(0.8) }) { Text("−", color = Color.White) }
                Text("%.1f m".format(camH), color = Color.White)
                TextButton({ camH = (camH + 0.1).coerceAtMost(2.2) }) { Text("+", color = Color.White) }
            }
            val outlined = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    if (step != Step.CORNERS) { step = Step.CORNERS; hint = "Height measurement cancelled." }
                    else if (corners.isNotEmpty()) corners.removeAt(corners.lastIndex)
                }, colors = outlined) { Text("Undo") }
                OutlinedButton(onClick = {
                    if (step == Step.CORNERS) { step = Step.HEIGHT_BASE; hint = "Tap where the wall meets the ground." }
                    else { step = Step.CORNERS; hint = "Height measurement cancelled." }
                }, colors = outlined) { Text(if (step == Step.CORNERS) "Height" else "Cancel") }
                Button(onClick = {
                    if (corners.size < 2) hint = "Place at least 2 points (3 for a building)."
                    else { if (corners.size < 3) kind = CaptureKind.PATH; showSave = true }
                }) { Text("Finish (${corners.size})") }
            }
        }
    }

    if (showSave) SaveDialog(
        corners = corners.toList(), kind = kind, onKind = { kind = it }, height = height, heightErr = heightErr,
        onDismiss = { showSave = false },
        onConfirm = { name, k, square ->
            val mean = sqrt(corners.sumOf { it.errM * it.errM } / corners.size)
            var pts = corners.map { doubleArrayOf(it.lat, it.lon) }
            val squared = square && k.closed && pts.size >= 4
            if (squared) {
                val lat0 = pts[0][0]; val lon0 = pts[0][1]
                pts = CaptureGeo.fromLocal(CaptureGeo.squareUp(CaptureGeo.toLocal(pts, lat0, lon0)), lat0, lon0)
            }
            onSave(Capture(
                id = nextId, name = name.ifBlank { "${k.label} $nextId" }, kind = k, pts = pts,
                heightM = height,
                heightErrM = heightErr, accuracyM = mean, squared = squared, createdAt = System.currentTimeMillis(),
            ))
        },
    )
}

@Composable
private fun SaveDialog(
    corners: List<Corner>, kind: CaptureKind, onKind: (CaptureKind) -> Unit,
    height: Double?, heightErr: Double?,
    onDismiss: () -> Unit, onConfirm: (String, CaptureKind, Boolean) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var square by remember { mutableStateOf(true) }
    val local = remember(corners) {
        CaptureGeo.toLocal(corners.map { doubleArrayOf(it.lat, it.lon) }, corners[0].lat, corners[0].lon)
    }
    val canSave = if (kind.closed) corners.size >= 3 else corners.size >= 2
    val mean = sqrt(corners.sumOf { it.errM * it.errM } / corners.size)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save capture") },
        text = {
            Column {
                OutlinedTextField(name, { name = it }, label = { Text("Name (optional)") }, singleLine = true)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CaptureKind.entries.forEach { k ->
                        FilterChip(selected = kind == k, onClick = { onKind(k) }, label = { Text(k.label) })
                    }
                }
                if (kind.closed && corners.size >= 4) Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(square, { square = it })
                    Text("  Square up corners", style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    (if (kind.closed) "Area %.0f m²".format(CaptureGeo.areaM2(local))
                     else "Length %.0f m".format(CaptureGeo.lengthM(local, false))) +
                        "\nPoints: ${corners.size}   Accuracy ≈ ±%.1f m".format(mean) +
                        (height?.let { "\nHeight %.1f m (±%.1f m)".format(it, heightErr ?: 0.0) } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (mean > 5) Text("Accuracy is low. Getting closer to the walls improves it.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton({ onConfirm(name.trim(), kind, square) }, enabled = canSave) { Text("Save") } },
        dismissButton = { TextButton(onDismiss) { Text("Keep editing") } },
    )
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
