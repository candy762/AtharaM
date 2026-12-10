package org.example.vkmap

import android.content.Context
import android.content.res.AssetManager
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot

/** JNI entry points. All calls come from the UI thread; the native side owns its render thread. */
object NativeBridge {
    init { System.loadLibrary("vkmap") }

    external fun start(surface: Surface, assets: AssetManager)
    external fun resize(width: Int, height: Int)
    external fun stop()

    external fun pan(dxPx: Float, dyPx: Float)
    external fun zoom(scale: Float)        // >1 = closer
    external fun rotate(radians: Float)    // clockwise twist = positive
    external fun tilt(radians: Float)      // positive = toward top-down
}

/**
 * Gestures:
 *  - 1 finger drag            -> pan
 *  - 2 finger pinch           -> zoom
 *  - 2 finger twist           -> rotate
 *  - 2 finger vertical drag   -> tilt (drag up = toward the horizon)
 */
class VkMapView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {

    init { holder.addCallback(this) }

    override fun surfaceCreated(holder: SurfaceHolder) {
        NativeBridge.start(holder.surface, context.assets)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        NativeBridge.resize(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        NativeBridge.stop()
    }

    private var lastX = 0f
    private var lastY = 0f
    private var lastDist = 0f
    private var lastAngle = 0f
    private var lastMidY = 0f
    private var twoFinger = false

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x; lastY = e.y; twoFinger = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.pointerCount == 2) { twoFinger = true; captureTwo(e) }
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2) {
                    handleTwo(e)
                } else if (!twoFinger) {
                    NativeBridge.pan(e.x - lastX, e.y - lastY)
                    lastX = e.x; lastY = e.y
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (e.pointerCount == 2) {
                    // one finger remains: resume panning from its position without a jump
                    val remaining = if (e.actionIndex == 0) 1 else 0
                    lastX = e.getX(remaining); lastY = e.getY(remaining)
                    twoFinger = false
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> twoFinger = false
        }
        return true
    }

    private fun captureTwo(e: MotionEvent) {
        val dx = e.getX(1) - e.getX(0)
        val dy = e.getY(1) - e.getY(0)
        lastDist = hypot(dx, dy)
        lastAngle = atan2(dy, dx)
        lastMidY = (e.getY(0) + e.getY(1)) * 0.5f
    }

    private fun handleTwo(e: MotionEvent) {
        val dx = e.getX(1) - e.getX(0)
        val dy = e.getY(1) - e.getY(0)
        val dist = hypot(dx, dy)
        val angle = atan2(dy, dx)
        val midY = (e.getY(0) + e.getY(1)) * 0.5f

        if (lastDist > 1f) NativeBridge.zoom(dist / lastDist)

        var da = (angle - lastAngle).toDouble()
        while (da > PI) da -= 2 * PI
        while (da < -PI) da += 2 * PI
        NativeBridge.rotate(da.toFloat())

        NativeBridge.tilt((midY - lastMidY) * 0.005f)

        lastDist = dist; lastAngle = angle; lastMidY = midY
    }
}
