# WiFiCam v5.1: laporan audit, perbaikan, dan pengujian

Baseline: WiFiCam v5 + WiFiCam_OBS_Installer. Backup v5 asli disimpan sebelum perubahan. Fokus: stabilitas dan kompatibilitas OBS.
Tidak ada fitur yang dihapus (Camera2, MediaCodec, RTSP/RTP, H.264, HEVC, kontrol kamera tetap). Protokol streaming tidak diubah.

## 1. Daftar perubahan per file
| File | Perubahan |
|---|---|
| `RtspServer.kt` | Ditulis ulang: lifecycle start/stop/restart aman (idempotent, thread di-join, socket ditutup), timeout handshake 10 s dan idle 65 s, deteksi write macet (>5 s) lewat watchdog, batas client (default 1) dengan penggantian client basi, client kedua ditolak 503, hitung koneksi kumulatif vs aktif vs PLAY, antrean dibatasi umur DAN byte, ukur queue age dan durasi write terpisah, sequence RTP diisi ulang saat kirim, timestamp tidak pernah mundur, pemulihan keyframe (rate-limit 1,5 s + paksa ulang kalau keyframe tidak datang), tanda WMM AC_VI di socket |
| `RtpPacketizer.kt` | Tambah `RtpUtil.renumber` (sequence valid walau ada frame dibuang). Packetizer H.264/HEVC tidak diubah |
| `AdaptiveBitrate.kt` | Ditulis ulang: berbasis sampel (queue age, write puncak, drop, FPS kamera/encoder), histeresis, jeda naik yang digandakan saat osilasi, batas min/max, klasifikasi penyebab (jaringan / client / encoder) |
| `CameraEncoder.kt` | `start()` sekali pakai dan bersih-bersih sendiri kalau gagal; `stop()` idempotent (melepas surface, codec, thread); validasi resolusi/FPS/bitrate terhadap kamera dan encoder SEBELUM membuka apa pun; pilih encoder hardware, software hanya dengan catatan; koreksi dicatat di `notes` (tidak diam-diam); metrik FPS kamera, FPS encoder, bitrate aktual, jumlah error encoder; fallback HEVC ke H.264 dicatat. Kontrol kamera (ISO, shutter, EV, WB, fokus, zoom, torch, preview) tidak diubah |
| `StreamService.kt` | Ditulis ulang: urutan start lock, encoder, server, monitor; urutan stop server, encoder, lock, service; pemulihan encoder otomatis (maks 3x per menit, server dan koneksi OBS tetap hidup); deteksi kamera/encoder macet 5 s; monitor 500 ms; wake lock dengan batas waktu yang diperpanjang; `stopForeground`; info WiFi (band, channel, RSSI, link speed) |
| `Diag.kt` | Baru: log diagnostik ringan (ring buffer 200 baris + logcat), event berulang dibatasi |
| `StreamConfig.kt` | Tambah `minBitrateKbps`, `maxClients` |
| `MainActivity.kt` | Status menampilkan: FPS kamera/encoder, bitrate encoder/kirim/target, client aktif/PLAY/total/ditolak, drop, queue age, write avg/puncak, WiFi, penyebab, jumlah pemulihan, error, catatan koreksi. Pengaturan: bitrate minimum adaptif. Tombol "Info & log" menampilkan info kamera dan log. Tidak ada redesign UI |
| `dialog_settings.xml` | Kolom bitrate minimum |
| `obs/wificam_setup.lua` | v2: validasi IP/port/nama, cek tipe source (tidak menimpa sumber non-Media Source), cek scene aktif, `pcall` di semua jalur, opsi RTSP `timeout`, pemulihan otomatis (opsional), tombol restart; mode Stabil/Seimbang/Latensi rendah dan hardware decoding dipertahankan |
| `obs/Install-WiFiCam-OBS.bat` | Idempotent: cek signature, bandingkan file (`fc`), simpan `.bak` hanya kalau berbeda, hanya menyentuh satu file |
| `obs/Uninstall-WiFiCam-OBS.bat` | Hanya menghapus `wificam_setup.lua` (dan `.bak`) yang bersignature WiFiCam; folder dihapus hanya kalau kosong (tanpa `rmdir /S`) |
| `tests/` | Harness server (FFmpeg sebagai client), tes Lua (OBS API tiruan), `RESULTS.txt` |

## 2. Bug yang ditemukan dan diperbaiki
1. **v5 tidak bisa di-compile.** `RtspServer.kt` memakai smart cast pada `p.vps` (`p` var lokal). Ditemukan lewat compile-check. Diperbaiki.
2. **Reconnect OBS bisa terblokir koneksi lama.** Tidak ada timeout socket, jadi koneksi setengah-mati menahan slot dan sumber di OBS tampak "macet". Diperbaiki dengan timeout, watchdog write, dan penggantian client basi. Teruji: reconnect setelah client dimatikan paksa, dan client basi diganti.
3. **Lubang sequence RTP setelah frame dibuang.** Sequence diberikan saat packetize, padahal frame bisa dibuang di antrean. Diperbaiki (renumber saat kirim). Teruji: 0 gap dengan 102 frame dibuang.
4. **Antrean hanya dibatasi jumlah frame**, bukan byte. Ditambah batas byte (teruji: puncak 364 KB, batas 2048 KB).
5. **Hitungan drop salah**: frame yang menunggu keyframe setelah PLAY dihitung sebagai drop. Dipisah (`droppedFrames` vs `skippedWaitingKey`). Ditemukan oleh tes baseline.
6. **Kebocoran resource saat start gagal** di `CameraEncoder` (thread kamera, surface encoder tidak dilepas) dan `fail()` yang hanya `return`. Diperbaiki.
7. **Service**: wake lock tanpa batas waktu, urutan stop tidak menjamin server berhenti dulu, tidak ada `stopForeground`, tidak ada pemulihan. Diperbaiki.
8. **Adaptive bitrate** v5 bereaksi per frame dan terpancing lonjakan keyframe. Diganti sampel 500 ms dengan histeresis.
9. **OBS**: script menimpa sumber apa pun yang bernama sama, tidak ada validasi, tidak ada opsi timeout RTSP (opsi `timeout` diverifikasi dari source FFmpeg); uninstaller memakai penghapusan folder rekursif. Diperbaiki.

## 3. Hasil build
- **Gradle debug/release APK: TIDAK BISA dibuild di lingkungan ini.** Akses ke dl.google.com, Maven Central, dan services.gradle.org diblokir, dan tidak ada Android SDK. Tidak ada APK yang dihasilkan.
- Pengganti yang dijalankan: kompilasi seluruh sumber Kotlin (73 class) dengan kotlinc 1.9.24 terhadap `android.jar` API 34 dan stub androidx: **0 error**. Ini tidak memeriksa resource XML (aapt), manifest merge, atau perilaku runtime.
- Build di Android Studio: Build > Build APK(s) (debug). Release perlu keystore sendiri (Build > Generate Signed App Bundle / APK).

## 4. Hasil pengujian (lihat `tests/RESULTS.txt`)
Dijalankan: kode asli server/RTP/ABR + FFmpeg 6.1.1 sebagai client RTSP (loopback, klip sintetis). 33/33 lulus.
| Tes | Hasil |
|---|---|
| 1080p30 H.264, 10 Mbps, 20 s | 601 frame, drop 0, error FFmpeg 0, terkirim 9,7 Mbps |
| HEVC 720p30, 5 Mbps, 15 s | 448 frame, drop 0, error 0 |
| Soak 150 s 1080p30 (melewati timeout idle 65 s dua kali) | 4501 frame, drop 0, tanpa stall, fd stabil (8 ke 7), heap 32 ke 37 MB |
| Client kedua | ditolak 503, client pertama tetap 301 frame |
| Client mati paksa lalu reconnect | frame pertama client baru 3,1 s setelah client lama mati (termasuk start FFmpeg dan menunggu keyframe klip) |
| Client setengah-mati (berhenti membaca) | diganti client baru setelah ~10-14 s (percobaan ulang tiap beberapa detik) |
| Client lambat (2 Mbps vs stream 8 Mbps), 16 s | drop 102 frame dalam 6 kejadian, antrean maks 364 KB, seqGap 0, timestamp mundur 0, setiap pemulihan dimulai dari keyframe |
| Timeout handshake dan putus mendadak | koneksi aktif kembali 0 |
| 20 siklus start/stop server | fd 6 ke 7, thread 0 ke 0, start ganda ditolak, port terpakai melempar error, `stop()` ganda aman |
| ABR (jam palsu) | stabil: tidak berubah; macet: 12 ke 4 Mbps bertahap; pulih bertahap; tanpa client: tidak berubah; encoder lambat dan sinyal kuat diklasifikasikan berbeda |
| Script OBS (Lua, OBS API tiruan) | 23/23: validasi, buat/perbarui tanpa duplikat, tidak menimpa non-Media Source, tanpa scene, gagal create/add, watchdog, tanpa kebocoran referensi |

## 5. Belum terselesaikan / tidak teruji (jujur)
- **Tidak ada APK, tidak ada tes di HP.** Camera2, MediaCodec (H.264 dan HEVC dari encoder HP), validasi kemampuan encoder, deteksi hardware encoder, dan service di Android belum dijalankan sama sekali. Hanya lolos kompilasi.
- **Tes yang diminta tetapi tidak bisa dilakukan di sini:** OBS asli 60 menit (yang jalan: soak 150 s dengan FFmpeg), 20 siklus start/stop service (yang jalan: 20 siklus server), gangguan WiFi nyata (hanya disimulasikan lewat client lambat/berhenti membaca di loopback), kegagalan inisialisasi encoder, kamera tidak tersedia, pemulihan encoder, HEVC dari MediaCodec asli. Jalur kodenya ada, tetapi belum terbukti.
- Angka latensi/queue di loopback jauh lebih baik daripada WiFi ramai; jangan dibaca sebagai performa di lapangan.
- Klasifikasi NETWORK vs CLIENT di adaptive bitrate adalah heuristik dari sisi pengirim (RSSI dan link speed); tidak bisa membedakan "udara padat" dari "OBS/PC lambat" dengan pasti.
- Penandaan WMM AC_VI (`trafficClass`) belum diukur manfaatnya di WiFi nyata dan bisa diabaikan perangkat.
- Installer/uninstaller `.bat` belum dijalankan di Windows (ditinjau saja). Script Lua diuji dengan OBS API tiruan, belum di OBS asli. Opsi `timeout` diverifikasi dari source FFmpeg, belum diamati di OBS 33.
- Waktu pemulihan client setengah-mati bergantung pada pengisian buffer TCP (di loopback buffer besar, di WiFi nyata biasanya lebih cepat).
- Batas client (`maxClients`) ada di konfigurasi tetapi belum punya kolom di UI.

## 6. Tambahan v5.2: mode transmitter (kamera USB)
Perubahan: `StreamConfig.external`; `CameraEncoder` memilih kamera `LENS_FACING_EXTERNAL` (error yang jelas kalau belum terdeteksi),
mengenali kamera eksternal; `StreamService` boleh start saat kamera USB belum ada dan memulihkan tanpa batas (server tetap hidup);
`MainActivity` menambah pilihan kamera USB, preview tanpa rotasi untuk kamera USB, petunjuk di layar, dan laporan USB/Camera2 di Info & log.
Verifikasi: compile-check 74 class tanpa error. TIDAK diuji dengan HP maupun capture card. Risiko utama: HP (khususnya Samsung A-series)
mungkin tidak mengekspos webcam USB lewat Camera2; beban dekode MJPEG dan panas HP belum diketahui; jalur library UVC native belum ada.
