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
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MeshForegroundService : Service() {
    inner class LocalBinder : Binder() { fun getService(): MeshForegroundService = this@MeshForegroundService }
    private val binder = LocalBinder()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val resourcesReleased = AtomicBoolean(false)
    @Volatile private var isExiting = false
    private var scheduler: ScheduledExecutorService? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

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
            if (isExiting) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val st = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            if (level >= 0 && scale > 0) {
                policy.lastBatteryPercent = (level * 100) / scale
                policy.lastIsCharging = (st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL)
                val exec = scheduler
                if (exec != null && !exec.isShutdown) {
                    runCatching {
                        exec.execute {
                            runCatching {
                                policy.enforceFifo(db)
                                updateForegroundNotif()
                                notifyUi()
                            }
                        }
                    }
                } else {
                    runCatching { policy.enforceFifo(db) }
                    updateForegroundNotif()
                    notifyUi()
                }
            }
        }
    }

    private fun normalizeIp(raw: String): String {
        var s = raw.trim().removePrefix("/")
        if (s.startsWith("::ffff:", ignoreCase = true)) s = s.substring(7)
        val zone = s.indexOf('%')
        if (zone > 0) s = s.substring(0, zone)
        return s
    }

    private fun safePort(port: Int): Int = if (port in 1..65535) port else MeshConst.TCP_PORT

    private fun isSelfIp(ip: String): Boolean {
        val clean = normalizeIp(ip)
        if (clean.isBlank() || clean == "127.0.0.1" || clean == "::1" || clean == "0.0.0.0") return true
        if (clean == normalizeIp(isolationDetector.localIp)) return true
        if (clean in isolationDetector.localIps) return true
        if (isolationDetector.lanIp.isNotBlank() && clean == normalizeIp(isolationDetector.lanIp)) return true
        if (isolationDetector.p2pIp.isNotBlank() && clean == normalizeIp(isolationDetector.p2pIp)) return true
        if (isolationDetector.apIp.isNotBlank() && clean == normalizeIp(isolationDetector.apIp)) return true
        if (wifiDirect.groupFormed && wifiDirect.isGroupOwner && clean == normalizeIp(wifiDirect.groupOwnerIp)) return true
        return false
    }

    private fun clearStaleSelfPeerIps() {
        val selfIps = buildSet<String> {
            addAll(isolationDetector.localIps)
            if (isolationDetector.localIp.isNotBlank()) add(isolationDetector.localIp)
            if (isolationDetector.lanIp.isNotBlank()) add(isolationDetector.lanIp)
            if (isolationDetector.p2pIp.isNotBlank()) add(isolationDetector.p2pIp)
            if (isolationDetector.apIp.isNotBlank()) add(isolationDetector.apIp)
            if (wifiDirect.groupFormed && wifiDirect.isGroupOwner && wifiDirect.groupOwnerIp.isNotBlank()) {
                add(wifiDirect.groupOwnerIp)
            }
        }
        if (selfIps.isNotEmpty()) db.clearStalePeerIps(selfIps)
    }

    private fun readP2pArpNeighbors(): List<String> {
        val out = LinkedHashSet<String>()
        runCatching {
            val f = File("/proc/net/arp")
            if (!f.exists() || !f.canRead()) return@runCatching
            f.forEachLine { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 4) {
                    val ip = normalizeIp(parts[0])
                    val flags = parts[2]
                    if (ip.startsWith("192.168.49.") && ip != "192.168.49.1" && ip != "192.168.49.255" && flags != "0x0" && !isSelfIp(ip)) {
                        out.add(ip)
                    }
                }
            }
        }
        return out.toList()
    }

    private fun collectExtraBeaconTargets(): List<String> {
        val targets = LinkedHashSet<String>()
        targets.addAll(readP2pArpNeighbors())
        val recentCut = System.currentTimeMillis() - 10 * 60_000L
        runCatching {
            for (p in db.getAllPeers()) {
                val ip = normalizeIp(p.lastIp)
                if (ip.isBlank() || isSelfIp(ip)) continue
                if (p.lastSeenMs >= recentCut || ip.startsWith("192.168.49.")) targets.add(ip)
            }
        }
        return targets.toList()
    }

    private fun runDiscoveryCycle(notifyClientCallback: Boolean = false) {
        if (isExiting) return
        runCatching {
            isolationDetector.refreshNetworkInfo()
            wifiDirect.refreshGroupState(notifyClientCallback = notifyClientCallback)
            clearStaleSelfPeerIps()
            lan.broadcastPresence()

            val myP2pIp = normalizeIp(isolationDetector.p2pIp)
            val isP2pClientByIp = myP2pIp.startsWith("192.168.49.") && myP2pIp != "192.168.49.1"
            val isP2pGoByIp = myP2pIp == "192.168.49.1"

            if ((wifiDirect.groupFormed && !wifiDirect.isGroupOwner) || isP2pClientByIp) {
                val goIp = normalizeIp(
                    if (wifiDirect.groupFormed && !wifiDirect.isGroupOwner) {
                        wifiDirect.groupOwnerIp.ifBlank { "192.168.49.1" }
                    } else {
                        "192.168.49.1"
                    }
                )
                if (goIp.isNotBlank() && !isSelfIp(goIp)) {
                    router.sendHello(goIp, MeshConst.TCP_PORT, "P2P")
                    router.flushRelayToAddress(goIp, MeshConst.TCP_PORT)
                }
            }

            if ((wifiDirect.groupFormed && wifiDirect.isGroupOwner) || isP2pGoByIp) {
                val recentCut = System.currentTimeMillis() - 10 * 60_000L
                val p2pTargets = LinkedHashSet<String>()
                p2pTargets.addAll(readP2pArpNeighbors())
                for (p in db.getAllPeers()) {
                    val ip = normalizeIp(p.lastIp)
                    if (ip.startsWith("192.168.49.") && p.lastSeenMs >= recentCut && !isSelfIp(ip)) {
                        p2pTargets.add(ip)
                    }
                }
                for (clientIp in p2pTargets) {
                    router.sendHello(clientIp, MeshConst.TCP_PORT, "P2P")
                    router.flushRelayToAddress(clientIp, MeshConst.TCP_PORT)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
        crypto = CryptoManager()
        db = MeshDbHelper(applicationContext, crypto)
        policy = BatteryCachePolicyManager(applicationContext)
        isolationDetector = ApIsolationDetector(applicationContext)
        wifiConnector = WifiConnector(applicationContext)

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicastLock = wm?.createMulticastLock("grandchat_multicast")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm?.createWifiLock(lockMode, "grandchat_wifilock")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }

        lan = LanSocketManager(
            getIdentity = { db.getOrCreateIdentity() },
            getBroadcastIp = { isolationDetector.broadcastIp },
            getLanInfo = {
                val lanIp = isolationDetector.lanIp
                val lanBcast = if (!isolationDetector.isP2pOnly && isolationDetector.apIp.isBlank()) {
                    isolationDetector.broadcastIp
                } else {
                    ""
                }
                lanIp to lanBcast
            },
            getP2pIp = {
                isolationDetector.p2pIp.ifBlank {
                    if (wifiDirect.groupFormed && wifiDirect.isGroupOwner) wifiDirect.groupOwnerIp else ""
                }
            },
            getApInfo = {
                isolationDetector.apIp to isolationDetector.apBroadcast
            },
            getExtraBeaconTargets = { collectExtraBeaconTargets() },
            onBeaconSeen = { nodeId, name, pub, ip, port ->
                if (isExiting) return@LanSocketManager
                val cleanIp = normalizeIp(ip)
                val myId = db.getOrCreateIdentity()
                if (nodeId != myId.nodeId && !isSelfIp(cleanIp)) {
                    val isP2p = cleanIp.startsWith("192.168.49.") || isolationDetector.isP2pOnly
                    if (!isP2p) isolationDetector.markLanPeerTrafficSeen()
                    val sn = crypto.computeSafetyNumber(myId.pubKeyB64, pub)
                    val ex = db.getPeer(nodeId)
                    val validPort = safePort(port)
                    db.upsertPeer(
                        PeerInfo(
                            nodeId,
                            name,
                            pub,
                            sn,
                            cleanIp,
                            validPort,
                            if (isP2p) "P2P" else "LAN",
                            System.currentTimeMillis(),
                            ex?.verified ?: false
                        )
                    )
                    router.flushRelayToAddress(cleanIp, validPort)
                    notifyUi()
                }
            },
            onFrameReceived = { frame, ip, port ->
                if (isExiting) return@LanSocketManager
                val cleanIp = normalizeIp(ip)
                if (!isSelfIp(cleanIp)) {
                    val isP2p = cleanIp.startsWith("192.168.49.") || isolationDetector.isP2pOnly
                    if (!isP2p) isolationDetector.markLanPeerTrafficSeen()
                    router.onIncomingFrame(frame, cleanIp, port, if (isP2p) "P2P" else "LAN")
                }
            }
        )

        router = MeshRouter(
            db, crypto, policy,
            sendFrameToAddress = { ip, port, frame ->
                val cleanIp = normalizeIp(ip)
                if (isExiting || isSelfIp(cleanIp)) false else lan.sendFrame(cleanIp, safePort(port), frame)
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
                if (isExiting) return@WifiDirectManager
                runCatching {
                    exec.execute {
                        runCatching {
                            isolationDetector.refreshNetworkInfo()
                            clearStaleSelfPeerIps()
                            val cleanGo = normalizeIp(goIp)
                            if (!isSelfIp(cleanGo)) {
                                router.sendHello(cleanGo, MeshConst.TCP_PORT, "P2P")
                                router.flushRelayToAddress(cleanGo, MeshConst.TCP_PORT)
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
            if (isExiting) return@scheduleAtFixedRate
            runDiscoveryCycle(notifyClientCallback = false)
            runCatching { router.periodicTick() }
            updateForegroundNotif()
            notifyUi()
        }, 1, 6, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_EXIT_TOTAL_CLEAR) {
            exitTotalAndClearCache()
            return START_NOT_STICKY
        }
        if (isExiting) return START_NOT_STICKY
        startForegroundSafe()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder
    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyUi() { if (!isExiting) listeners.forEach { listener -> runCatching { listener() } } }

    fun buildPairingJson(): String {
        val id = db.getOrCreateIdentity()
        val advertIp = if (wifiDirect.groupFormed && wifiDirect.isGroupOwner) {
            wifiDirect.groupOwnerIp.ifBlank { isolationDetector.p2pIp.ifBlank { isolationDetector.localIp } }
        } else {
            isolationDetector.p2pIp.ifBlank {
                isolationDetector.apIp.ifBlank {
                    isolationDetector.lanIp.ifBlank { isolationDetector.localIp }
                }
            }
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
            val nodeId = o.optString("id")
            val pub = o.optString("pub")
            if (nodeId.isBlank() || pub.isBlank()) return "Data pairing tidak valid."
            val myId = db.getOrCreateIdentity()
            if (nodeId == myId.nodeId) return "Tidak dapat pairing dengan perangkat sendiri."
            val name = o.optString("name", nodeId)
            val rawIp = normalizeIp(o.optString("ip"))
            val safeIp = if (rawIp.isNotBlank() && !isSelfIp(rawIp)) rawIp else ""
            val port = safePort(o.optInt("port", MeshConst.TCP_PORT))
            val wdSsid = o.optString("wdSsid")
            val wdPass = o.optString("wdPass")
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
        } catch (e: Exception) {
            "Gagal memproses pairing: ${e.message}"
        }
    }

    fun getBondedBtDevices(): List<BluetoothDevice> = btHandshake.getBondedDevices()
    fun isMulticastHeld(): Boolean = multicastLock?.isHeld == true

    fun triggerProbeNow() {
        if (isExiting) return
        startForegroundSafe()
        runCatching {
            scheduler?.execute {
                runDiscoveryCycle(notifyClientCallback = true)
                runCatching { ble.start(db.getOrCreateIdentity().nodeId) }
                runCatching { btHandshake.startServer() }
                updateForegroundNotif()
                notifyUi()
            }
        }
    }

    fun exitTotalAndClearCache() {
        isExiting = true
        releaseAllResources()
        clearAppCacheSafe()
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIF_MSG_ID)
            nm?.cancel(NOTIF_SERVICE_ID)
            nm?.cancelAll()
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        stopSelf()
    }

    private fun deleteChildren(dir: File?) {
        if (dir == null || !dir.exists()) return
        val items = dir.listFiles() ?: return
        for (f in items) {
            runCatching { f.deleteRecursively() }
        }
    }

    private fun clearAppCacheSafe() {
        runCatching { db.clearRelayAndDedupCache() }
        runCatching { deleteChildren(policy.getRelayFilesDir()) }
        runCatching { deleteChildren(applicationContext.cacheDir) }
        runCatching { deleteChildren(applicationContext.externalCacheDir) }
    }

    private fun releaseAllResources() {
        if (!resourcesReleased.compareAndSet(false, true)) return
        runCatching { unregisterReceiver(batteryReceiver) }
        runCatching { scheduler?.shutdownNow() }
        runCatching { lan.stop() }
        runCatching { wifiDirect.stop() }
        runCatching { ble.stop() }
        runCatching { btHandshake.stop() }
        runCatching { router.shutdown() }
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    private fun startForegroundSafe() {
        if (isExiting) return
        val notif = buildServiceNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_SERVICE_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_SERVICE_ID, notif)
            }
        } catch (_: Exception) {
            runCatching { startForeground(NOTIF_SERVICE_ID, notif) }
        }
    }

    private fun updateForegroundNotif() {
        if (isExiting) return
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.notify(NOTIF_SERVICE_ID, buildServiceNotification())
        }
    }

    private fun buildServiceNotification(): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val iso = when {
            isolationDetector.isP2pOnly -> " • Wi-Fi Direct"
            isolationDetector.apIp.isNotBlank() && isolationDetector.lanIp.isBlank() -> " • Hotspot"
            isolationDetector.status == IsolationStatus.LIKELY_ISOLATED -> " • Isolasi Wi-Fi!"
            isolationDetector.status == IsolationStatus.LAN_OPEN -> " • LAN Aktif"
            else -> ""
        }
        return NotificationCompat.Builder(this, CH_SERVICE).setSmallIcon(R.drawable.ic_app_logo)
            .setContentTitle("GrandChatOffline aktif$iso")
            .setContentText("Cache Relay: ${policy.formatBytes(db.getRelayTotalBytes())} / ${policy.getPolicyLabel()}")
            .setContentIntent(pi).setOngoing(true).build()
    }

    private fun showIncomingNotification(title: String, body: String, peerId: String) {
        if (isExiting) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val pi = PendingIntent.getActivity(
            this,
            NOTIF_MSG_ID,
            Intent(this, ChatActivity::class.java).apply { putExtra("peer_id", peerId) },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, CH_MSG)
            .setSmallIcon(R.drawable.ic_app_logo)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setGroup(GROUP_MSG_LATEST)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(NOTIF_MSG_ID, n) }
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
        releaseAllResources()
    }

    companion object {
        const val CH_SERVICE = "grandchat_mesh_channel"
        const val CH_MSG = "grandchat_msg_channel"
        const val NOTIF_SERVICE_ID = 1001
        const val NOTIF_MSG_ID = 1002
        const val GROUP_MSG_LATEST = "grandchat_latest_msg"
        const val ACTION_EXIT_TOTAL_CLEAR = "com.grandy.grandchatoffline.ACTION_EXIT_TOTAL_CLEAR"
    }
}
