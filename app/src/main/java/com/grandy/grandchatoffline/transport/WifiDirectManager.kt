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
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

class WifiDirectManager(
    private val ctx: Context,
    private val onGroupOwnerConnected: (goIp: String) -> Unit,
    private val onStatusChanged: (String) -> Unit
) {
    private val manager: WifiP2pManager? = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var channel: WifiP2pManager.Channel? = null
    private var registered = false
    private var hostActionInProgress = false
    private var busyRetryCount = 0

    @Volatile var groupSsid: String = ""
    @Volatile var groupPass: String = ""
    @Volatile var statusText: String = "Standby"
    @Volatile var groupFormed: Boolean = false
    @Volatile var isGroupOwner: Boolean = false
    @Volatile var groupOwnerIp: String = ""

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    @Suppress("DEPRECATION")
                    val netInfo: NetworkInfo? = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO, NetworkInfo::class.java)
                    } else {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO)
                    }
                    val p2pInfo: WifiP2pInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        if (Build.VERSION.SDK_INT >= 33) {
                            intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                        }
                    } else null

                    val connected = (netInfo?.isConnected == true) || (p2pInfo?.groupFormed == true)
                    if (connected) {
                        requestConnectionAndGroupInfo(notifyClientCallback = true, clearIfNone = false)
                    } else {
                        clearGroupState("P2P terputus / Standby")
                    }
                }
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_P2P_STATE, -1)
                    if (state == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                        clearGroupState("Wi-Fi Direct nonaktif (aktifkan Wi-Fi)")
                    }
                }
            }
        }
    }

    fun hasP2pPermission(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureChannel(): WifiP2pManager.Channel? {
        val m = manager ?: return null
        if (channel == null) {
            channel = m.initialize(ctx, ctx.mainLooper) {
                channel = null
                clearGroupState("Channel P2P terputus — coba ulang")
            }
        }
        return channel
    }

    fun start() {
        if (manager == null) {
            statusText = "Perangkat tidak mendukung Wi-Fi Direct"
            return
        }
        ensureChannel()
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
        refreshGroupState(notifyClientCallback = true)
    }

    fun stop() {
        mainHandler.removeCallbacksAndMessages(null)
        hostActionInProgress = false
        if (registered) {
            runCatching { ctx.unregisterReceiver(receiver) }
            registered = false
        }
    }

    fun refreshGroupState(notifyClientCallback: Boolean = false) {
        requestConnectionAndGroupInfo(notifyClientCallback = notifyClientCallback, clearIfNone = false)
    }

    @SuppressLint("MissingPermission")
    fun startGroupHost() {
        if (!hasP2pPermission()) {
            statusText = "Izin Wi-Fi Sekitar / Lokasi belum diberikan"
            onStatusChanged(statusText)
            return
        }
        val m = manager ?: return
        val ch = ensureChannel() ?: return
        if (hostActionInProgress) {
            statusText = "Sedang menyiapkan grup P2P..."
            onStatusChanged(statusText)
            return
        }
        hostActionInProgress = true
        busyRetryCount = 0

        // Cek apakah grup sudah aktif agar tidak memicu createGroup saat grup masih ada (kode 2 / BUSY)
        m.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
            if (info != null && info.groupFormed) {
                hostActionInProgress = false
                applyConnectionInfo(m, ch, info, notifyClientCallback = true)
            } else {
                stopDiscoveryThenCreateGroup(m, ch)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun resetGroupAndHost() {
        if (!hasP2pPermission()) {
            statusText = "Izin Wi-Fi Sekitar / Lokasi belum diberikan"
            onStatusChanged(statusText)
            return
        }
        val m = manager ?: return
        val ch = ensureChannel() ?: return
        hostActionInProgress = true
        busyRetryCount = 0
        m.stopPeerDiscovery(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { removeThenCreate(m, ch) }
            override fun onFailure(reason: Int) { removeThenCreate(m, ch) }
        })
    }

    @SuppressLint("MissingPermission")
    private fun removeThenCreate(m: WifiP2pManager, ch: WifiP2pManager.Channel) {
        m.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                clearGroupState("Grup lama dibersihkan, membuat ulang...")
                mainHandler.postDelayed({ createGroupInternal(m, ch) }, 450L)
            }
            override fun onFailure(reason: Int) {
                mainHandler.postDelayed({ createGroupInternal(m, ch) }, 450L)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun stopDiscoveryThenCreateGroup(m: WifiP2pManager, ch: WifiP2pManager.Channel) {
        m.stopPeerDiscovery(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                mainHandler.postDelayed({ createGroupInternal(m, ch) }, 250L)
            }
            override fun onFailure(reason: Int) {
                mainHandler.postDelayed({ createGroupInternal(m, ch) }, 250L)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun createGroupInternal(m: WifiP2pManager, ch: WifiP2pManager.Channel) {
        if (!hasP2pPermission()) {
            hostActionInProgress = false
            return
        }
        m.createGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                hostActionInProgress = false
                busyRetryCount = 0
                statusText = "Group Owner aktif (tunggu klien / QR)"
                onStatusChanged(statusText)
                requestConnectionAndGroupInfo(notifyClientCallback = true, clearIfNone = false)
                mainHandler.postDelayed({
                    requestConnectionAndGroupInfo(notifyClientCallback = false, clearIfNone = false)
                }, 700L)
            }

            override fun onFailure(reason: Int) {
                if (reason == WifiP2pManager.BUSY) {
                    m.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
                        if (info != null && info.groupFormed) {
                            hostActionInProgress = false
                            busyRetryCount = 0
                            applyConnectionInfo(m, ch, info, notifyClientCallback = true)
                        } else if (busyRetryCount < 1) {
                            busyRetryCount++
                            statusText = "P2P sibuk (kode 2), mencoba ulang..."
                            onStatusChanged(statusText)
                            mainHandler.postDelayed({ stopDiscoveryThenCreateGroup(m, ch) }, 1200L)
                        } else {
                            hostActionInProgress = false
                            statusText = "Gagal membuat grup P2P: ${reasonLabel(reason)} — matikan/nyalakan Wi-Fi lalu coba lagi"
                            onStatusChanged(statusText)
                        }
                    }
                } else {
                    hostActionInProgress = false
                    statusText = "Gagal membuat grup P2P: ${reasonLabel(reason)}"
                    onStatusChanged(statusText)
                }
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        if (!hasP2pPermission()) {
            statusText = "Izin Wi-Fi Sekitar / Lokasi belum diberikan"
            onStatusChanged(statusText)
            return
        }
        val m = manager ?: return
        val ch = ensureChannel() ?: return
        m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                statusText = "Memindai peer Wi-Fi Direct..."
                onStatusChanged(statusText)
            }
            override fun onFailure(reason: Int) {
                statusText = "Scan P2P gagal: ${reasonLabel(reason)}"
                onStatusChanged(statusText)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun requestConnectionAndGroupInfo(notifyClientCallback: Boolean, clearIfNone: Boolean) {
        if (!hasP2pPermission()) return
        val m = manager ?: return
        val ch = ensureChannel() ?: return
        m.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
            if (info != null && info.groupFormed) {
                applyConnectionInfo(m, ch, info, notifyClientCallback)
            } else if (clearIfNone || groupFormed) {
                clearGroupState("Standby")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun applyConnectionInfo(
        m: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        info: WifiP2pInfo,
        notifyClientCallback: Boolean
    ) {
        val goIp = info.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
        groupFormed = true
        isGroupOwner = info.isGroupOwner
        groupOwnerIp = goIp
        if (info.isGroupOwner) {
            m.requestGroupInfo(ch) { g: WifiP2pGroup? ->
                if (g != null) {
                    groupSsid = g.networkName ?: ""
                    groupPass = g.passphrase ?: ""
                    val count = g.clientList?.size ?: 0
                    statusText = "P2P Host ($goIp · $count klien)"
                } else {
                    statusText = "P2P Host ($goIp)"
                }
                onStatusChanged(statusText)
            }
        } else {
            statusText = "P2P Klien → $goIp"
            onStatusChanged(statusText)
            m.requestGroupInfo(ch) { g: WifiP2pGroup? ->
                if (g != null) {
                    groupSsid = g.networkName ?: ""
                    groupPass = g.passphrase ?: ""
                }
            }
            if (notifyClientCallback) onGroupOwnerConnected(goIp)
        }
    }

    private fun clearGroupState(newStatus: String) {
        groupFormed = false
        isGroupOwner = false
        groupOwnerIp = ""
        groupSsid = ""
        groupPass = ""
        statusText = newStatus
        onStatusChanged(statusText)
    }

    private fun reasonLabel(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "Tidak didukung (kode 1)"
        WifiP2pManager.BUSY -> "Sibuk / BUSY (kode 2)"
        WifiP2pManager.ERROR -> "Error internal (kode 0)"
        else -> "kode $reason"
    }

    fun getDeviceListDebug(): List<WifiP2pDevice> = emptyList()
}
