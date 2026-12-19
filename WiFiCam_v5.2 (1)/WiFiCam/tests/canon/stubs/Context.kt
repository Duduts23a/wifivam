package android.content

open class Context {
    open fun getSystemService(name: String): Any = error("No Android service in this test.")

    companion object {
        const val USB_SERVICE = "usb"
    }
}
