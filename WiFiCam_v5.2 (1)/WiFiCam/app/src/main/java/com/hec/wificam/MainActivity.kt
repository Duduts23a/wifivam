package com.hec.wificam

import android.Manifest
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/** UI full-screen ala Samsung Pro Video: preview penuh, tombol rekam/flash/setting di kanan, kontrol manual di bawah. */
class MainActivity : ComponentActivity() {

    private enum class Chip(val label: String) {
        EV("EV"), ISO("ISO"), SHUTTER("SHUTTER"), FOCUS("FOKUS"), WB("WB"), ZOOM("ZOOM")
    }

    private val pro: ProSettings get() = StreamService.pro

    private lateinit var prefs: SharedPreferences
    private lateinit var previewHost: FrameLayout
    private lateinit var preview: TextureView
    private lateinit var focusRing: View
    private lateinit var tvStatus: TextView
    private lateinit var tvHint: TextView
    private lateinit var btnFlash: TextView
    private lateinit var btnRec: FrameLayout
    private lateinit var recDot: View
    private lateinit var btnSettings: TextView
    private lateinit var panel: LinearLayout
    private lateinit var btnAuto: TextView
    private lateinit var btnLock: TextView
    private lateinit var seek: SeekBar
    private lateinit var tvPanelValue: TextView
    private lateinit var chipRow: LinearLayout
    private lateinit var scale: ScaleGestureDetector

    private val chips = LinkedHashMap<Chip, TextView>()
    private var selected: Chip? = null
    private var texture: SurfaceTexture? = null
    private var previewEngine: CameraEncoder? = null
    private var updatingSeek = false
    private var scaled = false
    private var resumed = false
    private var starting = false
    private var startingSince = 0L
    private var noPreviewUntil = 0L
    private var lastOn: Boolean? = null
    private var pendingStart = false
    private var lastXformKey = ""
    private var usbPermissionPending = false
    private val usbPermissionAction = "com.hec.wificam.CANON_USB_PERMISSION"
    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            usbPermissionPending = false
            if (intent.action != usbPermissionAction) return
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                if (pendingStart) {
                    pendingStart = false
                    startStream()
                } else {
                    startPreviewEngine()
                }
            } else {
                pendingStart = false
                toast("Izin USB kamera Canon ditolak")
            }
        }
    }

    private val resolutions = listOf("1280x720", "1920x1080", "2560x1440", "3840x2160")
    private val fpsList = listOf(24, 30, 60)
    private val cams = listOf(
        "Belakang",
        "Depan",
        "USB (capture card / UVC)",
        "Canon DSLR (USB-OTG / PTP)",
    )
    private val bufModes = listOf("Stabil (buffer 1 detik)", "Seimbang (0,5 detik)", "Latensi rendah (0,25 detik)")
    private val bufMsList = listOf(1000, 500, 250)
    private val codecs = listOf("H.264 (paling kompatibel)", "HEVC / H.265 (bitrate lebih hemat)")
    private val isoCandidates = listOf(
        50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800,
        1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400
    )
    private val shutterDenoms = listOf(8000, 4000, 2000, 1000, 500, 250, 200, 125, 100, 60, 50, 30, 25, 24)

    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            tickOnce()
            ui.postDelayed(this, 500)
        }
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasCamera()) {
                if (pendingStart) {
                    pendingStart = false
                    startStream()
                } else {
                    startPreviewEngine()
                }
            } else {
                toast("Izin kamera dibutuhkan")
            }
        }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupWindow()
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("wificam", Context.MODE_PRIVATE)
        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            IntentFilter(usbPermissionAction),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        previewHost = findViewById(R.id.previewHost)
        preview = findViewById(R.id.preview)
        focusRing = findViewById(R.id.focusRing)
        tvStatus = findViewById(R.id.tvStatus)
        tvHint = findViewById(R.id.tvHint)
        btnFlash = findViewById(R.id.btnFlash)
        btnRec = findViewById(R.id.btnRec)
        recDot = findViewById(R.id.recDot)
        btnSettings = findViewById(R.id.btnSettings)
        panel = findViewById(R.id.panel)
        btnAuto = findViewById(R.id.btnAuto)
        btnLock = findViewById(R.id.btnLock)
        seek = findViewById(R.id.seek)
        tvPanelValue = findViewById(R.id.tvPanelValue)
        chipRow = findViewById(R.id.chipRow)

        buildChips()

        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                texture = st
                attachPreview()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                texture = null
                val e = engine()
                return if (e != null) {
                    e.detachPreview(st) // encoder yang melepas texture setelah sesi dibangun ulang
                    false
                } else {
                    true
                }
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val e = engine() ?: return true
                val c = e.caps ?: return true
                scaled = true
                pro.zoom = (pro.zoom * d.scaleFactor).coerceIn(c.zoomMin, c.zoomMax)
                e.refresh()
                if (selected == Chip.ZOOM) configurePanel()
                return true
            }
        })

        previewHost.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) scaled = false
            scale.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP && !scaled && ev.eventTime - ev.downTime < 300) {
                onTap(ev.x, ev.y)
            }
            true
        }

        btnRec.setOnClickListener {
            if (StreamService.running) {
                startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_STOP))
            } else if (hasCamera()) {
                startStream()
            } else {
                pendingStart = true
                askPermissions()
            }
        }

        btnFlash.setOnClickListener {
            val e = engine()
            if (e == null || !e.hasFlash) {
                toast("Kamera ini tidak punya flash")
            } else {
                e.setTorch(!pro.torch)
                btnFlash.isSelected = pro.torch
            }
        }

        btnSettings.setOnClickListener { showSettings() }

        btnAuto.setOnClickListener { onAutoClicked() }
        btnLock.setOnClickListener {
            val sel = selected ?: return@setOnClickListener
            if (sel == Chip.WB) pro.awbLock = !pro.awbLock else pro.aeLock = !pro.aeLock
            engine()?.refresh()
            updatePanelTexts()
        }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser && !updatingSeek) onSeek(p)
            }

            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })

        if (!hasCamera()) askPermissions()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        StreamService.listener = { runOnUiThread { tickOnce() } }
        ui.post(tick)
        startPreviewEngine()
    }

    override fun onPause() {
        resumed = false
        ui.removeCallbacks(tick)
        StreamService.listener = null
        stopPreviewEngine()
        if (!StreamService.running) pro.torch = false
        super.onPause()
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbPermissionReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    private fun setupWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        hideBars()
    }

    private fun hideBars() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }

    // ------------------------------------------------------------ engine / preview

    private fun engine(): CameraEncoder? = StreamService.activeEncoder ?: previewEngine

    private fun hasCamera() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        permLauncher.launch(perms.toTypedArray())
    }

    private fun cfgFromPrefs(): StreamConfig {
        val camera = prefs.getInt("cam", 0)
        val (w, h) = resolutions[prefs.getInt("res", 1).coerceIn(0, resolutions.size - 1)]
            .split("x").map { it.toInt() }
        return StreamConfig(
            width = w, height = h,
            fps = fpsList[prefs.getInt("fps", 1).coerceIn(0, fpsList.size - 1)],
            bitrateKbps = prefs.getInt("mbps", 20).coerceIn(1, 100) * 1000,
            port = prefs.getInt("port", 8554).coerceIn(1024, 65535),
            front = camera == 1,
            external = camera == 2,
            directUsb = camera == 3,
        )
    }

    private fun startPreviewEngine() {
        if (!resumed || StreamService.running || starting || previewEngine != null) return
        val cfg = cfgFromPrefs()
        if ((!cfg.directUsb && !hasCamera()) || SystemClock.elapsedRealtime() < noPreviewUntil) return
        if (cfg.directUsb && !ensureCanonUsbPermission()) return
        val e = CameraEncoder(
            context = applicationContext,
            cfg = cfg,
            pro = pro,
            previewOnly = true,
            onFrame = { _, _, _ -> },
            fail = { msg ->
                runOnUiThread {
                    val current = cfgFromPrefs()
                    if (!current.external && (!current.directUsb || !msg.contains("tidak terdeteksi", true))) {
                        toast(msg)
                    }
                    noPreviewUntil = SystemClock.elapsedRealtime() + 5000
                    stopPreviewEngine()
                }
            },
        )
        try {
            e.start()
            previewEngine = e
            attachPreview()
        } catch (ex: Exception) {
            try { e.stop() } catch (_: Exception) {}
            noPreviewUntil = SystemClock.elapsedRealtime() + (if (cfgFromPrefs().external || cfgFromPrefs().directUsb) 3000 else 5000)
            if (!cfgFromPrefs().external && !cfgFromPrefs().directUsb) toast("Preview gagal: ${ex.message}")
        }
    }

    private fun ensureCanonUsbPermission(): Boolean {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager
        val device = CanonEosLiveView.findDevice(manager) ?: return false
        if (manager.hasPermission(device)) return true
        if (!usbPermissionPending) {
            usbPermissionPending = true
            val permissionIntent = PendingIntent.getBroadcast(
                this,
                712,
                Intent(usbPermissionAction).setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
            )
            manager.requestPermission(device, permissionIntent)
        }
        return false
    }

    private fun stopPreviewEngine() {
        val e = previewEngine ?: return
        previewEngine = null
        try { e.stop() } catch (_: Exception) {}
    }

    private fun attachPreview() {
        val t = texture ?: return
        val e = engine() ?: return
        if (e.previewTextureAttached !== t) e.setPreview(t)
    }

    private fun startStream() {
        val cfg = cfgFromPrefs()
        if (!hasCamera()) {
            pendingStart = true
            askPermissions()
            return
        }
        if (cfg.directUsb && !ensureCanonUsbPermission()) {
            pendingStart = true
            val manager = getSystemService(Context.USB_SERVICE) as UsbManager
            if (CanonEosLiveView.findDevice(manager) == null) {
                pendingStart = false
                toast("Sambungkan Canon dengan kabel USB-OTG, lalu coba lagi")
            }
            return
        }
        stopPreviewEngine()
        starting = true
        startingSince = SystemClock.elapsedRealtime()
        val i = Intent(this, StreamService::class.java)
            .setAction(StreamService.ACTION_START)
            .putExtra("w", cfg.width).putExtra("h", cfg.height).putExtra("fps", cfg.fps)
            .putExtra("kbps", cfg.bitrateKbps).putExtra("port", cfg.port)
            .putExtra("front", cfg.front)
            .putExtra("ext", cfg.external)
            .putExtra("ptp", cfg.directUsb)
            .putExtra("adaptive", prefs.getBoolean("adaptive", true))
            .putExtra("minkbps", prefs.getInt("minmbps", 0) * 1000)
            .putExtra("codec", prefs.getInt("codec", 0))
            .putExtra("bufms", bufMsList[prefs.getInt("buf", 0).coerceIn(0, bufMsList.size - 1)])
        ContextCompat.startForegroundService(this, i)
    }

    private fun fitPreview() {
        val hw = previewHost.width
        val hh = previewHost.height
        if (hw <= 0 || hh <= 0) return
        val ps = engine()?.previewSize
        val ratio = if (ps != null) ps.width.toFloat() / ps.height else 16f / 9f
        var w = hw
        var h = (w / ratio).toInt()
        if (h > hh) {
            h = hh
            w = (h * ratio).toInt()
        }
        val lp = preview.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            lp.gravity = Gravity.CENTER
            preview.layoutParams = lp
        }
        applyPreviewTransform()
    }

    /**
     * Camera2 mengirim buffer ke TextureView dalam orientasi portrait alami HP, jadi di layar landscape
     * gambarnya miring dan gepeng. Matriks ini memutar dan mengembalikan rasio supaya tegak.
     */
    @Suppress("DEPRECATION")
    private fun applyPreviewTransform() {
        val ps = engine()?.previewSize ?: return
        val vw = preview.width.toFloat()
        val vh = preview.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val rotation = windowManager.defaultDisplay.rotation
        val ext = engine()?.isExternal == true
        val key = "$vw,$vh,$rotation,${ps.width}x${ps.height},$ext"
        if (key == lastXformKey) return
        lastXformKey = key
        if (ext) {
            // Kamera USB (UVC) sudah menghasilkan gambar landscape tegak: tidak perlu diputar seperti kamera bawaan HP
            preview.setTransform(Matrix())
            return
        }
        val m = Matrix()
        val viewRect = RectF(0f, 0f, vw, vh)
        val bufferRect = RectF(0f, 0f, ps.height.toFloat(), ps.width.toFloat())
        val cx = viewRect.centerX()
        val cy = viewRect.centerY()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
            m.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val s = max(vh / ps.height, vw / ps.width)
            m.postScale(s, s, cx, cy)
            m.postRotate(90f * (rotation - 2), cx, cy)
        } else if (rotation == Surface.ROTATION_180) {
            m.postRotate(180f, cx, cy)
        }
        preview.setTransform(m)
    }

    @Suppress("DEPRECATION")
    private fun onTap(x: Float, y: Float) {
        val e = engine() ?: return
        if (pro.focusManual) return
        val w = preview.width
        val h = preview.height
        if (w <= 0 || h <= 0) return
        val nx = (x - preview.left) / w
        val ny = (y - preview.top) / h
        if (nx < 0f || nx > 1f || ny < 0f || ny > 1f) return
        val flip = windowManager.defaultDisplay.rotation == Surface.ROTATION_270
        e.tapToFocus(if (flip) 1f - nx else nx, if (flip) 1f - ny else ny)
        focusRing.animate().cancel()
        focusRing.translationX = x - focusRing.width / 2f
        focusRing.translationY = y - focusRing.height / 2f
        focusRing.scaleX = 1.5f
        focusRing.scaleY = 1.5f
        focusRing.alpha = 1f
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(200).withEndAction {
            focusRing.animate().alpha(0f).setStartDelay(800).setDuration(300).start()
        }.start()
    }

    // ------------------------------------------------------------ periodic UI

    private fun tickOnce() {
        if (StreamService.running) starting = false
        else if (starting && SystemClock.elapsedRealtime() - startingSince > 5000) starting = false
        startPreviewEngine()
        attachPreview()
        fitPreview()
        refreshUi()
        updateChips()
        if (selected != null) updatePanelTexts()
    }

    private fun refreshUi() {
        val on = StreamService.running
        if (lastOn != on) {
            lastOn = on
            recDot.setBackgroundResource(if (on) R.drawable.bg_rec_square else R.drawable.bg_rec_dot)
        }
        val e = engine()
        btnFlash.isSelected = pro.torch
        btnFlash.alpha = if (e?.hasFlash == true) 1f else 0.4f

        val cfg0 = cfgFromPrefs()
        tvHint.text = when {
            !cfg0.directUsb && !hasCamera() -> "Izin kamera dibutuhkan"
            StreamService.waitingUsb -> "Menunggu kamera USB...\nStream tetap aktif, preview muncul saat kamera terdeteksi"
            e == null && !on && cfg0.directUsb -> "Sambungkan Canon USB-OTG lalu izinkan akses USB\nLive View dimulai saat preview atau stream aktif"
            e == null && !on && cfg0.external -> "Kamera USB belum terdeteksi\nColok capture card (UVC) ke HP, pakai hub OTG yang bisa mengisi daya"
            e?.previewUnavailable == true -> "Preview tidak didukung di mode ini\n(stream tetap jalan)"
            else -> ""
        }

        val cfg = cfgFromPrefs()
        val ips = StreamService.localIps()
        val port = if (on) StreamService.activePort else cfg.port
        val url = if (ips.isEmpty()) "Tidak ada WiFi" else ips.joinToString("\n") { "rtsp://$it:$port/live" }
        val err = StreamService.lastError
        val f1 = { x: Float -> String.format(Locale.US, "%.1f", x) }
        tvStatus.text = if (on) {
            val l = StreamService.live
            if (l == null) {
                "● LIVE  ${StreamService.info}\n$url"
            } else {
                "● LIVE  ${StreamService.info}  (target kini ${f1(l.targetKbps / 1000f)}M)\n" +
                    "kamera ${f1(l.captureFps)} • encoder ${f1(l.encoderFps)} fps • enc ${f1(l.encoderKbps / 1000f)}M • kirim ${f1(l.sentKbps / 1000f)}M\n" +
                    "client ${l.playingClients}/${l.activeClients} (total ${l.totalConnections}, tolak ${l.rejected}) • drop ${l.dropped} • " +
                    "antrean ${l.queueAgeMs}ms • write ${l.writeAvgMs}/${l.writePeakMs}ms\n" +
                    "WiFi ${l.wifi}" +
                    (if (l.cause != Cause.NONE) " • masalah: ${l.cause}" else "") +
                    (if (l.recoveries > 0) " • pulih ${l.recoveries}x" else "") +
                    (if (l.encoderErrors > 0) " • err ${l.encoderErrors}" else "") + "\n" +
                    (if (l.notes.isNotEmpty()) l.notes + "\n" else "") +
                    "$url\n${l.lastEvent}"
            }
        } else {
            val notes = e?.notes?.joinToString("\n") ?: ""
            (if (err != null) "Error: $err\n" else "") +
                "Siap  ${cfg.width}x${cfg.height} ${cfg.fps}fps ${cfg.bitrateKbps / 1000}Mbps\n" +
                (if (notes.isNotEmpty()) notes + "\n" else "") + url
        }
    }

    // ------------------------------------------------------------ pro chips & panel

    private fun buildChips() {
        for (c in Chip.values()) {
            val t = TextView(this)
            t.gravity = Gravity.CENTER
            t.setTextColor(Color.WHITE)
            t.textSize = 12f
            t.setBackgroundResource(R.drawable.bg_chip)
            t.setPadding(dp(14), dp(6), dp(14), dp(6))
            t.minWidth = dp(64)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.marginEnd = dp(8)
            t.layoutParams = lp
            t.setOnClickListener { toggleChip(c) }
            t.text = c.label
            chips[c] = t
            chipRow.addView(t)
        }
    }

    private fun fmtShutter(ns: Long) = "1/${(1_000_000_000.0 / ns).roundToInt()}"

    private fun focusText(d: Float) =
        if (d < 0.05f) "∞" else String.format(Locale.US, "%.2fm", 1f / d)

    private fun updateChips() {
        val e = engine()
        val c = e?.caps
        for ((chip, tv) in chips) {
            val value = when (chip) {
                Chip.EV -> if (c == null || pro.aeManual) "–"
                else String.format(Locale.US, "%+.1f", pro.ev * c.evStep)
                Chip.ISO -> if (pro.aeManual) "${pro.iso}"
                else if (e != null && e.lastIso > 0) "${e.lastIso} A" else "A"
                Chip.SHUTTER -> {
                    val ns = if (pro.aeManual) pro.exposureNs else (e?.lastExposureNs ?: 0L)
                    if (ns > 0) fmtShutter(ns) + (if (pro.aeManual) "" else " A") else "A"
                }
                Chip.FOCUS -> if (pro.focusManual) focusText(pro.focusDiopter) else "AF"
                Chip.WB -> (WB_LABELS[pro.wbMode] ?: "Auto") + (if (pro.awbLock) " 🔒" else "")
                Chip.ZOOM -> String.format(Locale.US, "%.1fx", pro.zoom)
            }
            val supported = !cfgFromPrefs().directUsb && (c == null || when (chip) {
                Chip.EV -> c.evMax > c.evMin
                Chip.ISO, Chip.SHUTTER -> c.hasManualSensor && c.isoRange != null && c.exposureRange != null
                Chip.FOCUS -> c.minFocusDiopter > 0f
                Chip.WB -> c.wbModes.size > 1
                Chip.ZOOM -> c.zoomMax > c.zoomMin
            })
            tv.text = "${chip.label}\n${if (supported) value else "N/A"}"
            tv.alpha = if (supported) 1f else 0.5f
            tv.isSelected = chip == selected
        }
    }

    private fun isoSteps(c: CameraCaps): List<Int> {
        val r = c.isoRange ?: return emptyList()
        return isoCandidates.filter { it >= r.lower && it <= r.upper }.ifEmpty { listOf(r.lower) }
    }

    private fun shutterSteps(c: CameraCaps): List<Long> {
        val r = c.exposureRange ?: return emptyList()
        val fps = cfgFromPrefs().fps
        return shutterDenoms.filter { it >= fps }
            .map { 1_000_000_000L / it }
            .filter { it >= r.lower && it <= r.upper }
    }

    private fun nearestIndex(list: List<Long>, v: Long): Int =
        list.indices.minByOrNull { abs(list[it] - v) } ?: 0

    private fun progressToZoom(c: CameraCaps, p: Int): Float {
        val lo = max(c.zoomMin, 0.1f)
        val hi = max(c.zoomMax, lo)
        return lo * (hi / lo).pow(p / 100f)
    }

    private fun zoomToProgress(c: CameraCaps, z: Float): Int {
        val lo = max(c.zoomMin, 0.1f)
        val hi = max(c.zoomMax, lo)
        if (hi <= lo) return 0
        return (ln(z / lo) / ln(hi / lo) * 100f).roundToInt().coerceIn(0, 100)
    }

    private fun toggleChip(c: Chip) {
        if (selected == c) {
            selected = null
            panel.visibility = View.GONE
            updateChips()
            return
        }
        val caps = engine()?.caps
        if (caps == null) {
            toast(
                if (cfgFromPrefs().directUsb) "Kontrol kamera USB belum tersedia; WiFiCam hanya mengambil Live View."
                else "Kamera belum siap"
            )
            return
        }
        when (c) {
            Chip.ISO, Chip.SHUTTER -> if (!caps.hasManualSensor || caps.isoRange == null || caps.exposureRange == null) {
                toast("HP ini tidak mendukung ISO/shutter manual lewat Camera2")
                return
            }
            Chip.FOCUS -> if (caps.minFocusDiopter <= 0f) {
                toast("Fokus manual tidak didukung kamera ini")
                return
            }
            Chip.WB -> if (caps.wbModes.size < 2) {
                toast("White balance manual tidak didukung")
                return
            }
            Chip.EV -> if (caps.evMax <= caps.evMin) {
                toast("Kompensasi eksposur tidak didukung kamera ini")
                return
            }
            Chip.ZOOM -> if (caps.zoomMax <= caps.zoomMin) {
                toast("Zoom tidak didukung kamera ini")
                return
            }
        }
        selected = c
        panel.visibility = View.VISIBLE
        configurePanel()
        updateChips()
    }

    private fun configurePanel() {
        val sel = selected ?: return
        val e = engine() ?: return
        val c = e.caps ?: return
        updatingSeek = true
        btnAuto.text = "AUTO"
        btnLock.visibility = View.GONE
        when (sel) {
            Chip.EV -> {
                seek.max = (c.evMax - c.evMin).coerceAtLeast(1)
                seek.progress = pro.ev.coerceIn(c.evMin, c.evMax) - c.evMin
                btnAuto.text = "RESET"
                if (c.aeLockOk) btnLock.visibility = View.VISIBLE
            }
            Chip.ISO -> {
                val st = isoSteps(c).map { it.toLong() }
                seek.max = (st.size - 1).coerceAtLeast(1)
                seek.progress = nearestIndex(st, (if (pro.aeManual) pro.iso else e.lastIso.takeIf { it > 0 } ?: 100).toLong())
                if (c.aeLockOk) btnLock.visibility = View.VISIBLE
            }
            Chip.SHUTTER -> {
                val st = shutterSteps(c)
                seek.max = (st.size - 1).coerceAtLeast(1)
                seek.progress = nearestIndex(st, if (pro.aeManual) pro.exposureNs else e.lastExposureNs)
                if (c.aeLockOk) btnLock.visibility = View.VISIBLE
            }
            Chip.FOCUS -> {
                seek.max = 100
                val d = if (pro.focusManual) pro.focusDiopter else e.lastFocus
                seek.progress = (d / c.minFocusDiopter * 100f).roundToInt().coerceIn(0, 100)
            }
            Chip.WB -> {
                seek.max = (c.wbModes.size - 1).coerceAtLeast(1)
                seek.progress = c.wbModes.indexOf(pro.wbMode).coerceAtLeast(0)
                if (c.awbLockOk) btnLock.visibility = View.VISIBLE
            }
            Chip.ZOOM -> {
                seek.max = 100
                seek.progress = zoomToProgress(c, pro.zoom)
                btnAuto.text = "1x"
            }
        }
        updatingSeek = false
        updatePanelTexts()
    }

    private fun updatePanelTexts() {
        val sel = selected ?: return
        val e = engine() ?: return
        val c = e.caps ?: return
        when (sel) {
            Chip.EV -> {
                tvPanelValue.text = String.format(Locale.US, "%+.1f EV", pro.ev * c.evStep)
                btnAuto.isSelected = pro.ev == 0
            }
            Chip.ISO -> {
                tvPanelValue.text = if (pro.aeManual) "ISO ${pro.iso}" else "ISO ${e.lastIso} A"
                btnAuto.isSelected = !pro.aeManual
            }
            Chip.SHUTTER -> {
                val ns = if (pro.aeManual) pro.exposureNs else e.lastExposureNs
                tvPanelValue.text = if (ns > 0) fmtShutter(ns) + (if (pro.aeManual) "" else " A") else "A"
                btnAuto.isSelected = !pro.aeManual
            }
            Chip.FOCUS -> {
                tvPanelValue.text = if (pro.focusManual) focusText(pro.focusDiopter) else "AF"
                btnAuto.isSelected = !pro.focusManual
            }
            Chip.WB -> {
                tvPanelValue.text = WB_LABELS[pro.wbMode] ?: "Auto"
                btnAuto.isSelected = pro.wbMode == CameraMetadata.CONTROL_AWB_MODE_AUTO
            }
            Chip.ZOOM -> {
                tvPanelValue.text = String.format(Locale.US, "%.1fx", pro.zoom)
                btnAuto.isSelected = pro.zoom == 1f
            }
        }
        val locked = if (sel == Chip.WB) pro.awbLock else pro.aeLock
        btnLock.isSelected = locked
        btnLock.text = if (locked) "KUNCI ✓" else "KUNCI"
    }

    /** HP mulai dari nilai AUTO terakhir supaya tidak lompat saat masuk mode manual. */
    private fun ensureManual(e: CameraEncoder, c: CameraCaps) {
        if (pro.aeManual) return
        val isoS = isoSteps(c)
        val shS = shutterSteps(c)
        if (e.lastIso > 0 && isoS.isNotEmpty()) {
            pro.iso = isoS[nearestIndex(isoS.map { it.toLong() }, e.lastIso.toLong())]
        }
        if (e.lastExposureNs > 0 && shS.isNotEmpty()) {
            pro.exposureNs = shS[nearestIndex(shS, e.lastExposureNs)]
        }
        pro.aeManual = true
    }

    private fun onSeek(p: Int) {
        val sel = selected ?: return
        val e = engine() ?: return
        val c = e.caps ?: return
        when (sel) {
            Chip.EV -> {
                pro.aeManual = false
                pro.ev = c.evMin + p
            }
            Chip.ISO -> {
                val st = isoSteps(c)
                if (st.isEmpty()) return
                ensureManual(e, c)
                pro.iso = st[p.coerceIn(0, st.size - 1)]
            }
            Chip.SHUTTER -> {
                val st = shutterSteps(c)
                if (st.isEmpty()) return
                ensureManual(e, c)
                pro.exposureNs = st[p.coerceIn(0, st.size - 1)]
            }
            Chip.FOCUS -> {
                pro.focusManual = true
                pro.focusDiopter = p / 100f * c.minFocusDiopter
            }
            Chip.WB -> pro.wbMode = c.wbModes[p.coerceIn(0, c.wbModes.size - 1)]
            Chip.ZOOM -> pro.zoom = progressToZoom(c, p).coerceIn(c.zoomMin, c.zoomMax)
        }
        e.refresh()
        updatePanelTexts()
        updateChips()
    }

    private fun onAutoClicked() {
        val sel = selected ?: return
        val e = engine() ?: return
        val c = e.caps ?: return
        when (sel) {
            Chip.EV -> {
                pro.ev = 0
                pro.aeManual = false
            }
            Chip.ISO, Chip.SHUTTER -> pro.aeManual = false
            Chip.FOCUS -> pro.focusManual = false
            Chip.WB -> {
                pro.wbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO
                pro.awbLock = false
            }
            Chip.ZOOM -> pro.zoom = 1f.coerceIn(c.zoomMin, c.zoomMax)
        }
        e.refresh()
        configurePanel()
        updateChips()
    }

    // ------------------------------------------------------------ settings dialog

    private fun showSettings() {
        if (StreamService.running) {
            toast("Stop streaming dulu untuk mengubah pengaturan")
            return
        }
        val v = layoutInflater.inflate(R.layout.dialog_settings, null)
        val spRes = v.findViewById<Spinner>(R.id.spResolution)
        val spFps = v.findViewById<Spinner>(R.id.spFps)
        val spCam = v.findViewById<Spinner>(R.id.spCamera)
        val etBitrate = v.findViewById<EditText>(R.id.etBitrate)
        val etPort = v.findViewById<EditText>(R.id.etPort)
        val cbAdaptive = v.findViewById<CheckBox>(R.id.cbAdaptive)
        val etMinBitrate = v.findViewById<EditText>(R.id.etMinBitrate)
        etMinBitrate.setText(prefs.getInt("minmbps", 0).toString())
        val spBuf = v.findViewById<Spinner>(R.id.spBuffer)
        val spCodec = v.findViewById<Spinner>(R.id.spCodec)
        spBuf.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, bufModes)
        spCodec.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, codecs)
        spBuf.setSelection(prefs.getInt("buf", 0).coerceIn(0, bufModes.size - 1))
        spCodec.setSelection(prefs.getInt("codec", 0).coerceIn(0, codecs.size - 1))
        cbAdaptive.isChecked = prefs.getBoolean("adaptive", true)
        spRes.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, resolutions)
        spFps.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, fpsList)
        spCam.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, cams)
        spRes.setSelection(prefs.getInt("res", 1))
        spFps.setSelection(prefs.getInt("fps", 1))
        spCam.setSelection(prefs.getInt("cam", 0))
        etBitrate.setText(prefs.getInt("mbps", 20).toString())
        etPort.setText(prefs.getInt("port", 8554).toString())

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Pengaturan stream")
            .setView(v)
            .setPositiveButton("Simpan") { _, _ ->
                prefs.edit()
                    .putInt("res", spRes.selectedItemPosition)
                    .putInt("fps", spFps.selectedItemPosition)
                    .putInt("cam", spCam.selectedItemPosition)
                    .putInt("mbps", etBitrate.text.toString().toIntOrNull()?.coerceIn(1, 100) ?: 20)
                    .putInt("port", etPort.text.toString().toIntOrNull()?.coerceIn(1024, 65535) ?: 8554)
                    .putBoolean("adaptive", cbAdaptive.isChecked)
                    .putInt("minmbps", etMinBitrate.text.toString().toIntOrNull()?.coerceIn(0, 100) ?: 0)
                    .putInt("buf", spBuf.selectedItemPosition)
                    .putInt("codec", spCodec.selectedItemPosition)
                    .apply()
                stopPreviewEngine() // restart dengan resolusi/kamera baru
                selected = null
                panel.visibility = View.GONE
                startPreviewEngine()
            }
            .setNegativeButton("Batal", null)
            .setNeutralButton("Info & log") { _, _ -> showCamInfo() }
            .show()
    }

    /**
     * Laporan untuk mode transmitter: apakah HP mendukung kamera eksternal, perangkat USB apa yang terpasang,
     * dan apakah Camera2 melihatnya sebagai kamera (LENS_FACING_EXTERNAL).
     */
    private fun usbReport(): String {
        val sb = StringBuilder("== Kamera USB (mode transmitter) ==\n")
        if (cfgFromPrefs().directUsb) {
            sb.append("Mode aktif: Canon DSLR langsung lewat USB-OTG/PTP\n")
        }
        sb.append("Fitur kamera eksternal HP: ")
            .append(if (packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_EXTERNAL)) "ADA" else "TIDAK ADA (HP mungkin tidak mendukung webcam USB lewat Camera2)")
            .append("\n")
        try {
            val um = getSystemService(Context.USB_SERVICE) as UsbManager
            val canon = CanonEosLiveView.findDevice(um)
            sb.append("Canon DSLR PTP: ")
                .append(
                    canon?.let {
                        "${it.productName ?: it.deviceName} (${if (um.hasPermission(it)) "izin ada" else "izin belum diberikan"})"
                    } ?: "tidak terdeteksi"
                )
                .append("\n")
            val devs = um.deviceList.values
            if (devs.isEmpty()) {
                sb.append("Perangkat USB terpasang: tidak ada\n")
            } else {
                for (d in devs) {
                    var video = false
                    var audio = false
                    for (i in 0 until d.interfaceCount) {
                        val c = d.getInterface(i).interfaceClass
                        if (c == 14) video = true
                        if (c == 1) audio = true
                    }
                    sb.append(String.format(Locale.US, "USB %04x:%04x %s%s%s\n", d.vendorId, d.productId,
                        d.productName ?: "", if (video) " [video/UVC]" else "", if (audio) " [audio]" else ""))
                }
            }
        } catch (e: Exception) {
            sb.append("Gagal membaca perangkat USB: ${e.message}\n")
        }
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val parts = cm.cameraIdList.map { id ->
                val ch = cm.getCameraCharacteristics(id)
                val face = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "depan"
                    CameraCharacteristics.LENS_FACING_BACK -> "belakang"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "USB/EKSTERNAL"
                    else -> "lain"
                }
                "[$id $face]"
            }
            val ext = parts.any { it.contains("EKSTERNAL") }
            sb.append("Camera2 melihat: ${parts.joinToString(" ")}\n")
            sb.append(if (ext) "=> Kamera USB TERDETEKSI oleh Camera2, pilih Kamera: USB di Pengaturan.\n"
            else "=> Belum ada kamera USB di Camera2 (belum dicolok, atau HP tidak mendukung).\n")
        } catch (e: Exception) {
            sb.append("Gagal membaca daftar kamera: ${e.message}\n")
        }
        return sb.toString()
    }

    private fun showCamInfo() {
        val e = engine()
        val camInfo = e?.info?.takeIf { it.isNotEmpty() } ?: "Kamera belum siap. Tunggu preview muncul lalu coba lagi."
        val notes = e?.notes?.joinToString("\n") ?: ""
        val txt = usbReport() + "\n\n" + camInfo + (if (notes.isNotEmpty()) "\n\nKoreksi otomatis:\n$notes" else "") +
            "\n\nLog diagnostik (terbaru di bawah):\n" + Diag.last(80)
        val tv = TextView(this)
        tv.text = txt
        tv.textSize = 12f
        tv.setTextIsSelectable(true)
        tv.setPadding(dp(20), dp(12), dp(20), dp(12))
        val sv = ScrollView(this)
        sv.addView(tv)
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Info kamera & log")
            .setView(sv)
            .setPositiveButton("OK", null)
            .show()
    }

    // ------------------------------------------------------------ util

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
