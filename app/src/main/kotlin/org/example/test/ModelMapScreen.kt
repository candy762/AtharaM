package org.example.test

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.AssetFileDescriptor
import android.os.ParcelFileDescriptor
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

private const val APP_URL = "https://appassets.androidplatform.net/assets/map/index.html"

/**
 * Serves files from <filesDir>/offline/ at https://appassets.androidplatform.net/offline/...
 * (offline basemap: style.json, *.pmtiles, glyphs, sprites, extra .glb models). Supports HTTP Range,
 * which PMTiles needs to read tiles out of a single large archive.
 */
private fun serveOffline(ctx: Context, request: WebResourceRequest): WebResourceResponse? {
    val rel = request.url.path?.removePrefix("/offline/") ?: return null
    if (rel.contains("..")) return null
    val file = File(File(ctx.filesDir, "offline"), rel)
    if (!file.isFile) {
        return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }
    val mime = when (file.extension.lowercase()) {
        "json" -> "application/json"
        "pbf" -> "application/x-protobuf"
        "png" -> "image/png"
        "glb" -> "model/gltf-binary"
        else -> "application/octet-stream"
    }
    val len = file.length()
    val range = request.requestHeaders["Range"]?.removePrefix("bytes=")?.split("-")
    if (range == null || range.size != 2) {
        val h = mapOf("Accept-Ranges" to "bytes", "Content-Length" to "$len")
        return WebResourceResponse(mime, null, 200, "OK", h, FileInputStream(file))
    }
    val start = range[0].toLongOrNull() ?: 0L
    val end = (range[1].toLongOrNull() ?: (len - 1)).coerceAtMost(len - 1)
    if (start > end) {
        return WebResourceResponse(mime, null, 416, "Range Not Satisfiable", mapOf("Content-Range" to "bytes */$len"), ByteArrayInputStream(ByteArray(0)))
    }
    val h = mapOf("Accept-Ranges" to "bytes", "Content-Range" to "bytes $start-$end/$len", "Content-Length" to "${end - start + 1}")
    return WebResourceResponse(mime, null, 206, "Partial Content", h, rangeStream(file, start, end - start + 1))
}

/**
 * Serves big uncompressed assets under /assets/map/data/ (the suggested-buildings .pmtiles) with HTTP Range.
 * AssetsPathHandler ignores Range, which PMTiles needs. Missing file -> 404, so the page just skips the layer.
 */
private fun serveDataAsset(ctx: Context, request: WebResourceRequest): WebResourceResponse? {
    val rel = request.url.path?.removePrefix("/assets/") ?: return null
    if (rel.contains("..")) return null
    val afd = try { ctx.assets.openFd(rel) } catch (e: IOException) {
        return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }
    val len = afd.length
    val range = request.requestHeaders["Range"]?.removePrefix("bytes=")?.split("-")
    if (range == null || range.size != 2) {
        val h = mapOf("Accept-Ranges" to "bytes", "Content-Length" to "$len")
        return WebResourceResponse("application/octet-stream", null, 200, "OK", h, assetRangeStream(afd, 0, len))
    }
    val start = range[0].toLongOrNull() ?: 0L
    val end = (range[1].toLongOrNull() ?: (len - 1)).coerceAtMost(len - 1)
    if (start > end) {
        afd.close()
        return WebResourceResponse("application/octet-stream", null, 416, "Range Not Satisfiable", mapOf("Content-Range" to "bytes */$len"), ByteArrayInputStream(ByteArray(0)))
    }
    val h = mapOf("Accept-Ranges" to "bytes", "Content-Range" to "bytes $start-$end/$len", "Content-Length" to "${end - start + 1}")
    return WebResourceResponse("application/octet-stream", null, 206, "Partial Content", h, assetRangeStream(afd, start, end - start + 1))
}

private fun assetRangeStream(afd: AssetFileDescriptor, start: Long, length: Long): InputStream {
    // dup so the stream owns its own descriptor and can seek without touching the asset's shared offset
    val input = ParcelFileDescriptor.AutoCloseInputStream(afd.parcelFileDescriptor.dup())
    val base = afd.startOffset
    afd.close()
    input.channel.position(base + start)
    return object : InputStream() {
        var left = length
        override fun read(): Int {
            if (left <= 0) return -1
            val b = input.read(); if (b >= 0) left--
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = input.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }
        override fun close() = input.close()
    }
}

private fun rangeStream(file: File, start: Long, length: Long): InputStream {
    val raf = RandomAccessFile(file, "r").also { it.seek(start) }
    return object : InputStream() {
        var left = length
        override fun read(): Int {
            if (left <= 0) return -1
            val b = raf.read(); if (b >= 0) left--
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = raf.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }
        override fun close() = raf.close()
    }
}

/** Shares the camera with the native map through the same SharedPreferences entry it uses. */
private class CameraBridge(private val ctx: Context) {
    private val prefs get() = ctx.getSharedPreferences("map_prefs", Context.MODE_PRIVATE)

    @JavascriptInterface
    fun getCamera(): String = prefs.getString("last_camera", "") ?: ""

    @JavascriptInterface
    fun onCamera(lat: Double, lon: Double, zoom: Double, bearing: Double, pitch: Double) {
        prefs.edit().putString("last_camera", "$lat,$lon,$zoom,$bearing,$pitch").apply()
    }
}

/**
 * Full-screen MapLibre GL JS + three.js map that renders glTF models with true depth against
 * the 3D buildings. The page lives in assets/map/index.html and is served over
 * https://appassets.androidplatform.net so ES modules and CORS work.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ModelMapScreen(hasLocation: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    BackHandler(onBack = onClose)

    val webView = remember {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
            .build()
        if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true) // chrome://inspect for console logs
        }
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(CameraBridge(context), "Android")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    if (request.url.path?.startsWith("/offline/") == true) serveOffline(context, request)
                    else if (request.url.path?.startsWith("/assets/map/data/") == true) serveDataAsset(context, request)
                    else assetLoader.shouldInterceptRequest(request.url)
            }
            webChromeClient = object : WebChromeClient() {
                override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                    callback.invoke(origin, hasLocation, false)
                }
            }
            loadUrl(APP_URL)
        }
    }
    DisposableEffect(Unit) { onDispose { webView.destroy() } }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize())
        SmallFloatingActionButton(
            onClick = onClose,
            modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(12.dp),
        ) { Text("✕") }
    }
}
