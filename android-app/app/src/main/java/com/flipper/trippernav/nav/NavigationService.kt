package com.flipper.trippernav.nav

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.flipper.trippernav.MainActivity
import com.flipper.trippernav.R
import com.flipper.trippernav.TripperApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.math.roundToInt

class NavigationService : Service() {

    companion object {
        const val ACTION_START_LIVE = "com.flipper.trippernav.START_LIVE"
        const val ACTION_STOP = "com.flipper.trippernav.STOP"
        private const val CHANNEL_ID = "tripper_nav_channel"
        private const val NOTIF_ID = 101
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: TripperApp
    private lateinit var locationManager: LocationManager
    private var currentStepIdx = 0
    private var lastMapSentMs = 0L
    private var lastGpsLocation: LatLon? = null

    private val locationListener = LocationListener { loc ->
        onLocationUpdate(
            pos = LatLon(loc.latitude, loc.longitude),
            speedMps = if (loc.hasSpeed()) loc.speed else 0f,
            bearingDeg = if (loc.hasBearing()) loc.bearing.toDouble() else null
        )
    }

    override fun onCreate() {
        super.onCreate()
        app = application as TripperApp
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_LIVE -> startNavigation()
            ACTION_STOP -> stopNavigation()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopLocationUpdates()
        scope.cancel()
        super.onDestroy()
    }

    private fun startNavigation() {
        val route = app.activeRoute ?: return
        currentStepIdx = 0
        lastMapSentMs = 0L
        lastGpsLocation = null

        app.bleManager.tryAutoConnect()
        startForeground(NOTIF_ID, buildNotification("Starting navigation...", route.destinationName))

        startLocationUpdates()
        // Emit initial state immediately
        val firstStep = route.steps.firstOrNull()
        if (firstStep != null) {
            publishHud(
                isNavigating = true,
                turn = firstStep.turn,
                distMeters = firstStep.distanceMeters,
                etaSeconds = route.totalDurationSeconds,
                speedKmh = 0,
                instruction = firstStep.instruction
            )
        }
    }

    private fun stopNavigation() {
        stopLocationUpdates()
        app.hudState.value = NavHudState(isNavigating = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    1000L,
                    2f,
                    locationListener,
                    Looper.getMainLooper()
                )
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    2000L,
                    5f,
                    locationListener,
                    Looper.getMainLooper()
                )
            }
        } catch (_: SecurityException) {
            stopNavigation()
        }
    }

    private fun stopLocationUpdates() {
        try {
            locationManager.removeUpdates(locationListener)
        } catch (_: Exception) {
        }
    }

    private fun onLocationUpdate(
        pos: LatLon,
        speedMps: Float,
        bearingDeg: Double?
    ) {
        val route = app.activeRoute ?: return
        if (route.steps.isEmpty()) return

        val heading = bearingDeg ?: lastGpsLocation?.let { GeoMath.bearingDegrees(it, pos) } ?: 0.0
        lastGpsLocation = pos

        // Advance step when passing near the next maneuver point
        while (currentStepIdx < route.steps.lastIndex) {
            val nextManeuver = route.steps[currentStepIdx + 1].maneuverPoint
            val distToNext = GeoMath.distanceMeters(pos, nextManeuver)
            if (distToNext < 28.0) {
                currentStepIdx++
            } else {
                break
            }
        }

        val currentStep = route.steps[currentStepIdx]
        val nextTarget = if (currentStepIdx < route.steps.lastIndex) {
            route.steps[currentStepIdx + 1].maneuverPoint
        } else {
            currentStep.maneuverPoint
        }
        val distToTurn = GeoMath.distanceMeters(pos, nextTarget)

        val remainingDuration = route.steps
            .drop(currentStepIdx)
            .sumOf { it.durationSeconds }
            .coerceAtLeast(60.0)
        val remainingMeters = (distToTurn + route.steps
            .drop(currentStepIdx + 1)
            .sumOf { it.distanceMeters }).coerceAtLeast(0.0)

        val displayTurn = if (currentStepIdx < route.steps.lastIndex && distToTurn < 250.0) {
            route.steps[currentStepIdx + 1].turn
        } else {
            currentStep.turn
        }
        val displayInstr = if (currentStepIdx < route.steps.lastIndex && distToTurn < 250.0) {
            route.steps[currentStepIdx + 1].instruction
        } else {
            currentStep.instruction
        }
        val nextAfterIdx = if (currentStepIdx < route.steps.lastIndex && distToTurn < 250.0) {
            currentStepIdx + 2
        } else {
            currentStepIdx + 1
        }
        val nextAfterStep = route.steps.getOrNull(nextAfterIdx)
        val thenLabel = nextAfterStep?.let { "Then ${it.instruction.lowercase()}" } ?: ""
        val thenDist = nextAfterStep?.let { GeoMath.formatDistance(it.distanceMeters) } ?: ""

        val speedKmh = (speedMps * 3.6f).roundToInt().coerceIn(0, 299)
        publishHud(
            isNavigating = true,
            turn = displayTurn,
            distMeters = distToTurn,
            etaSeconds = remainingDuration,
            speedKmh = speedKmh,
            instruction = displayInstr,
            thenText = thenLabel,
            thenDistText = thenDist,
            remainingMeters = remainingMeters,
            destName = route.destinationName,
            pos = pos,
            heading = heading
        )

        // Send 2D map geometry packet every ~1.2s
        val now = System.currentTimeMillis()
        if (now - lastMapSentMs >= 1200L) {
            lastMapSentMs = now
            val closestIdx = findClosestGeometryIndex(pos, route.geometry)
            val mapPacket = GeoMath.buildFlipperMapPacket(pos, heading, route.geometry, closestIdx)
            if (mapPacket != null) {
                app.bleManager.sendLine(mapPacket)
            }
        }
    }

    private fun findClosestGeometryIndex(pos: LatLon, geom: List<LatLon>): Int {
        var bestIdx = 0
        var bestDist = Double.MAX_VALUE
        for (i in geom.indices) {
            val d = GeoMath.distanceMeters(pos, geom[i])
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun publishHud(
        isNavigating: Boolean,
        turn: TurnCode,
        distMeters: Double,
        etaSeconds: Double,
        speedKmh: Int,
        instruction: String,
        thenText: String = "",
        thenDistText: String = "",
        remainingMeters: Double = distMeters,
        destName: String = "",
        pos: LatLon? = null,
        heading: Double = 0.0
    ) {
        val distStr = GeoMath.formatDistance(distMeters)
        val etaStr = if (etaSeconds <= 0.0) "0m" else GeoMath.formatEta(etaSeconds)
        val remStr = GeoMath.formatDistance(remainingMeters)
        val cleanInstr = instruction.replace("|", " ").replace("\n", " ").trim()
        val cleanThen = thenText.replace("|", " ").replace("\n", " ").trim()
        val cal = java.util.Calendar.getInstance().apply {
            add(java.util.Calendar.SECOND, etaSeconds.roundToInt().coerceAtLeast(0))
        }
        val arrTime = java.text.SimpleDateFormat("hh:mm a", java.util.Locale.getDefault())
            .format(cal.time)
        val arrivalLine = if (destName.isNotEmpty()) "Arrive $arrTime • $destName" else "Arrive $arrTime"

        app.hudState.value = NavHudState(
            isNavigating = isNavigating,
            turn = turn,
            distText = distStr,
            etaText = etaStr,
            speedKmh = speedKmh,
            instruction = cleanInstr,
            streetTitle = cleanInstr,
            thenText = cleanThen,
            thenDistText = thenDistText,
            remainingDistText = remStr,
            remainingDistKm = (remainingMeters / 1000.0).coerceAtLeast(0.1),
            arrivalTimeText = arrivalLine,
            currentPosition = pos,
            currentHeading = heading
        )

        val flipThen = cleanThen.uppercase().take(56)
        val packet = "N|${turn.wire}|$distStr|$etaStr|$speedKmh|$cleanInstr|$flipThen|$thenDistText|$remStr\n"
        app.bleManager.sendLine(packet)

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification("$distStr • $cleanInstr", "ETA $etaStr • $speedKmh km/h"))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Tripper Navigation",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_turn_straight)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
