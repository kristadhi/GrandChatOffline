package com.grandy.grandchatoffline.ui

import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.grandy.grandchatoffline.R
import com.grandy.grandchatoffline.crypto.CryptoManager
import com.grandy.grandchatoffline.db.MeshDbHelper
import com.grandy.grandchatoffline.mesh.BatteryCachePolicyManager
import com.grandy.grandchatoffline.util.UiInsets
import org.json.JSONArray
import java.nio.charset.StandardCharsets

class AboutActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)
        UiInsets.applySystemBarPadding(findViewById(R.id.rootAbout))
        val tvStats = findViewById<TextView>(R.id.tvNodeStats)
        val tvContributors = findViewById<TextView>(R.id.tvContributors)
        val db = MeshDbHelper(applicationContext, CryptoManager())
        try {
            val policy = BatteryCachePolicyManager(applicationContext)
            val id = db.getOrCreateIdentity()
            tvStats.text = buildString {
                append("Identitas Node Saya\n• Nama: ${id.displayName}\n• ID: ${id.nodeId}\n\n")
                append("Statistik Jembatan Komunal\n")
                append("• Paket komunal ikut diteruskan: ${db.getStat("relayed_count")} paket\n")
                append("• Rekor lompatan terjauh: ${db.getStat("max_hop")} node (hop)\n")
                append("• Isi antrean cache saat ini: ${db.getRelayCount()} paket (${policy.formatBytes(db.getRelayTotalBytes())})")
            }
        } finally { db.close() }
        tvContributors.text = loadContributorsOffline()
        findViewById<Button>(R.id.btnBackAbout).setOnClickListener { finish() }
    }

    private fun loadContributorsOffline(): String {
        return try {
            val arr = JSONArray(assets.open("contributors.json").use { String(it.readBytes(), StandardCharsets.UTF_8) })
            buildString {
                append("Daftar Pengembang (Tersedia Offline)\n\n")
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    append("${i + 1}. ${o.optString("name", "-")} — ${o.optString("role", "Pengembang Komunal")}\n")
                }
                append("\nHak cipta awal © 2026 Eko Grandy Kristadhi.\nSumber terbuka berlisensi GNU GPL-3.0.")
            }
        } catch (_: Exception) {
            "Daftar Pengembang\n\n1. Eko Grandy Kristadhi — Pengembang Awal (Founder)\n\nSumber terbuka berlisensi GNU GPL-3.0."
        }
    }
}
