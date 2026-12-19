package com.hec.wificam

import java.io.ByteArrayOutputStream

/** Pecah data Annex-B (00 00 01 / 00 00 00 01) jadi list NAL unit tanpa start code. */
fun splitAnnexB(d: ByteArray): List<ByteArray> {
    val out = ArrayList<ByteArray>()
    var i = 0
    var start = -1
    while (i + 3 <= d.size) {
        if (d[i] == 0.toByte() && d[i + 1] == 0.toByte() && d[i + 2] == 1.toByte()) {
            if (start >= 0) {
                var end = i
                while (end > start && d[end - 1] == 0.toByte()) end--
                if (end > start) out.add(d.copyOfRange(start, end))
            }
            start = i + 3
            i += 3
        } else {
            i++
        }
    }
    if (start in 0 until d.size) out.add(d.copyOfRange(start, d.size))
    return out
}

/**
 * RTP H.264 (RFC 6184, packetization-mode=1), langsung dibungkus interleaved RTSP-over-TCP:
 * '$' + channel(0) + length(2 byte) + paket RTP.
 */
interface Packetizer {
    fun packetize(nals: List<ByteArray>, ts: Int, out: ByteArrayOutputStream)
}

class H264Packetizer(private val ssrc: Int, private val maxPayload: Int = 1400) : Packetizer {
    private var seq = 0

    override fun packetize(nals: List<ByteArray>, ts: Int, out: ByteArrayOutputStream) {
        for ((i, nal) in nals.withIndex()) {
            val lastNal = i == nals.lastIndex
            if (nal.size <= maxPayload) {
                emit(out, lastNal, ts, EMPTY, nal, 0, nal.size)
            } else {
                val hdr = nal[0].toInt() and 0xff
                val indicator = ((hdr and 0xE0) or 28).toByte()
                val type = hdr and 0x1f
                var off = 1
                while (off < nal.size) {
                    val len = minOf(maxPayload - 2, nal.size - off)
                    val first = off == 1
                    val end = off + len >= nal.size
                    val fu = ((if (first) 0x80 else 0) or (if (end) 0x40 else 0) or type).toByte()
                    emit(out, lastNal && end, ts, byteArrayOf(indicator, fu), nal, off, len)
                    off += len
                }
            }
        }
    }

    private fun emit(
        out: ByteArrayOutputStream, marker: Boolean, ts: Int,
        head: ByteArray, data: ByteArray, off: Int, len: Int,
    ) {
        val total = 12 + head.size + len
        out.write(0x24); out.write(0); out.write(total shr 8); out.write(total and 0xff)
        out.write(0x80); out.write((if (marker) 0x80 else 0) or 96)
        out.write(seq shr 8); out.write(seq and 0xff)
        out.write(ts ushr 24); out.write(ts ushr 16); out.write(ts ushr 8); out.write(ts)
        out.write(ssrc ushr 24); out.write(ssrc ushr 16); out.write(ssrc ushr 8); out.write(ssrc)
        out.write(head, 0, head.size)
        out.write(data, off, len)
        seq = (seq + 1) and 0xffff
    }

    private companion object {
        val EMPTY = ByteArray(0)
    }
}

/** RTP H.265 / HEVC (RFC 7798): single NAL atau FU (type 49), dibungkus interleaved RTSP-over-TCP. */
class H265Packetizer(private val ssrc: Int, private val maxPayload: Int = 1400) : Packetizer {
    private var seq = 0

    override fun packetize(nals: List<ByteArray>, ts: Int, out: ByteArrayOutputStream) {
        for ((i, nal) in nals.withIndex()) {
            if (nal.size < 3) continue
            val lastNal = i == nals.lastIndex
            if (nal.size <= maxPayload) {
                emit(out, lastNal, ts, EMPTY, nal, 0, nal.size)
            } else {
                val b0 = nal[0].toInt() and 0xff
                val b1 = nal[1].toInt() and 0xff
                val type = (b0 shr 1) and 0x3f
                val h0 = ((b0 and 0x81) or (49 shl 1)).toByte()
                val h1 = b1.toByte()
                var off = 2
                while (off < nal.size) {
                    val len = minOf(maxPayload - 3, nal.size - off)
                    val first = off == 2
                    val end = off + len >= nal.size
                    val fu = ((if (first) 0x80 else 0) or (if (end) 0x40 else 0) or type).toByte()
                    emit(out, lastNal && end, ts, byteArrayOf(h0, h1, fu), nal, off, len)
                    off += len
                }
            }
        }
    }

    private fun emit(
        out: ByteArrayOutputStream, marker: Boolean, ts: Int,
        head: ByteArray, data: ByteArray, off: Int, len: Int,
    ) {
        val total = 12 + head.size + len
        out.write(0x24); out.write(0); out.write(total shr 8); out.write(total and 0xff)
        out.write(0x80); out.write((if (marker) 0x80 else 0) or 96)
        out.write(seq shr 8); out.write(seq and 0xff)
        out.write(ts ushr 24); out.write(ts ushr 16); out.write(ts ushr 8); out.write(ts)
        out.write(ssrc ushr 24); out.write(ssrc ushr 16); out.write(ssrc ushr 8); out.write(ssrc)
        out.write(head, 0, head.size)
        out.write(data, off, len)
        seq = (seq + 1) and 0xffff
    }

    private companion object {
        val EMPTY = ByteArray(0)
    }
}

object RtpUtil {
    /**
     * Isi ulang sequence number semua paket RTP di dalam [blob] (format '$' ch len + paket RTP) mulai dari [startSeq].
     * Dipanggil saat paket benar-benar dikirim ke client, jadi frame yang dibuang tidak meninggalkan lubang sequence.
     * Mengembalikan sequence berikutnya. Blob harus salinan milik client (tidak dibagi antar client).
     */
    fun renumber(blob: ByteArray, startSeq: Int): Int {
        var pos = 0
        var seq = startSeq and 0xffff
        while (pos + 16 <= blob.size && blob[pos] == 0x24.toByte()) {
            val len = ((blob[pos + 2].toInt() and 0xff) shl 8) or (blob[pos + 3].toInt() and 0xff)
            if (len < 12 || pos + 4 + len > blob.size) break
            blob[pos + 6] = (seq shr 8).toByte()
            blob[pos + 7] = (seq and 0xff).toByte()
            seq = (seq + 1) and 0xffff
            pos += 4 + len
        }
        return seq
    }
}
