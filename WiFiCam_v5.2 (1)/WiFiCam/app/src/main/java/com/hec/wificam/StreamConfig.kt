package com.hec.wificam

data class StreamConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Int,
    val port: Int,
    val front: Boolean,
    val adaptive: Boolean = true,
    val codec: Int = 0,        // 0 = H.264, 1 = HEVC
    val bufferMs: Int = 1000,  // batas umur antrean kirim sebelum frame dibuang
    val minBitrateKbps: Int = 0, // batas bawah bitrate adaptif (0 = otomatis)
    val maxClients: Int = 1,     // jumlah client RTSP aktif
    val external: Boolean = false, // true = kamera USB (capture card / UVC) lewat Camera2 LENS_FACING_EXTERNAL
    val directUsb: Boolean = false, // true = Canon EOS Live View lewat USB-OTG/PTP
)
