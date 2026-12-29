package com.multidock.app.modules

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Bluetooth BLE bridge module: lets the PC scan and connect to BLE peripherals
 * using the phone's Bluetooth radio.
 */
class BluetoothModule(private val context: Context) : HubModule {
    override val name: String = "bluetooth"

    private val handler = Handler(Looper.getMainLooper())
    private val gattConnections = ConcurrentHashMap<String, BluetoothGatt>()
    private val macRegex = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
    private var activeScanCallback: ScanCallback? = null

    private fun bluetoothManager(): BluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    override fun handle(
        action: String,
        payload: JSONObject,
        emitEvent: (String, JSONObject) -> Unit,
    ): JSONObject = when (action) {
        "status" -> adapterStatus()
        "scan.start" -> startScan(payload.optInt("duration_ms", 5000).coerceIn(1000, 30_000), emitEvent)
        "scan.stop" -> {
            stopScan()
            JSONObject().put("scanning", false)
        }
        "gatt.connect" -> connectGatt(payload.optString("address", ""), emitEvent)
        "gatt.disconnect" -> disconnectGatt(payload.optString("address", ""))
        else -> throw IllegalArgumentException("Unknown bluetooth action: $action")
    }

    private fun adapterStatus(): JSONObject {
        val adapter = bluetoothManager().adapter
        val bleSupported = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        return JSONObject()
            .put("enabled", adapter?.isEnabled == true)
            .put("ble_supported", bleSupported)
            .put("connected_count", gattConnections.size)
    }

    private fun hasPermission(permission: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    private fun startScan(durationMs: Int, emitEvent: (String, JSONObject) -> Unit): JSONObject {
        require(hasPermission(Manifest.permission.BLUETOOTH_SCAN)) { "Missing BLUETOOTH_SCAN permission" }
        val scanner = bluetoothManager().adapter?.bluetoothLeScanner
            ?: throw IllegalStateException("BLE scanner unavailable (is Bluetooth enabled?)")

        stopScan()
        val seen = ConcurrentHashMap<String, JSONObject>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return
                val addr = device.address ?: return
                val name = if (hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
                    device.name ?: "Unknown"
                } else {
                    "Unknown"
                }
                val entry = JSONObject()
                    .put("address", addr)
                    .put("name", name)
                    .put("rssi", result.rssi)
                if (seen.put(addr, entry) == null) {
                    emitEvent("scan.device", entry)
                }
            }
        }
        activeScanCallback = cb
        scanner.startScan(cb)
        handler.postDelayed({ stopScan() }, durationMs.toLong())
        return JSONObject()
            .put("scanning", true)
            .put("duration_ms", durationMs)
            .put("devices", JSONArray())
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        val cb = activeScanCallback ?: return
        activeScanCallback = null
        if (hasPermission(Manifest.permission.BLUETOOTH_SCAN)) {
            runCatching { bluetoothManager().adapter?.bluetoothLeScanner?.stopScan(cb) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectGatt(rawAddress: String, emitEvent: (String, JSONObject) -> Unit): JSONObject {
        require(hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) { "Missing BLUETOOTH_CONNECT permission" }
        val address = rawAddress.uppercase()
        require(macRegex.matches(address)) { "Invalid Bluetooth MAC address" }
        val adapter = bluetoothManager().adapter
            ?: throw IllegalStateException("Bluetooth adapter unavailable")
        val device = adapter.getRemoteDevice(address)
        val bondRequested = if (device.bondState == android.bluetooth.BluetoothDevice.BOND_NONE) {
            runCatching { device.createBond() }.getOrDefault(false)
        } else {
            false
        }

        val gatt = device.connectGatt(context, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    gattConnections.remove(address)
                    g.close()
                    emitEvent("gatt.disconnected", JSONObject().put("address", address))
                }
            }
        })
        gattConnections[address] = gatt
        return JSONObject()
            .put("address", address)
            .put("connecting", true)
            .put("bond_requested", bondRequested)
    }

    @SuppressLint("MissingPermission")
    private fun disconnectGatt(rawAddress: String): JSONObject {
        val address = rawAddress.uppercase()
        require(macRegex.matches(address)) { "Invalid Bluetooth MAC address" }
        gattConnections.remove(address)?.let { gatt ->
            runCatching {
                gatt.disconnect()
                gatt.close()
            }
        }
        return JSONObject().put("address", address).put("disconnected", true)
    }

    override fun stop() {
        stopScan()
        gattConnections.keys.toList().forEach { runCatching { disconnectGatt(it) } }
    }
}
