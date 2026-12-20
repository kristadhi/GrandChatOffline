package com.grandy.grandchatoffline.ui

import android.Manifest
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.grandy.grandchatoffline.R
import com.grandy.grandchatoffline.model.IsolationStatus
import com.grandy.grandchatoffline.service.MeshForegroundService
import com.grandy.grandchatoffline.util.AppShareHelper
import com.grandy.grandchatoffline.util.Prefs
import com.grandy.grandchatoffline.util.UiInsets

class DiagnosticsActivity : AppCompatActivity() {
    private var meshService: MeshForegroundService? = null
    private var isBound = false
    private lateinit var tvReport: TextView
    private lateinit var tvWifiList: TextView
    private lateinit var cbAnchorLimit: CheckBox

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            meshService = (binder as MeshForegroundService.LocalBinder).getService()
            isBound = true
            refreshReport()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            meshService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics)
        UiInsets.applySystemBarPadding(findViewById(R.id.rootDiag))
        tvReport = findViewById(R.id.tvDiagReport)
        tvWifiList = findViewById(R.id.tvWifiList)
        cbAnchorLimit = findViewById<CheckBox>(R.id.cbAnchorLimit).apply {
            isChecked = Prefs.isAnchorAtSystemLimit(this@DiagnosticsActivity)
        }
        cbAnchorLimit.setOnCheckedChangeListener { _, checked ->
            Prefs.setAnchorAtSystemLimit(this, checked)
            meshService?.let {
                it.policy.enforceFifo(it.db)
                refreshReport()
            }
        }
        findViewById<Button>(R.id.btnRunProbe).setOnClickListener {
            meshService?.triggerProbeNow()
            tvReport.postDelayed({ refreshReport() }, 1200)
        }
        findViewById<Button>(R.id.btnBatteryBypass).setOnClickListener { requestBatteryBypass() }
        findViewById<Button>(R.id.btnPruneNow).setOnClickListener {
            val svc = meshService ?: return@setOnClickListener
            Toast.makeText(
                this,
                "Pembersihan FIFO selesai (${svc.policy.enforceFifo(svc.db)} paket dihapus).",
                Toast.LENGTH_SHORT
            ).show()
            refreshReport()
        }
        val etSsid = findViewById<EditText>(R.id.etWifiSsid)
        val etUser = findViewById<EditText>(R.id.etWifiUser)
        val etPass = findViewById<EditText>(R.id.etWifiPass)
        findViewById<Button>(R.id.btnSaveConnectWifi).setOnClickListener {
            val svc = meshService ?: return@setOnClickListener
            val ssid = etSsid.text.toString().trim()
            if (ssid.isEmpty()) {
                Toast.makeText(this, "Isi SSID terlebih dahulu.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val user = etUser.text.toString().trim()
            val pass = etPass.text.toString()
            svc.db.saveWifiProfile(ssid, user, pass)
            Toast.makeText(
                this,
                svc.wifiConnector.connectOrSuggest(ssid, user, pass),
                Toast.LENGTH_LONG
            ).show()
            etPass.setText("")
            refreshReport()
        }
        findViewById<Button>(R.id.btnShareApk).setOnClickListener { AppShareHelper.shareOwnApk(this) }
        findViewById<Button>(R.id.btnEditName).setOnClickListener { showEditNameDialog() }
        findViewById<Button>(R.id.btnBackDiag).setOnClickListener { finish() }
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, MeshForegroundService::class.java), conn, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (isBound) {
            runCatching { unbindService(conn) }
            isBound = false
        }
    }

    private fun granted(p: String): String =
        if (ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED) "OK" else "BELUM"

    private fun refreshReport() {
        val svc = meshService ?: return
        val ignoring = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isIgnoringBatteryOptimizations(packageName) == true
        } else true
        val iso = when (svc.isolationDetector.status) {
            IsolationStatus.LAN_OPEN -> "Terbuka (LAN chat lancar)"
            IsolationStatus.LIKELY_ISOLATED -> "TERISOLASI (gunakan Wi-Fi Direct / BLE)"
            IsolationStatus.NO_WIFI -> "Tidak terhubung ke Wi-Fi"
            IsolationStatus.UNKNOWN -> "Belum terdeteksi peer LAN / uji ulang"
        }
        val nearby = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            granted(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else "N/A (pakai Lokasi)"
        val bt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "${granted(Manifest.permission.BLUETOOTH_SCAN)}/${granted(Manifest.permission.BLUETOOTH_CONNECT)}"
        } else "N/A (API <31)"
        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            granted(Manifest.permission.POST_NOTIFICATIONS)
        } else "OK"
        tvReport.text = buildString {
            append("Perangkat: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})\n")
            append("IP Lokal: ${svc.isolationDetector.localIp.ifBlank { "-" }} | Gateway: ${svc.isolationDetector.gatewayIp.ifBlank { "-" }}\n")
            append("Status Isolasi Wi-Fi: $iso\nMulticastLock: ${if (svc.isMulticastHeld()) "Aktif" else "Nonaktif"}\n")
            append("Wi-Fi Direct: ${svc.wifiDirect.statusText}\nBLE: ${svc.ble.statusText} (terakhir lihat: ${svc.lastBleSighting})\n")
            append("Baterai: ${svc.policy.lastBatteryPercent}% (${if (svc.policy.lastIsCharging) "Dicharge" else "Baterai"})\n")
            append("Cache Relay FIFO: ${svc.policy.formatBytes(svc.db.getRelayTotalBytes())} / ${svc.policy.getPolicyLabel()} (${svc.db.getRelayCount()} paket)\n")
            append("Izin Lokasi: ${granted(Manifest.permission.ACCESS_FINE_LOCATION)} | Kamera: ${granted(Manifest.permission.CAMERA)}\n")
            append("Izin Nearby Wi-Fi: $nearby | BT: $bt | Notif: $notif\nBebas Optimasi Baterai: ${if (ignoring) "YA" else "TIDAK (disarankan aktifkan)"}\n\n")
            append("Tips Huawei EMUI: aktifkan Protected Apps / App Launch Manual.\nTips Samsung One UI: atur Baterai aplikasi ke Tanpa Pembatasan (Unrestricted).")
        }
        val profs = svc.db.getWifiProfiles()
        tvWifiList.text = if (profs.isEmpty()) {
            "Belum ada profil Wi-Fi tersimpan."
        } else {
            profs.joinToString("\n") { p ->
                "• ${p.ssid} [${p.securityType}]${if (p.username.isNotBlank()) " (${p.username})" else ""}"
            }
        }
    }

    private fun requestBatteryBypass() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                })
            }
        } catch (_: Exception) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun showEditNameDialog() {
        val svc = meshService ?: return
        val input = EditText(this).apply { setText(svc.db.getOrCreateIdentity().displayName) }
        AlertDialog.Builder(this)
            .setTitle("Ubah Nama Node Saya")
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                input.text.toString().trim().takeIf { it.isNotEmpty() }?.let {
                    svc.db.updateDisplayName(it)
                    Toast.makeText(this, "Nama node diperbarui ke $it", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }
}
