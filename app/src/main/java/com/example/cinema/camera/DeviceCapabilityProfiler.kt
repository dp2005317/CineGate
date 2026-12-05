package com.example.cinema.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size
import com.example.cinema.model.HardwareTier
import com.example.cinema.model.LensFacing
import com.example.cinema.model.LensProfile
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Inspects all rear and front camera sensors using Camera2 CameraCharacteristics
 * and classifies each lens into:
 * - Tier 1: LEVEL_3 or FULL + RAW_SENSOR capability (CinemaDNG + 10-bit HLG + Full Active Array Open Gate)
 * - Tier 2: FULL HAL or native 10-bit HLG without RAW (10-bit HEVC + 4:3 Open Gate stream)
 * - Tier 3: LIMITED / LEGACY HAL (Simulated 4:3 Open Gate + GLES 3.0 Log shader + OEM de-processing)
 */
class DeviceCapabilityProfiler(private val context: Context) {

    companion object {
        private const val TAG = "DeviceCapProfiler"
        private const val OPEN_GATE_TARGET_RATIO = 4.0f / 3.0f
        private const val WIDESCREEN_TARGET_RATIO = 16.0f / 9.0f
    }

    fun profileAllLenses(): List<LensProfile> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return emptyList()

        val profiles = mutableListOf<LensProfile>()
        val cameraIds = try {
            manager.cameraIdList
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enumerate Camera2 IDs", e)
            return emptyList()
        }

        for (id in cameraIds) {
            try {
                val chars = manager.getCameraCharacteristics(id)
                profiles.add(buildLensProfile(id, chars))
            } catch (e: Exception) {
                Log.w(TAG, "Skipping camera $id due to characteristics error: ${e.message}")
            }
        }

        // Order: Rear Wide (~24mm) first, then other rear lenses by focal length, then front lenses.
        // Deduplicate virtual cropped lenses that share identical facing + shortLabel (e.g., dual front IDs).
        return profiles
            .sortedWith(
                compareBy<LensProfile>(
                    { it.facing != LensFacing.BACK },
                    { abs(it.equivalentFocalMm - 24) },
                    { -it.openGateSize.width.toLong() * it.openGateSize.height.toLong() },
                    { it.focalLengthMm }
                )
            )
            .distinctBy { it.facing to it.shortLabel }
    }

    internal fun buildLensProfile(cameraId: String, chars: CameraCharacteristics): LensProfile {
        val facingInt = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
        val facing = when (facingInt) {
            CameraCharacteristics.LENS_FACING_FRONT -> LensFacing.FRONT
            CameraCharacteristics.LENS_FACING_EXTERNAL -> LensFacing.EXTERNAL
            else -> LensFacing.BACK
        }

        val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED
        val hwLevelName = hardwareLevelLabel(hwLevel)

        val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val hasRawCapability = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        val hasManualSensor = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val hasManualPost = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)

        val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSizes = streamMap?.getOutputSizes(ImageFormat.RAW_SENSOR) ?: emptyArray()
        val maxRawSize = rawSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
        val supportsRawSensor = hasRawCapability && maxRawSize != null

        val supports10BitHlg = checkTenBitHlgSupport(chars, capabilities)

        val tier = classifyTier(
            hardwareLevel = hwLevel,
            supportsRawSensor = supportsRawSensor,
            supports10BitHlg = supports10BitHlg
        )

        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val activeW = activeArray?.width() ?: 4000
        val activeH = activeArray?.height() ?: 3000

        val surfaceSizes = streamMap?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
        val openGateSize = selectBestOpenGateSize(surfaceSizes, tier)
        val video16x9Size = selectBest16x9Size(surfaceSizes)
        val isSimulatedOpenGate = tier == HardwareTier.TIER_3_LOG_SIM ||
            (openGateSize.width < activeW * 0.85f)

        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val focalMm = focalLengths?.firstOrNull() ?: 4.5f
        val sensorPhysical = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val cropFactor = if (sensorPhysical != null && sensorPhysical.width > 0.5f) {
            36.0f / sensorPhysical.width
        } else {
            5.5f
        }
        val eqFocalMm = (focalMm * cropFactor).roundToInt().coerceIn(10, 300)

        val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
        val aperture = apertures?.firstOrNull() ?: 1.8f

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        val supportsOis = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)

        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
        val supportsEis = eisModes.any {
            it == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    it == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
        }

        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
        val supportsEdgeOff = edgeModes.contains(CameraMetadata.EDGE_MODE_OFF)

        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
        val supportsNrOff = nrModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF)

        val shadingModes = chars.get(CameraCharacteristics.SHADING_AVAILABLE_MODES) ?: IntArray(0)
        val supportsShadingOff = shadingModes.contains(CameraMetadata.SHADING_MODE_OFF)

        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: Range(50, 3200)
        val exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: Range(125_000L, 1_000_000_000L)
        val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10.0f

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
        val supportedFps = extractCinemaFrameRates(fpsRanges)

        val cfaPattern = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            ?: CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION)
            ?: if (facing == LensFacing.FRONT) 270 else 90

        val shortLabel = when {
            facing == LensFacing.FRONT -> "FRONT"
            eqFocalMm <= 18 -> "0.6×"
            eqFocalMm in 19..35 -> "1×"
            eqFocalMm in 36..64 -> "2×"
            eqFocalMm in 65..100 -> "3×"
            else -> "${(eqFocalMm / 24.0f).roundToInt()}×"
        }

        val displayName = when {
            facing == LensFacing.FRONT -> "Front ${eqFocalMm}mm f/$aperture"
            eqFocalMm <= 18 -> "Ultra-Wide ${eqFocalMm}mm f/$aperture"
            eqFocalMm in 19..35 -> "Main Wide ${eqFocalMm}mm f/$aperture"
            else -> "Telephoto ${eqFocalMm}mm f/$aperture"
        }

        return LensProfile(
            cameraId = cameraId,
            displayName = displayName,
            shortLabel = shortLabel,
            facing = facing,
            focalLengthMm = focalMm,
            equivalentFocalMm = eqFocalMm,
            aperture = aperture,
            hardwareLevelName = hwLevelName,
            tier = tier,
            activeArrayWidth = activeW,
            activeArrayHeight = activeH,
            openGateSize = openGateSize,
            video16x9Size = video16x9Size,
            rawSensorSize = maxRawSize,
            isSimulatedOpenGate = isSimulatedOpenGate,
            supportsRawSensor = supportsRawSensor,
            supports10BitHlg = supports10BitHlg,
            supportsManualSensor = hasManualSensor,
            supportsManualPostProcessing = hasManualPost,
            supportsOis = supportsOis,
            supportsEis = supportsEis,
            supportsEdgeModeOff = supportsEdgeOff,
            supportsNoiseReductionOff = supportsNrOff,
            supportsShadingModeOff = supportsShadingOff,
            isoRange = isoRange,
            exposureRangeNs = exposureRange,
            minFocusDistance = minFocusDist,
            supportedFpsList = supportedFps,
            cfaPattern = cfaPattern,
            sensorOrientation = sensorOrientation
        )
    }

    private fun checkTenBitHlgSupport(
        chars: CameraCharacteristics,
        capabilities: IntArray
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val hasTenBitCap = capabilities.contains(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT
        )
        if (!hasTenBitCap) return false
        val profiles = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            ?: return false
        val supported = profiles.supportedProfiles
        return supported.contains(DynamicRangeProfiles.HLG10) ||
            supported.contains(DynamicRangeProfiles.HDR10) ||
            supported.contains(DynamicRangeProfiles.HDR10_PLUS)
    }

    internal fun classifyTier(
        hardwareLevel: Int,
        supportsRawSensor: Boolean,
        supports10BitHlg: Boolean
    ): HardwareTier {
        val isFlagshipOrFull = hardwareLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 ||
            hardwareLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL

        return when {
            isFlagshipOrFull && supportsRawSensor -> HardwareTier.TIER_1_RAW
            isFlagshipOrFull || supports10BitHlg -> HardwareTier.TIER_2_10BIT
            else -> HardwareTier.TIER_3_LOG_SIM
        }
    }

    /**
     * Selects the highest practical 4:3 Open Gate resolution for real-time video encoding.
     * Caps max width at 4096px for Tier 1/2 and 2880px for Tier 3 mid-range SoCs (e.g., Exynos/MediaTek)
     * so MediaCodec and GPU shaders maintain smooth 24-60fps without thermal overload.
     */
    internal fun selectBestOpenGateSize(sizes: Array<Size>, tier: HardwareTier): Size {
        if (sizes.isEmpty()) return Size(1440, 1080)
        val maxWidthCap = when (tier) {
            HardwareTier.TIER_1_RAW -> 4096
            HardwareTier.TIER_2_10BIT -> 3840
            HardwareTier.TIER_3_LOG_SIM -> 2880
        }

        val fourByThree = sizes.filter { size ->
            if (size.height <= 0 || size.width <= 0) return@filter false
            val ratio = size.width.toFloat() / size.height.toFloat()
            abs(ratio - OPEN_GATE_TARGET_RATIO) < 0.08f && size.width <= maxWidthCap
        }

        return fourByThree.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: sizes.filter { it.width <= maxWidthCap }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: sizes.first()
    }

    private fun selectBest16x9Size(sizes: Array<Size>): Size {
        if (sizes.isEmpty()) return Size(1920, 1080)
        val widescreen = sizes.filter { size ->
            if (size.height <= 0 || size.width <= 0) return@filter false
            val ratio = size.width.toFloat() / size.height.toFloat()
            abs(ratio - WIDESCREEN_TARGET_RATIO) < 0.06f && size.width <= 3840
        }
        return widescreen.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(1920, 1080)
    }

    private fun extractCinemaFrameRates(ranges: Array<Range<Int>>): List<Int> {
        val candidates = listOf(24, 25, 30, 60)
        val supported = candidates.filter { fps ->
            ranges.any { range -> fps in range.lower..range.upper }
        }
        return supported.ifEmpty { listOf(24, 30) }
    }

    private fun hardwareLevelLabel(level: Int): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "LEGACY"
    }
}
