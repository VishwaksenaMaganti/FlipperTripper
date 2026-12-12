package com.flipper.trippernav.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

data class ScannedDevice(
    val device: BluetoothDevice,
    val name: String,
    val address: String,
    val rssi: Int,
    val isFlipper: Boolean
)

sealed class BleState {
    data object Disconnected : BleState()
    data class Scanning(val count: Int) : BleState()
    data class Connecting(val name: String, val isAuto: Boolean = false) : BleState()
    data class Connected(val name: String) : BleState()
    data class Error(val message: String) : BleState()
}

@SuppressLint("MissingPermission")
class FlipperBleManager(context: Context) {

    companion object {
        val FLIPPER_SERIAL_SERVICE_UUID: UUID =
            UUID.fromString("8fe5b3d5-2e7f-4a98-2a48-7acc60fe0000")
        val FLIPPER_RX_CHAR_UUID: UUID =
            UUID.fromString("19ed82ae-ed21-4c9d-4145-228e62fe0000")
        val FLIPPER_TX_CHAR_UUID: UUID =
            UUID.fromString("19ed82ae-ed21-4c9d-4145-228e61fe0000")

        private const val PREFS_NAME = "flipper_ble_prefs"
        private const val KEY_SAVED_ADDR = "saved_flipper_address"
        private const val KEY_SAVED_NAME = "saved_flipper_name"
        private const val AUTO_SCAN_TIMEOUT_MS = 8000L
        private const val RETRY_DELAY_MS = 2500L
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager.adapter
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _bleState = MutableStateFlow<BleState>(BleState.Disconnected)
    val bleState: StateFlow<BleState> = _bleState

    private val _scannedDevices = MutableStateFlow<List<ScannedDevice>>(emptyList())
    val scannedDevices: StateFlow<List<ScannedDevice>> = _scannedDevices

    private val _savedDeviceName = MutableStateFlow<String?>(prefs.getString(KEY_SAVED_NAME, null))
    val savedDeviceName: StateFlow<String?> = _savedDeviceName

    private val deviceMap = LinkedHashMap<String, ScannedDevice>()
    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var mtuPayloadSize = 20
    private val writeQueue = ConcurrentLinkedQueue<ByteArray>()
    private var isWriting = false

    private enum class ScanPurpose { NONE, MANUAL_PICKER, AUTO_RECONNECT }
    private var scanPurpose = ScanPurpose.NONE
    private var manualDisconnect = false
    private var currentConnectingIsAuto = false
    private var autoScanAttempts = 0

    private val manualScanTimeoutRunnable = Runnable {
        if (scanPurpose == ScanPurpose.MANUAL_PICKER) {
            stopScanInternal(resetStateToDisconnected = true)
        }
    }

    private val autoScanTimeoutRunnable = Runnable {
        if (scanPurpose == ScanPurpose.AUTO_RECONNECT) {
            stopScanInternal(resetStateToDisconnected = false)
            armPassiveAutoConnect()
        }
    }

    private val retryAutoRunnable = Runnable {
        if (!manualDisconnect && hasSavedDevice() && !isConnected()) {
            tryAutoConnect()
        }
    }

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_ON -> {
                    if (!manualDisconnect && hasSavedDevice()) {
                        mainHandler.postDelayed({ tryAutoConnect() }, 800L)
                    }
                }
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    cancelTimersAndScans()
                    closeGattInternal()
                    _bleState.value = BleState.Disconnected
                }
            }
        }
    }

    init {
        try {
            appContext.registerReceiver(
                btStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            )
        } catch (_: Exception) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val name = result.scanRecord?.deviceName ?: dev.name ?: "Unknown BLE"
            val hasFlipperUuid = result.scanRecord?.serviceUuids?.any {
                it.uuid == FLIPPER_SERIAL_SERVICE_UUID
            } == true
            val isFlipper = hasFlipperUuid || name.contains("Flipper", ignoreCase = true)

            if (scanPurpose == ScanPurpose.AUTO_RECONNECT) {
                val targetAddr = getSavedDeviceAddress()
                val targetName = getSavedDeviceName()
                val addrMatch = targetAddr != null && dev.address.equals(targetAddr, ignoreCase = true)
                val nameMatch = isFlipper && targetName != null && name == targetName
                if (addrMatch || nameMatch) {
                    stopScanInternal(resetStateToDisconnected = false)
                    autoScanAttempts = 0
                    connectDeviceInternal(dev, isAuto = true, useAutoConnectFlag = false)
                }
                return
            }

            if (scanPurpose != ScanPurpose.MANUAL_PICKER) return

            val item = ScannedDevice(
                device = dev,
                name = name,
                address = dev.address,
                rssi = result.rssi,
                isFlipper = isFlipper
            )
            deviceMap[dev.address] = item
            val sorted = deviceMap.values.sortedWith(
                compareByDescending<ScannedDevice> { it.isFlipper }
                    .thenByDescending { it.rssi }
            )
            _scannedDevices.value = sorted
            _bleState.value = BleState.Scanning(sorted.size)
        }

        override fun onScanFailed(errorCode: Int) {
            val wasAuto = (scanPurpose == ScanPurpose.AUTO_RECONNECT)
            scanPurpose = ScanPurpose.NONE
            if (wasAuto) {
                armPassiveAutoConnect()
            } else {
                _bleState.value = BleState.Error("BLE scan failed ($errorCode)")
            }
        }
    }

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasSavedDevice(): Boolean = !getSavedDeviceAddress().isNullOrBlank()

    fun getSavedDeviceAddress(): String? = prefs.getString(KEY_SAVED_ADDR, null)

    fun getSavedDeviceName(): String? = prefs.getString(KEY_SAVED_NAME, null)

    private fun savePairedDevice(address: String, name: String) {
        prefs.edit()
            .putString(KEY_SAVED_ADDR, address)
            .putString(KEY_SAVED_NAME, name)
            .apply()
        _savedDeviceName.value = name
    }

    fun forgetSavedDevice() {
        prefs.edit().remove(KEY_SAVED_ADDR).remove(KEY_SAVED_NAME).apply()
        _savedDeviceName.value = null
        autoScanAttempts = 0
        disconnect(userInitiated = true)
    }

    fun startScan(durationMs: Long = 10000L) {
        if (!hasBlePermissions() || !isBluetoothEnabled()) return
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            _bleState.value = BleState.Error("Bluetooth LE unavailable")
            return
        }
        cancelTimersAndScans()
        closeGattInternal()
        deviceMap.clear()
        _scannedDevices.value = emptyList()
        scanPurpose = ScanPurpose.MANUAL_PICKER
        _bleState.value = BleState.Scanning(0)

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(null, settings, scanCallback)
            mainHandler.postDelayed(manualScanTimeoutRunnable, durationMs)
        } catch (e: Exception) {
            scanPurpose = ScanPurpose.NONE
            _bleState.value = BleState.Error("Scan failed: ${e.message}")
        }
    }

    fun stopScan() {
        stopScanInternal(resetStateToDisconnected = true)
    }

    private fun cancelTimersAndScans() {
        mainHandler.removeCallbacks(manualScanTimeoutRunnable)
        mainHandler.removeCallbacks(autoScanTimeoutRunnable)
        mainHandler.removeCallbacks(retryAutoRunnable)
        stopScanInternal(resetStateToDisconnected = false)
    }

    private fun stopScanInternal(resetStateToDisconnected: Boolean) {
        mainHandler.removeCallbacks(manualScanTimeoutRunnable)
        mainHandler.removeCallbacks(autoScanTimeoutRunnable)
        if (scanPurpose == ScanPurpose.NONE) return
        scanPurpose = ScanPurpose.NONE
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        if (resetStateToDisconnected && _bleState.value is BleState.Scanning) {
            _bleState.value = BleState.Disconnected
        }
    }

    fun connect(device: BluetoothDevice) {
        manualDisconnect = false
        autoScanAttempts = 0
        cancelTimersAndScans()
        connectDeviceInternal(device, isAuto = false, useAutoConnectFlag = false)
    }

    fun tryAutoConnect(force: Boolean = false) {
        if (force) {
            manualDisconnect = false
            autoScanAttempts = 0
        }
        if (manualDisconnect || !hasSavedDevice()) return
        if (isConnected() || scanPurpose == ScanPurpose.MANUAL_PICKER) return
        if (!hasBlePermissions() || !isBluetoothEnabled()) return
        if (_bleState.value is BleState.Connecting || scanPurpose == ScanPurpose.AUTO_RECONNECT) return

        val savedAddr = getSavedDeviceAddress() ?: return
        val label = getSavedDeviceName() ?: savedAddr
        _bleState.value = BleState.Connecting(label, isAuto = true)

        val scanner = adapter?.bluetoothLeScanner
        if (scanner != null) {
            closeGattInternal()
            scanPurpose = ScanPurpose.AUTO_RECONNECT
            val settings = ScanSettings.Builder()
                .setScanMode(
                    if (autoScanAttempts < 2) ScanSettings.SCAN_MODE_LOW_LATENCY
                    else ScanSettings.SCAN_MODE_BALANCED
                )
                .build()
            try {
                scanner.startScan(null, settings, scanCallback)
                mainHandler.postDelayed(autoScanTimeoutRunnable, AUTO_SCAN_TIMEOUT_MS)
                return
            } catch (_: Exception) {
                scanPurpose = ScanPurpose.NONE
            }
        }
        armPassiveAutoConnect()
    }

    private fun armPassiveAutoConnect() {
        if (manualDisconnect || !hasSavedDevice() || isConnected()) {
            if (_bleState.value is BleState.Connecting) {
                _bleState.value = BleState.Disconnected
            }
            return
        }
        if (!hasBlePermissions() || !isBluetoothEnabled()) {
            _bleState.value = BleState.Disconnected
            return
        }

        val dev = resolveSavedDevice()
        if (dev != null) {
            connectDeviceInternal(dev, isAuto = true, useAutoConnectFlag = true)
        } else {
            _bleState.value = BleState.Disconnected
        }
    }

    private fun resolveSavedDevice(): BluetoothDevice? {
        val savedAddr = getSavedDeviceAddress() ?: return null
        val savedName = getSavedDeviceName()
        try {
            val bonded = adapter?.bondedDevices.orEmpty()
            val bondedMatch = bonded.firstOrNull { it.address.equals(savedAddr, ignoreCase = true) }
                ?: bonded.firstOrNull { savedName != null && it.name == savedName }
            if (bondedMatch != null) return bondedMatch
        } catch (_: Exception) {
        }
        return try {
            adapter?.getRemoteDevice(savedAddr)
        } catch (_: Exception) {
            null
        }
    }

    private fun connectDeviceInternal(
        device: BluetoothDevice,
        isAuto: Boolean,
        useAutoConnectFlag: Boolean
    ) {
        closeGattInternal()
        currentConnectingIsAuto = isAuto
        val label = device.name ?: getSavedDeviceName() ?: device.address
        _bleState.value = BleState.Connecting(label, isAuto = isAuto)

        if (!useAutoConnectFlag && device.bondState == BluetoothDevice.BOND_NONE) {
            try {
                device.createBond()
            } catch (_: Exception) {
            }
        }
        gatt = try {
            device.connectGatt(
                appContext,
                useAutoConnectFlag,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
        } catch (e: Exception) {
            _bleState.value = BleState.Error("GATT connect error: ${e.message}")
            null
        }
    }

    fun disconnect(userInitiated: Boolean = true) {
        if (userInitiated) {
            manualDisconnect = true
        }
        cancelTimersAndScans()
        closeGattInternal()
        _bleState.value = BleState.Disconnected
    }

    private fun closeGattInternal() {
        writeQueue.clear()
        isWriting = false
        rxChar = null
        val currentGatt = gatt
        gatt = null
        if (currentGatt != null) {
            try {
                currentGatt.disconnect()
                currentGatt.close()
            } catch (_: Exception) {
            }
        }
    }

    fun isConnected(): Boolean = _bleState.value is BleState.Connected && rxChar != null

    fun sendLine(line: String) {
        val g = gatt ?: return
        val ch = rxChar ?: return
        val data = (if (line.endsWith("\n")) line else "$line\n").toByteArray(Charsets.UTF_8)

        var offset = 0
        val chunkSize = mtuPayloadSize.coerceAtLeast(20)
        while (offset < data.size) {
            val end = (offset + chunkSize).coerceAtMost(data.size)
            writeQueue.add(data.copyOfRange(offset, end))
            offset = end
        }
        drainQueue(g, ch)
    }

    @Synchronized
    private fun drainQueue(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        if (isWriting) return
        val next = writeQueue.poll() ?: return
        isWriting = true
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val res = g.writeCharacteristic(
                ch,
                next,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
            res == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.value = next
            @Suppress("DEPRECATION")
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
        if (!ok) {
            isWriting = false
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== this@FlipperBleManager.gatt) {
                try {
                    gatt.close()
                } catch (_: Exception) {
                }
                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                autoScanAttempts = 0
                gatt.requestMtu(247)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                rxChar = null
                writeQueue.clear()
                isWriting = false
                this@FlipperBleManager.gatt = null
                try {
                    gatt.close()
                } catch (_: Exception) {
                }

                if (!manualDisconnect && hasSavedDevice()) {
                    autoScanAttempts++
                    val targetLabel = getSavedDeviceName() ?: "Flipper"
                    _bleState.value = BleState.Connecting(targetLabel, isAuto = true)
                    mainHandler.removeCallbacks(retryAutoRunnable)
                    mainHandler.postDelayed(
                        retryAutoRunnable,
                        if (autoScanAttempts <= 3) RETRY_DELAY_MS else 6000L
                    )
                } else {
                    _bleState.value = if (status != BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_DISCONNECTED) {
                        BleState.Error("BLE error ($status)")
                    } else {
                        BleState.Disconnected
                    }
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt !== this@FlipperBleManager.gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                mtuPayloadSize = (mtu - 3).coerceAtMost(240)
            }
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== this@FlipperBleManager.gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                closeGattInternal()
                _bleState.value = BleState.Error("Service discovery failed ($status)")
                scheduleAutoRetryIfNeeded()
                return
            }
            val serialService = gatt.getService(FLIPPER_SERIAL_SERVICE_UUID)
            val rx = serialService?.getCharacteristic(FLIPPER_RX_CHAR_UUID)
            if (rx == null) {
                // Flipper may still be on default OS menu; retry cleanly until Flipper Nav BLE launches
                closeGattInternal()
                _bleState.value = BleState.Error("Open 'Flipper Nav BLE' app on Flipper!")
                scheduleAutoRetryIfNeeded(delayMs = 4000L)
                return
            }
            rxChar = rx
            val name = gatt.device.name ?: getSavedDeviceName() ?: gatt.device.address
            savePairedDevice(gatt.device.address, name)
            _bleState.value = BleState.Connected(name)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (gatt !== this@FlipperBleManager.gatt) return
            isWriting = false
            if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION
            ) {
                try {
                    gatt.device.createBond()
                } catch (_: Exception) {
                }
            }
            val ch = rxChar
            if (ch != null && writeQueue.isNotEmpty()) {
                drainQueue(gatt, ch)
            }
        }
    }

    private fun scheduleAutoRetryIfNeeded(delayMs: Long = RETRY_DELAY_MS) {
        if (manualDisconnect || !hasSavedDevice()) return
        mainHandler.removeCallbacks(retryAutoRunnable)
        mainHandler.postDelayed(retryAutoRunnable, delayMs)
    }
}
