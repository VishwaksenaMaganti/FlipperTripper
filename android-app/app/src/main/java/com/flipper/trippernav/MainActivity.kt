package com.flipper.trippernav

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.flipper.trippernav.ble.BleState
import com.flipper.trippernav.ble.ScannedDevice
import com.flipper.trippernav.databinding.ActivityMainBinding
import com.flipper.trippernav.nav.GeoMath
import com.flipper.trippernav.nav.GoogleMapsNotificationListener
import com.flipper.trippernav.nav.LatLon
import com.flipper.trippernav.nav.NavHudState
import com.flipper.trippernav.nav.NavRoute
import com.flipper.trippernav.nav.NavigationService
import com.flipper.trippernav.nav.PlaceResult
import com.flipper.trippernav.nav.TurnCode
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: TripperApp
    private val placeAdapter = PlaceAdapter { place -> onPlaceSelected(place) }

    private var scanDialog: AlertDialog? = null
    private var scanListAdapter: ArrayAdapter<String>? = null
    private var currentDevices: List<ScannedDevice> = emptyList()

    private var scootyMarker: Marker? = null
    private var destMarker: Marker? = null
    private var routePolyline: Polyline? = null
    private var selectedDestination: PlaceResult? = null
    private var followRider = true
    private var searchExpanded = true
    private var wasNavigating = false

    private enum class Tab { NAVIGATE, BIKE, FLIPPER }

    private val bikePrefs by lazy {
        getSharedPreferences(PREFS_BIKE, Context.MODE_PRIVATE)
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            Toast.makeText(
                this,
                "Location & Bluetooth permissions are needed for Tripper navigation.",
                Toast.LENGTH_LONG
            ).show()
        }
        app.bleManager.tryAutoConnect()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Configuration.getInstance().userAgentValue = packageName
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        app = application as TripperApp

        setupMap()
        setupTabs()
        setupListeners()
        loadSavedBikeStats()

        requestMissingPermissions()
        observeState()
        app.bleManager.tryAutoConnect()
    }

    private fun setupMap() {
        val map = binding.mapView
        val googleMapsSource = object : OnlineTileSourceBase(
            "GoogleMaps",
            0,
            20,
            256,
            ".png",
            arrayOf(
                "https://mt0.google.com/vt/lyrs=m&hl=en",
                "https://mt1.google.com/vt/lyrs=m&hl=en",
                "https://mt2.google.com/vt/lyrs=m&hl=en",
                "https://mt3.google.com/vt/lyrs=m&hl=en"
            )
        ) {
            override fun getTileURLString(pMapTileIndex: Long): String {
                val x = MapTileIndex.getX(pMapTileIndex)
                val y = MapTileIndex.getY(pMapTileIndex)
                val z = MapTileIndex.getZoom(pMapTileIndex)
                return "$baseUrl&x=$x&y=$y&z=$z"
            }
        }
        map.setTileSource(googleMapsSource)
        map.setMultiTouchControls(true)
        map.controller.setZoom(15.5)

        val startPos = getLastKnownLatLon() ?: LatLon(28.7041, 77.1025)
        map.controller.setCenter(GeoPoint(startPos.lat, startPos.lon))

        scootyMarker = Marker(map).apply {
            position = GeoPoint(startPos.lat, startPos.lon)
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            icon = ContextCompat.getDrawable(this@MainActivity, R.drawable.ic_scooty_pep_red)
            title = "Scooty Pep"
        }
        map.overlays.add(scootyMarker)
    }

    private fun setupTabs() {
        selectTab(Tab.FLIPPER)
        binding.tabNavigate.setOnClickListener { selectTab(Tab.NAVIGATE) }
        binding.tabBike.setOnClickListener { selectTab(Tab.BIKE) }
        binding.tabFlipper.setOnClickListener { selectTab(Tab.FLIPPER) }
    }

    private fun selectTab(tab: Tab) {
        binding.viewNavigate.visibility = if (tab == Tab.NAVIGATE) View.VISIBLE else View.GONE
        binding.viewBike.visibility = if (tab == Tab.BIKE) View.VISIBLE else View.GONE
        binding.viewFlipper.visibility = if (tab == Tab.FLIPPER) View.VISIBLE else View.GONE

        val primaryColor = getColor(R.color.light_primary)
        val inactiveColor = getColor(R.color.light_on_surface_variant)
        val white = Color.WHITE
        val transparent = Color.TRANSPARENT

        // Navigate tab styling
        binding.tabNavigate.backgroundTintList =
            ColorStateList.valueOf(if (tab == Tab.NAVIGATE) primaryColor else transparent)
        binding.ivTabNavigate.imageTintList =
            ColorStateList.valueOf(if (tab == Tab.NAVIGATE) white else inactiveColor)
        binding.tvTabNavigate.setTextColor(if (tab == Tab.NAVIGATE) white else inactiveColor)

        // My Bike tab styling (keep Scooty Pep icon red when inactive, highlight pill when selected)
        binding.tabBike.backgroundTintList =
            ColorStateList.valueOf(if (tab == Tab.BIKE) primaryColor else transparent)
        binding.tvTabBike.setTextColor(if (tab == Tab.BIKE) white else inactiveColor)

        // Flipper tab styling
        binding.tabFlipper.backgroundTintList =
            ColorStateList.valueOf(if (tab == Tab.FLIPPER) primaryColor else transparent)
        binding.ivTabFlipper.imageTintList =
            ColorStateList.valueOf(if (tab == Tab.FLIPPER) white else inactiveColor)
        binding.tvTabFlipper.setTextColor(if (tab == Tab.FLIPPER) white else inactiveColor)

        updateNotifPermStatus()
    }

    private fun setupListeners() {
        binding.rvSearchResults.layoutManager = LinearLayoutManager(this)
        binding.rvSearchResults.adapter = placeAdapter

        binding.btnConnectFlipper.setOnClickListener { onBleButtonClick() }
        binding.btnForgetFlipper.setOnClickListener {
            app.bleManager.forgetSavedDevice()
            Toast.makeText(this, "Saved Flipper cleared", Toast.LENGTH_SHORT).show()
        }
        binding.btnGrantNotifAccess.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        // Navigate top bar & POI listeners
        binding.btnSearch.setOnClickListener { performSearch(binding.etDestination.text.toString()) }
        binding.etDestination.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch(binding.etDestination.text.toString())
                true
            } else {
                false
            }
        }

        binding.btnClearRoute.setOnClickListener {
            binding.etDestination.setText("")
            binding.cardSearchResults.visibility = View.GONE
            selectedDestination = null
            app.activeRoute = null
            routePolyline?.let { binding.mapView.overlays.remove(it) }
            destMarker?.let { binding.mapView.overlays.remove(it) }
            binding.mapView.invalidate()
            updateHudUi(app.hudState.value)
        }

        // Floating map controls & status pills
        binding.btnToggleSearch.setOnClickListener {
            searchExpanded = !searchExpanded
            applyNavigateVisibility(app.hudState.value)
        }

        binding.btnRecenter.setOnClickListener {
            followRider = true
            val pos = app.hudState.value.currentPosition ?: getLastKnownLatLon()
            if (pos != null) {
                binding.mapView.controller.animateTo(GeoPoint(pos.lat, pos.lon))
                binding.mapView.controller.setZoom(16.5)
            }
        }

        binding.pillGarage.setOnClickListener { selectTab(Tab.BIKE) }
        binding.pillScooty.setOnClickListener { selectTab(Tab.FLIPPER) }

        // Bottom sheet buttons
        binding.btnBottomGmaps.setOnClickListener { launchGoogleMapsApp(selectedDestination) }
        binding.btnStartEndRide.setOnClickListener { onGetDirectionsClick() }

        // Bike tab listeners
        binding.btnCalcMileage.setOnClickListener { calculateFuelEconomy() }
        binding.btnBikeOpenGmaps.setOnClickListener { launchGoogleMapsApp(selectedDestination) }
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
        updateNotifPermStatus()
        app.bleManager.tryAutoConnect()
    }

    override fun onPause() {
        super.onPause()
        binding.mapView.onPause()
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.bleManager.bleState.collect { state ->
                        val outline = getColor(R.color.light_outline)
                        val orange = getColor(R.color.flipper_orange)
                        val success = getColor(R.color.moto_success)
                        val secondary = getColor(R.color.light_secondary)
                        val container = getColor(R.color.light_surface_container)
                        val onSurfaceVariant = getColor(R.color.light_on_surface_variant)

                        when (state) {
                            is BleState.Disconnected -> {
                                binding.tvHeaderStatusBadge.text = "Disconnected"
                                binding.tvHeaderStatusBadge.backgroundTintList =
                                    ColorStateList.valueOf(secondary)
                                binding.tvHubStatusLabel.text = "Disconnected"
                                binding.vStatusDot.backgroundTintList =
                                    ColorStateList.valueOf(outline)
                                binding.vMapBleDot.backgroundTintList =
                                    ColorStateList.valueOf(outline)
                                binding.tvHubStatusPill.text = "Offline"
                                binding.tvHubStatusPill.backgroundTintList =
                                    ColorStateList.valueOf(container)
                                binding.tvHubStatusPill.setTextColor(onSurfaceVariant)
                                binding.btnConnectFlipper.text = "Connect Flipper"
                            }
                            is BleState.Scanning -> {
                                binding.tvHeaderStatusBadge.text = "Scanning BLE"
                                binding.tvHeaderStatusBadge.backgroundTintList =
                                    ColorStateList.valueOf(orange)
                                binding.tvHubStatusLabel.text = "Scanning (${state.count} found)..."
                                binding.vStatusDot.backgroundTintList =
                                    ColorStateList.valueOf(orange)
                                binding.vMapBleDot.backgroundTintList =
                                    ColorStateList.valueOf(orange)
                                binding.tvHubStatusPill.text = "Scanning"
                                binding.tvHubStatusPill.backgroundTintList =
                                    ColorStateList.valueOf(orange)
                                binding.tvHubStatusPill.setTextColor(Color.WHITE)
                            }
                            is BleState.Connecting -> {
                                binding.tvHeaderStatusBadge.text =
                                    if (state.isAuto) "Auto-Connecting" else "Connecting..."
                                binding.tvHeaderStatusBadge.backgroundTintList =
                                    ColorStateList.valueOf(orange)
                                binding.tvHubStatusLabel.text =
                                    if (state.isAuto) "Waiting for ${state.name}..." else "Pairing with ${state.name}..."
                                binding.vStatusDot.backgroundTintList =
                                    ColorStateList.valueOf(orange)
                                binding.vMapBleDot.backgroundTintList =
                                    ColorStateList.valueOf(orange)
                                binding.tvHubStatusPill.text =
                                    if (state.isAuto) "Auto" else "Pairing"
                                binding.tvHubStatusPill.backgroundTintList =
                                    ColorStateList.valueOf(orange)
                                binding.tvHubStatusPill.setTextColor(Color.WHITE)
                                binding.btnConnectFlipper.text = "Connect Flipper"
                            }
                            is BleState.Connected -> {
                                binding.tvHeaderStatusBadge.text = "Connected"
                                binding.tvHeaderStatusBadge.backgroundTintList =
                                    ColorStateList.valueOf(success)
                                binding.tvHubStatusLabel.text = "Connected to ${state.name}"
                                binding.vStatusDot.backgroundTintList =
                                    ColorStateList.valueOf(success)
                                binding.vMapBleDot.backgroundTintList =
                                    ColorStateList.valueOf(success)
                                binding.tvHubStatusPill.text = "Connected"
                                binding.tvHubStatusPill.backgroundTintList =
                                    ColorStateList.valueOf(success)
                                binding.tvHubStatusPill.setTextColor(Color.WHITE)
                                binding.btnConnectFlipper.text = "Disconnect Flipper"
                                scanDialog?.dismiss()
                            }
                            is BleState.Error -> {
                                binding.tvHeaderStatusBadge.text = "Error"
                                binding.tvHeaderStatusBadge.backgroundTintList =
                                    ColorStateList.valueOf(getColor(R.color.light_primary))
                                binding.tvHubStatusLabel.text = state.message
                                binding.vStatusDot.backgroundTintList =
                                    ColorStateList.valueOf(getColor(R.color.light_primary))
                                binding.vMapBleDot.backgroundTintList =
                                    ColorStateList.valueOf(getColor(R.color.light_primary))
                                binding.tvHubStatusPill.text = "Error"
                                binding.tvHubStatusPill.backgroundTintList =
                                    ColorStateList.valueOf(getColor(R.color.light_primary))
                                binding.tvHubStatusPill.setTextColor(Color.WHITE)
                                binding.btnConnectFlipper.text = "Connect Flipper"
                            }
                        }
                    }
                }
                launch {
                    app.bleManager.savedDeviceName.collect { savedName ->
                        if (savedName != null) {
                            binding.tvAutoConnectStatus.text = "Saved: $savedName (auto-connects)"
                            binding.btnForgetFlipper.visibility = View.VISIBLE
                        } else {
                            binding.tvAutoConnectStatus.text =
                                "Connect once to enable automatic pairing"
                            binding.btnForgetFlipper.visibility = View.GONE
                        }
                    }
                }
                launch {
                    app.bleManager.scannedDevices.collect { devices ->
                        currentDevices = devices
                        val labels = devices.map { d ->
                            val tag = if (d.isFlipper) "[FLIPPER] " else ""
                            "$tag${d.name} (${d.rssi} dBm)\n${d.address}"
                        }
                        scanListAdapter?.let { adapter ->
                            adapter.clear()
                            adapter.addAll(labels)
                            adapter.notifyDataSetChanged()
                        }
                    }
                }
                launch {
                    app.hudState.collect { hud ->
                        if (hud.isNavigating && !wasNavigating) {
                            searchExpanded = false
                        } else if (!hud.isNavigating && wasNavigating) {
                            searchExpanded = true
                        }
                        wasNavigating = hud.isNavigating
                        updateHudUi(hud)
                    }
                }
            }
        }
    }

    private fun updateHudUi(hud: NavHudState) {
        binding.ivBannerTurn.setImageResource(turnIconRes(hud.turn))
        binding.tvBannerDist.text = hud.distText
        binding.tvBannerStreet.text = hud.streetTitle.ifBlank { extractStreet(hud.instruction) }
        binding.tvBannerInstr.text = hud.instruction

        if (hud.thenText.isNotBlank()) {
            binding.rowThenStrip.visibility = View.VISIBLE
            binding.tvThenText.text = hud.thenText
            binding.tvThenDist.text = hud.thenDistText
        } else {
            binding.rowThenStrip.visibility = View.GONE
        }

        binding.tvMapSpeed.text = hud.speedKmh.toString()

        val activeTripKm = currentTripKm(hud)
        val tripKmStr = String.format(Locale.US, "%.1f km", activeTripKm)
        binding.tvCalcTripDist.text = tripKmStr

        val route = app.activeRoute
        if (hud.isNavigating) {
            val distDisplay = hud.remainingDistText.ifBlank { tripKmStr }
            binding.tvScootyPill.text = "Scooty Pep  $distDisplay"
            binding.tvBottomEta.text = hud.etaText
            binding.tvBottomDist.text = distDisplay
            val destLabel = selectedDestination?.title ?: route?.destinationName ?: "Active Route"
            binding.tvBottomArrival.text = if (hud.arrivalTimeText.isNotBlank()) {
                "Arrive ${hud.arrivalTimeText} • $destLabel"
            } else {
                destLabel
            }
            binding.btnStartEndRide.text = "End Ride"
            binding.tvBikeTripStats.text = "${hud.speedKmh} km/h  •  $distDisplay  •  ETA ${hud.etaText}"
        } else if (route != null) {
            val etaMins = (route.totalDurationSeconds / 60.0).roundToInt().coerceAtLeast(1)
            val routeDist = GeoMath.formatDistance(route.totalDistanceMeters)
            binding.tvScootyPill.text = "Scooty Pep  $routeDist"
            binding.tvBottomEta.text = "$etaMins min"
            binding.tvBottomDist.text = routeDist
            binding.tvBottomArrival.text = "Ready • ${route.destinationName}"
            binding.btnStartEndRide.text = "Start Ride"
            binding.tvBikeTripStats.text = "0 km/h  •  $routeDist  •  Ready"
        } else {
            binding.tvScootyPill.text = "Scooty Pep  Ready"
            binding.tvBottomEta.text = "--"
            binding.tvBottomDist.text = "-- km"
            binding.tvBottomArrival.text = selectedDestination?.title ?: "Search a destination to ride"
            binding.btnStartEndRide.text = "Start Ride"
            binding.tvBikeTripStats.text = "0 km/h  •  ETA --"
        }

        applyNavigateVisibility(hud)

        hud.currentPosition?.let { pos ->
            val gp = GeoPoint(pos.lat, pos.lon)
            scootyMarker?.position = gp
            if (followRider) {
                binding.mapView.controller.animateTo(gp)
            }
            binding.mapView.invalidate()
        }
    }

    private fun applyNavigateVisibility(hud: NavHudState) {
        binding.cardNavBanner.visibility = if (hud.isNavigating) View.VISIBLE else View.GONE
        binding.cardSearchContainer.visibility = if (searchExpanded) View.VISIBLE else View.GONE
    }

    private fun extractStreet(instruction: String): String {
        val idx = instruction.indexOf(" onto ", ignoreCase = true)
        return if (idx >= 0) instruction.substring(idx + 6).trim() else ""
    }

    private fun currentTripKm(hud: NavHudState): Double {
        if (hud.isNavigating && hud.remainingDistKm > 0.0) {
            return hud.remainingDistKm
        }
        val route = app.activeRoute
        if (route != null && route.totalDistanceMeters > 0.0) {
            return route.totalDistanceMeters / 1000.0
        }
        return 14.2
    }

    private fun loadSavedBikeStats() {
        val lastOdo = bikePrefs.getFloat(KEY_LAST_ODO, 4812f)
        val lastFuel = bikePrefs.getFloat(KEY_LAST_FUEL, 0.32f)
        val lastMileage = bikePrefs.getString(KEY_LAST_MILEAGE, "44.4 km/L") ?: "44.4 km/L"
        val lastNote = bikePrefs.getString(KEY_LAST_NOTE, "Based on 14.2 km trip") ?: "Based on 14.2 km trip"

        binding.etOdometerKm.setText(
            if (lastOdo % 1f == 0f) lastOdo.toInt().toString() else String.format(Locale.US, "%.1f", lastOdo)
        )
        binding.etFuelUsedL.setText(String.format(Locale.US, "%.2f", lastFuel))
        binding.tvFuelEconomyResult.text = lastMileage
        binding.tvMileageNote.text = lastNote
        binding.tvGaragePill.text = "Garage $lastMileage"
    }

    private fun calculateFuelEconomy() {
        val odo = binding.etOdometerKm.text.toString().trim().toDoubleOrNull()
        val fuel = binding.etFuelUsedL.text.toString().trim().toDoubleOrNull()
        if (fuel == null || fuel <= 0.0) {
            Toast.makeText(this, "Enter fuel used in liters (> 0)", Toast.LENGTH_SHORT).show()
            return
        }

        val tripKm = currentTripKm(app.hudState.value)
        val prevOdo = bikePrefs.getFloat(KEY_LAST_ODO, -1f).toDouble()
        val (distanceKm, note) = if (odo != null && odo > 0.0 && prevOdo > 0.0 && odo > prevOdo) {
            val delta = odo - prevOdo
            delta to String.format(Locale.US, "Odometer delta %.1f km", delta)
        } else {
            tripKm to String.format(Locale.US, "Based on %.1f km trip", tripKm)
        }

        val mileage = distanceKm / fuel
        val formatted = String.format(Locale.US, "%.1f km/L", mileage)

        bikePrefs.edit().apply {
            if (odo != null && odo > 0.0) putFloat(KEY_LAST_ODO, odo.toFloat())
            putFloat(KEY_LAST_FUEL, fuel.toFloat())
            putString(KEY_LAST_MILEAGE, formatted)
            putString(KEY_LAST_NOTE, note)
        }.apply()

        binding.tvFuelEconomyResult.text = formatted
        binding.tvMileageNote.text = note
        binding.tvGaragePill.text = "Garage $formatted"
        Toast.makeText(this, "Scooty Pep mileage: $formatted", Toast.LENGTH_SHORT).show()
    }

    private fun onGetDirectionsClick() {
        if (app.hudState.value.isNavigating) {
            startService(Intent(this, NavigationService::class.java).apply {
                action = NavigationService.ACTION_STOP
            })
            return
        }

        val dest = selectedDestination
        if (dest == null && app.activeRoute == null) {
            AlertDialog.Builder(this)
                .setTitle("Start Ride")
                .setItems(
                    arrayOf(
                        "Search Destination on Map",
                        "Open Google Maps App (Streams via Sync)"
                    )
                ) { _, which ->
                    if (which == 0) {
                        searchExpanded = true
                        binding.cardSearchContainer.visibility = View.VISIBLE
                        binding.etDestination.requestFocus()
                    } else {
                        launchGoogleMapsApp(null)
                    }
                }
                .show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Start Navigation")
            .setItems(
                arrayOf(
                    "Navigate in Google Maps App (Streams to Flipper)",
                    "Navigate Here (Built-in + Map on Flipper)"
                )
            ) { _, which ->
                if (which == 0) {
                    if (!isNotificationListenerEnabled()) {
                        Toast.makeText(
                            this,
                            "Enable Notification Access for Flipper Tripper first!",
                            Toast.LENGTH_LONG
                        ).show()
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    } else {
                        launchGoogleMapsApp(dest)
                    }
                } else {
                    if (!hasLocationPermission()) {
                        requestMissingPermissions()
                    } else {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, NavigationService::class.java).apply {
                                action = NavigationService.ACTION_START_LIVE
                            }
                        )
                    }
                }
            }
            .show()
    }

    private fun launchGoogleMapsApp(dest: PlaceResult?) {
        val uri = if (dest != null) {
            Uri.parse("google.navigation:q=${dest.location.lat},${dest.location.lon}&mode=d")
        } else {
            Uri.parse("geo:0,0?q=")
        }
        val mapIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.google.android.apps.maps")
        }
        try {
            startActivity(mapIntent)
        } catch (_: Exception) {
            Toast.makeText(this, "Google Maps app not found on this phone", Toast.LENGTH_SHORT).show()
        }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val cn = ComponentName(this, GoogleMapsNotificationListener::class.java)
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        return flat != null && flat.contains(cn.flattenToString())
    }

    private fun updateNotifPermStatus() {
        val enabled = isNotificationListenerEnabled()
        binding.tvNotifPermStatus.text = if (enabled) {
            "Enabled — Google Maps turns stream to Flipper"
        } else {
            "Disabled — Tap Enable to sync Google Maps app"
        }
        binding.btnGrantNotifAccess.text = if (enabled) "Enabled" else "Enable"
    }

    private fun drawRouteOnMap(route: NavRoute) {
        val map = binding.mapView
        routePolyline?.let { map.overlays.remove(it) }
        destMarker?.let { map.overlays.remove(it) }

        val pts = route.geometry.map { GeoPoint(it.lat, it.lon) }
        if (pts.isNotEmpty()) {
            routePolyline = Polyline(map).apply {
                setPoints(pts)
                outlinePaint.color = Color.parseColor("#D32F2F")
                outlinePaint.strokeWidth = 15f
            }
            map.overlays.add(0, routePolyline)

            destMarker = Marker(map).apply {
                position = pts.last()
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                title = route.destinationName
            }
            map.overlays.add(destMarker)
            map.controller.animateTo(pts.first())
            map.controller.setZoom(15.5)
            map.invalidate()
        }
    }

    private fun onBleButtonClick() {
        if (app.bleManager.isConnected()) {
            app.bleManager.disconnect()
            return
        }
        if (!hasBlePermissions()) {
            requestMissingPermissions()
            return
        }
        if (!app.bleManager.isBluetoothEnabled()) {
            Toast.makeText(this, "Please turn on Bluetooth first", Toast.LENGTH_SHORT).show()
            return
        }
        showDevicePickerDialog()
        app.bleManager.startScan(12000L)
    }

    private fun showDevicePickerDialog() {
        val adapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, mutableListOf())
        scanListAdapter = adapter
        scanDialog = AlertDialog.Builder(this)
            .setTitle("Select Flipper Zero")
            .setAdapter(adapter) { _, which ->
                val picked = currentDevices.getOrNull(which) ?: return@setAdapter
                app.bleManager.connect(picked.device)
            }
            .setNegativeButton("Cancel") { _, _ -> app.bleManager.stopScan() }
            .setOnDismissListener { app.bleManager.stopScan() }
            .show()
    }

    private fun performSearch(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        searchExpanded = true
        binding.cardSearchContainer.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val results = app.routingRepository.searchPlaces(q)
                placeAdapter.submit(results)
                binding.cardSearchResults.visibility =
                    if (results.isEmpty()) View.GONE else View.VISIBLE
                if (results.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No places found for '$q'", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "Search error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun onPlaceSelected(place: PlaceResult) {
        binding.cardSearchResults.visibility = View.GONE
        selectedDestination = place
        binding.etDestination.setText(place.title)

        val origin = getLastKnownLatLon()
        if (origin == null) {
            binding.mapView.controller.animateTo(GeoPoint(place.location.lat, place.location.lon))
            binding.mapView.controller.setZoom(16.0)
            updateHudUi(app.hudState.value)
            Toast.makeText(
                this,
                "Destination pinned! Tap Start Ride to navigate.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        lifecycleScope.launch {
            try {
                val route = app.routingRepository.fetchRoute(origin, place.location, place.title)
                app.activeRoute = route
                drawRouteOnMap(route)
                updateHudUi(app.hudState.value)
                Toast.makeText(
                    this@MainActivity,
                    "Route ready (${GeoMath.formatDistance(route.totalDistanceMeters)}). Tap Start Ride!",
                    Toast.LENGTH_SHORT
                ).show()
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "Route error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun getLastKnownLatLon(): LatLon? {
        if (!hasLocationPermission()) return null
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        var best: Location? = null
        for (p in providers) {
            val loc = try {
                lm.getLastKnownLocation(p)
            } catch (_: Exception) {
                null
            }
            if (loc != null && (best == null || loc.accuracy < best.accuracy)) {
                best = loc
            }
        }
        return best?.let { LatLon(it.latitude, it.longitude) }
    }

    private fun turnIconRes(turn: TurnCode): Int = when (turn) {
        TurnCode.STRAIGHT -> R.drawable.ic_turn_straight
        TurnCode.LEFT -> R.drawable.ic_turn_left
        TurnCode.RIGHT -> R.drawable.ic_turn_right
        TurnCode.SLIGHT_LEFT -> R.drawable.ic_turn_slight_left
        TurnCode.SLIGHT_RIGHT -> R.drawable.ic_turn_slight_right
        TurnCode.UTURN -> R.drawable.ic_turn_uturn
        TurnCode.ROUNDABOUT -> R.drawable.ic_turn_roundabout
        TurnCode.ARRIVE -> R.drawable.ic_turn_arrive
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            hasLocationPermission()
        }
    }

    private fun requestMissingPermissions() {
        val needed = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed.add(Manifest.permission.BLUETOOTH_SCAN)
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    private class PlaceAdapter(
        private val onClick: (PlaceResult) -> Unit
    ) : RecyclerView.Adapter<PlaceAdapter.VH>() {

        private val items = mutableListOf<PlaceResult>()

        fun submit(newItems: List<PlaceResult>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_search_result, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = item.title
            holder.subtitle.text = item.subtitle
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(R.id.tvPlaceName)
            val subtitle: TextView = v.findViewById(R.id.tvPlaceAddress)
        }
    }

    companion object {
        private const val PREFS_BIKE = "tripper_bike_prefs"
        private const val KEY_LAST_ODO = "last_odometer_km"
        private const val KEY_LAST_FUEL = "last_fuel_used_l"
        private const val KEY_LAST_MILEAGE = "last_mileage_text"
        private const val KEY_LAST_NOTE = "last_mileage_note"
    }
}
