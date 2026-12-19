package com.hec.wificam

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable
import java.io.IOException

internal class CanonEosLiveView private constructor(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
) : Closeable {

    data class CameraInfo(val model: String, val operations: Set<Int>)

    private var transactionId = 0L
    private var sessionOpen = false
    private var remoteMode = false
    private var liveViewActive = false
    private var closed = false
    @Volatile private var transportFailed = false

    @Synchronized
    fun start(): CameraInfo {
        val deviceInfo = transactIn(OP_GET_DEVICE_INFO, emptyList(), transaction = 0L)
            ?: throw IOException("Canon camera returned no PTP device information.")
        val info = parseDeviceInfo(deviceInfo)
        if (info.vendorExtensionId != CANON_VENDOR_EXTENSION_ID) {
            throw IOException("USB camera is not a Canon EOS PTP camera.")
        }
        val required = setOf(
            OP_SET_DEVICE_PROP_VALUE_EX,
            OP_SET_REMOTE_MODE,
            OP_SET_EVENT_MODE,
            OP_GET_EVENT,
            OP_GET_VIEWFINDER_DATA,
        )
        val missing = required - info.operations
        if (missing.isNotEmpty()) {
            throw IOException("Canon camera does not support USB Live View (missing ${missing.joinToString { "0x%04X".format(it) }}).")
        }

        try {
            transactionId = 1L
            transact(OP_OPEN_SESSION, listOf(1L))
            sessionOpen = true
            transact(OP_SET_REMOTE_MODE, listOf(1L))
            remoteMode = true
            transact(OP_SET_EVENT_MODE, listOf(1L))
            transactIn(OP_GET_EVENT, emptyList())
            setProperty(PROP_EVF_MODE, 1L, 2)
            liveViewActive = true
            setProperty(PROP_EVF_OUTPUT_DEVICE, 2L, 4)
        } catch (e: Exception) {
            close()
            throw e
        }

        return CameraInfo(info.model.ifBlank { "Canon EOS" }, info.operations)
    }

    @Synchronized
    fun readFrame(): ByteArray {
        check(liveViewActive && !closed) { "Canon USB Live View is not active." }
        val deadline = System.currentTimeMillis() + LIVE_VIEW_READY_TIMEOUT_MS
        var retryMs = 10L
        while (true) {
            try {
                val payload = transactIn(
                    OP_GET_VIEWFINDER_DATA,
                    listOf(VIEWFINDER_REQUEST_BYTES, 0L, 0L),
                    maxPayload = MAX_VIEWFINDER_RESPONSE_BYTES,
                ) ?: throw IOException("Canon camera returned no Live View data.")
                return CanonEosLiveViewParser.extractJpeg(payload)
            } catch (e: PtpResponseException) {
                if (e.code != RESPONSE_DEVICE_BUSY && e.code != RESPONSE_VIEWFINDER_NOT_READY) throw e
                if (System.currentTimeMillis() >= deadline) throw e
                Thread.sleep(retryMs)
                retryMs = (retryMs + 10L).coerceAtMost(100L)
            }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        if (liveViewActive && !transportFailed) {
            runCatching { setProperty(PROP_EVF_OUTPUT_DEVICE, 0L, 4) }
            if (!transportFailed) runCatching { setProperty(PROP_EVF_MODE, 0L, 2) }
            liveViewActive = false
        }
        if (remoteMode && !transportFailed) {
            runCatching { transact(OP_SET_EVENT_MODE, listOf(0L)) }
            if (!transportFailed) runCatching { transact(OP_SET_REMOTE_MODE, listOf(0L)) }
            remoteMode = false
        }
        if (sessionOpen && !transportFailed) {
            runCatching { transact(OP_CLOSE_SESSION, emptyList()) }
            sessionOpen = false
        }
        closed = true
        runCatching { connection.releaseInterface(usbInterface) }
        connection.close()
    }

    private fun setProperty(code: Int, value: Long, valueBytes: Int) {
        val payload = ByteArray(8 + valueBytes)
        payload.putU32Le(0, payload.size.toLong())
        payload.putU32Le(4, code.toLong())
        repeat(valueBytes) { payload[8 + it] = (value ushr (8 * it)).toByte() }
        transactDataOut(OP_SET_DEVICE_PROP_VALUE_EX, payload)
    }

    private fun transact(
        operation: Int,
        parameters: List<Long>,
    ) {
        transactIn(operation, parameters)
    }

    private fun transactIn(
        operation: Int,
        parameters: List<Long>,
        transaction: Long = nextTransactionId(),
        maxPayload: Int = MAX_METADATA_BYTES,
    ): ByteArray? {
        check(!closed) { "Canon USB connection is closed." }
        writeContainer(TYPE_COMMAND, operation, transaction, parameters)
        val first = readContainer(maxPayload)
        val data = when (first.type) {
            TYPE_DATA -> {
                if (first.code != operation || first.transaction != transaction) {
                    throw IOException("Unexpected PTP data container for operation 0x%04X.".format(first.code))
                }
                first.payload
            }
            TYPE_RESPONSE -> {
                checkResponse(first)
                return null
            }
            else -> throw IOException("Unexpected PTP container type ${first.type}.")
        }
        val response = readContainer(MAX_METADATA_BYTES)
        checkResponse(response, operation, transaction)
        return data
    }

    private fun transactDataOut(operation: Int, payload: ByteArray) {
        check(!closed) { "Canon USB connection is closed." }
        val id = nextTransactionId()
        writeContainer(TYPE_COMMAND, operation, id, emptyList())
        writeContainer(TYPE_DATA, operation, id, emptyList(), payload)
        checkResponse(readContainer(MAX_METADATA_BYTES), operation, id)
    }

    private fun checkResponse(container: Container, operation: Int? = null, id: Long? = null) {
        if (container.type != TYPE_RESPONSE) throw IOException("Expected a PTP response container.")
        if (operation != null && (container.code != operation || container.transaction != id)) {
            throw IOException("PTP response does not match operation 0x%04X.".format(operation))
        }
        if (container.code != RESPONSE_OK) throw PtpResponseException(container.code)
    }

    private fun nextTransactionId(): Long = transactionId++.also {
        if (transactionId > 0xFFFF_FFFFL) transactionId = 1L
    }

    private fun writeContainer(
        type: Int,
        code: Int,
        id: Long,
        parameters: List<Long>,
        payload: ByteArray = ByteArray(0),
    ) {
        val header = ByteArray(PTP_HEADER_BYTES + parameters.size * 4)
        header.putU32Le(0, (header.size + payload.size).toLong())
        header.putU16Le(4, type)
        header.putU16Le(6, code)
        header.putU32Le(8, id)
        parameters.forEachIndexed { index, value ->
            require(value in 0..0xFFFF_FFFFL) { "PTP parameter is outside UINT32." }
            header.putU32Le(12 + index * 4, value)
        }
        writeAll(header)
        if (payload.isNotEmpty()) writeAll(payload)
    }

    private fun readContainer(maxPayload: Int): Container {
        val header = readExact(PTP_HEADER_BYTES)
        val length = header.u32Le(0)
        val type = header.u16Le(4)
        val code = header.u16Le(6)
        val id = header.u32Le(8)
        if (length < PTP_HEADER_BYTES || length - PTP_HEADER_BYTES > maxPayload) {
            throw IOException("PTP container payload length $length exceeds the allowed limit.")
        }
        val payloadBytes = (length - PTP_HEADER_BYTES).toInt()
        return Container(type, code, id, readExact(payloadBytes))
    }

    private fun readExact(size: Int): ByteArray {
        val result = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val count = connection.bulkTransfer(input, result, offset, size - offset, USB_TIMEOUT_MS)
            if (count <= 0) {
                transportFailed = true
                throw IOException("USB PTP read failed (result $count).")
            }
            offset += count
        }
        return result
    }

    private fun writeAll(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = connection.bulkTransfer(output, bytes, offset, bytes.size - offset, USB_TIMEOUT_MS)
            if (count <= 0) {
                transportFailed = true
                throw IOException("USB PTP write failed (result $count).")
            }
            offset += count
        }
    }

    private data class Container(
        val type: Int,
        val code: Int,
        val transaction: Long,
        val payload: ByteArray,
    )

    private data class DeviceInfo(val vendorExtensionId: Long, val operations: Set<Int>, val model: String)

    private fun parseDeviceInfo(data: ByteArray): DeviceInfo {
        val cursor = PtpCursor(data)
        cursor.u16()
        val vendorExtensionId = cursor.u32()
        cursor.u16()
        cursor.string()
        cursor.u16()
        val operations = cursor.u16Array().toSet()
        cursor.u16Array()
        cursor.u16Array()
        cursor.u16Array()
        cursor.u16Array()
        cursor.string()
        val model = cursor.string()
        cursor.string()
        cursor.string()
        return DeviceInfo(vendorExtensionId, operations, model)
    }

    private class PtpCursor(private val data: ByteArray) {
        private var offset = 0

        fun u16(): Int {
            requireRemaining(2)
            return data.u16Le(offset).also { offset += 2 }
        }

        fun u32(): Long {
            requireRemaining(4)
            return data.u32Le(offset).also { offset += 4 }
        }

        fun u16Array(): List<Int> {
            val count = u32()
            if (count > data.size / 2) throw IOException("Malformed PTP device-info array.")
            return List(count.toInt()) { u16() }
        }

        fun string(): String {
            requireRemaining(1)
            val count = data[offset++].toInt() and 0xFF
            if (count == 0) return ""
            val byteCount = count * 2
            requireRemaining(byteCount)
            val value = String(data, offset, byteCount - 2, Charsets.UTF_16LE)
            offset += byteCount
            return value
        }

        private fun requireRemaining(size: Int) {
            if (size < 0 || offset > data.size - size) throw IOException("Malformed PTP device-info data.")
        }
    }

    companion object {
        const val CANON_VENDOR_ID = 0x04A9
        private const val PTP_HEADER_BYTES = 12
        private const val TYPE_COMMAND = 1
        private const val TYPE_DATA = 2
        private const val TYPE_RESPONSE = 3
        private const val RESPONSE_OK = 0x2001
        private const val RESPONSE_DEVICE_BUSY = 0x2019
        private const val RESPONSE_VIEWFINDER_NOT_READY = 0xA102
        private const val OP_GET_DEVICE_INFO = 0x1001
        private const val OP_OPEN_SESSION = 0x1002
        private const val OP_CLOSE_SESSION = 0x1003
        private const val OP_SET_DEVICE_PROP_VALUE_EX = 0x9110
        private const val OP_SET_REMOTE_MODE = 0x9114
        private const val OP_SET_EVENT_MODE = 0x9115
        private const val OP_GET_EVENT = 0x9116
        private const val OP_GET_VIEWFINDER_DATA = 0x9153
        private const val PROP_EVF_OUTPUT_DEVICE = 0xD1B0
        private const val PROP_EVF_MODE = 0xD1B1
        private const val CANON_VENDOR_EXTENSION_ID = 0x0000000BL
        private const val VIEWFINDER_REQUEST_BYTES = 0x00200000L
        private const val MAX_METADATA_BYTES = 1024 * 1024
        private const val MAX_VIEWFINDER_RESPONSE_BYTES = 8 * 1024 * 1024
        private const val LIVE_VIEW_READY_TIMEOUT_MS = 2500L
        private const val USB_TIMEOUT_MS = 1200

        fun findDevice(manager: UsbManager): UsbDevice? =
            manager.deviceList.values.firstOrNull { it.isCanonPtpDevice() }

        fun hasPtpPermission(manager: UsbManager): Boolean =
            findDevice(manager)?.let(manager::hasPermission) == true

        fun open(context: Context, device: UsbDevice): CanonEosLiveView {
            val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
            if (device.vendorId != CANON_VENDOR_ID || !device.isCanonPtpDevice()) {
                throw IOException("Selected USB device is not a Canon PTP camera.")
            }
            if (!manager.hasPermission(device)) {
                throw IOException("USB permission is required for ${device.productName ?: "the Canon camera"}.")
            }
            val ptpInterface = (0 until device.interfaceCount)
                .map(device::getInterface)
                .firstOrNull {
                    it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE &&
                        it.interfaceSubclass == 1 && it.interfaceProtocol == 1
                } ?: throw IOException("Canon camera does not expose a USB PTP interface.")
            val input = ptpInterface.bulkEndpoint(UsbConstants.USB_DIR_IN)
                ?: throw IOException("Canon PTP interface has no bulk IN endpoint.")
            val output = ptpInterface.bulkEndpoint(UsbConstants.USB_DIR_OUT)
                ?: throw IOException("Canon PTP interface has no bulk OUT endpoint.")
            val connection = manager.openDevice(device)
                ?: throw IOException("Android could not open the Canon camera USB device.")
            if (!connection.claimInterface(ptpInterface, true)) {
                connection.close()
                throw IOException("Android could not claim the Canon camera PTP interface.")
            }
            return CanonEosLiveView(connection, ptpInterface, input, output)
        }

        private fun UsbDevice.isCanonPtpDevice(): Boolean =
            vendorId == CANON_VENDOR_ID && (0 until interfaceCount).any {
                val candidate = getInterface(it)
                candidate.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE &&
                    candidate.interfaceSubclass == 1 && candidate.interfaceProtocol == 1
            }

        private fun UsbInterface.bulkEndpoint(direction: Int): UsbEndpoint? =
            (0 until endpointCount)
                .map(::getEndpoint)
                .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == direction }
    }
}

private class PtpResponseException(val code: Int) :
    IOException("Canon camera returned PTP response 0x%04X.".format(code))

internal class CanonUsbUnavailableException(message: String) : IOException(message)

private fun ByteArray.putU16Le(offset: Int, value: Int) {
    this[offset] = value.toByte()
    this[offset + 1] = (value ushr 8).toByte()
}

private fun ByteArray.putU32Le(offset: Int, value: Long) {
    repeat(4) { this[offset + it] = (value ushr (8 * it)).toByte() }
}

private fun ByteArray.u16Le(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

private fun ByteArray.u32Le(offset: Int): Long =
    (this[offset].toLong() and 0xFF) or
        ((this[offset + 1].toLong() and 0xFF) shl 8) or
        ((this[offset + 2].toLong() and 0xFF) shl 16) or
        ((this[offset + 3].toLong() and 0xFF) shl 24)

