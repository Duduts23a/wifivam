WiFiCam - script OBS (v2)
=========================

Pasang (Windows):
1. Ekstrak zip ini.
2. Klik dua kali Install-WiFiCam-OBS.bat (aman dijalankan berulang kali).
3. Di OBS: Tools > Scripts > tombol + > pilih wificam_setup.lua (cukup sekali).
4. Isi IP HP (tampil di app), pilih Mode, klik "Buat / perbarui sumber".

Yang dilakukan script:
- Membuat satu Media Source (RTSP) di scene aktif, atau memperbarui sumber WiFiCam yang sudah ada (tidak membuat duplikat).
- Menolak menimpa sumber lain yang kebetulan bernama sama tetapi bukan Media Source.
- Opsi RTSP timeout: koneksi yang diam > 5 detik dianggap putus, lalu OBS menyambung ulang sendiri.
- Pemulihan otomatis: kalau sumber tetap berhenti/error > 15 detik, sumber di-restart (tidak perlu hapus dan buat ulang).
  Bisa dimatikan lewat opsi "Pulihkan otomatis". Tombol "Restart sumber sekarang" untuk manual.

Mode:
- Seimbang (disarankan): buffer kecil, aman di sebagian besar jaringan.
- Latensi rendah: delay paling kecil, paling mudah patah kalau WiFi ramai.
- Stabil: buffer lebih besar untuk WiFi ramai. Delay video bertambah, samakan audio lewat Sync Offset.

Hapus: jalankan Uninstall-WiFiCam-OBS.bat. Ia hanya menghapus wificam_setup.lua (dan .bak) milik WiFiCam,
dan folder wificam hanya kalau sudah kosong. Script OBS lain tidak disentuh. Hapus dulu script dari daftar OBS (tombol minus).

Mac / Linux: salin wificam_setup.lua ke folder mana saja, lalu pilih lewat Tools > Scripts > +.

Script hanya membuat atau memperbarui Media Source. Tidak mengunduh atau menjalankan program lain.
