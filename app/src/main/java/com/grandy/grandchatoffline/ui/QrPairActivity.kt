package com.grandy.grandchatoffline.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.BarcodeFormat
import com.grandy.grandchatoffline.R
import com.grandy.grandchatoffline.service.MeshForegroundService
import com.grandy.grandchatoffline.util.UiInsets
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class QrPairActivity : AppCompatActivity() {
    private var meshService: MeshForegroundService? = null
    private var isBound = false
    private lateinit var tvInfo: TextView
    private lateinit var ivQr: ImageView

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val data = result.contents
        if (data.isNullOrBlank()) { Toast.makeText(this, "Pemindaian dibatalkan.", Toast.LENGTH_SHORT).show(); return@registerForActivityResult }
        val msg = meshService?.handlePairJson(data, "QR") ?: "Layanan belum siap."
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        if (msg.startsWith("Berhasil")) finish()
    }
    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            meshService = (binder as MeshForegroundService.LocalBinder).getService(); isBound = true; renderMyQr()
        }
        override fun onServiceDisconnected(name: ComponentName) { meshService = null; isBound = false }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_qr_pair)
        UiInsets.applySystemBarPadding(findViewById(R.id.rootQr))
        tvInfo = findViewById(R.id.tvQrInfo); ivQr = findViewById(R.id.ivMyQr)
        findViewById<Button>(R.id.btnRefreshQr).setOnClickListener {
            val svc = meshService ?: return@setOnClickListener
            Thread { svc.isolationDetector.refreshNetworkInfo(); runOnUiThread { renderMyQr(); Toast.makeText(this, "QR diperbarui", Toast.LENGTH_SHORT).show() } }.start()
        }
        findViewById<Button>(R.id.btnScanQr).setOnClickListener {
            scanLauncher.launch(ScanOptions().apply { setDesiredBarcodeFormats(ScanOptions.QR_CODE); setPrompt("Arahkan kamera ke QR GrandChatOffline teman"); setBeepEnabled(false); setOrientationLocked(false) })
        }
        findViewById<Button>(R.id.btnBackQr).setOnClickListener { finish() }
    }

    override fun onStart() { super.onStart(); bindService(Intent(this, MeshForegroundService::class.java), conn, Context.BIND_AUTO_CREATE) }
    override fun onStop() { super.onStop(); if (isBound) { runCatching { unbindService(conn) }; isBound = false } }

    private fun renderMyQr() {
        val svc = meshService ?: return; val id = svc.db.getOrCreateIdentity()
        tvInfo.text = "Node: ${id.displayName} (${id.nodeId})\nIP LAN: ${svc.isolationDetector.localIp.ifBlank { "Belum ada IP LAN" }}\nWi-Fi Direct GO: ${svc.wifiDirect.groupSsid.ifBlank { "Tidak aktif" }}"
        try { ivQr.setImageBitmap(BarcodeEncoder().encodeBitmap(svc.buildPairingJson(), BarcodeFormat.QR_CODE, 600, 600)) }
        catch (e: Exception) { Toast.makeText(this, "Gagal membuat QR: ${e.message}", Toast.LENGTH_LONG).show() }
    }
}
