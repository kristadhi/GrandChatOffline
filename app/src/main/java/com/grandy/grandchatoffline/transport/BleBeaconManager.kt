package com.grandy.grandchatoffline.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.grandy.grandchatoffline.model.MeshConst
import java.nio.charset.StandardCharsets
import java.util.UUID

class BleBeaconManager(private val ctx: Context, private val onNodeBeaconDetected: (shortId: String) -> Unit) {
    private val serviceUuid = ParcelUuid(UUID.fromString(MeshConst.UUID_SERVICE))
    private val btManager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    @Volatile var statusText: String = "BT Standby"
    @Volatile private var scanning = false
    @Volatile private var advertising = false

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val bytes = result.scanRecord?.getServiceData(serviceUuid) ?: return
            val shortId = String(bytes, StandardCharsets.UTF_8)
            if (shortId.isNotBlank()) onNodeBeaconDetected(shortId)
        }
    }
    private val advCallback = object : AdvertiseCallback() {}

    fun hasBleScanPerm(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    else ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun hasBleAdvertisePerm(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
    else true

    @SuppressLint("MissingPermission")
    fun start(myNodeId: String) {
        val adapter = btManager?.adapter ?: run { statusText = "Perangkat tanpa Bluetooth"; return }
        if (!adapter.isEnabled) { statusText = "BT Nonaktif (QR & Wi-Fi tetap aktif)"; return }
        if (!hasBleScanPerm()) { statusText = "Izin Bluetooth belum aktif"; return }
        try {
            val scanner = adapter.bluetoothLeScanner
            if (scanner != null && !scanning) {
                scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(serviceUuid).build()), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), scanCallback)
                scanning = true
            }
        } catch (_: Exception) {}
        try {
            val advertiser = adapter.bluetoothLeAdvertiser
            if (advertiser != null && hasBleAdvertisePerm() && !advertising) {
                val settings = AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER).setConnectable(false).build()
                val primaryData = AdvertiseData.Builder().addServiceUuid(serviceUuid).build() // <= 31 byte
                val scanRespData = AdvertiseData.Builder().addServiceData(serviceUuid, myNodeId.take(8).toByteArray(StandardCharsets.UTF_8)).build() // <= 31 byte
                advertiser.startAdvertising(settings, primaryData, scanRespData, advCallback)
                advertising = true
            }
        } catch (_: Exception) {}
        statusText = if (scanning) "BLE Beacon Aktif" else "BT Terbatas (Gunakan QR/Wi-Fi)"
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        val adapter = btManager?.adapter ?: return
        if (scanning && hasBleScanPerm()) { runCatching { adapter.bluetoothLeScanner?.stopScan(scanCallback) }; scanning = false }
        if (advertising && hasBleAdvertisePerm()) { runCatching { adapter.bluetoothLeAdvertiser?.stopAdvertising(advCallback) }; advertising = false }
    }
}
