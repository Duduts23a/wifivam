package android.util
object Log {
    @JvmStatic fun d(tag: String, msg: String): Int { if (System.getenv("WIFICAM_LOG") != null) System.err.println("D/$tag: $msg"); return 0 }
}
