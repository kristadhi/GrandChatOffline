package com.grandy.grandchatoffline.wifi

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiEnterpriseConfig
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build

class WifiConnector(private val ctx: Context) {
    private var peerCallback: ConnectivityManager.NetworkCallback? = null

    fun connectOrSuggest(ssid: String, username: String, password: String): String {
        val s = ssid.trim()
        if (s.isEmpty()) return "SSID tidak boleh kosong."
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return "Layanan Wi-Fi tidak tersedia."
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val b = WifiNetworkSuggestion.Builder().setSsid(s)
                if (username.isNotBlank()) {
                    b.setWpa2EnterpriseConfig(WifiEnterpriseConfig().apply {
                        identity = username.trim(); this.password = password
                        eapMethod = WifiEnterpriseConfig.Eap.PEAP; phase2Method = WifiEnterpriseConfig.Phase2.MSCHAPV2
                    })
                } else if (password.isNotBlank()) b.setWpa2Passphrase(password)
                val res = wm.addNetworkSuggestions(listOf(b.build()))
                if (res == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) "Profil '$s' didaftarkan ke sistem Android 10+ (otomatis diprioritaskan)."
                else "Status registrasi suggestion: kode $res (cek izin lokasi/Wi-Fi)."
            } catch (e: Exception) { "Gagal mendaftarkan suggestion: ${e.message}" }
        } else connectLegacy(wm, s, username, password)
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun connectLegacy(wm: WifiManager, ssid: String, username: String, password: String): String {
        return try {
            val cfg = WifiConfiguration().apply {
                SSID = "\"$ssid\""
                when {
                    username.isNotBlank() -> {
                        allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_EAP)
                        enterpriseConfig.apply { identity = username.trim(); this.password = password; eapMethod = WifiEnterpriseConfig.Eap.PEAP; phase2Method = WifiEnterpriseConfig.Phase2.MSCHAPV2 }
                    }
                    password.isNotBlank() -> preSharedKey = "\"$password\""
                    else -> allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                }
            }
            val netId = wm.addNetwork(cfg)
            if (netId == -1) return "Gagal menambah jaringan '$ssid' di Android lama."
            wm.disconnect(); wm.enableNetwork(netId, true); wm.reconnect()
            "Menghubungkan ke '$ssid' (Android 7–9)..."
        } catch (e: Exception) { "Error koneksi Wi-Fi lama: ${e.message}" }
    }

    fun requestPeerWifi(ssid: String, passphrase: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.let { connectLegacy(it, ssid, "", passphrase) }
            return
        }
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            peerCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
            val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(passphrase).build()
            val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).setNetworkSpecifier(spec).build()
            val cb = object : ConnectivityManager.NetworkCallback() {}
            peerCallback = cb
            cm.requestNetwork(req, cb)
        } catch (_: Exception) {}
    }
}
