package com.hec.wificam

import android.os.SystemClock
import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** VPS (hanya HEVC), SPS, PPS tanpa start code. */
class ParamSets(val vps: ByteArray?, val sps: ByteArray, val pps: ByteArray)

/** Ringkasan kondisi server untuk UI dan adaptive bitrate. */
class ServerStats(
    val totalConnections: Int,   // semua koneksi yang pernah masuk (kumulatif, termasuk yang ditolak)
    val activeClients: Int,      // koneksi yang sedang terbuka (belum ditolak / ditutup)
    val playingClients: Int,     // client yang sudah PLAY
    val rejected: Int,           // client yang ditolak karena batas client
    val droppedFrames: Int,      // frame yang dibuang karena antrean macet (kumulatif)
    val skippedWaitingKey: Int,  // frame yang tidak dikirim karena menunggu keyframe (setelah PLAY / setelah drop)
    val dropEvents: Int,         // berapa kali antrean dibuang
    val queueAgeMs: Long,        // umur frame tertua di antrean (backlog), diukur saat frame baru masuk
    val queueBytes: Int,         // isi antrean saat ini
    val writeMsLast: Long,       // durasi write+flush socket terakhir
    val writeMsAvg: Long,        // rata-rata bergerak durasi write
    val writeMsPeak: Long,       // durasi write terlama sejak snapshot sebelumnya
    val bytesSent: Long,         // total byte terkirim (kumulatif)
    val state: String,
    val lastEvent: String,
)

/**
 * RTSP server minimal (H.264 atau HEVC, RTP over TCP interleaved).
 * UDP sengaja ditolak (461) supaya OBS/FFmpeg otomatis fallback ke TCP yang stabil.
 *
 * Kebijakan client: maksimal [maxClients] (default 1). Client baru ditolak (503) hanya kalau client lama masih sehat;
 * kalau client lama basi (tidak ada write sukses / request baru dalam [healthyWindowMs]), client lama diganti.
 * Ini yang membuat OBS bisa reconnect tanpa harus menunggu koneksi lama expired.
 *
 * Antrean kirim dibatasi umur ([bufferMs]) DAN ukuran ([maxQueueBytes]). Sequence number RTP diisi ulang saat paket
 * benar-benar dikirim, jadi frame yang dibuang tidak membuat lubang sequence di sisi OBS.
 */
class RtspServer(
    private val port: Int,
    private val streamPath: String,
    private val hevc: Boolean,
    private val bufferMs: Int,
    private val getParams: () -> ParamSets?,
    private val needKeyFrame: () -> Unit,
    private val maxQueueBytes: Int = 4 * 1024 * 1024,
    private val maxClients: Int = 1,
    private val handshakeTimeoutMs: Int = 10_000,
    private val idleTimeoutMs: Int = 65_000,
    private val writeStallMs: Long = 5_000,
    private val healthyWindowMs: Long = 3_000,
) {
    private var server: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Client>()
    private val packetizer: Packetizer =
        if (hevc) H265Packetizer(ssrc = 0x57494649) else H264Packetizer(ssrc = 0x57494649)

    private val started = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val admitLock = Any()
    private var acceptThread: Thread? = null
    private var watchThread: Thread? = null

    @Volatile private var running = false
    private var basePts = -1L
    private var lastPtsUs = 0L
    private var lastKeyReq = 0L

    // Statistik (ditulis dari beberapa thread, dibaca UI / service)
    private val totalConn = AtomicInteger()
    private val rejectedCount = AtomicInteger()
    private val droppedFramesCount = AtomicInteger()
    private val skippedCount = AtomicInteger()
    private val dropEventsCount = AtomicInteger()
    private val bytesSentTotal = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var queueAge = 0L
    @Volatile private var writeLast = 0L
    @Volatile private var writeAvg = 0L
    @Volatile private var writePeak = 0L
    @Volatile var lastEvent = "belum ada koneksi"
        private set

    val playingClients: Int get() = clients.count { it.playing }
    val activeClients: Int get() = clients.count { !it.rejected && !it.closed.get() }

    private fun event(msg: String) {
        lastEvent = msg
        Diag.event("rtsp", msg)
    }

    /** Minta keyframe, dibatasi sekali per 1,5 detik supaya drop tidak memicu lingkaran keyframe besar. */
    private fun requestKey(force: Boolean = false) {
        val n = SystemClock.elapsedRealtime()
        if (force || n - lastKeyReq > 1500) {
            lastKeyReq = n
            try { needKeyFrame() } catch (e: Exception) { Diag.event("rtsp", "needKeyFrame gagal: ${e.message}") }
        }
    }

    fun stats(consumePeak: Boolean = false): ServerStats {
        val live = clients.filter { !it.rejected && !it.closed.get() }
        val playing = live.count { it.playing }
        val peak = writePeak
        if (consumePeak) writePeak = 0L
        return ServerStats(
            totalConnections = totalConn.get(),
            activeClients = live.size,
            playingClients = playing,
            rejected = rejectedCount.get(),
            droppedFrames = droppedFramesCount.get(),
            skippedWaitingKey = skippedCount.get(),
            dropEvents = dropEventsCount.get(),
            queueAgeMs = queueAge,
            queueBytes = live.sumOf { it.queuedBytes.get() },
            writeMsLast = writeLast,
            writeMsAvg = writeAvg,
            writeMsPeak = peak,
            bytesSent = bytesSentTotal.get(),
            state = when {
                !running -> "berhenti"
                playing > 0 -> "streaming ke $playing client"
                live.isNotEmpty() -> "client terhubung, belum PLAY"
                else -> "menunggu client"
            },
            lastEvent = lastEvent,
        )
    }

    /** Boleh dipanggil sekali per instance. Melempar exception kalau port tidak bisa dibuka. */
    fun start() {
        check(started.compareAndSet(false, true)) { "RtspServer sudah pernah distart" }
        val s = ServerSocket()
        try {
            s.reuseAddress = true
            s.bind(InetSocketAddress(port))
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            started.set(false)
            throw e
        }
        server = s
        running = true
        acceptThread = Thread({ acceptLoop(s) }, "rtsp-accept").also { it.isDaemon = true; it.start() }
        watchThread = Thread({ watchLoop() }, "rtsp-watch").also { it.isDaemon = true; it.start() }
        event("server aktif di port $port (${if (hevc) "HEVC" else "H.264"}, maks $maxClients client)")
    }

    /** Aman dipanggil berkali-kali dan dari thread mana pun. */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        running = false
        try { server?.close() } catch (_: Exception) {}
        for (c in clients) c.close("server berhenti")
        clients.clear()
        for (t in listOf(acceptThread, watchThread)) {
            if (t != null && t != Thread.currentThread()) {
                try { t.join(1000) } catch (_: InterruptedException) {}
            }
        }
        event("server berhenti")
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val sock: Socket
            try {
                sock = s.accept()
            } catch (e: IOException) {
                if (running) {
                    Diag.event("rtsp", "accept error: ${e.message}")
                    try { Thread.sleep(100) } catch (_: InterruptedException) {}
                    continue
                }
                break
            }
            try {
                admit(sock)
            } catch (e: Exception) {
                Diag.event("rtsp", "gagal memproses koneksi: ${e.javaClass.simpleName} ${e.message}")
                try { sock.close() } catch (_: Exception) {}
            }
        }
    }

    /** Terima atau tolak koneksi baru sesuai kebijakan maxClients. */
    private fun admit(sock: Socket) {
        totalConn.incrementAndGet()
        val who = sock.inetAddress?.hostAddress ?: "?"
        var reject = false
        synchronized(admitLock) {
            val live = clients.filter { !it.rejected && !it.closed.get() }
            if (live.size >= maxClients) {
                val stale = live.filter { !it.healthy(healthyWindowMs) }.minByOrNull { it.connectedAtNs }
                if (stale != null) {
                    stale.close("diganti client baru (client lama tidak aktif)")
                    event("client lama tidak aktif diganti oleh $who")
                } else {
                    reject = true
                }
            }
        }
        val c = Client(sock, reject)
        clients.add(c)
        if (reject) {
            rejectedCount.incrementAndGet()
            event("client $who ditolak (sudah ada $maxClients client aktif)")
        } else {
            event("koneksi masuk dari $who")
        }
        c.start()
    }

    /** Pemantau: tutup client yang write-nya macet terlalu lama (socket Java tidak punya write timeout). */
    private fun watchLoop() {
        while (running) {
            try { Thread.sleep(500) } catch (_: InterruptedException) { break }
            val now = System.nanoTime()
            for (c in clients) {
                val ws = c.writeStartNs
                if (ws != 0L && (now - ws) / 1_000_000L > writeStallMs) {
                    c.close("write macet > ${writeStallMs}ms")
                }
            }
        }
    }

    /** Dipanggil dari thread encoder untuk tiap frame. */
    fun pushFrame(nals: List<ByteArray>, ptsUs: Long, isKey: Boolean) {
        if (!running || playingClients == 0) return
        if (basePts < 0) basePts = ptsUs
        val p = if (ptsUs < lastPtsUs) lastPtsUs else ptsUs // timestamp tidak pernah mundur
        lastPtsUs = p
        val ts = (((p - basePts) * 9) / 100).toInt() // 90 kHz
        val bo = ByteArrayOutputStream(nals.sumOf { it.size } + 512)
        packetizer.packetize(nals, ts, bo)
        val blob = bo.toByteArray()
        for (c in clients) c.offer(blob, isKey)
    }

    private class Item(val t: Long, val blob: ByteArray)

    private inner class Client(val sock: Socket, val rejected: Boolean) {
        val closed = AtomicBoolean(false)
        val connectedAtNs = System.nanoTime()
        val queuedBytes = AtomicInteger()
        @Volatile var lastRxNs = connectedAtNs
        @Volatile var lastWriteOkNs = 0L
        @Volatile var writeStartNs = 0L
        @Volatile var playing = false
        @Volatile private var waitKey = true
        @Volatile private var waitSinceNs = connectedAtNs
        private val queue = ArrayBlockingQueue<Item>(600)
        private val session = (100000000 + (Math.random() * 899999999).toInt()).toString()
        private var nextSeq = (Math.random() * 65535).toInt()
        private val who = sock.inetAddress?.hostAddress ?: "?"
        private var input: DataInputStream? = null
        private var output: BufferedOutputStream? = null
        private val lock = Any()
        private var readThread: Thread? = null
        private var writeThread: Thread? = null

        /** Sehat = baru terhubung, atau ada write sukses / request masuk dalam [windowMs]. */
        fun healthy(windowMs: Long): Boolean {
            if (closed.get()) return false
            val now = System.nanoTime()
            val ref = if (playing) maxOf(lastWriteOkNs, connectedAtNs) else maxOf(lastRxNs, connectedAtNs)
            val win = if (playing) windowMs else maxOf(windowMs, 10_000L)
            if (playing && writeStartNs != 0L && (now - writeStartNs) / 1_000_000L > windowMs) return false
            return (now - ref) / 1_000_000L < win
        }

        fun start() {
            try {
                sock.tcpNoDelay = true
                sock.keepAlive = true
                sock.sendBufferSize = 1 shl 17
                sock.soTimeout = handshakeTimeoutMs
                // Tandai sebagai video (WMM AC_VI) supaya lebih diprioritaskan saat udara WiFi padat
                try { sock.trafficClass = 0xA0 } catch (_: Exception) {}
                input = DataInputStream(BufferedInputStream(sock.getInputStream()))
                output = BufferedOutputStream(sock.getOutputStream(), 65536)
            } catch (e: Exception) {
                close("gagal menyiapkan socket: ${e.message}")
                return
            }
            readThread = Thread({ readLoop() }, "rtsp-read").also { it.isDaemon = true; it.start() }
            if (!rejected) {
                writeThread = Thread({ writeLoop() }, "rtsp-write").also { it.isDaemon = true; it.start() }
            }
        }

        fun offer(blob: ByteArray, key: Boolean) {
            if (!playing || closed.get() || rejected) return
            val now = System.nanoTime()
            if (waitKey) {
                if (!key) {
                    skippedCount.incrementAndGet()
                    if ((now - waitSinceNs) / 1_000_000L > 2500) {
                        waitSinceNs = now
                        requestKey(force = true) // keyframe tidak datang: minta lagi
                    }
                    return
                }
                clearQueue()
                waitKey = false
            }
            val oldestMs = queue.peek()?.let { (now - it.t) / 1_000_000L } ?: 0L
            queueAge = oldestMs
            val overBytes = queuedBytes.get() + blob.size > maxQueueBytes
            if (oldestMs > bufferMs || overBytes || !queue.offer(Item(now, blob))) {
                // macet lebih lama dari bufferMs (atau antrean kepenuhan): buang antrean, tunggu keyframe baru
                val n = clearQueue() + 1
                droppedFramesCount.addAndGet(n)
                dropEventsCount.incrementAndGet()
                waitKey = true
                waitSinceNs = now
                requestKey()
                Diag.eventLimited(
                    "drop", 1000, "queue",
                    "buang $n frame (umur ${oldestMs}ms, ${queuedBytes.get() / 1024}KB, batas ${bufferMs}ms/${maxQueueBytes / 1024}KB)"
                )
            } else {
                queuedBytes.addAndGet(blob.size)
            }
        }

        private fun clearQueue(): Int {
            var n = 0
            while (true) {
                val it = queue.poll() ?: break
                queuedBytes.addAndGet(-it.blob.size)
                n++
            }
            return n
        }

        fun close(reason: String = "ditutup") {
            if (!closed.compareAndSet(false, true)) return
            playing = false
            try { sock.close() } catch (_: Exception) {}
            clearQueue()
            queuedBytes.set(0)
            clients.remove(this)
            val rt = readThread
            val wt = writeThread
            if (wt != null && wt != Thread.currentThread()) wt.interrupt()
            if (rt != null && rt != Thread.currentThread()) rt.interrupt()
            if (!rejected) event("client $who: $reason")
        }

        private fun writeLoop() {
            val out = output ?: return
            try {
                while (!closed.get()) {
                    val item = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    queuedBytes.addAndGet(-item.blob.size)
                    val data = item.blob.copyOf() // salinan milik client ini, aman untuk diisi ulang sequence-nya
                    nextSeq = RtpUtil.renumber(data, nextSeq)
                    val t0 = System.nanoTime()
                    writeStartNs = t0
                    synchronized(lock) {
                        out.write(data)
                        out.flush()
                    }
                    val t1 = System.nanoTime()
                    writeStartNs = 0L
                    lastWriteOkNs = t1
                    val ms = (t1 - t0) / 1_000_000L
                    writeLast = ms
                    writeAvg = (writeAvg * 8 + ms * 2) / 10 // EMA alpha 0,2
                    if (ms > writePeak) writePeak = ms
                    bytesSentTotal.addAndGet(data.size.toLong())
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                close("kirim gagal: ${e.javaClass.simpleName}")
            } finally {
                writeStartNs = 0L
            }
        }

        private fun readLoop() {
            val inp = input ?: return
            try {
                while (!closed.get()) {
                    val first = inp.read()
                    if (first < 0) {
                        close("client menutup koneksi")
                        return
                    }
                    lastRxNs = System.nanoTime()
                    if (first == 0x24) { // RTCP interleaved dari client: abaikan
                        inp.readUnsignedByte()
                        val len = inp.readUnsignedShort()
                        inp.readFully(ByteArray(len))
                        lastRxNs = System.nanoTime()
                        continue
                    }
                    val text = readRequest(inp, first)
                    lastRxNs = System.nanoTime()
                    handle(text)
                }
            } catch (e: SocketTimeoutException) {
                close(if (playing) "tidak ada aktivitas ${idleTimeoutMs / 1000}s" else "handshake timeout")
            } catch (e: InterruptedException) {
            } catch (e: Exception) {
                close("koneksi putus: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
            }
        }

        private fun readRequest(inp: DataInputStream, first: Int): String {
            val sb = StringBuilder()
            sb.append(first.toChar())
            while (!sb.endsWith("\r\n\r\n")) {
                val b = inp.read()
                if (b < 0) throw IOException("eof")
                sb.append(b.toChar())
                if (sb.length > 16384) throw IOException("request terlalu besar")
            }
            return sb.toString()
        }

        private fun handle(text: String) {
            val lines = text.split("\r\n")
            val parts = lines[0].split(" ")
            val method = parts.getOrNull(0) ?: return
            val headers = HashMap<String, String>()
            for (l in lines.drop(1)) {
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            headers["content-length"]?.toIntOrNull()?.let {
                if (it in 1..65536) input?.readFully(ByteArray(it))
            }
            val cseq = headers["cseq"] ?: "0"
            if (!rejected) lastEvent = "$method dari $who"

            if (rejected) { // client kedua: jawab 503 lalu tutup, tanpa mengganggu client yang sedang jalan
                reply(cseq, 503, listOf("Retry-After: 3"))
                close("ditolak")
                return
            }

            when (method) {
                "OPTIONS" -> reply(cseq, 200, listOf("Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER"))
                "DESCRIBE" -> describe(cseq)
                "SETUP" -> {
                    val tr = headers["transport"] ?: ""
                    if (tr.contains("interleaved")) {
                        reply(
                            cseq, 200,
                            listOf("Transport: RTP/AVP/TCP;unicast;interleaved=0-1", "Session: $session;timeout=60")
                        )
                    } else {
                        event("SETUP UDP dari $who ditolak, minta client pakai TCP")
                        reply(cseq, 461) // paksa fallback ke TCP
                    }
                }
                "PLAY" -> {
                    reply(cseq, 200, listOf("Session: $session", "Range: npt=0.000-"))
                    clearQueue()
                    waitKey = true
                    waitSinceNs = System.nanoTime()
                    lastWriteOkNs = System.nanoTime()
                    playing = true
                    try { sock.soTimeout = idleTimeoutMs } catch (_: Exception) {}
                    requestKey(force = true)
                    event("PLAY ok dari $who")
                }
                "TEARDOWN" -> {
                    reply(cseq, 200, listOf("Session: $session"))
                    close("TEARDOWN")
                }
                "GET_PARAMETER", "SET_PARAMETER" -> reply(cseq, 200, listOf("Session: $session"))
                else -> reply(cseq, 405)
            }
        }

        private fun describe(cseq: String) {
            var p = getParams()
            var tries = 0
            while (p == null && tries < 30 && !closed.get()) {
                Thread.sleep(100)
                p = getParams()
                tries++
            }
            if (p == null) {
                event("DESCRIBE gagal: parameter video belum dari encoder")
                reply(cseq, 503)
                return
            }
            val b64 = { b: ByteArray -> Base64.encodeToString(b, Base64.NO_WRAP) }
            val host = sock.localAddress?.hostAddress ?: "0.0.0.0"
            val media: String
            val vpsBytes = p.vps
            if (hevc && vpsBytes != null) {
                media = "a=rtpmap:96 H265/90000\r\n" +
                    "a=fmtp:96 sprop-vps=${b64(vpsBytes)};sprop-sps=${b64(p.sps)};sprop-pps=${b64(p.pps)}\r\n"
            } else {
                if (p.sps.size < 4) {
                    reply(cseq, 503)
                    return
                }
                val profile = "%02X%02X%02X".format(
                    p.sps[1].toInt() and 0xff, p.sps[2].toInt() and 0xff, p.sps[3].toInt() and 0xff
                )
                media = "a=rtpmap:96 H264/90000\r\n" +
                    "a=fmtp:96 packetization-mode=1;profile-level-id=$profile;" +
                    "sprop-parameter-sets=${b64(p.sps)},${b64(p.pps)}\r\n"
            }
            val sdp = "v=0\r\n" +
                "o=- 0 0 IN IP4 $host\r\n" +
                "s=WiFiCam\r\n" +
                "c=IN IP4 0.0.0.0\r\n" +
                "t=0 0\r\n" +
                "m=video 0 RTP/AVP 96\r\n" +
                media +
                "a=control:streamid=0\r\n"
            reply(
                cseq, 200,
                listOf("Content-Base: rtsp://$host:$port/$streamPath/", "Content-Type: application/sdp"),
                sdp
            )
        }

        private fun reply(cseq: String, code: Int, headers: List<String> = emptyList(), body: String? = null) {
            val out = output ?: return
            val reason = when (code) {
                200 -> "OK"
                405 -> "Method Not Allowed"
                461 -> "Unsupported Transport"
                503 -> "Service Unavailable"
                else -> "Error"
            }
            val sb = StringBuilder()
            sb.append("RTSP/1.0 $code $reason\r\nCSeq: $cseq\r\n")
            for (h in headers) sb.append(h).append("\r\n")
            if (body != null) sb.append("Content-Length: ${body.toByteArray().size}\r\n")
            sb.append("\r\n")
            if (body != null) sb.append(body)
            synchronized(lock) {
                out.write(sb.toString().toByteArray())
                out.flush()
            }
        }
    }
}
