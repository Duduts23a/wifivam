package com.hec.wificam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Camera2 + kontrol manual (ISO, shutter, EV, WB, fokus, zoom, torch) + preview.
 * Mode normal: Camera2 -> MediaCodec H.264 -> callback NAL per frame.
 * Mode previewOnly: hanya preview (dipakai UI sebelum Start), tanpa encoder.
 */
class CameraEncoder(
    private val context: Context,
    private val cfg: StreamConfig,
    private val pro: ProSettings,
    private val onFrame: (nals: List<ByteArray>, ptsUs: Long, isKey: Boolean) -> Unit,
    private val fail: (String) -> Unit,
    private val previewOnly: Boolean = false,
) {
    private val camThread = HandlerThread("wificam-camera").also { it.start() }
    private val camHandler = Handler(camThread.looper)
    private var codec: MediaCodec? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var drain: Thread? = null
    private var usbFrameThread: Thread? = null
    private var encSurface: Surface? = null
    @Volatile private var previewSurface: Surface? = null
    private val previewSurfaceLock = Any()
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var canonLiveView: CanonEosLiveView? = null
    private var cameraChars: CameraCharacteristics? = null
    private var activeArray: Rect? = null
    private var builder: CaptureRequest.Builder? = null
    private var previewDisabled = false
    private var pendingRelease: SurfaceTexture? = null
    private var cameraMgr: CameraManager? = null
    private var cameraId: String? = null
    private var openAttempts = 0
    private val closedLatch = CountDownLatch(1)

    @Volatile private var running = false
    private val startedFlag = AtomicBoolean(false)
    private val stoppedFlag = AtomicBoolean(false)

    // Metrik (diperbarui tiap ~1 detik lewat sampleMetrics())
    private val capFrames = AtomicInteger()
    private val encFrames = AtomicInteger()
    private val encBytes = AtomicLong()
    private var lastMetricNs = System.nanoTime()
    @Volatile var captureFps = 0f
        private set
    @Volatile var encoderFps = 0f
        private set
    @Volatile var actualKbps = 0
        private set
    @Volatile var encoderErrors = 0
        private set
    @Volatile var lastEncoderError = ""
        private set
    @Volatile var encoderName = ""
        private set
    @Volatile var encoderHardware = false
        private set
    @Volatile var effFps = cfg.fps
        private set
    @Volatile var effKbps = cfg.bitrateKbps
        private set
    /** Koreksi yang dilakukan karena batas kamera/encoder (ditampilkan ke pengguna, tidak diam-diam). */
    val notes = CopyOnWriteArrayList<String>()

    @Volatile var sps: ByteArray? = null
        private set

    @Volatile var pps: ByteArray? = null
        private set

    @Volatile var vps: ByteArray? = null
        private set

    @Volatile var usingHevc = false
        private set

    @Volatile var previewTextureAttached: SurfaceTexture? = null
        private set

    @Volatile var hasFlash = false
        private set

    @Volatile var previewUnavailable = false
        private set

    @Volatile var caps: CameraCaps? = null
        private set

    @Volatile var info: String = ""
        private set

    // Nilai terakhir dari kamera (untuk tampilan AUTO)
    @Volatile var lastIso = 0
        private set

    @Volatile var lastExposureNs = 0L
        private set

    @Volatile var lastFocus = 0f
        private set

    /** true kalau kamera yang dipakai adalah kamera USB / eksternal (capture card UVC). */
    @Volatile var isExternal = false
        private set

    @Volatile var sensorOrientation = 0
        private set

    var actualSize: Size = Size(cfg.width, cfg.height)
        private set

    var previewSize: Size = Size(1280, 720)
        private set

    private fun note(msg: String) {
        notes.add(msg)
        Diag.event("kamera", msg)
    }

    /**
     * Start aman: dipanggil sekali per instance. Kalau gagal di tengah jalan, semua resource yang sudah dibuka
     * dibersihkan dan exception dilempar ke pemanggil (tidak ada thread/kamera yang tertinggal).
     */
    @SuppressLint("MissingPermission")
    fun start() {
        check(startedFlag.compareAndSet(false, true)) { "CameraEncoder sudah pernah distart" }
        try {
            startInternal()
        } catch (e: Exception) {
            Diag.event("kamera", "start gagal: ${e.javaClass.simpleName} ${e.message}")
            stop()
            throw e
        }
    }

    @SuppressLint("MissingPermission")
    private fun startInternal() {
        if (cfg.directUsb) {
            startCanonUsb()
            return
        }
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val wanted = when {
            cfg.external -> CameraCharacteristics.LENS_FACING_EXTERNAL
            cfg.front -> CameraCharacteristics.LENS_FACING_FRONT
            else -> CameraCharacteristics.LENS_FACING_BACK
        }
        val ids = mgr.cameraIdList
        val matched = ids.firstOrNull { mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted }
        val id = when {
            matched != null -> matched
            cfg.external -> throw IllegalStateException(
                "Kamera USB belum terdeteksi. Colok capture card / kamera USB (UVC) dan pastikan HP mendukung kamera eksternal lewat Camera2."
            )
            ids.isEmpty() -> throw IllegalStateException("Kamera tidak ditemukan di HP ini")
            else -> ids.first().also { note("Kamera ${if (cfg.front) "depan" else "belakang"} tidak ada, memakai kamera id $it") }
        }
        cameraMgr = mgr
        cameraId = id

        val chars = mgr.getCameraCharacteristics(id)
        cameraChars = chars
        isExternal = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        caps = buildCaps(chars)

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("Kamera tidak memberi daftar resolusi")
        val sizes = map.getOutputSizes(MediaCodec::class.java) ?: emptyArray()
        if (sizes.isEmpty()) throw IllegalStateException("Kamera tidak mendukung keluaran untuk encoder video")

        // ---- Validasi resolusi / FPS / bitrate terhadap kamera DAN encoder sebelum apa pun dibuka ----
        val mime = if (cfg.codec == 1 && hevcAvailable()) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        if (cfg.codec == 1 && mime != MediaFormat.MIMETYPE_VIDEO_HEVC) note("HEVC tidak tersedia di HP ini, memakai H.264")
        val picked = if (previewOnly) null else pickEncoder(mime)
        if (!previewOnly && picked == null) throw IllegalStateException("Tidak ada encoder video ($mime) di HP ini")
        if (picked != null) {
            encoderName = picked.name
            encoderHardware = isHardware(picked)
            if (!encoderHardware) note("Encoder software dipakai (${picked.name}): lebih berat dan panas, kualitas/FPS bisa turun")
        }
        val vc = picked?.getCapabilitiesForType(mime)?.videoCapabilities

        val want = cfg.width * cfg.height
        val candidates = sizes.sortedWith(
            compareByDescending<Size> { it.width == cfg.width && it.height == cfg.height }
                .thenByDescending { it.width * it.height <= want }
                .thenByDescending { if (it.width * it.height <= want) it.width * it.height else -it.width * it.height }
        )
        var chosen: Size? = null
        for (sz in candidates) {
            if (vc == null || vc.isSizeSupported(sz.width, sz.height)) { chosen = sz; break }
        }
        actualSize = chosen ?: candidates.first()
        if (actualSize.width != cfg.width || actualSize.height != cfg.height) {
            note("Resolusi ${cfg.width}x${cfg.height} tidak tersedia, memakai ${actualSize.width}x${actualSize.height}")
        }

        var fps = cfg.fps
        val minDur = map.getOutputMinFrameDuration(MediaCodec::class.java, actualSize)
        if (minDur > 0) {
            val camMax = (1_000_000_000.0 / minDur).toInt()
            if (fps > camMax) { note("Kamera maksimal ${camMax}fps di ${actualSize.width}x${actualSize.height}, FPS diturunkan dari $fps"); fps = camMax }
        }
        if (vc != null) {
            val encMax = try { vc.getSupportedFrameRatesFor(actualSize.width, actualSize.height).upper.toInt() } catch (_: Exception) { fps }
            if (fps > encMax) { note("Encoder maksimal ${encMax}fps di ${actualSize.width}x${actualSize.height}, FPS diturunkan dari $fps"); fps = encMax }
        }
        effFps = fps.coerceAtLeast(1)
        var kb = cfg.bitrateKbps
        if (vc != null) {
            val br = vc.bitrateRange
            val lo = br.lower / 1000
            val hi = br.upper / 1000
            if (kb > hi) { note("Bitrate ${kb / 1000}Mbps di atas batas encoder, diturunkan ke ${hi / 1000}Mbps"); kb = hi }
            if (kb < lo) { note("Bitrate dinaikkan ke batas minimum encoder"); kb = lo }
        }
        effKbps = kb

        // Preview besar (full screen) kalau stream <= 1080p, kalau 4K dibatasi supaya kombinasi stream tetap didukung
        val cap = if (actualSize.width <= 1920) 1920 else 1280
        val ratio = actualSize.width.toFloat() / actualSize.height
        val pv = map.getOutputSizes(SurfaceTexture::class.java)?.filter { it.width <= cap } ?: emptyList()
        previewSize = pv.filter { abs(it.width.toFloat() / it.height - ratio) < 0.02f }
            .maxByOrNull { it.width * it.height }
            ?: pv.maxByOrNull { it.width * it.height }
            ?: Size(1280, 720)

        info = buildInfo(mgr, id, chars)
        running = true
        if (!previewOnly) {
            val c = createEncoder(actualSize, picked)
            encSurface = c.createInputSurface()
            c.start()
            codec = c
            lastMetricNs = System.nanoTime()
            drain = Thread({ drainLoop(c) }, "wificam-drain").also { it.isDaemon = true; it.start() }
            Diag.event("encoder", "${encoderName.ifEmpty { "?" }} hw=$encoderHardware ${if (usingHevc) "HEVC" else "H.264"} " +
                "${actualSize.width}x${actualSize.height}@$effFps ${effKbps / 1000.0}Mbps")
        }
        openCamera()
    }

    private fun startCanonUsb() {
        val usb = context.getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
        val device = CanonEosLiveView.findDevice(usb)
            ?: throw CanonUsbUnavailableException(
                "Canon camera USB tidak terdeteksi. Sambungkan kamera dengan kabel USB-OTG."
            )
        val source = CanonEosLiveView.open(context, device)
        canonLiveView = source

        val wantHevc = cfg.codec == 1 && hevcAvailable()
        val mime = if (wantHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        var picked = pickEncoder(mime)
        if (picked == null && wantHevc) picked = pickEncoder(MediaFormat.MIMETYPE_VIDEO_AVC)
        if (picked == null) throw IllegalStateException("Tidak ada encoder video yang kompatibel di HP ini.")
        encoderName = picked.name
        encoderHardware = isHardware(picked)
        if (!encoderHardware) note("Encoder software dipakai (${picked.name}): beban CPU dan panas bisa meningkat")

        val selectedMime = if (picked.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } &&
            wantHevc
        ) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val videoCaps = picked.getCapabilitiesForType(selectedMime).videoCapabilities
        val requested = Size(cfg.width and -2, cfg.height and -2)
        val candidates = listOf(
            requested,
            Size(1920, 1080),
            Size(1280, 720),
            Size(960, 540),
            Size(640, 480),
        ).distinct().filter { it.width <= requested.width && it.height <= requested.height }
        actualSize = candidates.firstOrNull { videoCaps.isSizeSupported(it.width, it.height) }
            ?: throw IllegalStateException("Encoder tidak mendukung resolusi ${cfg.width}x${cfg.height} atau resolusi lebih rendah.")
        previewSize = actualSize
        effFps = cfg.fps.coerceAtLeast(1)
        val fpsRange = try {
            videoCaps.getSupportedFrameRatesFor(actualSize.width, actualSize.height)
        } catch (_: Exception) {
            null
        }
        if (fpsRange != null) {
            val supportedFps = effFps.coerceIn(fpsRange.lower.toInt(), fpsRange.upper.toInt())
            if (supportedFps != effFps) note("FPS ${effFps} tidak didukung encoder, memakai $supportedFps")
            effFps = supportedFps
        }
        effKbps = cfg.bitrateKbps
        val range = videoCaps.bitrateRange
        effKbps = effKbps.coerceIn((range.lower / 1000).coerceAtLeast(1), (range.upper / 1000).coerceAtLeast(1))
        isExternal = true
        sensorOrientation = 0
        hasFlash = false
        info = "Canon USB-OTG menghubungkan Live View ${actualSize.width}x${actualSize.height}"

        running = true
        if (!previewOnly) {
            val c = createEncoder(actualSize, picked)
            encSurface = c.createInputSurface()
            c.start()
            codec = c
            lastMetricNs = System.nanoTime()
            drain = Thread({ drainLoop(c) }, "wificam-drain").also { it.isDaemon = true; it.start() }
            Diag.event("encoder", "${encoderName} USB-OTG ${actualSize.width}x${actualSize.height}@$effFps ${effKbps / 1000.0}Mbps")
        }
        usbFrameThread = Thread({ canonFrameLoop(source) }, "wificam-canon-usb").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun canonFrameLoop(source: CanonEosLiveView) {
        var nextFrameNs = System.nanoTime()
        val intervalNs = 1_000_000_000L / effFps.coerceAtLeast(1)
        var renderer: CodecSurfaceRenderer? = null
        try {
            val cameraInfo = source.start()
            info = "${cameraInfo.model} USB-OTG Live View ${actualSize.width}x${actualSize.height}"
            if (!previewOnly) {
                renderer = CodecSurfaceRenderer(
                    checkNotNull(encSurface),
                    actualSize.width,
                    actualSize.height,
                )
            }
            while (running) {
                val jpeg = source.readFrame()
                val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                    ?: throw IllegalStateException("JPEG Live View Canon tidak dapat dibaca.")
                try {
                    renderer?.draw(bitmap, System.nanoTime())
                    drawPreview(bitmap)
                    capFrames.incrementAndGet()
                } finally {
                    bitmap.recycle()
                }
                nextFrameNs += intervalNs
                val waitNs = nextFrameNs - System.nanoTime()
                if (waitNs > 0) {
                    try {
                        Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                    } catch (_: InterruptedException) {
                        if (!running) break
                    }
                } else {
                    nextFrameNs = System.nanoTime()
                }
            }
        } catch (e: Exception) {
            if (running) {
                Diag.event("usb", "Canon Live View gagal: ${e.message ?: e.javaClass.simpleName}")
                fail("Canon USB Live View gagal: ${e.message ?: e.javaClass.simpleName}")
            }
        } finally {
            try { renderer?.close() } catch (_: Exception) {}
            try { source.close() } catch (_: Exception) {}
        }
    }

    private fun drawPreview(bitmap: Bitmap) {
        synchronized(previewSurfaceLock) {
            drawToSurface(previewSurface, bitmap)
        }
    }

    private fun drawToSurface(surface: Surface?, bitmap: Bitmap) {
        if (surface == null || !surface.isValid) return
        var canvas: Canvas? = null
        try {
            canvas = surface.lockCanvas(null)
            canvas.drawColor(Color.BLACK)
            val dst = fitRect(bitmap.width, bitmap.height, canvas.width, canvas.height)
            canvas.drawBitmap(bitmap, null, dst, previewPaint)
        } finally {
            if (canvas != null) surface.unlockCanvasAndPost(canvas)
        }
    }

    private fun fitRect(sourceWidth: Int, sourceHeight: Int, targetWidth: Int, targetHeight: Int): RectF {
        val scale = minOf(targetWidth.toFloat() / sourceWidth, targetHeight.toFloat() / sourceHeight)
        val width = sourceWidth * scale
        val height = sourceHeight * scale
        val left = (targetWidth - width) / 2f
        val top = (targetHeight - height) / 2f
        return RectF(left, top, left + width, top + height)
    }

    private fun isHardware(ci: android.media.MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) ci.isHardwareAccelerated && !ci.isSoftwareOnly
        else !(ci.name.startsWith("OMX.google.") || ci.name.startsWith("c2.android.") || ci.name.contains(".sw.", true))

    /** Pilih encoder hardware dulu; software hanya kalau tidak ada pilihan lain (dan dicatat). */
    private fun pickEncoder(mime: String): android.media.MediaCodecInfo? = try {
        val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { ci -> ci.isEncoder && ci.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
        all.firstOrNull { isHardware(it) } ?: all.firstOrNull()
    } catch (e: Exception) {
        null
    }

    private fun buildCaps(c: CameraCharacteristics): CameraCaps {
        val capList = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
        val manual = capList.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val evR = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
        var zMin = 1f
        var zMax = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        if (Build.VERSION.SDK_INT >= 30) {
            c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { zMin = it.lower; zMax = it.upper }
        }
        zMax = minOf(zMax, 10f)
        val avail = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList() ?: emptyList()
        return CameraCaps(
            hasManualSensor = manual,
            isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
            exposureRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
            evMin = evR?.lower ?: 0,
            evMax = evR?.upper ?: 0,
            evStep = step,
            zoomMin = zMin,
            zoomMax = zMax,
            minFocusDiopter = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            wbModes = WB_ORDER.filter { avail.contains(it) },
            aeLockOk = c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true,
            awbLockOk = c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true,
            afRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0,
            aeRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0,
            hasFlash = hasFlash,
        )
    }

    private fun buildInfo(mgr: CameraManager, id: String, c: CameraCharacteristics): String {
        val cp = caps
        val level = when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "?"
        }
        val capNames = mapOf(
            0 to "BACKWARD_COMPAT", 1 to "MANUAL_SENSOR", 2 to "MANUAL_POST_PROC", 3 to "RAW",
            6 to "BURST", 9 to "HIGH_SPEED_VIDEO", 11 to "LOGICAL_MULTI_CAMERA"
        )
        val caplist = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
        fun modes(arr: IntArray?): String = arr?.joinToString(",") ?: "-"
        val sb = StringBuilder()
        sb.append("Kamera id=$id  level=$level  sensor=${c.get(CameraCharacteristics.SENSOR_ORIENTATION)}°\n")
        sb.append("Kemampuan: ${caplist.joinToString(", ") { capNames[it] ?: it.toString() }}\n")
        if (cp != null) {
            sb.append("ISO manual: ${cp.isoRange ?: "tidak ada"}\n")
            val er = cp.exposureRange
            sb.append(
                "Shutter manual: " +
                    (if (er != null) "1/${(1e9 / er.upper).roundToInt()} .. 1/${(1e9 / er.lower).roundToInt()}" else "tidak ada") + "\n"
            )
            sb.append("EV: ${cp.evMin}..${cp.evMax} (step ${cp.evStep})\n")
            sb.append("Fokus manual: " + (if (cp.minFocusDiopter > 0f) "ya, terdekat ${"%.0f".format(100f / cp.minFocusDiopter)} cm" else "tidak (fixed)") + "\n")
            sb.append("Zoom: ${cp.zoomMin}x .. ${cp.zoomMax}x\n")
            sb.append("WB: ${cp.wbModes.joinToString(", ") { WB_LABELS[it] ?: it.toString() }}\n")
            sb.append("Kunci AE/AWB: ${cp.aeLockOk}/${cp.awbLockOk}   Region AF/AE: ${cp.afRegions}/${cp.aeRegions}\n")
            sb.append("Flash: ${cp.hasFlash}\n")
        }
        sb.append("AE mode: ${modes(c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES))}  (0 = OFF/manual)\n")
        sb.append("AF mode: ${modes(c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES))}\n")
        sb.append("Stream: ${actualSize.width}x${actualSize.height}  preview ${previewSize.width}x${previewSize.height}\n")
        sb.append("Semua kamera: ")
        try {
            for (cid in mgr.cameraIdList) {
                val cc = mgr.getCameraCharacteristics(cid)
                val face = when (cc.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "depan"
                    CameraCharacteristics.LENS_FACING_BACK -> "belakang"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "USB/eksternal"
                    else -> "lain"
                }
                val f = cc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                sb.append("[$cid $face f=${f ?: "?"}] ")
            }
        } catch (_: Exception) {
        }
        return sb.toString()
    }

    private fun hevcAvailable(): Boolean = hevcEncoderAvailable()

    /** HEVC kalau diminta dan HP punya encoder-nya; kalau gagal otomatis kembali ke H.264. */
    private fun createEncoder(size: Size, picked: android.media.MediaCodecInfo?): MediaCodec {
        if (cfg.codec == 1 && hevcAvailable()) {
            try {
                val c = buildEncoder(size, true, picked)
                usingHevc = true
                return c
            } catch (_: Exception) {
            }
        }
        usingHevc = false
        return buildEncoder(size, false, if (picked != null && picked.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }) picked else pickEncoder(MediaFormat.MIMETYPE_VIDEO_AVC))
    }

    /** Coba setting latensi paling rendah dulu, turun bertahap kalau HP menolak. */
    private fun buildEncoder(size: Size, hevc: Boolean, picked: android.media.MediaCodecInfo?): MediaCodec {
        val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        fun format(level: Int): MediaFormat {
            val f = MediaFormat.createVideoFormat(mime, size.width, size.height)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            f.setInteger(MediaFormat.KEY_BIT_RATE, effKbps * 1000)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, effFps)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2) // keyframe tiap 2 detik: lonjakan lebih jarang
            f.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
            if (level <= 1 && !hevc) {
                f.setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                )
            }
            if (level == 0) {
                if (Build.VERSION.SDK_INT >= 23) {
                    f.setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
                    f.setInteger(MediaFormat.KEY_OPERATING_RATE, effFps)
                }
                if (Build.VERSION.SDK_INT >= 29) f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LATENCY, 1)
                f.setInteger("vendor.qti-ext-enc-low-latency.enable", 1) // Qualcomm, diabaikan kalau tidak ada
            }
            return f
        }

        var last: Exception? = null
        for (level in 0..2) {
            val c = if (picked != null && picked.supportedTypes.any { it.equals(mime, true) }) MediaCodec.createByCodecName(picked.name)
                else MediaCodec.createEncoderByType(mime)
            try {
                c.configure(format(level), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return c
            } catch (e: Exception) {
                last = e
                try { c.release() } catch (_: Exception) {}
            }
        }
        throw last ?: IllegalStateException("Encoder tidak bisa dibuat")
    }

    private fun drainLoop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val idx = c.dequeueOutputBuffer(info, 10_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = c.outputFormat
                    for (k in listOf("csd-0", "csd-1")) {
                        f.getByteBuffer(k)?.let { bb ->
                            val a = ByteArray(bb.remaining())
                            bb.duplicate().get(a)
                            storeParams(splitAnnexB(a))
                        }
                    }
                    continue
                }
                if (idx < 0) continue
                val buf = c.getOutputBuffer(idx)
                if (buf != null && info.size > 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val data = ByteArray(info.size)
                    buf.get(data)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        storeParams(splitAnnexB(data))
                    } else {
                        encFrames.incrementAndGet()
                        encBytes.addAndGet(info.size.toLong())
                        handleFrame(data, info)
                    }
                }
                c.releaseOutputBuffer(idx, false)
            }
        } catch (e: Exception) {
            if (running) {
                encoderErrors++
                lastEncoderError = "${e.javaClass.simpleName}: ${e.message}"
                Diag.event("encoder", "error: $lastEncoderError")
                fail("Encoder error: ${e.message}")
            }
        }
    }

    private fun nalType(n: ByteArray): Int =
        if (usingHevc) (n[0].toInt() shr 1) and 0x3f else n[0].toInt() and 0x1f

    private fun storeParams(nals: List<ByteArray>) {
        for (n in nals) {
            if (n.isEmpty()) continue
            if (usingHevc) {
                when (nalType(n)) {
                    32 -> vps = n
                    33 -> sps = n
                    34 -> pps = n
                }
            } else {
                when (nalType(n)) {
                    7 -> sps = n
                    8 -> pps = n
                }
            }
        }
    }

    /** Parameter video untuk SDP; null kalau encoder belum mengeluarkannya. */
    fun paramSets(): ParamSets? {
        val s = sps ?: return null
        val p = pps ?: return null
        if (usingHevc) {
            val v = vps ?: return null
            return ParamSets(v, s, p)
        }
        return ParamSets(null, s, p)
    }

    private fun handleFrame(data: ByteArray, info: MediaCodec.BufferInfo) {
        var nals = splitAnnexB(data)
        if (nals.isEmpty()) return
        storeParams(nals)
        val hasIdr = nals.any {
            it.isNotEmpty() && (if (usingHevc) nalType(it) in 16..21 else nalType(it) == 5)
        }
        val isKey = hasIdr || (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        val first = nalType(nals[0])
        val ps = paramSets()
        if (isKey && ps != null && first != (if (usingHevc) 32 else 7)) {
            val v = ps.vps
            nals = (if (v != null) listOf(v, ps.sps, ps.pps) else listOf(ps.sps, ps.pps)) + nals
        }
        onFrame(nals, info.presentationTimeUs, isKey)
    }

    private fun pickFps(chars: CameraCharacteristics): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        return ranges.filter { it.upper == effFps }.maxByOrNull { it.lower }
            ?: ranges.filter { it.upper <= effFps }.maxWithOrNull(
                compareBy<Range<Int>> { it.upper }.thenBy { it.lower }
            )
    }

    // ---------- Kamera ----------

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val mgr = cameraMgr ?: return
        val id = cameraId ?: return
        try {
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    camera = d
                    startSession(d)
                }

                override fun onClosed(d: CameraDevice) {
                    closedLatch.countDown()
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (running) fail("Kamera terputus")
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (error == ERROR_CAMERA_IN_USE && running && openAttempts < 6) {
                        openAttempts++
                        camHandler.postDelayed({ if (running) openCamera() }, 400)
                    } else if (running) {
                        fail("Error kamera ($error)")
                    }
                }
            }, camHandler)
        } catch (e: Exception) {
            fail("Gagal membuka kamera: ${e.message}")
        }
    }

    private val captureCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult
        ) {
            capFrames.incrementAndGet()
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExposureNs = it }
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocus = it }
        }
    }

    /** Terapkan semua setting manual ke request. */
    private fun applyPro(req: CaptureRequest.Builder) {
        val c = cameraChars ?: return
        val cp = caps ?: return
        val p = pro

        if (hasFlash) {
            req.set(
                CaptureRequest.FLASH_MODE,
                if (p.torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
        }

        val ir = cp.isoRange
        val er = cp.exposureRange
        val manual = p.aeManual && cp.hasManualSensor && ir != null && er != null
        if (manual && ir != null && er != null) {
            req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            req.set(CaptureRequest.SENSOR_SENSITIVITY, p.iso.coerceIn(ir.lower, ir.upper))
            req.set(CaptureRequest.SENSOR_EXPOSURE_TIME, p.exposureNs.coerceIn(er.lower, er.upper))
            req.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / effFps)
        } else {
            req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            req.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, p.ev.coerceIn(cp.evMin, cp.evMax))
            if (cp.aeLockOk) req.set(CaptureRequest.CONTROL_AE_LOCK, p.aeLock)
        }

        if (cp.wbModes.contains(p.wbMode)) req.set(CaptureRequest.CONTROL_AWB_MODE, p.wbMode)
        if (cp.awbLockOk) req.set(CaptureRequest.CONTROL_AWB_LOCK, p.awbLock)

        if (p.focusManual && cp.minFocusDiopter > 0f) {
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            req.set(CaptureRequest.LENS_FOCUS_DISTANCE, p.focusDiopter.coerceIn(0f, cp.minFocusDiopter))
        } else {
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            val r = p.afRegion
            if (r != null && cp.afRegions > 0) req.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(r))
        }
        val r = p.afRegion
        if (r != null && !manual && cp.aeRegions > 0) {
            req.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(r))
        }

        val z = p.zoom.coerceIn(cp.zoomMin, cp.zoomMax)
        if (Build.VERSION.SDK_INT >= 30 && c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
            req.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
        } else {
            activeArray?.let { a ->
                val w = (a.width() / z).toInt()
                val h = (a.height() / z).toInt()
                val l = a.centerX() - w / 2
                val t = a.centerY() - h / 2
                req.set(CaptureRequest.SCALER_CROP_REGION, Rect(l, t, l + w, t + h))
            }
        }
    }

    /** Selalu dipanggil di thread camHandler. Dipakai juga untuk rebuild saat preview dipasang/dilepas. */
    @Suppress("DEPRECATION")
    private fun startSession(d: CameraDevice) {
        if (!running) return
        val pv = if (previewDisabled) null else previewSurface
        try {
            val targets = ArrayList<Surface>()
            encSurface?.let { targets.add(it) }
            if (pv != null) {
                previewTextureAttached?.setDefaultBufferSize(previewSize.width, previewSize.height)
                targets.add(pv)
            }
            if (targets.isEmpty()) { // previewOnly tanpa preview: tidak ada yang digambar
                try { session?.close() } catch (_: Exception) {}
                session = null
                builder = null
                releasePending()
                return
            }
            val req = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            for (t in targets) req.addTarget(t)
            cameraChars?.let { c -> pickFps(c)?.let { req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) } }
            applyPro(req)
            builder = req
            d.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        s.setRepeatingRequest(req.build(), captureCb, camHandler)
                    } catch (e: Exception) {
                        if (running) fail("Gagal mulai kamera: ${e.message}")
                    }
                    releasePending()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (pv != null && running) {
                        // kombinasi stream + preview tidak didukung HP: lanjut tanpa preview
                        previewDisabled = true
                        previewUnavailable = true
                        startSession(d)
                    } else if (running) {
                        fail("Konfigurasi kamera gagal (resolusi/fps tidak didukung?)")
                    }
                    releasePending()
                }
            }, camHandler)
        } catch (e: Exception) {
            fail("Gagal buka sesi kamera: ${e.message}")
        }
    }

    private fun releasePending() {
        pendingRelease?.let { try { it.release() } catch (_: Exception) {} }
        pendingRelease = null
    }

    /** Terapkan perubahan ProSettings ke kamera yang sedang jalan. */
    fun refresh() {
        camHandler.post {
            val s = session ?: return@post
            val b = builder ?: return@post
            try {
                applyPro(b)
                s.setRepeatingRequest(b.build(), captureCb, camHandler)
            } catch (_: Exception) {
            }
        }
    }

    fun setTorch(on: Boolean) {
        if (!hasFlash) return
        pro.torch = on
        refresh()
    }

    /** Tap to focus. nx/ny = posisi tap 0..1 di area gambar (preview mentah, tanpa rotasi). */
    fun tapToFocus(nx: Float, ny: Float) {
        val a = activeArray ?: return
        val cp = caps ?: return
        val ar = actualSize.width.toFloat() / actualSize.height
        var cw = a.width().toFloat()
        var ch = cw / ar
        if (ch > a.height()) {
            ch = a.height().toFloat()
            cw = ch * ar
        }
        val z = pro.zoom.coerceIn(cp.zoomMin, cp.zoomMax)
        cw /= z
        ch /= z
        val x = (a.exactCenterX() - cw / 2 + nx * cw).toInt()
        val y = (a.exactCenterY() - ch / 2 + ny * ch).toInt()
        val half = (minOf(cw, ch) * 0.07f).toInt()
        val rect = Rect(
            maxOf(a.left, x - half), maxOf(a.top, y - half),
            minOf(a.right - 1, x + half), minOf(a.bottom - 1, y + half)
        )
        pro.afRegion = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1)
        refresh()
    }

    // ---------- Preview ----------

    fun setPreview(tex: SurfaceTexture) {
        previewTextureAttached = tex
        if (cfg.directUsb) {
            synchronized(previewSurfaceLock) {
                try { previewSurface?.release() } catch (_: Exception) {}
                tex.setDefaultBufferSize(previewSize.width, previewSize.height)
                previewSurface = Surface(tex)
            }
            return
        }
        camHandler.post {
            try { previewSurface?.release() } catch (_: Exception) {}
            tex.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface = Surface(tex)
            val d = camera
            if (running && d != null && !previewDisabled) startSession(d)
        }
    }

    /** Lepas preview; texture dilepas setelah sesi kamera dibangun ulang tanpa preview. */
    fun detachPreview(tex: SurfaceTexture) {
        if (previewTextureAttached === tex) previewTextureAttached = null
        if (cfg.directUsb) {
            synchronized(previewSurfaceLock) {
                try { previewSurface?.release() } catch (_: Exception) {}
                previewSurface = null
            }
            try { tex.release() } catch (_: Exception) {}
            return
        }
        camHandler.post {
            try { previewSurface?.release() } catch (_: Exception) {}
            previewSurface = null
            val d = camera
            if (running && d != null) {
                pendingRelease = tex
                startSession(d)
            } else {
                try { tex.release() } catch (_: Exception) {}
            }
        }
    }

    /** Ubah bitrate encoder saat streaming (dipakai bitrate adaptif). */
    fun setBitrate(kbps: Int) {
        try {
            val b = Bundle()
            b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000)
            codec?.setParameters(b)
            effKbps = kbps
        } catch (e: Exception) {
            Diag.eventLimited("setbitrate", 5000, "encoder", "setBitrate($kbps) gagal: ${e.message}")
        }
    }

    /** Hitung FPS kamera, FPS encoder, dan bitrate aktual. Panggil berkala (tiap ~500 ms); nilai diperbarui tiap >= 1 detik. */
    fun sampleMetrics() {
        val now = System.nanoTime()
        val dt = (now - lastMetricNs) / 1e9
        if (dt < 1.0) return
        lastMetricNs = now
        captureFps = (capFrames.getAndSet(0) / dt).toFloat()
        encoderFps = (encFrames.getAndSet(0) / dt).toFloat()
        actualKbps = (encBytes.getAndSet(0) * 8 / 1000 / dt).toInt()
    }

    fun requestKeyFrame() {
        try {
            val b = Bundle()
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            codec?.setParameters(b)
        } catch (_: Exception) {
        }
    }

    /** Aman dipanggil berkali-kali dan juga kalau start() gagal di tengah jalan. */
    fun stop() {
        if (!stoppedFlag.compareAndSet(false, true)) return
        running = false
        try { session?.close() } catch (_: Exception) {}
        session = null
        val cam = camera
        try { cam?.close() } catch (_: Exception) {}
        camera = null
        if (cam != null && Thread.currentThread() != camThread) {
            // tunggu kamera benar-benar tertutup supaya bisa langsung dibuka pemilik berikutnya
            try { closedLatch.await(1, TimeUnit.SECONDS) } catch (_: Exception) {}
        }
        val t = drain
        if (t != null && t != Thread.currentThread()) {
            try { t.join(800) } catch (_: Exception) {}
        }
        usbFrameThread?.interrupt()
        val usbThread = usbFrameThread
        if (usbThread != null && usbThread !== Thread.currentThread()) {
            try { usbThread.join(5500) } catch (_: Exception) {}
        }
        usbFrameThread = null
        try { canonLiveView?.close() } catch (e: Exception) {
            Diag.event("usb", "stop Canon Live View: ${e.message}")
        }
        canonLiveView = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { encSurface?.release() } catch (_: Exception) {}
        encSurface = null
        try { previewSurface?.release() } catch (_: Exception) {}
        previewSurface = null
        previewTextureAttached = null
        releasePending()
        camThread.quitSafely()
        Diag.event("kamera", "berhenti (${if (previewOnly) "preview" else "stream"})")
    }
}

/** true kalau HP punya encoder HEVC. Dipakai juga saat menunggu kamera USB (codec harus sudah diketahui sebelum kamera ada). */
fun hevcEncoderAvailable(): Boolean = try {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { ci ->
        ci.isEncoder && ci.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
    }
} catch (_: Exception) {
    false
}
