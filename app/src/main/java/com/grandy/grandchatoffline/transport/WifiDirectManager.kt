package com.grandy.grandchatoffline.transport

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import androidx.core.content.ContextCompat

class WifiDirectManager(
    private val ctx: Context,
    private val onGroupOwnerConnected: (goIp: String) -> Unit,
    private val onStatusChanged: (String) -> Unit
) {
    private val manager: WifiP2pManager? = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var registered = false

    @Volatile var groupSsid: String = ""
    @Volatile var groupPass: String = ""
    @Volatile var statusText: String = "Standby"

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                @Suppress("DEPRECATION")
                val netInfo: NetworkInfo? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO, NetworkInfo::class.java)
                else intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO)
                if (netInfo?.isConnected == true) requestConnectionAndGroupInfo()
            }
        }
    }

    fun hasP2pPermission(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
    } else ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun start() {
        if (manager == null) { statusText = "Perangkat tidak mendukung Wi-Fi Direct"; return }
        channel = manager.initialize(ctx, ctx.mainLooper, null)
        if (!registered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(ctx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            registered = true
        }
    }

    fun stop() { if (registered) { runCatching { ctx.unregisterReceiver(receiver) }; registered = false } }

    @SuppressLint("MissingPermission")
    fun startGroupHost() {
        if (!hasP2pPermission()) { statusText = "Izin Wi-Fi Sekitar / Lokasi belum diberikan"; onStatusChanged(statusText); return }
        manager?.createGroup(channel ?: return, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { statusText = "Group Owner aktif (tunggu klien / QR)"; onStatusChanged(statusText); requestConnectionAndGroupInfo() }
            override fun onFailure(reason: Int) { statusText = "Gagal membuat grup P2P (kode $reason)"; onStatusChanged(statusText) }
        })
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        if (!hasP2pPermission()) { statusText = "Izin Wi-Fi Sekitar / Lokasi belum diberikan"; onStatusChanged(statusText); return }
        manager?.discoverPeers(channel ?: return, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { statusText = "Memindai peer Wi-Fi Direct..."; onStatusChanged(statusText) }
            override fun onFailure(reason: Int) { statusText = "Scan P2P gagal (kode $reason)"; onStatusChanged(statusText) }
        })
    }

    @SuppressLint("MissingPermission")
    private fun requestConnectionAndGroupInfo() {
        if (!hasP2pPermission()) return
        val m = manager ?: return; val ch = channel ?: return
        m.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
            if (info != null && info.groupFormed) {
                val goIp = info.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                statusText = if (info.isGroupOwner) "P2P Host ($goIp)" else "P2P Klien → $goIp"
                onStatusChanged(statusText)
                if (!info.isGroupOwner) onGroupOwnerConnected(goIp)
            }
        }
        m.requestGroupInfo(ch) { g -> if (g != null) { groupSsid = g.networkName ?: ""; groupPass = g.passphrase ?: "" } }
    }

    fun getDeviceListDebug(): List<WifiP2pDevice> = emptyList()
}
