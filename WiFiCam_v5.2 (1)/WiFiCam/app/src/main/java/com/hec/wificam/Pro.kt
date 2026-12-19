package com.hec.wificam

import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.MeteringRectangle
import android.util.Range

/** Setting manual ala Pro Video. Dipakai bersama oleh UI dan CameraEncoder. */
class ProSettings {
    @Volatile var torch = false
    @Volatile var aeManual = false          // true = ISO + shutter manual
    @Volatile var iso = 100
    @Volatile var exposureNs = 16_666_667L
    @Volatile var ev = 0                    // indeks kompensasi eksposur
    @Volatile var aeLock = false
    @Volatile var wbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO
    @Volatile var awbLock = false
    @Volatile var focusManual = false
    @Volatile var focusDiopter = 0f         // 0 = infinity
    @Volatile var zoom = 1f
    @Volatile var afRegion: MeteringRectangle? = null
}

/** Kemampuan kamera yang sedang dipakai (batas slider). */
class CameraCaps(
    val hasManualSensor: Boolean,
    val isoRange: Range<Int>?,
    val exposureRange: Range<Long>?,
    val evMin: Int,
    val evMax: Int,
    val evStep: Float,
    val zoomMin: Float,
    val zoomMax: Float,
    val minFocusDiopter: Float,
    val wbModes: List<Int>,
    val aeLockOk: Boolean,
    val awbLockOk: Boolean,
    val afRegions: Int,
    val aeRegions: Int,
    val hasFlash: Boolean,
)

val WB_ORDER = listOf(
    CameraMetadata.CONTROL_AWB_MODE_AUTO,
    CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
    CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT,
    CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT,
    CameraMetadata.CONTROL_AWB_MODE_TWILIGHT,
    CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
    CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
    CameraMetadata.CONTROL_AWB_MODE_SHADE,
)

val WB_LABELS = mapOf(
    CameraMetadata.CONTROL_AWB_MODE_AUTO to "Auto",
    CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "2800K",
    CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT to "3000K",
    CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "4000K",
    CameraMetadata.CONTROL_AWB_MODE_TWILIGHT to "4500K",
    CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "5500K",
    CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "6500K",
    CameraMetadata.CONTROL_AWB_MODE_SHADE to "7500K",
)
