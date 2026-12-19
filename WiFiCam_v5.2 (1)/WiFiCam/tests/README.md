# Tes WiFiCam v5.1

Semua tes dijalankan di lingkungan tanpa HP dan tanpa Android SDK/Gradle. Yang diuji adalah kode ASLI `RtspServer.kt`,
`RtpPacketizer.kt`, `AdaptiveBitrate.kt`, `Diag.kt` (dikompilasi dengan stub kecil untuk `android.util.Log/Base64` dan
`android.os.SystemClock`), dengan FFmpeg 6.1.1 sebagai client RTSP (library demuxer yang sama dipakai OBS).

Jalankan ulang (Linux/Mac, butuh JDK 17+, kotlinc 1.9.x, ffmpeg dengan libx264/libx265):

    kotlinc -jvm-target 17 app/src/main/java/com/hec/wificam/{RtspServer,RtpPacketizer,AdaptiveBitrate,Diag}.kt \
        tests/server/stubs/*.kt tests/server/ServerHarness.kt -d out
    java -cp out:kotlin-stdlib.jar harness.ServerHarnessKt <h264|hevc|second|reconnect|stale|slow|timeouts|lifecycle|abr|soak 150>

Tes script OBS (Lua, OBS API tiruan): `pip install lupa && python3 tests/obs/test_lua.py`

Tes parsing JPEG Canon EOS Live View (Kotlin standar):

    kotlinc -jvm-target 17 app/src/main/java/com/hec/wificam/CanonEosLiveView.kt \
        app/src/main/java/com/hec/wificam/CanonEosLiveViewParser.kt \
        tests/canon/stubs/*.kt tests/canon/CanonLiveViewParserHarness.kt -include-runtime -d canon-liveview-test.jar
    java -jar canon-liveview-test.jar

Lihat RESULTS.txt untuk hasil dan angka aktual.
