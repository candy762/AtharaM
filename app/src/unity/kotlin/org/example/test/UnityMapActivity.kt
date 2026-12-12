package org.example.test

import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import com.unity3d.player.UnityPlayer
import org.json.JSONObject

/** Hosts the Unity renderer (Unity 2022.3 UnityPlayer is a FrameLayout) with a Compose glass UI on top. */
class UnityMapActivity : ComponentActivity() {
    private lateinit var player: UnityPlayer
    private var tap by mutableStateOf<String?>(null)
    private var ready by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFormat(PixelFormat.RGBX_8888)
        player = UnityPlayer(this)
        val regions = RegionManager(this)
        val ui = ComposeView(this).apply {
            setContent { GlassOverlay(regions, ready, tap, onFly = { r -> flyTo(r.lat, r.lon, 900.0) }) }
        }
        setContentView(FrameLayout(this).apply { addView(player, MATCH_PARENT, MATCH_PARENT); addView(ui, MATCH_PARENT, MATCH_PARENT) })
        player.requestFocus()
    }

    fun flyTo(lat: Double, lon: Double, dist: Double) = UnityPlayer.UnitySendMessage("Map", "FlyTo", "$lat,$lon,$dist")

    /** Called from Unity (MapBridge.Emit) on the Android UI thread's Unity-owned thread: hop to main before touching state. */
    fun onMapEvent(json: String) = runOnUiThread {
        val j = JSONObject(json)
        when (j.getString("e")) {
            "ready" -> ready = true
            "tap" -> tap = "%.5f, %.5f  ·  %.0f m".format(j.getDouble("lat"), j.getDouble("lon"), j.getDouble("alt"))
        }
    }

    override fun onResume() { super.onResume(); player.resume() }
    override fun onPause() { super.onPause(); player.pause() }
    override fun onDestroy() { player.destroy(); super.onDestroy() }
    override fun onLowMemory() { super.onLowMemory(); player.lowMemory() }
    override fun onConfigurationChanged(c: Configuration) { super.onConfigurationChanged(c); player.configurationChanged(c) }
    override fun onWindowFocusChanged(f: Boolean) { super.onWindowFocusChanged(f); player.windowFocusChanged(f) }
}
