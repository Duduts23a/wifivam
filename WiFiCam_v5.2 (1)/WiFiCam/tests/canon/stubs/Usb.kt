package android.hardware.usb

object UsbConstants {
    const val USB_CLASS_STILL_IMAGE = 6
    const val USB_DIR_IN = 128
    const val USB_DIR_OUT = 0
    const val USB_ENDPOINT_XFER_BULK = 2
}

class UsbDevice(
    val vendorId: Int,
    val productName: String?,
    val deviceName: String,
    private val interfaces: List<UsbInterface>,
) {
    val interfaceCount: Int get() = interfaces.size
    fun getInterface(index: Int): UsbInterface = interfaces[index]
}

class UsbDeviceConnection {
    fun claimInterface(usbInterface: UsbInterface, force: Boolean): Boolean = true
    fun releaseInterface(usbInterface: UsbInterface): Boolean = true
    fun close() = Unit
    fun bulkTransfer(endpoint: UsbEndpoint, buffer: ByteArray, offset: Int, length: Int, timeout: Int): Int = -1
}

class UsbEndpoint(val type: Int, val direction: Int)

class UsbInterface(
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    private val endpoints: List<UsbEndpoint>,
) {
    val endpointCount: Int get() = endpoints.size
    fun getEndpoint(index: Int): UsbEndpoint = endpoints[index]
}

class UsbManager(
    val deviceList: Map<String, UsbDevice> = emptyMap(),
) {
    fun hasPermission(device: UsbDevice): Boolean = true
    fun openDevice(device: UsbDevice): UsbDeviceConnection = UsbDeviceConnection()
}
