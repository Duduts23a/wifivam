package com.hec.wificam

import java.io.IOException

fun main() {
    val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
    check(CanonEosLiveViewParser.extractJpeg(block(0x0E, byteArrayOf(0x10, 0x20)) + block(0x0B, jpeg)).contentEquals(jpeg))
    expectFailure("missing JPEG") {
        CanonEosLiveViewParser.extractJpeg(block(0x0E, byteArrayOf(1, 2, 3, 4)))
    }
    expectFailure("invalid JPEG marker") {
        CanonEosLiveViewParser.extractJpeg(block(0x01, byteArrayOf(1, 2, 3, 4)))
    }
    expectFailure("short block length") {
        CanonEosLiveViewParser.extractJpeg(byteArrayOf(6, 0, 0, 0, 1, 0, 0, 0))
    }
    expectFailure("truncated block") {
        CanonEosLiveViewParser.extractJpeg(byteArrayOf(20, 0, 0, 0, 1, 0, 0, 0))
    }
    println("PASS Canon EOS Live View JPEG block parser")
}

private fun block(type: Int, bytes: ByteArray): ByteArray =
    ByteArray(8 + bytes.size).also { result ->
        result.putU32Le(0, result.size)
        result.putU32Le(4, type)
        bytes.copyInto(result, 8)
    }

private fun expectFailure(label: String, action: () -> Unit) {
    val thrown = runCatching(action).exceptionOrNull()
    check(thrown is IOException) { "$label should fail with IOException, got $thrown" }
}

private fun ByteArray.putU32Le(offset: Int, value: Int) {
    repeat(4) { this[offset + it] = (value ushr (8 * it)).toByte() }
}
