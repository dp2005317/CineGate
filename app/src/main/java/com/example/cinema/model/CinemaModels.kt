package com.example.cinema.model

import android.util.Range
import android.util.Size

enum class HardwareTier(
    val shortBadge: String,
    val title: String,
    val subtitle: String
) {
    TIER_1_RAW(
        shortBadge = "TIER 1 RAW",
        title = "Flagship Cinema RAW",
        subtitle = "LEVEL_3 / FULL + RAW_SENSOR CinemaDNG + 10-Bit HLG + Full-Sensor Open Gate"
    ),
    TIER_2_10BIT(
        shortBadge = "TIER 2 10-BIT",
        title = "Pro 10-Bit HEVC",
        subtitle = "FULL HAL + 10-Bit HEVC 100-200 Mbps + 4:3 Open Gate Stream"
    ),
    TIER_3_LOG_SIM(
        shortBadge = "TIER 3 LOG-SIM",
        title = "Adaptive Log-Sim Pipeline",
        subtitle = "LIMITED HAL + Simulated 4:3 Open Gate + Real-Time GLES 3.0 Log Shader"
    )
}

enum class LensFacing(val label: String) {
    BACK("Rear"),
    FRONT("Front"),
    EXTERNAL("External")
}

data class LensProfile(
    val cameraId: String,
    val displayName: String,
    val shortLabel: String,
    val facing: LensFacing,
    val focalLengthMm: Float,
    val equivalentFocalMm: Int,
    val aperture: Float,
    val hardwareLevelName: String,
    val tier: HardwareTier,
    val activeArrayWidth: Int,
    val activeArrayHeight: Int,
    val openGateSize: Size,
    val video16x9Size: Size,
    val rawSensorSize: Size?,
    val isSimulatedOpenGate: Boolean,
    val supportsRawSensor: Boolean,
    val supports10BitHlg: Boolean,
    val supportsManualSensor: Boolean,
    val supportsManualPostProcessing: Boolean,
    val supportsOis: Boolean,
    val supportsEis: Boolean,
    val supportsEdgeModeOff: Boolean,
    val supportsNoiseReductionOff: Boolean,
    val supportsShadingModeOff: Boolean,
    val isoRange: Range<Int>,
    val exposureRangeNs: Range<Long>,
    val minFocusDistance: Float,
    val supportedFpsList: List<Int>,
    val cfaPattern: Int,
    val sensorOrientation: Int = 90
)

enum class AspectGuide(val label: String, val ratio: Float?) {
    NONE("OFF", null),
    RATIO_239_1("2.39:1", 2.39f),
    RATIO_185_1("1.85:1", 1.85f),
    RATIO_16_9("16:9", 16f / 9f),
    RATIO_9_16("9:16", 9f / 16f)
}

enum class AnamorphicDesqueeze(val label: String, val factor: Float) {
    X1_00("1.0x", 1.0f),
    X1_33("1.33x", 1.33f),
    X1_55("1.55x", 1.55f),
    X2_00("2.0x", 2.0f)
}

enum class PeakingColor(val label: String, val r: Float, val g: Float, val b: Float) {
    RED("RED", 1.0f, 0.22f, 0.19f),
    GREEN("GRN", 0.19f, 0.85f, 0.36f),
    CYAN("CYN", 0.20f, 0.84f, 1.0f)
}

enum class VideoCodec(val label: String, val mimeType: String) {
    HEVC_H265("HEVC", "video/hevc"),
    AVC_H264("H.264", "video/avc")
}

enum class ThermalState(val label: String, val isWarning: Boolean) {
    NOMINAL("NOMINAL", false),
    LIGHT("WARM", false),
    MODERATE("THERMAL MOD", true),
    SEVERE("THROTTLING", true),
    CRITICAL("OVERHEAT", true)
}

enum class HudControlTab(val label: String) {
    NONE(""),
    SHUTTER("SHUTTER"),
    ISO("ISO"),
    WB("WB"),
    FOCUS("FOCUS"),
    LOG("LOG"),
    AUDIO("MIC")
}

data class LutPreset(
    val id: String,
    val name: String,
    val isBuiltIn: Boolean,
    val uriString: String? = null
)

data class HistogramData(
    val red: FloatArray = FloatArray(64),
    val green: FloatArray = FloatArray(64),
    val blue: FloatArray = FloatArray(64),
    val luma: FloatArray = FloatArray(64)
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HistogramData) return false
        return luma.contentEquals(other.luma)
    }

    override fun hashCode(): Int = luma.contentHashCode()
}

data class AudioMeterState(
    val leftDb: Float = -60f,
    val rightDb: Float = -60f,
    val leftPeakDb: Float = -60f,
    val rightPeakDb: Float = -60f,
    val isClipping: Boolean = false
)

data class RawBufferHealth(
    val isActive: Boolean = false,
    val fillPercent: Float = 0f,
    val writeSpeedMBps: Float = 0f,
    val framesWritten: Long = 0L,
    val framesDropped: Long = 0L,
    val usingNativeNdk: Boolean = false
)

data class RenderConfig(
    val applyLogShader: Boolean = true,
    val logShadowLift: Float = 0.04f,
    val logHighlightRolloff: Float = 0.78f,
    val lutEnabled: Boolean = false,
    val bakeLutIntoRecording: Boolean = false,
    val lutIntensity: Float = 1.0f,
    val focusPeakingEnabled: Boolean = false,
    val peakingColor: PeakingColor = PeakingColor.CYAN,
    val peakingThreshold: Float = 0.22f,
    val zebrasEnabled: Boolean = false,
    val zebraThresholdIre: Int = 95,
    val falseColorEnabled: Boolean = false,
    val anamorphicFactor: Float = 1.0f,
    val histogramEnabled: Boolean = true
)

data class CinemaUiState(
    val permissionsGranted: Boolean = false,
    val isCameraReady: Boolean = false,
    val lenses: List<LensProfile> = emptyList(),
    val activeLens: LensProfile? = null,
    val isRecording: Boolean = false,
    val recordingTimecode: String = "00:00:00:00",
    val recordingDurationMs: Long = 0L,
    val droppedFrames: Int = 0,
    val rawCinemaDngEnabled: Boolean = false,
    val rawLosslessCompression: Boolean = false,
    val tenBitHlgEnabled: Boolean = false,
    val openGateEnabled: Boolean = true,
    val selectedFps: Int = 24,
    val selectedCodec: VideoCodec = VideoCodec.HEVC_H265,
    val bitrateMbps: Int = 120,
    // Manual camera overrides (starts properly exposed on launch; switches to manual immediately on drag/lock)
    val autoExposure: Boolean = true,
    val shutterAngleLock180: Boolean = true,
    val shutterAngleDeg: Float = 180f,
    val shutterSpeedNs: Long = 20_833_333L, // 1/48s
    val isoValue: Int = 400,
    val liveIsoValue: Int = 400,
    val liveShutterNs: Long = 20_833_333L,
    val autoWhiteBalance: Boolean = true,
    val kelvinWb: Int = 5600,
    val tintWb: Int = 0,
    val autoFocus: Boolean = true,
    val focusDistance: Float = 0.0f, // 0 = infinity, max = minFocusDistance
    val oisEnabled: Boolean = true,
    val eisEnabled: Boolean = false,
    val disableOemProcessing: Boolean = true,
    // Color & Scopes
    val renderConfig: RenderConfig = RenderConfig(),
    val availableLuts: List<LutPreset> = emptyList(),
    val activeLutId: String = "rec709_neutral",
    val aspectGuide: AspectGuide = AspectGuide.NONE,
    val anamorphicDesqueeze: AnamorphicDesqueeze = AnamorphicDesqueeze.X1_00,
    val showGrid: Boolean = true,
    // Audio & Telemetry
    val micGainDb: Float = 0f,
    val audioMeter: AudioMeterState = AudioMeterState(),
    val histogram: HistogramData = HistogramData(),
    val rawBufferHealth: RawBufferHealth = RawBufferHealth(),
    val batteryPercent: Int = 100,
    val isCharging: Boolean = false,
    val storageAvailableGb: Float = 0f,
    val externalStorageUri: String? = null,
    val externalStorageName: String? = null,
    val thermalState: ThermalState = ThermalState.NOMINAL,
    // HUD interaction state
    val activeControlTab: HudControlTab = HudControlTab.NONE,
    val showSettingsSheet: Boolean = false,
    val showHardwareSheet: Boolean = false,
    val statusBannerMessage: String? = null,
    val lastRecordedSummary: String? = null
)
