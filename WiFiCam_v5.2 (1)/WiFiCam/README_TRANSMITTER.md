# WiFiCam sebagai transmitter (kamera Sony via capture card USB)

Rangkaian:

    Kamera Sony --HDMI--> capture card USB (UVC) --USB-C/OTG--> HP --WiFi--> router --> OBS di PC

HP tidak memakai kameranya sendiri. App mengambil gambar dari capture card sebagai "kamera USB" lewat Camera2 yang sama dengan
kamera bawaan, lalu meng-encode H.264/HEVC dan mengirim lewat RTSP seperti biasa. Semua fitur v5.1 (antrean, bitrate adaptif,
pemulihan, log) ikut bekerja.

## Yang dibutuhkan
1. **Capture card UVC** (USB Video Class, "webcam" untuk Windows/Mac tanpa driver). Harus bisa output **MJPEG** (atau H.264) di 1080p30.
   Format mentah (YUY2/NV12) 1080p tidak muat di USB 2.0 HP; port USB-C A34 itu USB 2.0.
2. **HP yang mengekspos kamera USB lewat Camera2.** Ini keputusan pabrikan, tidak bisa diubah dari app, dan tidak dijamin di Samsung seri A.
3. **Hub USB-C dengan charging pass-through** (colok charger ke hub). Tanpa itu baterai cepat habis dan HP panas.
4. Output HDMI kamera Sony dalam mode "clean" (tanpa overlay) dan tanpa auto power-off.

## Cek dulu sebelum beli/siaran
1. Colok capture card ke HP (dengan kamera Sony menyala dan HDMI tersambung).
2. Buka app, tekan ⚙ lalu **Info & log**. Lihat bagian **Kamera USB (mode transmitter)**:
   - `Fitur kamera eksternal HP: ADA`, dan `Camera2 melihat: ... [x USB/EKSTERNAL]`, dan `=> Kamera USB TERDETEKSI` → bisa dipakai.
   - Perangkat USB tampil `[video/UVC]` tetapi Camera2 tidak melihatnya → HP mengenali USB-nya tetapi Camera2 tidak mendukung.
     Jalur ini butuh library UVC native (belum ada di app).
   - Tidak ada perangkat USB sama sekali → kabel/hub/capture card bermasalah atau tidak ada daya.
3. Kalau terdeteksi: di Pengaturan pilih **Kamera: USB (capture card / UVC)**, simpan, lalu preview akan menampilkan gambar Sony.
   Pilih 1080p, 30 FPS, H.264, bitrate 8-10 Mbps. Kalau capture card tidak mendukung ukuran/FPS yang diminta, app memilih yang terdekat
   dan menampilkan catatan koreksinya (bukan diam-diam).

## Perilaku
- Kamera dicabut atau capture card mati: stream dan koneksi OBS tetap hidup, app menunggu kamera USB muncul lagi (cek tiap 2 detik)
  dan melanjutkan sendiri. Status menampilkan "menunggu kamera USB".
- Kamera USB belum dicolok saat menekan Start: stream tetap dimulai dan menunggu.
- Kontrol manual ISO/shutter/fokus/WB/zoom biasanya tidak tersedia untuk kamera USB (chip bertanda N/A). Atur eksposur dan fokus di kamera Sony.
- Hanya video. Audio HDMI tidak ikut terkirim; masukkan audio dari sumber lain di OBS dan samakan dengan Sync Offset.

## Batasan yang perlu diketahui
- Belum dites dengan capture card atau HP sungguhan (A34 khususnya). Kode ini hanya lolos compile-check.
- Beban dekode MJPEG oleh sistem Android (HAL) dan panas HP belum diketahui. Pantau suhu dan angka "kamera / encoder fps" di layar.
- Delay lebih besar dari kamera bawaan karena ada dekode MJPEG sebelum encode.

## Alternatif: Canon DSLR langsung lewat USB-OTG
Untuk Canon EOS 60D atau EOS 600D / Kiss X5, pilih **Canon DSLR (USB-OTG / PTP)** di Pengaturan. Sambungkan port USB kamera
langsung ke HP memakai kabel data dan adaptor OTG, izinkan akses USB saat diminta, lalu mulai preview atau stream. Jalur ini membaca
JPEG Canon EOS Live View lewat PTP, menampilkan preview di HP, dan meng-encode-nya ke H.264/HEVC untuk RTSP.

Jalur PTP ini berbeda dari capture card UVC di atas; jangan sambungkan HDMI capture card saat memilih mode Canon PTP. Fitur Live View
bergantung pada kamera yang mengiklankan operasi EVF Canon yang dibutuhkan. Kontrol kamera selain Live View belum didukung. Mode ini
memilih output EVF ke PC/USB, sehingga LCD kamera bisa mati; preview bersamaan di LCD dan HP tidak dijamin. Mode ini belum diuji dengan
kamera fisik; coba lebih dulu dengan baterai penuh dan resolusi/FPS rendah.
