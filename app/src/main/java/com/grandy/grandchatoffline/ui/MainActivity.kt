package com.grandy.grandchatoffline.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.grandy.grandchatoffline.R
import com.grandy.grandchatoffline.model.IsolationStatus
import com.grandy.grandchatoffline.model.MeshConst
import com.grandy.grandchatoffline.model.PeerInfo
import com.grandy.grandchatoffline.service.MeshForegroundService
import com.grandy.grandchatoffline.util.LocationHelper
import com.grandy.grandchatoffline.util.UiInsets
import java.io.File

class MainActivity : AppCompatActivity() {
    private var meshService: MeshForegroundService? = null
    private var isBound = false
    private var isExitingTotal = false
    private lateinit var adapter: PeerAdapter
    private lateinit var tvMyIdentity: TextView
    private lateinit var tvStatusMesh: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var tvIsolationBanner: TextView

    private val uiListener: () -> Unit = {
        runOnUiThread {
            if (!isExitingTotal && !isFinishing && !isDestroyed) {
                refreshUi()
            }
        }
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (!isExitingTotal) {
            meshService?.triggerProbeNow()
            refreshUi()
        }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (isExitingTotal) return
            val svc = (binder as MeshForegroundService.LocalBinder).getService()
            meshService = svc
            isBound = true
            svc.addListener(uiListener)
            svc.triggerProbeNow()
            refreshUi()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            meshService?.removeListener(uiListener)
            meshService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        UiInsets.applySystemBarPadding(findViewById(R.id.rootMain))
        tvMyIdentity = findViewById(R.id.tvMyIdentity)
        tvStatusMesh = findViewById(R.id.tvStatusMesh)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        tvIsolationBanner = findViewById(R.id.tvIsolationBanner)

        adapter = PeerAdapter { peer ->
            startActivity(Intent(this, ChatActivity::class.java).apply { putExtra("peer_id", peer.nodeId) })
        }
        findViewById<RecyclerView>(R.id.rvPeers).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
        }
        findViewById<Button>(R.id.btnSosGlobal).setOnClickListener { showSosDialog() }
        findViewById<Button>(R.id.btnPairQr).setOnClickListener { startActivity(Intent(this, QrPairActivity::class.java)) }
        findViewById<Button>(R.id.btnBtPair).setOnClickListener { showBtHandshakeDialog() }
        findViewById<Button>(R.id.btnWifiDirect).setOnClickListener { showWifiDirectDialog() }
        findViewById<Button>(R.id.btnDiagnostics).setOnClickListener { startActivity(Intent(this, DiagnosticsActivity::class.java)) }
        findViewById<Button>(R.id.btnAbout).setOnClickListener { startActivity(Intent(this, AboutActivity::class.java)) }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                showExitDialog()
            }
        })

        requestNeededPermissions()
        ContextCompat.startForegroundService(this, Intent(this, MeshForegroundService::class.java))
    }

    override fun onStart() {
        super.onStart()
        if (isExitingTotal) return
        if (!isBound) {
            bindService(Intent(this, MeshForegroundService::class.java), conn, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isExitingTotal) refreshUi()
    }

    override fun onStop() {
        super.onStop()
        if (isBound) {
            meshService?.removeListener(uiListener)
            runCatching { unbindService(conn) }
            meshService = null
            isBound = false
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    private fun refreshUi() {
        val svc = meshService ?: return
        val id = svc.db.getOrCreateIdentity()
        tvMyIdentity.text = "${id.displayName} • ${id.nodeId}"

        val iso = svc.isolationDetector.status
        val isP2pOnly = svc.isolationDetector.isP2pOnly
        val isHotspotOnly = svc.isolationDetector.apIp.isNotBlank() && svc.isolationDetector.lanIp.isBlank()
        val isoLabel = when {
            isP2pOnly -> "Wi-Fi Direct"
            isHotspotOnly -> "Hotspot"
            iso == IsolationStatus.LAN_OPEN -> "LAN Terbuka"
            iso == IsolationStatus.LIKELY_ISOLATED -> "TERISOLASI"
            iso == IsolationStatus.NO_WIFI -> "Tanpa Wi-Fi"
            else -> "Memindai"
        }
        val ipDisplay = svc.isolationDetector.localIp
            .ifBlank { svc.isolationDetector.p2pIp }
            .ifBlank { svc.isolationDetector.apIp }
            .ifBlank { svc.isolationDetector.lanIp }
            .ifBlank { "-" }

        val peers = svc.db.getAllPeers()
        val active = peers.count { System.currentTimeMillis() - it.lastSeenMs < 120_000L }
        tvStatusMesh.text = "Node aktif sekitar: $active • IP: $ipDisplay • ${svc.ble.statusText}"
        tvStatusDetail.text = "Baterai: ${svc.policy.lastBatteryPercent}%${if (svc.policy.lastIsCharging) " ⚡" else ""} | Cache: ${svc.policy.formatBytes(svc.db.getRelayTotalBytes())} / ${svc.policy.getPolicyLabel()} | Wi-Fi: $isoLabel"
        tvIsolationBanner.visibility = if (iso == IsolationStatus.LIKELY_ISOLATED && !isP2pOnly && !isHotspotOnly) View.VISIBLE else View.GONE

        val display = mutableListOf(
            PeerInfo(MeshConst.SOS_PEER_ID, "Kanal Darurat SOS Komunal", "", "-", "", 0, "SOS", System.currentTimeMillis(), true)
        )
        display.addAll(peers)
        adapter.submit(display) { pid -> svc.db.getLastMessagePreview(pid) }
    }

    private fun showExitDialog() {
        val options = arrayOf(
            "Minimize (tetap jalan di belakang layar)",
            "Exit Total & Bersihkan Cache"
        )
        AlertDialog.Builder(this)
            .setTitle("Keluar dari GrandChatOffline?")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> moveTaskToBack(true)
                    1 -> performExitTotalAndClearCache()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun performExitTotalAndClearCache() {
        isExitingTotal = true
        val svc = meshService
        if (svc != null) {
            svc.removeListener(uiListener)
            runCatching { svc.exitTotalAndClearCache() }
        } else {
            runCatching { stopService(Intent(this, MeshForegroundService::class.java)) }
            runCatching { deleteChildren(cacheDir) }
            runCatching { deleteChildren(externalCacheDir) }
            runCatching {
                (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancelAll()
            }
        }
        if (isBound) {
            runCatching { unbindService(conn) }
            isBound = false
        }
        meshService = null
        Toast.makeText(this, "Layanan dihentikan & cache dibersihkan.", Toast.LENGTH_SHORT).show()
        runCatching { finishAffinity() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            runCatching { finishAndRemoveTask() }
        }
    }

    private fun deleteChildren(dir: File?) {
        if (dir == null || !dir.exists()) return
        val items = dir.listFiles() ?: return
        for (f in items) {
            runCatching { f.deleteRecursively() }
        }
    }

    private fun showSosDialog() {
        val svc = meshService ?: return
        val input = EditText(this).apply { hint = "Deskripsi singkat darurat (opsional)" }
        AlertDialog.Builder(this).setTitle("Kirim Sinyal Darurat SOS")
            .setMessage("Disiarkan ke seluruh node sekitar dengan prioritas tertinggi (TTL 10 hop) dan koordinat GPS terakhir jika tersedia.")
            .setView(input).setPositiveButton("SIARKAN SOS") { _, _ ->
                val loc = LocationHelper.getBestLastKnownLocation(this)
                svc.router.sendSos(this, input.text.toString(), loc?.latitude, loc?.longitude, loc?.accuracy) { msg ->
                    runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show(); refreshUi() }
                }
            }.setNegativeButton("Batal", null).show()
    }

    @SuppressLint("MissingPermission")
    private fun showBtHandshakeDialog() {
        val svc = meshService ?: return
        val bonded = svc.getBondedBtDevices()
        if (bonded.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Bluetooth Handshake")
                .setMessage("Belum ada perangkat yang dipasangkan di Pengaturan Bluetooth HP. Pasangkan sekali atau gunakan QR Pair.")
                .setPositiveButton("Buka QR Pair") { _, _ -> startActivity(Intent(this, QrPairActivity::class.java)) }
                .setNegativeButton("Tutup", null).show()
            return
        }
        AlertDialog.Builder(this).setTitle("Pilih Perangkat BT untuk Handshake")
            .setItems(bonded.map { "${it.name ?: "Perangkat"} (${it.address})" }.toTypedArray()) { _, idx ->
                val dev = bonded[idx]
                Toast.makeText(this, "Menghubungi ${dev.name ?: dev.address}...", Toast.LENGTH_SHORT).show()
                svc.btHandshake.sendHandshakeTo(dev) { _, msg ->
                    runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show(); refreshUi() }
                }
            }.setNegativeButton("Batal", null).show()
    }

    private fun showWifiDirectDialog() {
        val svc = meshService ?: return
        AlertDialog.Builder(this).setTitle("Wi-Fi Direct (${svc.wifiDirect.statusText})")
            .setItems(
                arrayOf(
                    "Buat Grup Host (Group Owner)",
                    "Reset & Buat Ulang Grup Host",
                    "Pindai Peer Wi-Fi Direct",
                    "Buka QR Pair (Paling Stabil)"
                )
            ) { _, w ->
                when (w) {
                    0 -> svc.wifiDirect.startGroupHost()
                    1 -> svc.wifiDirect.resetGroupAndHost()
                    2 -> svc.wifiDirect.discoverPeers()
                    3 -> startActivity(Intent(this, QrPairActivity::class.java))
                }
                refreshUi()
            }.setNegativeButton("Tutup", null).show()
    }

    private class PeerAdapter(private val onClick: (PeerInfo) -> Unit) : RecyclerView.Adapter<PeerAdapter.VH>() {
        private var items: List<PeerInfo> = emptyList()
        private var previewFn: (String) -> String = { "Belum ada pesan" }
        fun submit(list: List<PeerInfo>, getPreview: (String) -> String) {
            items = list
            previewFn = getPreview
            notifyDataSetChanged()
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvName: TextView = v.findViewById(R.id.tvPeerName)
            val tvTransport: TextView = v.findViewById(R.id.tvPeerTransport)
            val tvSub: TextView = v.findViewById(R.id.tvPeerSub)
        }

        override fun onCreateViewHolder(p: ViewGroup, vt: Int): VH =
            VH(LayoutInflater.from(p.context).inflate(R.layout.item_peer, p, false))

        override fun onBindViewHolder(h: VH, pos: Int) {
            val p = items[pos]
            h.tvName.text = "${p.displayName}${if (p.verified && p.nodeId != MeshConst.SOS_PEER_ID) " ✓" else ""}"
            h.tvTransport.text = p.lastTransport
            val prev = previewFn(p.nodeId)
            h.tvSub.text = if (p.nodeId == MeshConst.SOS_PEER_ID) {
                prev
            } else {
                val ipTag = if (p.lastIp.isNotBlank()) " • ${p.lastIp}" else ""
                "${p.nodeId}$ipTag • $prev"
            }
            h.itemView.setOnClickListener { onClick(p) }
        }

        override fun getItemCount(): Int = items.size
    }
}
