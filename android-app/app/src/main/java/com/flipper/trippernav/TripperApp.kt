package com.flipper.trippernav

import android.app.Application
import com.flipper.trippernav.ble.FlipperBleManager
import com.flipper.trippernav.nav.NavHudState
import com.flipper.trippernav.nav.NavRoute
import com.flipper.trippernav.nav.RoutingRepository
import kotlinx.coroutines.flow.MutableStateFlow

class TripperApp : Application() {
    lateinit var bleManager: FlipperBleManager
        private set
    val routingRepository = RoutingRepository()
    val hudState = MutableStateFlow(NavHudState())
    var activeRoute: NavRoute? = null

    override fun onCreate() {
        super.onCreate()
        bleManager = FlipperBleManager(this)
        bleManager.tryAutoConnect()
    }
}
