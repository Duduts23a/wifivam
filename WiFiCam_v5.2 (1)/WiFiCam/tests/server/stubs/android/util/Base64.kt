package android.util
object Base64 {
    const val NO_WRAP = 2
    @JvmStatic fun encodeToString(b: ByteArray, flags: Int): String = java.util.Base64.getEncoder().encodeToString(b)
}
