# Panduan Kontribusi GrandChatOffline

Terima kasih telah memperkuat jaringan komunal **GrandChatOffline**.

## Alur Kontribusi
1. *Fork* repositori ini ke akun GitHub Anda.
2. Buat branch baru dari `main` (`git checkout -b fitur/nama-fitur`).
3. Pastikan kode mendukung `minSdk 24` (Android 7.0) tanpa library native NDK (`.so`) dan tanpa `java.time` / `java.util.Base64`.
4. Buka *Pull Request* ke branch `main`.
5. GitHub Actions akan otomatis memverifikasi proses build (`gradle assembleDebug`).
6. Setelah disetujui maintainer utama, nama Anda otomatis tercatat di grafik kontributor GitHub serta di menu **Tentang / Kredit** offline di dalam APK.

## Lisensi Kontribusi
Dengan mengirim Pull Request, kontribusi Anda dirilis di bawah lisensi **GNU GPL-3.0** yang sama dengan proyek ini.
