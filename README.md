# Proxy Checker — import list, cek live/dead + region, connect

## Baru di v2

- **Material 3 UI** — toolbar, kartu proxy, chip filter, tema terang/gelap bawaan Material You.
- **List berkategori** — grup per negara (header per negara), label kategori speed
  (Cepat ≤300 ms / Sedang ≤800 ms / Lambat), tetap bisa filter negara + urut tercepat.
- **Cek akses situs besar** — fase 2 otomatis untuk proxy live: Google, YouTube,
  GitHub, Muse, Meta diakses beneran lewat HTTPS melalui proxy (✅/❌ per situs).
- **Speed test** — download 2 MB lewat proxy (Cloudflare speed endpoint), hasil Mbps.
- **In-app browser** — WebView di dalam aplikasi; bisa dibuka lewat proxy tertentu
  (proxy override WebView, HTTP/SOCKS5 tanpa auth) atau lewat VPN Connect.
- **Scrape list gratisan** — sumber bawaan: monosans, TheSpeedX, jetkai, hookzof,
  clarketm (GitHub) + ProxyScrape API, plus URL mentah custom.

Aplikasi Android ringan buat mengelola proxy manual:

- **Import banyak list** — tempel teks, file `.txt`, atau URL list mentah (mis. raw GitHub).
  Format yang dikenali (satu per baris):
  - `1.2.3.4:8080`
  - `http://1.2.3.4:8080` · `socks5://user:pass@1.2.3.4:1080` · `socks4://1.2.3.4:1080`
  - `user:pass@1.2.3.4:1080`
  - `1.2.3.4:1080:user:pass`
  - Tipe tidak ditulis? Checker mencoba SOCKS5 → HTTP → SOCKS4 secara otomatis.
- **Checker live/dead** — 30 proxy dicek bersamaan. Bukan cuma ping port: proxy dipakai
  beneran buat mengambil `http://ip-api.com/json/`, jadi proxy yang connect tapi macet
  tetap ketahuan mati. Yang live langsung dapat: latency, IP keluar, **negara/kota,
  ISP, ASN** (dari ip-api.com, tanpa API key).
- **Filter & urut** — per status (live/dead), per negara, urut tercepat.
  Export yang live saja ke `.txt`, hapus semua yang dead sekali tekan.
- **Connect** — ketuk proxy yang live → *Connect*: seluruh HP lewat proxy itu
  (VpnService + hev-socks5-tunnel + penerjemah SOCKS lokal, jadi upstream
  SOCKS5 / SOCKS4 / HTTP CONNECT semua bisa). DNS diselesaikan lewat proxy
  (mapped-DNS hev), tidak bocor ke ISP lokal.

## Build pakai GitHub Actions (cara utama)

1. Buat repo GitHub baru (kosong), upload semua isi folder ini ke repo itu.
2. Buka tab **Actions** → workflow **Build APK** jalan otomatis tiap push
   (atau jalankan manual lewat *Run workflow*).
3. Workflow akan: clone hev-socks5-tunnel v2.9.3 → setup JDK 17 + Android SDK + NDK →
   build → APK muncul sebagai artifact **`proxy-checker-debug-apk`**
   di halaman run tersebut. Download, install di HP (izinkan install dari sumber ini).
4. Kalau build gagal, buka log langkah **Build debug APK** — kirim potongan error-nya
   ke Muse buat diperbaiki.

## Build lokal (opsional)

Butuh JDK 17, Android SDK (platform 34, build-tools) dan NDK 26:

```bash
git clone --recursive -b 2.9.3 https://github.com/heiher/hev-socks5-tunnel \
    app/src/main/jni/hev-socks5-tunnel
gradle :app:assembleDebug   # atau ./gradlew kalau wrapper sudah dibuat
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Batasan v1 (jujur)

- Connect mendukung **TCP** penuh. UDP hanya untuk DNS (ditangani mapped-DNS);
  aplikasi yang butuh UDP mentah (sebagian game/VoIP) bisa gagal lewat tunnel ini.
- Checker memakai ip-api.com gratis (tanpa key). Kalau layanannya rate-limit,
  sebagian hasil bisa gagal sesaat — jalankan Check lagi.
- Proxy publik gratisan cepat mati dan bisa menyadap trafik. Jangan pakai buat
  login akun penting / data sensitif.

## Kredit

- [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) (MIT) — core
  tun2socks untuk fitur connect; file `hev/htproxy/TProxyService.java` adalah
  binding JNI resmi dari proyek itu.
- Geolokasi IP: [ip-api.com](https://ip-api.com) (gratis untuk non-komersial).

## Refactor 2.1 (2026-12)

Perubahan pada paket refactor:
- Identitas duplikat proxy sekarang mempertimbangkan host, port, protokol, username,
  dan password; beberapa akun pada endpoint yang sama tidak saling menimpa.
- Parser menerima IPv6 dengan format bracket (`[2001:db8::1]:1080`) dan SOCKS4a.
- Checker memakai coroutine scope yang dibatalkan saat Activity dihancurkan, dan
  mencegah tombol Check memulai job kedua saat pemeriksaan masih berjalan.
- Pengambilan daftar dari URL dibatasi HTTP/HTTPS, timeout 15 detik, dan ukuran 4 MB.
- Koneksi native diperiksa hasil start-nya; kegagalan dibersihkan alih-alih menampilkan
  status seolah-olah VPN sudah terhubung.
- Local SOCKS listener menolak domain dengan panjang tidak valid dan menutup worker
  saat dihentikan.
- Deklarasi foreground service VPN diperbarui untuk Android 14+, dan start memakai
  `startForegroundService` pada Android yang mendukungnya.
- Versi aplikasi dinaikkan menjadi 2.1 (versionCode 3); workflow CI memverifikasi APK
  sebelum mengunggah artifact.

### Build dari GitHub Actions

Upload isi folder proyek ke repository GitHub, lalu jalankan workflow **Build APK**
melalui tab Actions. Artifact debug APK bernama `proxy-checker-debug-apk` akan muncul
setelah job berhasil. Build lokal pada sesi pengerjaan ini tidak dapat dijalankan karena
Android SDK/NDK dan Gradle tidak tersedia serta akses jaringan ke repositori dependency
terblokir; karena itu belum ada APK hasil kompilasi yang dapat diklaim sudah teruji.

### Catatan pengujian

Parser Kotlin dikompilasi dan diuji dengan beberapa kasus: endpoint biasa, beberapa
akun berbeda pada endpoint sama, skema SOCKS5, IPv6 bracket, serta baris invalid.
Build Android penuh dan pengujian VPN/browser di perangkat fisik tetap perlu dilakukan
melalui GitHub Actions dan HP Android.

Mockup konsep layar utama ada di `design/proxy-checker-home-mockup.png`. Mockup adalah
referensi visual, bukan screenshot dari APK yang sudah berjalan.
