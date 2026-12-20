package com.grandy.grandchatoffline.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.grandy.grandchatoffline.R
import com.grandy.grandchatoffline.crypto.CryptoManager
import com.grandy.grandchatoffline.db.MeshDbHelper
import com.grandy.grandchatoffline.mesh.BatteryCachePolicyManager
import com.grandy.grandchatoffline.mesh.MeshRouter
import com.grandy.grandchatoffline.model.IsolationStatus
import com.grandy.grandchatoffline.model.MeshConst
import com.grandy.grandchatoffline.model.PeerInfo
import com.grandy.grandchatoffline.transport.BleBeaconManager
import com.grandy.grandchatoffline.transport.BtClassicHandshakeManager
import com.grandy.grandchatoffline.transport.LanSocketManager
import com.grandy.grandchatoffline.transport.WifiDirectManager
import com.grandy.grandchatoffline.ui.ChatActivity
import com.grandy.grandchatoffline.ui.MainActivity
import com.grandy.grandchatoffline.wifi.ApIsolationDetector
import com.grandy.grandchatoffline.wifi.WifiConnector
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class MeshForegroundService : Service() {
    inner class LocalBinder : Binder() { fun getService(): MeshForegroundService = this@MeshForegroundService }
    private val binder = LocalBinder()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private var scheduler: ScheduledExecutorService? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    lateinit var crypto: CryptoManager
    lateinit var db: MeshDbHelper
    lateinit var policy: BatteryCachePolicyManager
    lateinit var isolationDetector: ApIsolationDetector
    lateinit var wifiConnector: WifiConnector
    lateinit var lan: LanSocketManager
    lateinit var wifiDirect: WifiDirectManager
    lateinit var ble: BleBeaconManager
    lateinit var btHandshake: BtClassicHandshakeManager
    lateinit var router: MeshRouter
    @Volatile var lastBleSighting: String = "-"

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val st = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            if (level >= 0 && scale > 0) {
                policy.lastBatteryPercent = (level * 100) / scale
                policy.lastIsCharging = (st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL)
                policy.enforceFifo(db); updateForegroundNotif(); notifyUi()
            }
        }
    }

    private fun isSelfIp(ip: String): Boolean {
        if (ip.isBlank() || ip == "127.0.0.1" || ip == "::1") return true
        val local = isolationDetector.localIp
        if (local.isNotBlank() && ip == local) return true
        if (wifiDirect.groupFormed && wifiDirect.isGroupOwner && ip == wifiDirect.groupOwnerIp) return true
        return false
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
        crypto = CryptoManager(); db = MeshDbHelper(applicationContext, crypto)
        policy = BatteryCachePolicyManager(applicationContext)
        isolationDetector = ApIsolationDetector(applicationContext)
        wifiConnector = WifiConnector(applicationContext)
        multicastLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("grandchat_multicast")?.apply { setReferenceCounted(false); runCatching { acquire() } }

        lan = LanSocketManager(
            getIdentity = { db.getOrCreateIdentity() },
            getBroadcastIp = { isolationDetector.broadcastIp },
            onBeaconSeen = { nodeId, name, pub, ip, port ->
                val myId = db.getOrCreateIdentity()
                if (nodeId != myId.nodeId && !isSelfIp(ip)) {
                    val isP2p = ip.startsWith("192.168.49.")
                    if (!isP2p) isolationDetector.markLanPeerTrafficSeen()
                    val sn = crypto.computeSafetyNumber(myId.pubKeyB64, pub)
                    val ex = db.getPeer(nodeId)
                    db.upsertPeer(
                        PeerInfo(
                            nodeId,
                            name,
                            pub,
                            sn,
                            ip,
                            port,
                            if (isP2p) "P2P" else "LAN",
                            System.currentTimeMillis(),
                            ex?.verified ?: false
                        )
                    )
                    router.flushRelayToAddress(ip, port)
                    notifyUi()
                }
            },
            onFrameReceived = { frame, ip, port ->
                if (!isSelfIp(ip)) {
                    val isP2p = ip.startsWith("192.168.49.")
                    if (!isP2p) isolationDetector.markLanPeerTrafficSeen()
                    router.onIncomingFrame(frame, ip, port, if (isP2p) "P2P" else "LAN")
                }
            }
        )

        router = MeshRouter(
            db, crypto, policy,
            sendFrameToAddress = { ip, port, frame ->
                if (isSelfIp(ip)) false else lan.sendFrame(ip, port, frame)
            },
            getActiveNeighbors = {
                val cut = System.currentTimeMillis() - 120_000L
                db.getAllPeers().filter {
                    it.lastSeenMs >= cut && it.lastIp.isNotBlank() && !isSelfIp(it.lastIp)
                }
            },
            onUiChanged = { notifyUi() },
            onNotify = { t, b, p -> showIncomingNotification(t, b, p) }
        )

        val exec = Executors.newSingleThreadScheduledExecutor()
        scheduler = exec

        wifiDirect = WifiDirectManager(
            ctx = applicationContext,
            onGroupOwnerConnected = { goIp ->
                runCatching {
                    exec.execute {
                        runCatching {
                            if (!isSelfIp(goIp)) {
                                router.sendHello(goIp, MeshConst.TCP_PORT, "P2P")
                                router.flushRelayToAddress(goIp, MeshConst.TCP_PORT)
                            }
                            notifyUi()
                        }
                    }
                }
            },
            onStatusChanged = { notifyUi() }
        )

        ble = BleBeaconManager(applicationContext) { id -> lastBleSighting = id; notifyUi() }
        btHandshake = BtClassicHandshakeManager(applicationContext, { buildPairingJson() }, { j -> handlePairJson(j, "BT") })
        ContextCompat.registerReceiver(this, batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_EXPORTED)

        startForegroundSafe()
        lan.start()
        wifiDirect.start()
        ble.start(db.getOrCreateIdentity().nodeId)
        btHandshake.startServer()

        exec.scheduleAtFixedRate({
            runCatching {
                isolationDetector.refreshNetworkInfo()
                wifiDirect.refreshGroupState()
                lan.broadcastPresence()
                if (wifiDirect.groupFormed && !wifiDirect.isGroupOwner) {
                    val goIp = wifiDirect.groupOwnerIp
                    if (goIp.isNotBlank() && !isSelfIp(goIp)) {
                        router.sendHello(goIp, MeshConst.TCP_PORT, "P2P")
                        router.flushRelayToAddress(goIp, MeshConst.TCP_PORT)
                    }
                }
                router.periodicTick()
                updateForegroundNotif()
                notifyUi()
            }
        }, 1, 10, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int { startForegroundSafe(); return START_STICKY }
    override fun onBind(intent: Intent?): IBinder = binder
    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyUi() { listeners.forEach { it() } }

    fun buildPairingJson(): String {
        val id = db.getOrCreateIdentity()
        val advertIp = isolationDetector.localIp.ifBlank {
            if (wifiDirect.groupFormed && wifiDirect.isGroupOwner) wifiDirect.groupOwnerIp else ""
        }
        return JSONObject().apply {
            put("v", 1); put("id", id.nodeId); put("name", id.displayName); put("pub", id.pubKeyB64)
            put("ip", advertIp); put("port", MeshConst.TCP_PORT)
            put("wdSsid", wifiDirect.groupSsid); put("wdPass", wifiDirect.groupPass)
        }.toString()
    }

    fun handlePairJson(json: String, source: String): String {
        return try {
            val o = JSONObject(json)
            val nodeId = o.optString("id"); val pub = o.optString("pub")
            if (nodeId.isBlank() || pub.isBlank()) return "Data pairing tidak valid."
            val myId = db.getOrCreateIdentity()
            if (nodeId == myId.nodeId) return "Tidak dapat pairing dengan perangkat sendiri."
            val name = o.optString("name", nodeId)
            val rawIp = o.optString("ip")
            val safeIp = if (rawIp.isNotBlank() && !isSelfIp(rawIp)) rawIp else ""
            val port = o.optInt("port", MeshConst.TCP_PORT)
            val wdSsid = o.optString("wdSsid"); val wdPass = o.optString("wdPass")
            val sn = crypto.computeSafetyNumber(myId.pubKeyB64, pub)
            db.upsertPeer(PeerInfo(nodeId, name, pub, sn, safeIp, port, source, System.currentTimeMillis(), source == "QR"))
            if (safeIp.isNotBlank()) {
                runCatching {
                    scheduler?.execute {
                        runCatching {
                            router.sendHello(safeIp, port, source)
                            router.flushRelayToAddress(safeIp, port)
                        }
                    }
                }
            }
            if (wdSsid.isNotBlank() && wdPass.isNotBlank()) wifiConnector.requestPeerWifi(wdSsid, wdPass)
            notifyUi()
            "Berhasil mengenal $name ($nodeId)"
        } catch (e: Exception) { "Gagal memproses pairing: ${e.message}" }
    }

    fun getBondedBtDevices(): List<BluetoothDevice> = btHandshake.getBondedDevices()
    fun isMulticastHeld(): Boolean = multicastLock?.isHeld == true

    fun triggerProbeNow() {
        startForegroundSafe()
        runCatching {
            scheduler?.execute {
                runCatching {
                    isolationDetector.refreshNetworkInfo()
                    wifiDirect.refreshGroupState()
                    lan.broadcastPresence()
                    if (wifiDirect.groupFormed && !wifiDirect.isGroupOwner) {
                        val goIp = wifiDirect.groupOwnerIp
                        if (goIp.isNotBlank() && !isSelfIp(goIp)) {
                            router.sendHello(goIp, MeshConst.TCP_PORT, "P2P")
                            router.flushRelayToAddress(goIp, MeshConst.TCP_PORT)
                        }
                    }
                    ble.start(db.getOrCreateIdentity().nodeId)
                    btHandshake.startServer()
                    notifyUi()
                }
            }
        }
    }

    private fun startForegroundSafe() {
        val notif = buildServiceNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_SERVICE_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(NOTIF_SERVICE_ID, notif)
        } catch (_: Exception) { runCatching { startForeground(NOTIF_SERVICE_ID, notif) } }
    }

    private fun updateForegroundNotif() {
        runCatching { (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.notify(NOTIF_SERVICE_ID, buildServiceNotification()) }
    }

    private fun buildServiceNotification(): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val iso = when (isolationDetector.status) { IsolationStatus.LIKELY_ISOLATED -> " • Isolasi Wi-Fi!"; IsolationStatus.LAN_OPEN -> " • LAN Aktif"; else -> "" }
        return NotificationCompat.Builder(this, CH_SERVICE).setSmallIcon(R.drawable.ic_app_logo)
            .setContentTitle("GrandChatOffline aktif$iso").setContentText("Cache Relay: ${policy.formatBytes(db.getRelayTotalBytes())} / ${policy.getPolicyLabel()}")
            .setContentIntent(pi).setOngoing(true).build()
    }

    private fun showIncomingNotification(title: String, body: String, peerId: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val pi = PendingIntent.getActivity(this, peerId.hashCode(), Intent(this, ChatActivity::class.java).apply { putExtra("peer_id", peerId) }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CH_MSG).setSmallIcon(R.drawable.ic_app_logo).setContentTitle(title).setContentText(body).setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH).setContentIntent(pi).build()
        runCatching { nm.notify((System.currentTimeMillis() and 0x7FFF).toInt(), n) }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.createNotificationChannel(NotificationChannel(CH_SERVICE, getString(R.string.notif_channel_service), NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CH_MSG, getString(R.string.notif_channel_msg), NotificationManager.IMPORTANCE_HIGH))
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(batteryReceiver) }
        scheduler?.shutdownNow(); lan.stop(); wifiDirect.stop(); ble.stop(); btHandshake.stop(); router.shutdown()
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
    }

    companion object {
        const val CH_SERVICE = "grandchat_mesh_channel"
        const val CH_MSG = "grandchat_msg_channel"
        const val NOTIF_SERVICE_ID = 1001
    }
}
