package harness

import com.hec.wificam.*
import java.io.*
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

// ---------------------------------------------------------------- klip uji (dibuat dengan ffmpeg libx264/libx265)

class Au(val nals: List<ByteArray>, val key: Boolean)
class Clip(val aus: List<Au>, val sps: ByteArray, val pps: ByteArray, val vps: ByteArray?, val fps: Int, val hevc: Boolean)

fun nalType(n: ByteArray, hevc: Boolean) = if (hevc) (n[0].toInt() shr 1) and 0x3f else n[0].toInt() and 0x1f

fun genClip(hevc: Boolean, w: Int, h: Int, fps: Int, sec: Int, kbps: Int): Clip {
    val f = File("/tmp/clip_${if (hevc) "h265" else "h264"}_${w}x${h}_${fps}_${kbps}.bin")
    if (!f.exists() || f.length() == 0L) {
        val enc = if (hevc) listOf("-c:v", "libx265", "-preset", "ultrafast", "-x265-params",
            "keyint=${fps * 2}:min-keyint=${fps * 2}:aud=1:repeat-headers=1:log-level=error")
        else listOf("-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-x264-params",
            "keyint=${fps * 2}:min-keyint=${fps * 2}:aud=1:repeat-headers=1")
        val cmd = listOf("ffmpeg", "-y", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
            "testsrc2=size=${w}x${h}:rate=$fps", "-t", "$sec") + enc +
            listOf("-b:v", "${kbps}k", "-maxrate", "${kbps}k", "-bufsize", "${kbps / 4}k", "-pix_fmt", "yuv420p",
                "-f", if (hevc) "hevc" else "h264", f.absolutePath)
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes()
        check(p.waitFor() == 0) { "ffmpeg gen gagal: ${String(out)}" }
    }
    val nals = splitAnnexB(f.readBytes())
    val aus = ArrayList<Au>()
    var cur = ArrayList<ByteArray>()
    var sps: ByteArray? = null; var pps: ByteArray? = null; var vps: ByteArray? = null
    fun flush() {
        if (cur.isEmpty()) return
        val key = cur.any { val t = nalType(it, hevc); if (hevc) t in 19..21 else t == 5 }
        aus.add(Au(cur, key)); cur = ArrayList()
    }
    for (n in nals) {
        val t = nalType(n, hevc)
        val aud = if (hevc) t == 35 else t == 9
        if (aud) { flush(); continue }
        if (hevc) { if (t == 32 && vps == null) vps = n; if (t == 33 && sps == null) sps = n; if (t == 34 && pps == null) pps = n }
        else { if (t == 7 && sps == null) sps = n; if (t == 8 && pps == null) pps = n }
        cur.add(n)
    }
    flush()
    return Clip(aus, sps!!, pps!!, vps, fps, hevc)
}

// ---------------------------------------------------------------- pengumpan frame (meniru thread encoder)

class Feeder(private val server: RtspServer, private val clip: Clip) {
    @Volatile var running = true
    val pushed = AtomicLong()
    private var th: Thread? = null
    fun start() {
        th = thread(name = "feeder") {
            var i = 0L
            val t0 = System.nanoTime()
            val frameNs = 1_000_000_000L / clip.fps
            while (running) {
                val au = clip.aus[(i % clip.aus.size).toInt()]
                val due = t0 + i * frameNs
                val wait = (due - System.nanoTime()) / 1_000_000L
                if (wait > 0) Thread.sleep(wait)
                server.pushFrame(au.nals, i * 1_000_000L / clip.fps, au.key)
                pushed.incrementAndGet(); i++
            }
        }
    }
    fun stop() { running = false; th?.join(2000) }
}

// ---------------------------------------------------------------- client mentah + analisis RTP

class RtpAnalysis {
    var packets = 0; var bytes = 0L
    var seqGaps = 0; var tsRegress = 0
    var aus = 0; var jumps = 0; var badRecovery = 0
    private var lastSeq = -1; private var lastTs = -1L
    private var curTs = -1L; private var curTypes = ArrayList<Int>()
    private var needKeyNext = false
    private var frameTicks = 3000L
    fun setFrameTicks(t: Long) { frameTicks = t }
    private fun isKeyAu(t: List<Int>, hevc: Boolean) = if (hevc) t.any { it in 19..21 } else t.any { it == 5 }
    var hevc = false
    private fun closeAu() {
        if (curTs < 0) return
        aus++
        if (needKeyNext) { if (!isKeyAu(curTypes, hevc)) badRecovery++; needKeyNext = false }
    }
    fun onPacket(p: ByteArray, len: Int) {
        if (len < 13) return
        packets++; bytes += len
        val seq = ((p[2].toInt() and 0xff) shl 8) or (p[3].toInt() and 0xff)
        val ts = ((p[4].toLong() and 0xff) shl 24) or ((p[5].toLong() and 0xff) shl 16) or ((p[6].toLong() and 0xff) shl 8) or (p[7].toLong() and 0xff)
        if (lastSeq >= 0 && seq != ((lastSeq + 1) and 0xffff)) seqGaps++
        lastSeq = seq
        if (lastTs >= 0 && ts < lastTs) tsRegress++
        if (ts != curTs) {
            closeAu()
            if (lastTs >= 0 && ts - lastTs > frameTicks * 3 / 2) { jumps++; needKeyNext = true } // ada frame dibuang
            curTs = ts; curTypes = ArrayList()
        }
        lastTs = ts
        val b0 = p[12].toInt() and 0xff
        if (!hevc) {
            val t = b0 and 0x1f
            if (t == 28) { val fu = p[13].toInt() and 0xff; if (fu and 0x80 != 0) curTypes.add(fu and 0x1f) } else curTypes.add(t)
        } else {
            val t = (b0 shr 1) and 0x3f
            if (t == 49) { val fu = p[14].toInt() and 0xff; if (fu and 0x80 != 0) curTypes.add(fu and 0x3f) } else curTypes.add(t)
        }
    }
    fun finish() { closeAu() }
}

class Raw(val port: Int) : Closeable {
    val sock = Socket("127.0.0.1", port)
    val inp = DataInputStream(BufferedInputStream(sock.getInputStream(), 1 shl 16))
    val out: OutputStream = sock.getOutputStream()
    var cseq = 1
    fun send(method: String, extra: String = "") {
        val s = "$method rtsp://127.0.0.1:$port/live RTSP/1.0\r\nCSeq: ${cseq++}\r\n$extra\r\n"
        out.write(s.toByteArray()); out.flush()
    }
    fun readResp(): Pair<Int, String> {
        val sb = StringBuilder()
        while (!sb.endsWith("\r\n\r\n")) { val b = inp.read(); if (b < 0) return Pair(-1, sb.toString()); sb.append(b.toChar()) }
        val head = sb.toString()
        val code = head.substringAfter(' ').substringBefore(' ').toIntOrNull() ?: -1
        val cl = Regex("Content-Length: (\\d+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)?.toInt() ?: 0
        if (cl > 0) { val b = ByteArray(cl); inp.readFully(b); return Pair(code, head + String(b)) }
        return Pair(code, head)
    }
    /** Mengembalikan kode status langkah pertama yang bukan 200, atau 200 kalau sampai PLAY. */
    fun handshake(): Int {
        send("OPTIONS"); var r = readResp(); if (r.first != 200) return r.first
        send("DESCRIBE", "Accept: application/sdp\r\n"); r = readResp(); if (r.first != 200) return r.first
        send("SETUP", "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n"); r = readResp(); if (r.first != 200) return r.first
        send("PLAY", "Range: npt=0.000-\r\n"); r = readResp(); return r.first
    }
    /** Baca stream interleaved selama [ms]; [throttleBps] > 0 = baca lambat. */
    fun readRtp(ms: Long, an: RtpAnalysis, throttleBps: Long = 0) {
        val end = System.currentTimeMillis() + ms
        val buf = ByteArray(70000)
        sock.soTimeout = 2000
        var windowStart = System.nanoTime(); var windowBytes = 0L
        try {
            while (System.currentTimeMillis() < end) {
                val b = inp.read(); if (b < 0) break
                if (b != 0x24) continue
                inp.readUnsignedByte(); val len = inp.readUnsignedShort(); inp.readFully(buf, 0, len)
                an.onPacket(buf, len)
                if (throttleBps > 0) {
                    windowBytes += len
                    val needNs = windowBytes * 1_000_000_000L / throttleBps
                    val sleepMs = (needNs - (System.nanoTime() - windowStart)) / 1_000_000L
                    if (sleepMs > 0) Thread.sleep(sleepMs)
                }
            }
        } catch (_: java.net.SocketTimeoutException) {} catch (_: IOException) {}
        an.finish()
    }
    override fun close() { try { sock.close() } catch (_: Exception) {} }
}

// ---------------------------------------------------------------- ffmpeg sebagai client (demuxer yang sama dengan OBS)

class Ff(val proc: Process, private val reader: Thread, private val buf: StringBuffer, val startNs: Long) {
    fun frames(): Int = Regex("frame=\\s*(\\d+)").findAll(buf).lastOrNull()?.groupValues?.get(1)?.toInt() ?: 0
    fun errors(): List<String> = buf.toString().split('\n', '\r').filter {
        val l = it.lowercase(); (l.contains("error") || l.contains("missed") || l.contains("corrupt") || l.contains("non-existing")) && !l.contains("error while decoding stream #0:0: invalid data found when processing input") }
    fun log(): String = buf.toString()
    fun waitFor(timeoutMs: Long): Int { if (!proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) { proc.destroyForcibly(); proc.waitFor() }; reader.join(1000); return proc.exitValue() }
    fun kill() { proc.destroyForcibly(); proc.waitFor(); reader.join(500) }
}

fun startFfmpeg(port: Int, seconds: Int): Ff {
    val cmd = listOf("ffmpeg", "-hide_banner", "-nostdin", "-loglevel", "warning", "-stats", "-rtsp_transport", "tcp",
        "-i", "rtsp://127.0.0.1:$port/live", "-t", "$seconds", "-f", "null", "-")
    val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
    val buf = StringBuffer()
    val t = thread(name = "ff-reader") { val r = p.inputStream.reader(); val c = CharArray(4096); while (true) { val n = r.read(c); if (n < 0) break; buf.append(c, 0, n) } }
    return Ff(p, t, buf, System.nanoTime())
}

// ---------------------------------------------------------------- util

fun mkServer(port: Int, clip: Clip, bufferMs: Int = 1000, maxQueueBytes: Int = 4 shl 20, keyReq: AtomicInteger = AtomicInteger(),
             handshakeMs: Int = 10_000, idleMs: Int = 65_000, stallMs: Long = 5_000, healthyMs: Long = 3_000, maxClients: Int = 1) =
    RtspServer(port, "live", clip.hevc, bufferMs, { ParamSets(clip.vps, clip.sps, clip.pps) }, { keyReq.incrementAndGet() },
        maxQueueBytes, maxClients, handshakeMs, idleMs, stallMs, healthyMs)

fun fds() = File("/proc/self/fd").list()?.size ?: -1
fun rtspThreads() = Thread.getAllStackTraces().keys.count { it.isAlive && (it.name.startsWith("rtsp-") || it.name == "feeder") }
fun heapMb() = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576
fun r(name: String, ok: Boolean, detail: String) { println((if (ok) "PASS " else "FAIL ") + name + " | " + detail); System.out.flush() }
fun kbps(bytes: Long, sec: Double) = (bytes * 8 / 1000.0 / sec).toInt()

// ---------------------------------------------------------------- tes

fun tBaseline(hevc: Boolean, w: Int, h: Int, kb: Int, genSec: Int, runSec: Int, port: Int) {
    val name = "${if (hevc) "HEVC" else "H.264"} ${w}x${h}@30 ${kb}kbps ${runSec}s"
    val clip = genClip(hevc, w, h, 30, genSec, kb)
    val keyReq = AtomicInteger()
    val srv = mkServer(port, clip, keyReq = keyReq); srv.start()
    val feeder = Feeder(srv, clip); feeder.start()
    Thread.sleep(500)
    val ff = startFfmpeg(port, runSec)
    val samples = ArrayList<ServerStats>()
    val t0 = System.nanoTime()
    while (ff.proc.isAlive && (System.nanoTime() - t0) / 1e9 < runSec + 12) { Thread.sleep(1000); samples.add(srv.stats(true)) }
    ff.waitFor(5000)
    val st = srv.stats()
    feeder.stop(); srv.stop()
    val expected = (runSec - 2) * 30
    val peakQ = samples.maxOfOrNull { it.queueAgeMs } ?: 0
    val peakW = samples.maxOfOrNull { it.writeMsPeak } ?: 0
    val avgW = if (samples.isEmpty()) 0 else samples.map { it.writeMsAvg }.average().toInt()
    val bps = kbps(st.bytesSent, runSec.toDouble() + 1.0)
    r("BASELINE $name", ff.frames() >= expected && st.droppedFrames == 0,
        "ffmpeg frames=${ff.frames()} (min $expected) drop=${st.droppedFrames} queueAgeMax=${peakQ}ms writePeak=${peakW}ms writeAvg=${avgW}ms " +
            "terkirim~${bps}kbps keyReq=${keyReq.get()} ffErrors=${ff.errors().size}")
    if (ff.errors().isNotEmpty()) println("   ffmpeg: " + ff.errors().take(3))
}

fun tSecondClient(port: Int) {
    val clip = genClip(false, 1280, 720, 30, 8, 4000)
    val srv = mkServer(port, clip); srv.start()
    val feeder = Feeder(srv, clip); feeder.start(); Thread.sleep(300)
    val a = startFfmpeg(port, 10)
    Thread.sleep(3000)
    val b = Raw(port)
    val codeB = try { b.handshake() } catch (e: Exception) { -2 }
    b.close()
    a.waitFor(15000)
    val st = srv.stats()
    feeder.stop(); srv.stop()
    r("CLIENT KEDUA DITOLAK", codeB == 503 && st.rejected >= 1 && a.frames() >= 200,
        "client B status=$codeB rejected=${st.rejected} client A frames=${a.frames()} total koneksi=${st.totalConnections}")
}

fun tReconnect(port: Int) {
    val clip = genClip(false, 1280, 720, 30, 8, 4000)
    val srv = mkServer(port, clip); srv.start()
    val feeder = Feeder(srv, clip); feeder.start(); Thread.sleep(300)
    val a = startFfmpeg(port, 30)
    Thread.sleep(4000)
    val framesA = a.frames()
    val tKill = System.nanoTime()
    a.kill() // meniru OBS crash / kabel dicabut: koneksi mati tanpa TEARDOWN
    val b = startFfmpeg(port, 6)
    var firstFrameMs = -1L
    while (System.nanoTime() - tKill < 15e9) { if (b.frames() > 0) { firstFrameMs = (System.nanoTime() - tKill) / 1_000_000L; break }; Thread.sleep(50) }
    b.waitFor(15000)
    val st = srv.stats()
    feeder.stop(); srv.stop()
    r("RECONNECT SETELAH CLIENT MATI", firstFrameMs in 0..8000 && b.frames() >= 100,
        "A frames sebelum mati=$framesA | B frame pertama ${firstFrameMs}ms setelah A mati, B total=${b.frames()} | rejected=${st.rejected} total koneksi=${st.totalConnections}")
}

fun tStaleTakeover(port: Int) {
    val clip = genClip(false, 1280, 720, 30, 8, 6000)
    val srv = mkServer(port, clip, stallMs = 3000, healthyMs = 2000); srv.start()
    val feeder = Feeder(srv, clip); feeder.start(); Thread.sleep(300)
    val c = Raw(port); val code = c.handshake()
    // c berhenti membaca (half-open): socket tetap terbuka
    val t0 = System.nanoTime()
    Thread.sleep(500)
    var firstMs = -1L
    var d: Ff? = null
    // coba sambung berkali-kali seperti OBS (reconnect delay 1 detik) sampai diterima
    var attempts = 0
    while (System.nanoTime() - t0 < 40e9) {
        attempts++
        val f = startFfmpeg(port, 4)
        Thread.sleep(2500)
        if (f.frames() > 0) { d = f; firstMs = (System.nanoTime() - t0) / 1_000_000L; break }
        f.kill(); Thread.sleep(1000)
    }
    d?.waitFor(8000)
    val st = srv.stats()
    c.close(); feeder.stop(); srv.stop()
    r("CLIENT BASI DIGANTI", code == 200 && firstMs > 0,
        "PLAY client C=$code | client D berhasil setelah ${firstMs}ms (percobaan=$attempts) frames D=${d?.frames()} | rejected=${st.rejected} drop=${st.droppedFrames}")
}

fun tSlowClient(port: Int) {
    val clip = genClip(false, 1280, 720, 30, 10, 8000)
    val keyReq = AtomicInteger()
    val srv = mkServer(port, clip, bufferMs = 500, maxQueueBytes = 2 shl 20, keyReq = keyReq); srv.start()
    val feeder = Feeder(srv, clip); feeder.start(); Thread.sleep(300)
    val c = Raw(port); val code = c.handshake()
    val an = RtpAnalysis(); an.setFrameTicks(3000)
    val samples = ArrayList<ServerStats>()
    val mon = thread { repeat(16) { Thread.sleep(1000); samples.add(srv.stats(true)) } }
    c.readRtp(16000, an, throttleBps = 250_000) // ~2 Mbps: jauh di bawah bitrate stream
    mon.join()
    val st = srv.stats()
    c.close(); feeder.stop(); srv.stop()
    val maxQB = samples.maxOfOrNull { it.queueBytes } ?: 0
    val maxAge = samples.maxOfOrNull { it.queueAgeMs } ?: 0
    r("CLIENT LAMBAT: drop terkendali + RTP valid", code == 200 && st.droppedFrames > 0 && maxQB <= (2 shl 20) + 100_000 && an.seqGaps == 0 && an.tsRegress == 0 && an.badRecovery == 0,
        "drop=${st.droppedFrames} (${st.dropEvents} kejadian) queueBytesMax=${maxQB / 1024}KB (batas 2048KB) queueAgeMax=${maxAge}ms writePeak=${samples.maxOfOrNull { it.writeMsPeak }}ms | " +
            "RTP: paket=${an.packets} seqGap=${an.seqGaps} tsMundur=${an.tsRegress} lompatan=${an.jumps} pemulihanBukanKeyframe=${an.badRecovery} keyReq=${keyReq.get()}")
}

fun tTimeouts(port: Int) {
    val clip = genClip(false, 1280, 720, 30, 8, 4000)
    val srv = mkServer(port, clip, handshakeMs = 2000); srv.start()
    val idle = Raw(port)
    Thread.sleep(300)
    val during = srv.stats().activeClients
    Thread.sleep(2600)
    val after = srv.stats().activeClients
    idle.close()
    // koneksi diputus mendadak di tengah handshake
    val x = Raw(port); x.send("OPTIONS"); x.readResp(); x.close(); Thread.sleep(300)
    val afterAbort = srv.stats().activeClients
    srv.stop()
    r("TIMEOUT HANDSHAKE + PUTUS MENDADAK", during == 1 && after == 0 && afterAbort == 0, "aktif saat idle=$during, setelah timeout=$after, setelah putus mendadak=$afterAbort")
}

fun tLifecycle(port: Int) {
    val clip = genClip(false, 1280, 720, 30, 8, 4000)
    val f0 = fds(); val t0 = rtspThreads()
    var okAll = true; var firstErr = ""
    repeat(20) { i ->
        val srv = mkServer(port, clip)
        try {
            srv.start()
            val fe = Feeder(srv, clip); fe.start()
            val c = Raw(port); val code = c.handshake()
            val an = RtpAnalysis(); c.readRtp(400, an)
            c.close(); fe.stop(); srv.stop(); srv.stop() // stop() ganda harus aman
            if (code != 200 || an.packets == 0) { okAll = false; firstErr = "siklus $i code=$code packets=${an.packets}" }
        } catch (e: Exception) { okAll = false; firstErr = "siklus $i: ${e.javaClass.simpleName} ${e.message}"; srv.stop() }
    }
    Thread.sleep(1500)
    val doubleStart = try { val s = mkServer(port, clip); s.start(); s.stop(); try { s.start(); false } catch (_: IllegalStateException) { true } } catch (e: Exception) { false }
    val portBusy = try { val a = mkServer(port, clip); a.start(); val b = mkServer(port, clip); val thrown = try { b.start(); false } catch (_: Exception) { true }; a.stop(); b.stop(); thrown } catch (e: Exception) { false }
    val f1 = fds(); val t1 = rtspThreads()
    r("LIFECYCLE 20 siklus start/stop", okAll && doubleStart && portBusy && f1 <= f0 + 2 && t1 <= t0,
        "fd $f0->$f1, thread rtsp/feeder $t0->$t1, start ganda ditolak=$doubleStart, port terpakai melempar error=$portBusy ${firstErr}")
}

fun tSoak(sec: Int, port: Int) {
    val clip = genClip(false, 1920, 1080, 30, 12, 10000)
    val srv = mkServer(port, clip); srv.start()
    val feeder = Feeder(srv, clip); feeder.start(); Thread.sleep(300)
    val f0 = fds(); val h0 = heapMb()
    val ff = startFfmpeg(port, sec)
    var maxQ = 0L; var maxW = 0L; var drops = 0; var samples = 0
    var lastFrames = 0; var stalls = 0
    val t0 = System.nanoTime()
    while (ff.proc.isAlive && (System.nanoTime() - t0) / 1e9 < sec + 15) {
        Thread.sleep(5000)
        val s = srv.stats(true); samples++
        maxQ = maxOf(maxQ, s.queueAgeMs); maxW = maxOf(maxW, s.writeMsPeak); drops = s.droppedFrames
        val fr = ff.frames(); if (fr == lastFrames) stalls++; lastFrames = fr
    }
    ff.waitFor(5000)
    val st = srv.stats()
    feeder.stop(); srv.stop()
    val f1 = fds(); val h1 = heapMb()
    r("SOAK ${sec}s 1080p30 H.264 (termasuk keepalive RTSP)", ff.frames() >= (sec - 3) * 30 && drops == 0 && stalls == 0,
        "frames=${ff.frames()} (min ${(sec - 3) * 30}) drop=$drops queueAgeMax=${maxQ}ms writePeak=${maxW}ms terkirim~${kbps(st.bytesSent, sec.toDouble())}kbps stallSampel=$stalls fd $f0->$f1 heapMB $h0->${h1} ffErrors=${ff.errors().size}")
    if (ff.errors().isNotEmpty()) println("   ffmpeg: " + ff.errors().take(3))
}

// ---------------------------------------------------------------- simulasi adaptive bitrate (jam palsu)

fun tAbr() {
    var now = 0L
    val applied = ArrayList<Pair<Long, Int>>()
    val abr = AdaptiveBitrate(12000, 0, { applied.add(Pair(now, it)) }, { println("   t=${now / 1000}s $it") }, { now })
    fun s(q: Long, w: Long, drops: Int, cap: Float = 30f, enc: Float = 30f, rssi: Int = -55, link: Int = 400, clients: Int = 1) =
        NetSample(q, w, drops, cap, enc, 30, 1000, rssi, link, clients)
    fun run(sec: Int, sample: () -> NetSample) { repeat(sec * 2) { now += 500; abr.update(sample()) } }

    println("-- skenario 1: stabil 30 dtk, tidak boleh ada perubahan")
    run(30) { s(20, 10, 0) }
    val noChange = abr.currentKbps == 12000
    println("-- skenario 2: macet 20 dtk dengan sinyal lemah (NETWORK), lalu pulih")
    run(20) { s(700, 400, 1, rssi = -75, link = 90) }
    val afterCongest = abr.currentKbps
    val causeNet = abr.lastCause
    run(60) { s(30, 10, 0) }
    val afterRecover = abr.currentKbps
    println("-- skenario 3: osilasi (jaringan buruk-bagus bergantian tiap 15 dtk) → jeda naik harus makin lama")
    val before = applied.size
    repeat(6) { run(15) { s(700, 400, 1, rssi = -75, link = 90) }; run(15) { s(30, 10, 0) } }
    val changes3 = applied.size - before
    println("-- skenario 4: client tidak ada → tidak ada adaptasi")
    val ab2 = AdaptiveBitrate(12000, 0, { }, { }, { now })
    repeat(100) { now += 500; ab2.update(s(900, 500, 3, clients = 0)) }
    println("-- skenario 5: encoder lambat (kamera 30fps, encoder 20fps, jaringan bagus)")
    val ab3 = AdaptiveBitrate(12000, 0, { }, { }, { now })
    var cause5 = Cause.NONE
    repeat(20) { now += 500; cause5 = ab3.update(s(20, 10, 0, cap = 30f, enc = 20f)) }
    println("-- skenario 6: sinyal kuat tapi antrean macet → CLIENT (OBS/PC atau udara padat)")
    val ab4 = AdaptiveBitrate(12000, 0, { }, { }, { now })
    var cause6 = Cause.NONE
    repeat(6) { now += 500; cause6 = ab4.update(s(800, 400, 1, rssi = -50, link = 600)) }
    val floorOk = abr.currentKbps >= abr.minKbps
    r("ABR histeresis", noChange && afterCongest < 12000 && afterCongest >= abr.minKbps && causeNet == Cause.NETWORK && afterRecover > afterCongest && floorOk &&
        ab2.currentKbps == 12000 && cause5 == Cause.ENCODER && ab3.currentKbps < 12000 && cause6 == Cause.CLIENT,
        "stabil=$noChange macet:12000→$afterCongest (min ${abr.minKbps}) penyebab=$causeNet pulih→$afterRecover osilasi: $changes3 perubahan dalam 180 dtk, tanpa client=${ab2.currentKbps} encoder=$cause5 sinyalKuat=$cause6")
}

fun main(args: Array<String>) {
    val which = args.getOrElse(0) { "all" }
    val port = 18554
    when (which) {
        "h264" -> tBaseline(false, 1920, 1080, 10000, 12, 20, port)
        "hevc" -> tBaseline(true, 1280, 720, 5000, 8, 15, port)
        "second" -> tSecondClient(port)
        "reconnect" -> tReconnect(port)
        "stale" -> tStaleTakeover(port)
        "slow" -> tSlowClient(port)
        "timeouts" -> tTimeouts(port)
        "lifecycle" -> tLifecycle(port)
        "soak" -> tSoak(args.getOrElse(1) { "120" }.toInt(), port)
        "abr" -> tAbr()
        else -> println("tes tidak dikenal")
    }
    System.exit(0)
}
