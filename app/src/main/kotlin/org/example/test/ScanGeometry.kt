package org.example.test

import org.maplibre.android.geometry.LatLng
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/** A building the scan proposes. The owner must confirm it before it becomes a real building. */
data class Proposal(
    val id: Int,
    val corners: List<LatLng>,
    val storeys: Int,
    val heightMeasured: Boolean,   // false: storeys is an assumed 1
    val confidence: Float,         // 0..1
) {
    val confidenceLabel get() = when { confidence >= 0.7f -> "High"; confidence >= 0.45f -> "Medium"; else -> "Low" }
}

/**
 * Pure maths for the "radar" scan: turn where the phone is aimed (compass heading + tilt) into ground points
 * and wall heights, then into a footprint. No Android classes except LatLng, so it can be unit-tested.
 *
 * Model: the owner stands still at the origin with the phone [camH] metres above the ground. Aiming the crosshair
 * at the bottom of a wall (where it meets the ground) at depression angle d gives a distance of camH / tan(d),
 * in the compass direction. Aiming at the roof edge at elevation e above the horizon gives a wall height of
 * camH + dist * tan(e). Local axes are metres east (e) and north (n) of the origin.
 */
object ScanGeometry {
    const val MIN_DEPRESSION_DEG = 2.0   // flatter than this and the distance estimate is mostly noise
    const val MAX_DIST_M = 45.0
    private const val M_LAT = 111_320.0

    data class XY(val e: Double, val n: Double) { val dist get() = hypot(e, n) }

    /** Camera direction from a row-major 3x3 rotation matrix (device -> world: x east, y north, z up). */
    fun cameraAzimuthDeg(r: FloatArray): Double {
        val az = Math.toDegrees(atan2(-r[2].toDouble(), -r[5].toDouble()))   // east component, north component of device -Z
        return (az + 360.0) % 360.0
    }

    /** Degrees above the horizon the camera points (negative = below). */
    fun cameraElevationDeg(r: FloatArray): Double = Math.toDegrees(asin((-r[8].toDouble()).coerceIn(-1.0, 1.0)))

    /** Ground point the crosshair is on, or null when it is not pointing down enough / is too far. */
    fun groundPoint(trueAzDeg: Double, elevDeg: Double, camH: Double): XY? {
        val depression = -elevDeg
        if (depression < MIN_DEPRESSION_DEG) return null
        val d = camH / tan(Math.toRadians(depression))
        if (d > MAX_DIST_M) return null
        val az = Math.toRadians(trueAzDeg)
        return XY(d * sin(az), d * cos(az))
    }

    /** Distance for a given depression angle, for the live readout (null when not pointing down). */
    fun distanceFor(elevDeg: Double, camH: Double): Double? {
        val depression = -elevDeg
        return if (depression < 0.5) null else camH / tan(Math.toRadians(depression))
    }

    /** Wall height when the crosshair is on the roof edge [elevDeg] above the horizon, [dist] metres away. */
    fun wallHeight(dist: Double, elevDeg: Double, camH: Double): Double = camH + dist * tan(Math.toRadians(elevDeg))

    /**
     * The marks are the bottom corners of the faces the owner can see, in order. The hidden sides can't be seen from
     * one spot, so the shape is closed by a back edge parallel to the chord first->last, pushed away from the owner
     * beyond the farthest mark. The owner confirms or redraws it.
     */
    fun footprint(marks: List<XY>): List<XY>? {
        if (marks.size < 2) return null
        val a = marks.first(); val b = marks.last()
        val cx = b.e - a.e; val cy = b.n - a.n
        val chord = hypot(cx, cy)
        if (chord < 1.5) return null
        var nx = -cy / chord; var ny = cx / chord
        if (nx * (a.e + b.e) / 2 + ny * (a.n + b.n) / 2 < 0) { nx = -nx; ny = -ny }   // point away from the owner
        val reach = marks.maxOf { (it.e - a.e) * nx + (it.n - a.n) * ny }.coerceAtLeast(0.0)
        val depth = reach + (0.6 * chord).coerceIn(5.0, 15.0)
        return marks + XY(b.e + nx * depth, b.n + ny * depth) + XY(a.e + nx * depth, a.n + ny * depth)
    }

    fun toLatLng(origin: LatLng, p: XY): LatLng {
        val lat = origin.latitude + p.n / M_LAT
        return LatLng(lat, origin.longitude + p.e / (M_LAT * cos(Math.toRadians(origin.latitude)).coerceAtLeast(0.01)))
    }

    /**
     * 0..1. Closer marks are better, a measured height helps, a poor GPS fix or compass hurts.
     * [gpsAccM] is the best accuracy seen at the origin; [compassOk] is false when the compass reports low accuracy.
     */
    fun confidence(marks: List<XY>, heightMeasured: Boolean, gpsAccM: Float?, compassOk: Boolean): Float {
        val mean = marks.map { it.dist }.average()
        var c = when { mean <= 20 -> 0.8f; mean <= 35 -> 0.6f; else -> 0.4f }
        if (heightMeasured) c += 0.1f
        if (gpsAccM == null || gpsAccM > 10f) c -= 0.2f
        if (!compassOk) c -= 0.2f
        return c.coerceIn(0.1f, 0.95f)
    }

    fun storeysFor(heightM: Double): Int = (heightM / OwnerGeo.STOREY_M).roundToInt().coerceIn(1, 60)
}
