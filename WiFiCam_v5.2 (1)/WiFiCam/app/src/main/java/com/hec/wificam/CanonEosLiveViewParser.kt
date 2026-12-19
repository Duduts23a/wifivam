package com.hec.wificam

import java.io.IOException

internal object CanonEosLiveViewParser {
    fun extractJpeg(payload: ByteArray): ByteArray {
        var offset = 0
        while (offset + 8 <= payload.size) {
            val length = payload.u32Le(offset)
            val type = payload.u32Le(offset + 4)
            if (length < 8L || length > payload.size - offset) {
                throw IOException("Canon Live View returned a malformed viewfinder block.")
            }
            if (type == 1L || type == 0x0BL) {
                val start = offset + 8
                val end = offset + length.toInt()
                if (end - start < 4 || payload[start] != 0xFF.toByte() || payload[start + 1] != 0xD8.toByte()) {
                    throw IOException("Canon Live View block did not contain a JPEG image.")
                }
                return payload.copyOfRange(start, end)
            }
            offset += length.toInt()
        }
        throw IOException("Canon Live View response did not contain a JPEG image.")
    }

    private fun ByteArray.u32Le(offset: Int): Long =
        (this[offset].toLong() and 0xFF) or
            ((this[offset + 1].toLong() and 0xFF) shl 8) or
            ((this[offset + 2].toLong() and 0xFF) shl 16) or
            ((this[offset + 3].toLong() and 0xFF) shl 24)
}
