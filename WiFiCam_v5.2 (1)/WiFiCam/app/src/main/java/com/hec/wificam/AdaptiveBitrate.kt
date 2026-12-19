package com.hec.wificam

import android.os.SystemClock

/** Perkiraan penyebab kemacetan (heuristik dari sisi pengirim, bukan pengukuran pasti). */
enum class Cause { NONE, NETWORK, CLIENT, ENCODER }

/** Satu sampel metrik, diambil tiap ~500 ms oleh service. */
class NetSample(
    val queueAgeMs: Long,   // umur frame tertua di antrean kirim
    val writeMsPeak: Long,  // durasi write socket terlama sejak sampel sebelumnya
    val dropsDelta: Int,    // frame dibuang sejak sampel sebelumnya
    val captureFps: Float,  // FPS aktual dari kamera
    val encoderFps: Float,  // FPS aktual keluaran encoder
    val targetFps: Int,
    val bufferMs: Int,      // batas buffer kirim (mode jaringan)
    val rssiDbm: Int,       // 0 = tidak diketahui
    val linkMbps: Int,      // 0 = tidak diketahui
    val clients: Int,       // client yang sedang PLAY
)

/**
 * Bitrate adaptif v5.1: berbasis metrik (umur antrean, durasi write socket, frame drop, FPS encoder) dan memakai histeresis.
 *
 * - Turun hanya setelah masalah bertahan >= 2 sampel (atau ada frame drop), dengan jeda minimum antar penurunan.
 * - Naik hanya setelah kondisi bagus terus-menerus selama [upBlockMs] (awal 10 detik), langkah kecil (+5% dari maksimum).
 * - Kalau baru naik lalu langsung turun (osilasi), jeda sebelum naik berikutnya digandakan (maks 60 detik).
 * - Batas bawah dan atas bisa diatur; default bawah = max(3 Mbps, 1/3 target).
 *
 * Pembeda penyebab (heuristik): ENCODER bila kamera mengirim normal tapi encoder lambat; NETWORK bila antrean macet dan
 * sinyal lemah (RSSI < -70 dBm atau link < 120 Mbps); selain itu CLIENT (OBS/PC lambat membaca, atau udara padat yang
 * tidak terlihat dari RSSI). Dari sisi pengirim, NETWORK padat dan CLIENT lambat tidak bisa dibedakan dengan pasti.
 */
class AdaptiveBitrate(
    private val maxKbps: Int,
    minKbps: Int = 0,
    private val apply: (Int) -> Unit,
    private val log: (String) -> Unit = {},
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    val minKbps: Int = (if (minKbps > 0) minKbps else maxOf(3000, maxKbps / 3)).coerceIn(500, maxKbps)

    var currentKbps: Int = maxKbps
        private set
    var lastCause: Cause = Cause.NONE
        private set

    private var badStreak = 0
    private var goodSince = -1L
    private var lastDownAt = Long.MIN_VALUE / 2
    private var lastUpAt = Long.MIN_VALUE / 2
    private var upBlockMs = 10_000L
    private var stableSince = -1L

    @Synchronized
    fun reset() {
        currentKbps = maxKbps
        badStreak = 0
        goodSince = -1L
        upBlockMs = 10_000L
        stableSince = -1L
        lastCause = Cause.NONE
    }

    @Synchronized
    fun update(s: NetSample): Cause {
        val now = nowMs()
        if (s.clients <= 0) {
            badStreak = 0
            goodSince = -1L
            return Cause.NONE
        }
        val encBad = s.captureFps >= s.targetFps * 0.9f && s.encoderFps > 0f && s.encoderFps < s.targetFps * 0.8f
        val netBad = s.dropsDelta > 0 || s.queueAgeMs > s.bufferMs * 0.5 || s.writeMsPeak > 250
        val good = !encBad && !netBad && s.queueAgeMs < s.bufferMs * 0.2 && s.writeMsPeak < 60

        var cause = Cause.NONE
        if (encBad && !netBad) {
            cause = Cause.ENCODER
        } else if (netBad) {
            val weak = (s.rssiDbm != 0 && s.rssiDbm < -70) || (s.linkMbps != 0 && s.linkMbps < 120)
            cause = if (weak) Cause.NETWORK else Cause.CLIENT
        }
        lastCause = cause

        if (cause != Cause.NONE) {
            badStreak++
            goodSince = -1L
            stableSince = -1L
            val hard = s.dropsDelta > 0
            val gap = when (cause) {
                Cause.NETWORK -> 2000L
                Cause.CLIENT -> 3000L
                else -> 5000L
            }
            if ((badStreak >= 2 || hard) && now - lastDownAt >= gap && currentKbps > minKbps) {
                val factor = if (cause == Cause.NETWORK) 0.80 else 0.90
                val next = maxOf(minKbps, (currentKbps * factor).toInt())
                if (now - lastUpAt < 20_000L) upBlockMs = minOf(upBlockMs * 2, 60_000L) // osilasi: tahan lebih lama
                lastDownAt = now
                setBitrate(next, "turun: ${causeText(cause)} (antrean ${s.queueAgeMs}ms, write puncak ${s.writeMsPeak}ms, drop ${s.dropsDelta})")
            }
            return cause
        }

        badStreak = 0
        if (good) {
            if (goodSince < 0) goodSince = now
            if (stableSince < 0) stableSince = now
            if (currentKbps < maxKbps && now - goodSince >= upBlockMs && now - lastUpAt >= 3000L &&
                now - lastDownAt >= upBlockMs
            ) {
                lastUpAt = now
                setBitrate(minOf(maxKbps, currentKbps + maxOf(100, maxKbps * 5 / 100)), "naik: jaringan stabil ${(now - goodSince) / 1000}s")
            }
            if (now - stableSince >= 60_000L) upBlockMs = 10_000L // lama stabil: jeda naik kembali normal
        } else {
            goodSince = -1L
        }
        return cause
    }

    private fun causeText(c: Cause) = when (c) {
        Cause.NETWORK -> "jaringan lemah/padat"
        Cause.CLIENT -> "client atau udara padat lambat"
        Cause.ENCODER -> "encoder lambat"
        Cause.NONE -> "-"
    }

    private fun setBitrate(kbps: Int, why: String) {
        if (kbps == currentKbps) return
        val old = currentKbps
        currentKbps = kbps
        log("bitrate ${old / 1000.0} -> ${kbps / 1000.0} Mbps, $why")
        apply(kbps)
    }
}
