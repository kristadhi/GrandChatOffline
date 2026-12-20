# GrandChatOffline

Aplikasi chat mesh komunal Android **100% offline** (tanpa kuota/server pusat) untuk **Android 7.0 (API 24) – Android 16**.

## Fitur Utama v1.0
- **Hybrid Multi-Transport:** Wi-Fi LAN / Router offline (TCP + UDP Broadcast), Wi-Fi Direct (P2P tanpa router), *Store-and-Forward* multi-hop ala LoRa, serta BLE Beacon & Bluetooth Classic SPP untuk *handshake* awal.
- **4 Muatan Inti:** `TEXT`, `SOS` (prioritas tertinggi + TTL panjang), `GPS` (tanpa Google Play Services), dan `FILE` (langsung maks 25 MB, relay multi-hop maks 1 MB).
- **Adaptive FIFO Cache Berdasarkan Baterai:**
  - Baterai kurang dari 20% (tidak dicharge): **0 MB** *(relay dijeda)*
  - Baterai 20% – 49%: **5 MB** FIFO
  - Baterai 50% – 99%: **10 MB** FIFO
  - Baterai 100% & dicharge *(atau opsi Anchor 80%+)*: **50 MB** FIFO
  - Data chat pribadi terpisah dan **tidak pernah** terhapus oleh FIFO.
- **Zero-Trust & Wi-Fi Publik:** E2EE (ECDH secp256r1 + AES-256-GCM), *Safety Number*, *rotating routing token*, *rate limit*, *mini Proof-of-Work* anti-spam, serta deteksi **AP/Client Isolation** otomatis.
- **Wi-Fi Vault:** Menyimpan kredensial Wi-Fi WPA2-PSK / Enterprise terenkripsi (API 24–28 via `WifiManager`, API 29+ via `WifiNetworkSuggestion` / `WifiNetworkSpecifier`).
- **Share APK Offline & Daftar Kontributor Offline:** Bagikan APK langsung dari aplikasi dan lihat kredit Pengembang Awal + Pengembang Komunal saat tanpa internet.

## Lisensi
Didistribusikan di bawah lisensi **GNU GPL-3.0**. Hak cipta awal © 2026 **Eko Grandy Kristadhi**.
