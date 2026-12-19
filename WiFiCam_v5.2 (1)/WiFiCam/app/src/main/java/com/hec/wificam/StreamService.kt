package com.hec.wificam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.net.Inet4Address
import java.net.NetworkInterface

/** Ringkasan kondisi streaming untuk UI (snapshot, diperbarui tiap 500 ms oleh service). */
class LiveStats(
    val captureFps: Float,
    val encoderFps: Float,
    val encoderKbps: Int,     // bitrate keluaran encoder (aktual)
    val sentKbps: Int,        // byte yang benar-benar ditulis ke socket
    val targetKbps: Int,      // target bitrate saat ini (setelah adaptif)
    val dropped: Int,
    val skipped: Int,
    val queueAgeMs: Long,
    val writeLastMs: Long,
    val writeAvgMs: Long,
    val writePeakMs: Long,
    val activeClients: Int,
    val playingClients: Int,
    val totalConnections: Int,
    val rejected: Int,
    val encoderErrors: Int,
    val recoveries: Int,
    val cause: Cause,
    val rtspState: String,
    val lastEvent: String,
    val wifi: String,
    val notes: String,
    val encoder: String,
)

class StreamService : Service() {

    companion object {
        const val ACTION_START = "com.hec.wificam.START"
        const val ACTION_STOP = "com.hec.wificam.STOP"
        private const val CHANNEL = "stream"
        private const val MAX_RECOVERIES_PER_MIN = 3

        @Volatile var running = false
        @Volatile var lastError: String? = null
        @Volatile var info: String = ""
        @Volatile var waitingUsb = false
        @Volatile var currentKbps: Int = 0
        @Volatile var activeServer: RtspServer? = null
        @Volatile var activeEncoder: CameraEncoder? = null
        @Volatile var live: LiveStats? = null
        val pro = ProSettings()
        @Volatile var activePort: Int = 8554
        @Volatile var listener: (() -> Unit)? = null

        /** IPv4 lokal (WiFi / hotspot), tanpa interface seluler. */
        fun localIps(): List<String> = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter {
                    it.isUp && !it.isLoopback &&
                        !it.name.startsWith("rmnet") && !it.name.startsWith("ccmni") &&
                        !it.name.startsWith("tun")
                }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var cfg: StreamConfig? = null
    private var encoder: CameraEncoder? = null
    private var server: RtspServer? = null
    private var abr: AdaptiveBitrate? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var hevcMode = false
    private var recovering = false
    private var recoveryAttempt = 0
    private val recoveryTimes = ArrayDeque<Long>()
    private var recoveryCount = 0
    private var zeroCapTicks = 0
    private var zeroEncTicks = 0
    private var startedAt = 0L
    private var lastDropped = 0
    private var lastBytes = 0L
    private var lastTickAt = 0L
    private var lastWake = 0L
    private var wifiText = "-"
    private var wifiRssi = 0
    private var wifiLink = 0
    private var wifiAt = 0L
    private var logAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            Diag.event("service", if (intent == null) "restart tanpa intent, berhenti" else "perintah stop")
            shutdown()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        if (running || cfg != null) {
            Diag.event("service", "start diabaikan: stream sudah berjalan")
            return START_NOT_STICKY
        }
        val c = StreamConfig(
            width = intent.getIntExtra("w", 1920),
            height = intent.getIntExtra("h", 1080),
            fps = intent.getIntExtra("fps", 30),
            bitrateKbps = intent.getIntExtra("kbps", 10000),
            port = intent.getIntExtra("port", 8554),
            front = intent.getBooleanExtra("front", false),
            external = intent.getBooleanExtra("ext", false),
            directUsb = intent.getBooleanExtra("ptp", false),
            adaptive = intent.getBooleanExtra("adaptive", true),
            codec = intent.getIntExtra("codec", 0),
            bufferMs = intent.getIntExtra("bufms", 1000),
            minBitrateKbps = intent.getIntExtra("minkbps", 0),
        )
        startStreaming(c)
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------ start

    private fun newEncoder(c: StreamConfig): CameraEncoder = CameraEncoder(
        context = this,
        cfg = c,
        pro = pro,
        onFrame = { nals, pts, key -> server?.pushFrame(nals, pts, key) },
        fail = { msg -> main.post { onEncoderFailure(msg) } },
    )

    /**
     * Urutan start: lock -> encoder (validasi kamera/encoder) -> server RTSP -> monitor.
     * Kalau salah satu gagal, semua yang sudah dibuka ditutup lagi lewat teardown().
     */
    private fun startStreaming(c: StreamConfig) {
        lastError = null
        cfg = c
        Diag.clear()
        Diag.event("service", "start ${c.width}x${c.height}@${c.fps} ${c.bitrateKbps / 1000}Mbps codec=${c.codec} port=${c.port} buf=${c.bufferMs}ms")
        try {
            acquireLocks()
            val enc = newEncoder(c)
            encoder = enc
            var waiting = false
            try {
                enc.start() // validasi + buka kamera/encoder; melempar exception kalau tidak bisa
            } catch (e: Exception) {
                if (!c.external && !(c.directUsb && e is CanonUsbUnavailableException)) throw e
                // Mode transmitter: kamera USB belum dicolok. Stream tetap dimulai (server hidup) dan menunggu kamera.
                waiting = true
                try { enc.stop() } catch (_: Exception) {}
                encoder = null
                Diag.event("usb", "menunggu kamera USB: ${e.message ?: e.javaClass.simpleName}")
            }
            hevcMode = if (waiting) (c.codec == 1 && hevcEncoderAvailable()) else enc.usingHevc
            val effKbps = if (waiting) c.bitrateKbps else enc.effKbps
            currentKbps = effKbps
            abr = if (c.adaptive) {
                AdaptiveBitrate(
                    maxKbps = effKbps,
                    minKbps = c.minBitrateKbps,
                    apply = { kbps ->
                        currentKbps = kbps
                        encoder?.setBitrate(kbps)
                    },
                    log = { Diag.event("abr", it) },
                )
            } else {
                null
            }
            val queueCap = ((effKbps * 1000L / 8) * c.bufferMs / 1000 * 2 + 256 * 1024)
                .coerceIn(512L * 1024, 16L * 1024 * 1024).toInt()
            val srv = RtspServer(
                port = c.port,
                streamPath = "live",
                hevc = hevcMode,
                bufferMs = c.bufferMs,
                getParams = { encoder?.paramSets() },
                needKeyFrame = { encoder?.requestKeyFrame() },
                maxQueueBytes = queueCap,
                maxClients = c.maxClients,
            )
            srv.start() // melempar exception kalau port dipakai
            server = srv
            activeServer = srv
            activeEncoder = if (waiting) null else enc
            activePort = c.port
            running = true
            startedAt = SystemClock.elapsedRealtime()
            lastTickAt = startedAt
            lastDropped = 0
            lastBytes = 0L
            zeroCapTicks = 0
            zeroEncTicks = 0
            val codecName = if (hevcMode) "HEVC" else "H.264"
            info = if (waiting) "${c.width}x${c.height} ${c.fps}fps ${c.bitrateKbps / 1000}Mbps $codecName (menunggu kamera USB)"
            else "${enc.actualSize.width}x${enc.actualSize.height} ${enc.effFps}fps ${enc.effKbps / 1000}Mbps $codecName"
            main.postDelayed(monitor, 500)
            if (waiting) {
                waitingUsb = true
                recovering = true
                recoveryAttempt = 0
                main.postDelayed({ restartEncoder() }, 2000L)
            }
        } catch (e: Exception) {
            val msg = "Gagal mulai: ${e.message ?: e.javaClass.simpleName}"
            Diag.event("service", msg)
            lastError = msg
            shutdown()
            return
        }
        listener?.invoke()
    }

    // ------------------------------------------------------------------ monitor & recovery

    private val monitor = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                tick()
            } catch (e: Exception) {
                Diag.eventLimited("monitor", 5000, "service", "monitor error: ${e.javaClass.simpleName} ${e.message}")
            }
            if (running) main.postDelayed(this, 500)
        }
    }

    private fun tick() {
        val enc = encoder
        val srv = server ?: return
        val now = SystemClock.elapsedRealtime()
        enc?.sampleMetrics()
        val ss = srv.stats(consumePeak = true)

        if (now - wifiAt > 2000) refreshWifi(now)

        val dt = (now - lastTickAt).coerceAtLeast(1)
        lastTickAt = now
        val sentKbps = ((ss.bytesSent - lastBytes) * 8 / dt).toInt() // byte*8/ms = kbit/s
        lastBytes = ss.bytesSent
        val dropsDelta = (ss.droppedFrames - lastDropped).coerceAtLeast(0)
        lastDropped = ss.droppedFrames

        var cause = Cause.NONE
        val a = abr
        if (a != null && enc != null && !recovering) {
            cause = a.update(
                NetSample(
                    queueAgeMs = ss.queueAgeMs, writeMsPeak = ss.writeMsPeak, dropsDelta = dropsDelta,
                    captureFps = enc.captureFps, encoderFps = enc.encoderFps, targetFps = enc.effFps,
                    bufferMs = cfg?.bufferMs ?: 1000, rssiDbm = wifiRssi, linkMbps = wifiLink,
                    clients = ss.playingClients,
                )
            )
        }

        // Kamera / encoder macet tanpa error eksplisit -> pulihkan otomatis
        if (enc != null && !recovering && now - startedAt > 8000) {
            zeroCapTicks = if (enc.captureFps == 0f) zeroCapTicks + 1 else 0
            zeroEncTicks = if (enc.captureFps > 0f && enc.encoderFps == 0f) zeroEncTicks + 1 else 0
            if (zeroCapTicks >= 10) onEncoderFailure("kamera tidak mengirim frame selama 5 detik")
            else if (zeroEncTicks >= 10) onEncoderFailure("encoder tidak mengeluarkan frame selama 5 detik")
        }

        if (now - lastWake > 30 * 60 * 1000L) { // perpanjang wake lock bertahap, tidak pernah tanpa batas
            lastWake = now
            try { wake?.acquire(2 * 60 * 60 * 1000L) } catch (_: Exception) {}
        }

        live = LiveStats(
            captureFps = enc?.captureFps ?: 0f, encoderFps = enc?.encoderFps ?: 0f, encoderKbps = enc?.actualKbps ?: 0,
            sentKbps = sentKbps, targetKbps = currentKbps, dropped = ss.droppedFrames, skipped = ss.skippedWaitingKey,
            queueAgeMs = ss.queueAgeMs, writeLastMs = ss.writeMsLast, writeAvgMs = ss.writeMsAvg, writePeakMs = ss.writeMsPeak,
            activeClients = ss.activeClients, playingClients = ss.playingClients, totalConnections = ss.totalConnections,
            rejected = ss.rejected, encoderErrors = enc?.encoderErrors ?: 0, recoveries = recoveryCount, cause = cause,
            rtspState = ss.state, lastEvent = ss.lastEvent, wifi = wifiText,
            notes = enc?.notes?.joinToString("\n") ?: "",
            encoder = enc?.let { "${it.encoderName.ifEmpty { "?" }}${if (it.encoderHardware) " (hardware)" else " (software)"}" } ?: "-",
        )

        if (now - logAt > 30_000L) { // ringkasan berkala, ringan
            logAt = now
            Diag.event(
                "stat",
                "cam ${"%.1f".format(enc?.captureFps ?: 0f)} enc ${"%.1f".format(enc?.encoderFps ?: 0f)} fps, " +
                    "enc ${enc?.actualKbps ?: 0}k kirim ${sentKbps}k target ${currentKbps}k, drop ${ss.droppedFrames}, " +
                    "antrean ${ss.queueAgeMs}ms, write avg ${ss.writeMsAvg}ms, client ${ss.playingClients}, wifi $wifiText"
            )
        }
        listener?.invoke()
    }

    @Suppress("DEPRECATION")
    private fun refreshWifi(now: Long) {
        wifiAt = now
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val i = wm.connectionInfo
            val f = i.frequency
            if (i == null || f <= 0 || i.rssi <= -127) {
                wifiText = "bukan client WiFi"
                wifiRssi = 0
                wifiLink = 0
                return
            }
            val band = when {
                f < 3000 -> "2.4GHz ch${(f - 2407) / 5}"
                f < 5900 -> "5GHz ch${(f - 5000) / 5}"
                else -> "6GHz ch${(f - 5950) / 5}"
            }
            wifiRssi = i.rssi
            wifiLink = i.linkSpeed.coerceAtLeast(0)
            wifiText = "$band ${i.rssi}dBm ${wifiLink}Mbps"
        } catch (e: Exception) {
            wifiText = "-"
        }
    }

    /** Kegagalan kamera/encoder: coba pulihkan tanpa menutup app (maks 3x per menit), server RTSP tetap hidup. */
    private fun onEncoderFailure(reason: String) {
        if (!running || recovering) return
        if (cfg?.directUsb == true && reason.contains("does not support USB Live View", ignoreCase = true)) {
            lastError = reason
            Diag.event("recovery", "Canon USB Live View tidak didukung: $reason")
            shutdown()
            return
        }
        val now = SystemClock.elapsedRealtime()
        while (recoveryTimes.isNotEmpty() && now - recoveryTimes.first() > 60_000L) recoveryTimes.removeFirst()
        if (cfg?.external != true && cfg?.directUsb != true && recoveryTimes.size >= MAX_RECOVERIES_PER_MIN) {
            val msg = "Gagal dipulihkan berulang kali: $reason"
            Diag.event("recovery", msg)
            lastError = msg
            shutdown()
            return
        }
        recoveryTimes.addLast(now)
        recoveryCount++
        recovering = true
        recoveryAttempt = 0
        Diag.event("recovery", "pulihkan encoder: $reason")
        restartEncoder()
    }

    private fun restartEncoder() {
        val c = cfg ?: return
        if (!running) return
        val old = encoder
        encoder = null
        activeEncoder = null
        try { old?.stop() } catch (_: Exception) {}
        try {
            val enc = newEncoder(c.copy(codec = if (hevcMode) 1 else 0, bitrateKbps = abr?.currentKbps ?: currentKbps))
            encoder = enc
            enc.start()
            if (enc.usingHevc != hevcMode) {
                throw IllegalStateException("codec berubah saat pemulihan (${if (hevcMode) "HEVC" else "H.264"} tidak tersedia lagi)")
            }
            activeEncoder = enc
            zeroCapTicks = 0
            zeroEncTicks = 0
            startedAt = SystemClock.elapsedRealtime()
            recovering = false
            waitingUsb = false
            info = "${enc.actualSize.width}x${enc.actualSize.height} ${enc.effFps}fps ${enc.effKbps / 1000}Mbps ${if (hevcMode) "HEVC" else "H.264"}"
            Diag.event("recovery", "encoder pulih (percobaan ${recoveryAttempt + 1})")
            listener?.invoke()
        } catch (e: Exception) {
            try { encoder?.stop() } catch (_: Exception) {}
            encoder = null
            recoveryAttempt++
            Diag.event("recovery", "percobaan $recoveryAttempt gagal: ${e.message ?: e.javaClass.simpleName}")
            if (
                (cfg?.external == true || (cfg?.directUsb == true && e is CanonUsbUnavailableException)) &&
                running
            ) {
                // Kamera USB dicabut / belum dicolok: server tetap hidup, coba lagi tiap 2 detik sampai terdeteksi
                waitingUsb = true
                Diag.eventLimited("usb", 10_000, "recovery", "menunggu kamera USB: ${e.message ?: e.javaClass.simpleName}")
                main.postDelayed({ restartEncoder() }, 2000L)
            } else if (recoveryAttempt >= 3 || !running) {
                lastError = "Pemulihan gagal: ${e.message ?: e.javaClass.simpleName}"
                recovering = false
                shutdown()
            } else {
                main.postDelayed({ restartEncoder() }, 1000L shl (recoveryAttempt - 1)) // 1s, 2s
            }
        }
    }

    // ------------------------------------------------------------------ stop

    /** Berhenti total: server dulu (tidak menerima client lagi), lalu encoder/kamera, lalu lock, lalu service. */
    private fun shutdown() {
        teardown()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    private fun teardown() {
        main.removeCallbacks(monitor)
        running = false
        recovering = false
        try { server?.stop() } catch (e: Exception) { Diag.event("service", "stop server: ${e.message}") }
        try { encoder?.stop() } catch (e: Exception) { Diag.event("service", "stop encoder: ${e.message}") }
        encoder = null
        server = null
        abr = null
        cfg = null
        activeServer = null
        activeEncoder = null
        live = null
        info = ""
        waitingUsb = false
        currentKbps = 0
        releaseLocks()
        Diag.event("service", "berhenti${lastError?.let { ": $it" } ?: ""}")
        listener?.invoke()
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ lock & notifikasi

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wificam:stream").also {
            it.setReferenceCounted(false)
            it.acquire(2 * 60 * 60 * 1000L)
        }
        lastWake = SystemClock.elapsedRealtime()
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifi = wm.createWifiLock(mode, "wificam:wifi").also {
            it.setReferenceCounted(false)
            it.acquire()
        }
    }

    private fun releaseLocks() {
        try { if (wake?.isHeld == true) wake?.release() } catch (_: Exception) {}
        try { if (wifi?.isHeld == true) wifi?.release() } catch (_: Exception) {}
        wake = null
        wifi = null
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Streaming", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, StreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("WiFiCam streaming")
            .setContentText("Kamera aktif untuk OBS")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(1, n)
        }
    }
}
