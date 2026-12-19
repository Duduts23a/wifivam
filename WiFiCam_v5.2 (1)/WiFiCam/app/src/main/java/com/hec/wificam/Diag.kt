package com.hec.wificam

import android.util.Log

/**
 * Log diagnostik ringan: ring buffer di memori (200 baris terakhir) + logcat.
 * Dipanggil jarang (peristiwa, bukan per frame) supaya tidak membebani streaming.
 */
object Diag {
    private const val MAX = 200
    private val lines = ArrayDeque<String>()
    private val t0 = System.nanoTime()
    private val lastByKey = HashMap<String, Long>()

    @Synchronized
    fun event(tag: String, msg: String) {
        val t = (System.nanoTime() - t0) / 1_000_000L
        val line = String.format("%7d.%03d [%s] %s", t / 1000, t % 1000, tag, msg)
        lines.addLast(line)
        while (lines.size > MAX) lines.removeFirst()
        Log.d("WiFiCam", "[$tag] $msg")
    }

    /** Event yang bisa berulang (mis. drop): hanya dicatat sekali per [everyMs] per key. */
    @Synchronized
    fun eventLimited(key: String, everyMs: Long, tag: String, msg: String) {
        val now = System.nanoTime() / 1_000_000L
        val last = lastByKey[key] ?: 0L
        if (now - last < everyMs) return
        lastByKey[key] = now
        event(tag, msg)
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")

    @Synchronized
    fun last(n: Int): String = lines.toList().takeLast(n).joinToString("\n")

    @Synchronized
    fun clear() {
        lines.clear()
        lastByKey.clear()
    }
}
