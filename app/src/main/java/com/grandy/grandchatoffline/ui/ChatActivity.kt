package com.grandy.grandchatoffline.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.grandy.grandchatoffline.R
import com.grandy.grandchatoffline.model.*
import com.grandy.grandchatoffline.service.MeshForegroundService
import com.grandy.grandchatoffline.util.AppShareHelper
import com.grandy.grandchatoffline.util.LocationHelper
import com.grandy.grandchatoffline.util.UiInsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatActivity : AppCompatActivity() {
    private var meshService: MeshForegroundService? = null
    private var isBound = false
    private lateinit var peerId: String
    private var isSosChannel = false
    private lateinit var tvTitle: TextView
    private lateinit var tvSub: TextView
    private lateinit var etMessage: EditText
    private lateinit var rvMessages: RecyclerView
    private lateinit var adapter: MessageAdapter

    private val uiListener: () -> Unit = { runOnUiThread { refreshChat() } }
    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? -> if (uri != null) sendSelectedFile(uri) }
    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val svc = (binder as MeshForegroundService.LocalBinder).getService()
            meshService = svc; isBound = true; svc.addListener(uiListener); refreshChat()
        }
        override fun onServiceDisconnected(name: ComponentName) {
            meshService?.removeListener(uiListener); meshService = null; isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)
        UiInsets.applySystemBarPadding(findViewById(R.id.rootChat))
        peerId = intent.getStringExtra("peer_id") ?: MeshConst.SOS_PEER_ID
        isSosChannel = (peerId == MeshConst.SOS_PEER_ID)
        tvTitle = findViewById(R.id.tvChatTitle); tvSub = findViewById(R.id.tvChatSub)
        etMessage = findViewById(R.id.etMessage); rvMessages = findViewById(R.id.rvMessages)
        adapter = MessageAdapter { msg -> showMessageDetail(msg) }
        rvMessages.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }; rvMessages.adapter = adapter

        findViewById<Button>(R.id.btnBackChat).setOnClickListener { finish() }
        val btnVerify = findViewById<Button>(R.id.btnVerifyKey)
        val btnGps = findViewById<Button>(R.id.btnSendGps)
        val btnFile = findViewById<Button>(R.id.btnSendFile)
        val btnSos = findViewById<Button>(R.id.btnSendSos)
        if (isSosChannel) { btnVerify.visibility = View.GONE; btnGps.isEnabled = false; btnFile.isEnabled = false; etMessage.hint = "Tulis pesan darurat SOS..." }
        btnVerify.setOnClickListener { showVerifyDialog() }
        findViewById<Button>(R.id.btnSendText).setOnClickListener { handleSendTextOrSos() }
        btnGps.setOnClickListener { handleSendGps() }
        btnFile.setOnClickListener { filePicker.launch(arrayOf("*/*")) }
        btnSos.setOnClickListener { showSosDialog() }
    }

    override fun onStart() { super.onStart(); bindService(Intent(this, MeshForegroundService::class.java), conn, Context.BIND_AUTO_CREATE) }
    override fun onStop() { super.onStop(); if (isBound) { meshService?.removeListener(uiListener); runCatching { unbindService(conn) }; isBound = false } }
    private fun getCurrentPeer(): PeerInfo? = meshService?.db?.getPeer(peerId)

    private fun refreshChat() {
        val svc = meshService ?: return
        if (isSosChannel) { tvTitle.text = "Kanal Darurat SOS"; tvSub.text = "Broadcast Komunal • Prioritas Tertinggi (TTL 10)" }
        else {
            val peer = getCurrentPeer()
            tvTitle.text = (peer?.displayName ?: peerId) + if (peer?.verified == true) " ✓" else ""
            tvSub.text = "E2EE • " + if (!peer?.lastIp.isNullOrBlank()) "${peer?.lastIp} (${peer?.lastTransport})" else "Offline / Menunggu Relay"
        }
        val msgs = svc.db.getMessagesForPeer(peerId)
        adapter.submit(msgs)
        if (msgs.isNotEmpty()) rvMessages.scrollToPosition(msgs.size - 1)
    }

    private fun handleSendTextOrSos() {
        val svc = meshService ?: return
        val txt = etMessage.text.toString().trim(); if (txt.isEmpty()) return
        if (isSosChannel) {
            val loc = LocationHelper.getBestLastKnownLocation(this)
            svc.router.sendSos(this, txt, loc?.latitude, loc?.longitude, loc?.accuracy) { msg ->
                runOnUiThread { etMessage.setText(""); Toast.makeText(this, msg, Toast.LENGTH_LONG).show(); refreshChat() }
            }; return
        }
        val peer = getCurrentPeer()
        if (peer == null || peer.pubKeyB64.isBlank()) { Toast.makeText(this, "Kunci publik node belum dikenal. Lakukan QR/BT Pair terlebih dahulu.", Toast.LENGTH_LONG).show(); return }
        etMessage.setText(""); svc.router.sendText(peer, txt) { runOnUiThread { refreshChat() } }
    }

    private fun handleSendGps() {
        val svc = meshService ?: return
        val peer = getCurrentPeer()
        if (peer == null || peer.pubKeyB64.isBlank()) { Toast.makeText(this, "Kunci publik node belum dikenal.", Toast.LENGTH_SHORT).show(); return }
        val loc = LocationHelper.getBestLastKnownLocation(this)
        if (loc != null) {
            svc.router.sendGps(peer, loc.latitude, loc.longitude, loc.accuracy, "Lokasi saat ini") {
                runOnUiThread { Toast.makeText(this, "Koordinat GPS dikirim", Toast.LENGTH_SHORT).show(); refreshChat() }
            }
        } else {
            val etManual = EditText(this).apply { hint = "Contoh: -8.1724, 113.7003" }
            AlertDialog.Builder(this).setTitle("GPS Belum Terkunci").setMessage("Aktifkan GPS HP atau masukkan koordinat manual (lat, lng):")
                .setView(etManual).setPositiveButton("Kirim Manual") { _, _ ->
                    val parts = etManual.text.toString().split(",")
                    val lat = parts.getOrNull(0)?.trim()?.toDoubleOrNull(); val lng = parts.getOrNull(1)?.trim()?.toDoubleOrNull()
                    if (lat == null || lng == null) { Toast.makeText(this, "Format koordinat tidak valid.", Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                    svc.router.sendGps(peer, lat, lng, 0f, "Koordinat manual") { runOnUiThread { refreshChat() } }
                }.setNegativeButton("Batal", null).show()
        }
    }

    private fun sendSelectedFile(uri: Uri) {
        val svc = meshService ?: return
        val peer = getCurrentPeer()
        if (peer == null || peer.pubKeyB64.isBlank()) { Toast.makeText(this, "Kunci publik node belum dikenal.", Toast.LENGTH_SHORT).show(); return }
        Toast.makeText(this, "Membaca file...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val fileName = resolveFileName(uri)
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                runOnUiThread {
                    if (bytes == null) { Toast.makeText(this, "Gagal membaca file.", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                    if (bytes.size > MeshConst.MAX_DIRECT_FILE_BYTES) { Toast.makeText(this, "Maksimal file langsung 25 MB.", Toast.LENGTH_LONG).show(); return@runOnUiThread }
                    if (bytes.size > MeshConst.MAX_RELAY_FILE_BYTES) {
                        AlertDialog.Builder(this).setTitle("File > 1 MB (${svc.policy.formatBytes(bytes.size.toLong())})")
                            .setMessage("File di atas 1 MB hanya dikirim lewat jalur langsung (0 node perantara) dan tidak dititipkan ke cache relay HP lain.")
                            .setPositiveButton("Kirim Langsung") { _, _ -> svc.router.sendFile(peer, fileName, bytes) { r -> runOnUiThread { Toast.makeText(this, r, Toast.LENGTH_LONG).show(); refreshChat() } } }
                            .setNegativeButton("Batal", null).show()
                    } else svc.router.sendFile(peer, fileName, bytes) { r -> runOnUiThread { Toast.makeText(this, r, Toast.LENGTH_LONG).show(); refreshChat() } }
                }
            } catch (_: OutOfMemoryError) { runOnUiThread { Toast.makeText(this, "Memori HP tidak cukup untuk membaca file sebesar ini.", Toast.LENGTH_LONG).show() } }
            catch (e: Exception) { runOnUiThread { Toast.makeText(this, "Error file: ${e.message}", Toast.LENGTH_LONG).show() } }
        }.start()
    }

    private fun resolveFileName(uri: Uri): String {
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        return "lampiran_${System.currentTimeMillis()}.bin"
    }

    private fun showSosDialog() {
        val svc = meshService ?: return
        val input = EditText(this).apply { hint = "Pesan darurat singkat" }
        AlertDialog.Builder(this).setTitle("Siarkan SOS ke Semua Node").setView(input)
            .setPositiveButton("SIARKAN") { _, _ ->
                val loc = LocationHelper.getBestLastKnownLocation(this)
                svc.router.sendSos(this, input.text.toString(), loc?.latitude, loc?.longitude, loc?.accuracy) { msg ->
                    runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show(); refreshChat() }
                }
            }.setNegativeButton("Batal", null).show()
    }

    private fun showVerifyDialog() {
        val svc = meshService ?: return; val peer = getCurrentPeer() ?: return
        AlertDialog.Builder(this).setTitle("Verifikasi Safety Number")
            .setMessage("Cocokkan angka berikut dengan layar HP ${peer.displayName}:\n\n${peer.safetyNumber}\n\nStatus: ${if (peer.verified) "Terverifikasi" else "Belum diverifikasi"}")
            .setPositiveButton("Tandai Terverifikasi") { _, _ -> svc.db.setPeerVerified(peer.nodeId, true); refreshChat() }
            .setNegativeButton("Tutup", null).show()
    }

    private fun showMessageDetail(msg: ChatMessage) {
        val svc = meshService ?: return
        val routeLabel = if (msg.hopCount == 0) "Langsung (0 node perantara)" else "Via ${msg.hopCount} node"
        val info = buildString {
            append("Tipe: ${msg.msgType.name}\nStatus: ${msg.status.name}\nRute: $routeLabel\nJejak node: ${msg.routePath}\n")
            if (msg.lat != null && msg.lng != null) append("Koordinat: ${msg.lat}, ${msg.lng} (akurasi ±${msg.accuracyM ?: 0f} m)\n")
            if (msg.fileName != null) append("File: ${msg.fileName} (${svc.policy.formatBytes(msg.fileSize)})\n")
            append("ID: ${msg.msgId.take(16)}...")
        }
        val b = AlertDialog.Builder(this).setTitle("Detail Paket Mesh").setMessage(info).setNegativeButton("Tutup", null)
        val fp = msg.filePath
        if (msg.msgType == PacketType.FILE && !fp.isNullOrBlank()) b.setPositiveButton("Buka File") { _, _ -> AppShareHelper.openReceivedFile(this, fp) }
        else if (msg.lat != null && msg.lng != null) b.setPositiveButton("Salin Koordinat") { _, _ ->
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("GPS", "${msg.lat}, ${msg.lng}"))
            Toast.makeText(this, "Koordinat disalin", Toast.LENGTH_SHORT).show()
        }
        b.show()
    }

    private class MessageAdapter(private val onClick: (ChatMessage) -> Unit) : RecyclerView.Adapter<MessageAdapter.VH>() {
        private var items: List<ChatMessage> = emptyList()
        private val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        fun submit(list: List<ChatMessage>) { items = list; notifyDataSetChanged() }
        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val bubble: LinearLayout = v.findViewById(R.id.msgBubble)
            val tvTag: TextView = v.findViewById(R.id.tvMsgTag)
            val tvBody: TextView = v.findViewById(R.id.tvMsgBody)
            val tvMeta: TextView = v.findViewById(R.id.tvMsgMeta)
        }
        override fun onCreateViewHolder(p: ViewGroup, vt: Int): VH = VH(LayoutInflater.from(p.context).inflate(R.layout.item_message, p, false))
        override fun onBindViewHolder(h: VH, pos: Int) {
            val m = items[pos]
            (h.bubble.layoutParams as LinearLayout.LayoutParams).also { it.gravity = if (m.direction == 1) Gravity.END else Gravity.START; h.bubble.layoutParams = it }
            h.bubble.setBackgroundResource(when { m.msgType == PacketType.SOS -> R.drawable.bg_bubble_sos; m.direction == 1 -> R.drawable.bg_bubble_out; else -> R.drawable.bg_bubble_in })
            h.tvTag.text = m.msgType.name
            h.tvBody.text = when (m.msgType) {
                PacketType.GPS -> "${m.bodyText}\nLat: ${m.lat}\nLng: ${m.lng}"
                PacketType.SOS -> if (m.lat != null && m.lng != null) "${m.bodyText}\nGPS: ${m.lat}, ${m.lng}" else m.bodyText
                else -> m.bodyText
            }
            val hop = when (m.status) { DeliveryStatus.DELIVERED -> if (m.hopCount == 0) "Langsung (0 node)" else "Via ${m.hopCount} node"; DeliveryStatus.RELAYED -> "Dititipkan relay"; DeliveryStatus.QUEUED -> "Antre menunggu node"; DeliveryStatus.EXPIRED -> "Kedaluwarsa" }
            h.tvMeta.text = "${fmt.format(Date(m.createdAtMs))} • $hop"
            h.bubble.setOnClickListener { onClick(m) }
        }
        override fun getItemCount(): Int = items.size
    }
}
