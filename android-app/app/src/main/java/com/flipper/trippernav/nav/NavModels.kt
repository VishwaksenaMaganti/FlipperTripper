package com.flipper.trippernav.nav

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class TurnCode(val wire: String) {
    STRAIGHT("S"),
    LEFT("L"),
    RIGHT("R"),
    SLIGHT_LEFT("SL"),
    SLIGHT_RIGHT("SR"),
    UTURN("U"),
    ROUNDABOUT("RB"),
    ARRIVE("F")
}

data class LatLon(val lat: Double, val lon: Double)

data class PlaceResult(
    val title: String,
    val subtitle: String,
    val location: LatLon
)

data class NavStep(
    val turn: TurnCode,
    val instruction: String,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val maneuverPoint: LatLon
)

data class NavRoute(
    val destinationName: String,
    val steps: List<NavStep>,
    val geometry: List<LatLon>,
    val totalDistanceMeters: Double,
    val totalDurationSeconds: Double
)

data class NavHudState(
    val isNavigating: Boolean = false,
    val turn: TurnCode = TurnCode.STRAIGHT,
    val distText: String = "--",
    val etaText: String = "--",
    val speedKmh: Int = 0,
    val instruction: String = "Search a destination to ride",
    val streetTitle: String = "",
    val thenText: String = "",
    val thenDistText: String = "",
    val remainingDistText: String = "--",
    val remainingDistKm: Double = 14.2,
    val arrivalTimeText: String = "",
    val currentPosition: LatLon? = null,
    val currentHeading: Double = 0.0
)

object GeoMath {
    private const val EARTH_RADIUS_M = 6371000.0

    fun distanceMeters(a: LatLon, b: LatLon): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val sinDLat = sin(dLat / 2.0)
        val sinDLon = sin(dLon / 2.0)
        val h = sinDLat * sinDLat + cos(lat1) * cos(lat2) * sinDLon * sinDLon
        return 2.0 * EARTH_RADIUS_M * atan2(sqrt(h), sqrt(1.0 - h))
    }

    fun bearingDegrees(from: LatLon, to: LatLon): Double {
        val lat1 = Math.toRadians(from.lat)
        val lat2 = Math.toRadians(to.lat)
        val dLon = Math.toRadians(to.lon - from.lon)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    fun formatDistance(meters: Double): String {
        val m = meters.coerceAtLeast(0.0)
        return when {
            m < 1000.0 -> "${(m / 10.0).roundToInt() * 10}m"
            m < 10000.0 -> String.format("%.1fkm", m / 1000.0)
            else -> "${(m / 1000.0).roundToInt()}km"
        }
    }

    fun formatEta(seconds: Double): String {
        val mins = (seconds / 60.0).roundToInt().coerceAtLeast(1)
        return if (mins < 60) {
            "${mins}m"
        } else {
            val h = mins / 60
            val m = mins % 60
            "${h}h${String.format("%02d", m)}m"
        }
    }

    /**
     * Projects the upcoming ~450m of route geometry onto Flipper Zero's 128x64 map area
     * (x in 2..125, y in 12..51), heading-up relative to [headingDeg], with rider at (64, 44).
     * Format: M|ux,uy,hx,hy|x0,y0;x1,y1;...
     */
    fun buildFlipperMapPacket(
        user: LatLon,
        headingDeg: Double,
        routeGeometry: List<LatLon>,
        closestIdx: Int
    ): String? {
        if (routeGeometry.size < 2) return null

        val userX = 64
        val userY = 44
        val headX = 64
        val headY = 36

        // Include 1-2 points slightly behind user + upcoming ~450m ahead
        val startIdx = (closestIdx - 2).coerceAtLeast(0)
        val localPts = mutableListOf<LatLon>()
        var accumMeters = 0.0
        for (i in startIdx until routeGeometry.size) {
            val pt = routeGeometry[i]
            localPts.add(pt)
            if (i >= closestIdx && i > startIdx) {
                accumMeters += distanceMeters(routeGeometry[i - 1], pt)
                if (accumMeters > 500.0 && localPts.size >= 4) break
            }
        }
        if (localPts.size < 2) return null

        val maxPts = 24
        val sampled = if (localPts.size <= maxPts) {
            localPts
        } else {
            val step = (localPts.size - 1).toDouble() / (maxPts - 1)
            (0 until maxPts).map { i -> localPts[(i * step).roundToInt().coerceIn(0, localPts.lastIndex)] }
        }

        // Scale: 9 m/px => ~108m per 12px scale bar, ~288m ahead of rider
        val metersPerPixel = 9.0
        val radHeading = Math.toRadians(headingDeg)
        val cosH = cos(radHeading)
        val sinH = sin(radHeading)
        val cosLat = cos(Math.toRadians(user.lat))

        val ptsStr = StringBuilder()
        for ((idx, pt) in sampled.withIndex()) {
            val eastMeters = (pt.lon - user.lon) * 111320.0 * cosLat
            val northMeters = (pt.lat - user.lat) * 110540.0

            val rightMeters = eastMeters * cosH - northMeters * sinH
            val forwardMeters = eastMeters * sinH + northMeters * cosH

            val sx = (userX + (rightMeters / metersPerPixel)).roundToInt().coerceIn(2, 125)
            val sy = (userY - (forwardMeters / metersPerPixel)).roundToInt().coerceIn(12, 51)
            if (idx > 0) ptsStr.append(';')
            ptsStr.append(sx).append(',').append(sy)
        }

        return "M|$userX,$userY,$headX,$headY|$ptsStr\n"
    }
}
