# WiFiCam

HP Android jadi webcam untuk OBS lewat WiFi. Tanpa watermark.

## Build
1. Buka folder ini di Android Studio (Koala atau lebih baru), tunggu Gradle sync.
2. Colok HP (USB debugging aktif) lalu Run, atau Build > Build APK.

## Pakai
1. HP dan PC di WiFi yang sama (paling bagus 5GHz).
2. Buka app, pilih resolusi/fps/bitrate, tekan Start. URL tampil di layar, contoh `rtsp://192.168.1.10:8554/live`.
3. OBS: Add Source > Media Source > hilangkan centang "Local File" > tempel URL.
   Untuk latensi kecil: Network Buffering 0 MB, hilangkan centang "Use hardware decoding" kalau patah-patah.

## Saran kualitas
- 1080p30 : 15-20 Mbps
- 1080p60 : 20-30 Mbps
- 4K30    : 30-40 Mbps (butuh router bagus, WiFi 5GHz/6)
- Kalau putus-putus, turunkan bitrate dulu sebelum turunkan resolusi.
- Pegang/pasang HP landscape (output mengikuti orientasi sensor kamera).

## Catatan
- Video H.264 (High profile kalau didukung HP), CBR, keyframe tiap 1 detik.
- RTP over TCP, tanpa autentikasi, jadi pakai di WiFi rumah/pribadi saja.

## Delay rendah (penting kalau audio dari sumber lain)
OBS Media Source:
- Local File: tanpa centang, Use hardware decoding: tanpa centang
- Network Buffering: paling kiri
- FFmpeg Options: `rtsp_transport=tcp fflags=nobuffer flags=low_delay analyzeduration=0 probesize=32`

Delay stabil, jadi sisanya diselaraskan di OBS: Audio Mixer > roda > Advanced Audio Properties > Sync Offset (isi nilai positif ms
di sumber audio supaya audio ikut tertunda sama dengan video).
Kalau "Frame di-drop" di app terus naik, turunkan bitrate atau pindah ke WiFi 5GHz yang lebih dekat router.

## Fitur
- Preview di HP (persis seperti yang diterima OBS), tombol Flash/torch (kamera belakang).

## Tampilan ala Pro Video (v3)
- Preview full-screen (landscape), apa adanya seperti yang diterima OBS. Preview jalan sebelum Start.
- Kanan: Flash, tombol rekam bulat (Start/Stop stream), Pengaturan (resolusi/FPS/kamera/bitrate/port).
- Bawah: EV, ISO, SHUTTER, FOKUS, WB, ZOOM. Ketuk chip untuk buka slider; AUTO/RESET kembali ke otomatis; KUNCI = AE/AWB lock.
- Tap layar = fokus + eksposur titik. Cubit = zoom (kalau HP mendukung zoom ratio, ultra-wide ikut kalau tersedia).
- App dikunci landscape. Preview sudah ditegakkan lewat matriks TextureView; kalau layar terbalik, putar HP 180 derajat.
- Pengaturan > Info kamera: menampilkan kemampuan kamera HP (level Camera2, ISO/shutter manual, WB, dll) untuk diagnosa.
- ISO/shutter manual butuh dukungan MANUAL_SENSOR dari HP (Samsung flagship umumnya ada).

## Bitrate adaptif (v4)
Saat antrean kirim mulai menumpuk, bitrate turun 7% (batas bawah 1/4 dari target, minimal 2.5 Mbps); saat ada frame di-drop turun 30%.
Setelah 6 detik stabil, bitrate naik pelan (+10% tiap 2 detik) sampai target. Bisa dimatikan di Pengaturan.
Tips Samsung: matikan "Pindah ke data seluler otomatis" (Smart network switch), matikan hemat daya, dan matikan data seluler saat siaran.

## v5 (gabungan v4 + perbaikan)
- Antrean kirim dibatasi berdasarkan UMUR frame (mode Stabil 1 detik / Seimbang 0,5 / Latensi rendah 0,25), bukan jumlah frame.
- Keyframe tiap 2 detik; permintaan keyframe saat drop dibatasi sekali per 1,5 detik (tidak ada lingkaran keyframe besar).
- Bitrate adaptif (AdaptiveBitrate.kt): turun 25% saat macet, 8% saat mulai menumpuk, naik 8% tiap 2 detik setelah 6 detik stabil. Batas bawah 1/3 target (minimal 3 Mbps). Bisa dimatikan.
- Codec H.264 atau HEVC (otomatis kembali ke H.264 kalau HP tidak punya encoder HEVC). HEVC butuh decode lebih berat di PC; nyalakan hardware decoding di OBS.
- Status menampilkan bitrate saat ini dan umur antrean ("buf").
- Folder obs/: script OBS + installer Windows (Install-WiFiCam-OBS.bat).

## v5.1 (stabilitas dan kompatibilitas OBS)
Lihat WiFiCam_v5.1_REPORT.md (perubahan, bug, hasil tes, hal yang belum teruji) dan tests/RESULTS.txt.
Ringkas: server RTSP dengan timeout, batas client, penggantian client basi, antrean umur+byte, sequence RTP valid; ABR histeresis;
validasi kamera/encoder; pemulihan encoder otomatis; metrik dan log diagnostik ("Info & log" di Pengaturan); script OBS v2 dengan pemulihan otomatis.
Belum dibuild sebagai APK dan belum dites di HP; build lewat Android Studio.

## v5.2: mode transmitter (kamera USB / capture card)
Pilihan Kamera: "USB (capture card / UVC)" memakai Camera2 LENS_FACING_EXTERNAL. Stream bisa dimulai saat kamera belum dicolok dan
pulih otomatis saat kamera dicabut lalu dicolok lagi. Info & log memuat laporan USB/Camera2. Lihat README_TRANSMITTER.md.
Belum dites dengan perangkat sungguhan; bergantung pada dukungan kamera eksternal di HP.

## v5.3: Canon DSLR langsung lewat USB-OTG
Pilihan Kamera baru: "Canon DSLR (USB-OTG / PTP)". WiFiCam meminta izin USB, mengaktifkan Canon EOS Live View, menampilkan preview
di HP, lalu mengirimnya ke OBS/VLC lewat RTSP yang sama. Live View JPEG dari kamera diubah ke H.264/HEVC oleh encoder HP.
Mode ini ditujukan untuk Canon EOS 60D dan EOS 600D / Kiss X5 yang mengiklankan operasi EVF Canon; kamera lain hanya dapat bekerja
jika mendukung operasi PTP yang sama. Pakai kabel data USB dan adaptor OTG; kamera harus menyala dan baterainya cukup.

Kontrol ISO, shutter, fokus, dan tombol shutter dari Helicon Remote belum menjadi bagian dari mode ini. Mode PTP saat ini memilih output
EVF ke PC/USB; layar kamera bisa mati saat Live View dikirim ke HP, sehingga preview bersamaan di layar kamera dan HP tidak dijamin.
Belum diuji dengan kamera fisik, jadi kompatibilitas PTP, tampilan LCD, dan performa FPS harus diverifikasi pada bodi kamera yang dipakai.
