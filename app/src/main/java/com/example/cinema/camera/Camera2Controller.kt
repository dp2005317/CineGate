package com.example.cinema.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import com.example.cinema.model.HardwareTier
import com.example.cinema.model.LensProfile
import com.example.cinema.raw.CinemaDngRingBuffer
import java.util.LinkedHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

data class CameraControlParams(
    val openGateEnabled: Boolean = true,
    val tenBitHlgEnabled: Boolean = false,
    val rawCinemaDngEnabled: Boolean = false,
    val rawLosslessCompression: Boolean = false,
    val isRawRecordingActive: Boolean = false,
    val targetFps: Int = 24,
    val autoExposure: Boolean = false,
    val shutterSpeedNs: Long = 20_833_333L,
    val isoValue: Int = 400,
    val autoWhiteBalance: Boolean = false,
    val kelvinWb: Int = 5600,
    val tintWb: Int = 0,
    val autoFocus: Boolean = true,
    val focusDistance: Float = 0.0f,
    val oisEnabled: Boolean = true,
    val eisEnabled: Boolean = false,
    val disableOemProcessing: Boolean = true
)

/**
 * Low-level Camera2 Engine (no CameraX).
 * Manages device lifecycle, Open Gate / 16:9 stream configuration, 10-bit HLG DynamicRangeProfiles,
 * Tier 1 RAW_SENSOR ImageReader pipeline, full manual CaptureRequest overrides, and frame-drop detection.
 */
class Camera2Controller(
    private val context: Context,
    private val rawRingBuffer: CinemaDngRingBuffer,
    private val onCameraReady: (width: Int, height: Int) -> Unit,
    private val onLiveTelemetry: (iso: Int, exposureNs: Long) -> Unit,
    private val onFrameDropped: (totalDropped: Int) -> Unit,
    private val onError: (String) -> Unit
) {

    companion object {
        private const val TAG = "Camera2Controller"
        private const val RAW_READER_MAX_IMAGES = 6
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var rawImageReader: ImageReader? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeLens: LensProfile? = null
    private var currentSurfaceTexture: SurfaceTexture? = null
    private var currentParams: CameraControlParams = CameraControlParams()

    private val isClosing = AtomicBoolean(false)
    private var lastSensorTimestampNs = 0L
    private var droppedFrameCount = 0
    private var lastTelemetryUpdateMs = 0L

    // Synchronized timestamp -> TotalCaptureResult cache to pair RAW_SENSOR Images with exact metadata
    private val recentResults = object : LinkedHashMap<Long, TotalCaptureResult>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, TotalCaptureResult>?): Boolean {
            return size > 24
        }
    }

    fun startThread() {
        if (cameraThread != null) return
        cameraThread = HandlerThread("CineGate-Camera2").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)
    }

    fun stopThread() {
        closeCamera()
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    @SuppressLint("MissingPermission")
    fun openCamera(
        lens: LensProfile,
        surfaceTexture: SurfaceTexture,
        params: CameraControlParams
    ) {
        startThread()
        isClosing.set(false)
        activeLens = lens
        currentSurfaceTexture = surfaceTexture
        currentParams = params
        lastSensorTimestampNs = 0L

        cameraHandler?.post {
            try {
                closeSessionAndDeviceInternal()
                activeCharacteristics = cameraManager.getCameraCharacteristics(lens.cameraId)

                cameraManager.openCamera(
                    lens.cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (isClosing.get()) {
                                camera.close()
                                return
                            }
                            cameraDevice = camera
                            createCaptureSessionInternal()
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            if (cameraDevice == camera) cameraDevice = null
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            camera.close()
                            if (cameraDevice == camera) cameraDevice = null
                            onError("Camera2 hardware error ($error) on ${lens.displayName}")
                        }
                    },
                    cameraHandler
                )
            } catch (e: SecurityException) {
                onError("Camera permission required")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open camera ${lens.cameraId}", e)
                onError("Unable to open ${lens.displayName}: ${e.localizedMessage}")
            }
        }
    }

    fun updateControlParams(params: CameraControlParams, reconfigureSessionIfNeeded: Boolean = false) {
        val prev = currentParams
        currentParams = params
        val needsReconfigure = reconfigureSessionIfNeeded ||
            prev.openGateEnabled != params.openGateEnabled ||
            prev.tenBitHlgEnabled != params.tenBitHlgEnabled ||
            prev.rawCinemaDngEnabled != params.rawCinemaDngEnabled

        cameraHandler?.post {
            if (cameraDevice == null) return@post
            if (needsReconfigure) {
                createCaptureSessionInternal()
            } else {
                applyRepeatingRequestInternal()
            }
        }
    }

    fun resetDroppedFrames() {
        droppedFrameCount = 0
    }

    fun closeCamera() {
        isClosing.set(true)
        cameraHandler?.post { closeSessionAndDeviceInternal() }
    }

    private fun closeSessionAndDeviceInternal() {
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null

        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null

        try {
            rawImageReader?.close()
        } catch (_: Exception) {
        }
        rawImageReader = null

        try {
            previewSurface?.release()
        } catch (_: Exception) {
        }
        previewSurface = null

        synchronized(recentResults) { recentResults.clear() }
    }

    private fun createCaptureSessionInternal() {
        val device = cameraDevice ?: return
        val lens = activeLens ?: return
        val st = currentSurfaceTexture ?: return
        val chars = activeCharacteristics ?: return

        try {
            captureSession?.close()
            captureSession = null
            rawImageReader?.close()
            rawImageReader = null
            previewSurface?.release()

            val targetSize = if (currentParams.openGateEnabled) lens.openGateSize else lens.video16x9Size
            st.setDefaultBufferSize(targetSize.width, targetSize.height)
            val surf = Surface(st)
            previewSurface = surf
            onCameraReady(targetSize.width, targetSize.height)

            val useRawStream = currentParams.rawCinemaDngEnabled &&
                lens.tier == HardwareTier.TIER_1_RAW &&
                lens.supportsRawSensor &&
                lens.rawSensorSize != null

            val targets = mutableListOf(surf)
            if (useRawStream) {
                val rawSize = lens.rawSensorSize!!
                val reader = ImageReader.newInstance(
                    rawSize.width,
                    rawSize.height,
                    ImageFormat.RAW_SENSOR,
                    RAW_READER_MAX_IMAGES
                )
                reader.setOnImageAvailableListener({ r ->
                    val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        if (currentParams.isRawRecordingActive) {
                            val matchedResult = synchronized(recentResults) {
                                recentResults[img.timestamp] ?: recentResults.values.lastOrNull()
                            }
                            rawRingBuffer.enqueueRawImage(
                                image = img,
                                characteristics = chars,
                                captureResult = matchedResult,
                                fps = currentParams.targetFps,
                                losslessCompression = currentParams.rawLosslessCompression
                            )
                        }
                    } finally {
                        img.close()
                    }
                }, cameraHandler)
                rawImageReader = reader
                targets.add(reader.surface)
            }

            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (isClosing.get() || cameraDevice == null) {
                        session.close()
                        return
                    }
                    captureSession = session
                    applyRepeatingRequestInternal()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e(TAG, "CaptureSession configuration failed; retrying standard SDR stream")
                    if (currentParams.tenBitHlgEnabled || currentParams.rawCinemaDngEnabled) {
                        currentParams = currentParams.copy(
                            tenBitHlgEnabled = false,
                            rawCinemaDngEnabled = false
                        )
                        createCaptureSessionInternal()
                    } else {
                        onError("Capture session failed on ${lens.displayName}")
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val useHlg10 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    currentParams.tenBitHlgEnabled &&
                    lens.supports10BitHlg &&
                    !useRawStream

                val outputConfigs = targets.mapIndexed { idx, surface ->
                    OutputConfiguration(surface).apply {
                        if (useHlg10 && idx == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            dynamicRangeProfile = DynamicRangeProfiles.HLG10
                        }
                    }
                }

                val executor = Executor { command -> cameraHandler?.post(command) }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputConfigs,
                    executor,
                    stateCallback
                )
                device.createCaptureSession(sessionConfig)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(targets, stateCallback, cameraHandler)
            }
        } catch (e: CameraAccessException) {
            Log.e(TAG, "CameraAccessException configuring session", e)
            onError("Camera session error: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Error configuring capture session", e)
            onError("Session setup error: ${e.localizedMessage}")
        }
    }

    private fun applyRepeatingRequestInternal() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val lens = activeLens ?: return
        val surf = previewSurface ?: return
        val params = currentParams

        try {
            val builder = try {
                device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            } catch (_: Exception) {
                device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            }
            builder.addTarget(surf)
            rawImageReader?.surface?.let { rawSurf ->
                if (params.isRawRecordingActive) {
                    builder.addTarget(rawSurf)
                }
            }

            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

            // 1. Frame rate range matching (24 / 25 / 30 / 60 fps)
            val fpsRange = selectFpsRange(params.targetFps)
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)

            // 2. Manual Exposure (Shutter Speed / Angle + ISO)
            if (!params.autoExposure && lens.supportsManualSensor) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                val clampedIso = params.isoValue.coerceIn(lens.isoRange.lower, lens.isoRange.upper)
                val clampedExp = params.shutterSpeedNs.coerceIn(
                    lens.exposureRangeNs.lower,
                    lens.exposureRangeNs.upper
                )
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / params.targetFps.coerceAtLeast(1))
            } else {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            }

            // 3. Manual Focus (Rack Focus) vs Continuous Video AF
            if (!params.autoFocus && lens.minFocusDistance > 0f) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                val clampedFocus = params.focusDistance.coerceIn(0f, lens.minFocusDistance)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, clampedFocus)
            } else {
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                )
            }

            // 4. Manual White Balance via Kelvin + Tint -> RggbChannelVector + Transform Matrix
            if (!params.autoWhiteBalance && lens.supportsManualPostProcessing) {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_MODE,
                    CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                )
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_GAINS,
                    ColorMath.kelvinTintToRggbGains(params.kelvinWb, params.tintWb)
                )
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                    ColorMath.rec709ColorSpaceTransform()
                )
            } else {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_MODE,
                    CameraMetadata.COLOR_CORRECTION_MODE_FAST
                )
            }

            // 5. OIS & EIS Stabilization
            if (lens.supportsOis) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    if (params.oisEnabled) {
                        CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                    } else {
                        CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
                    }
                )
            }
            if (lens.supportsEis) {
                builder.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    if (params.eisEnabled) {
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    } else {
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                    }
                )
            }

            // 6. Tier 3 OEM de-sharpening & Tier 1 Pure Linear RAW sensor readout
            val wantPureRaw = params.rawCinemaDngEnabled && lens.tier == HardwareTier.TIER_1_RAW
            if (wantPureRaw || params.disableOemProcessing) {
                if (lens.supportsEdgeModeOff) {
                    builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                }
                if (lens.supportsNoiseReductionOff) {
                    builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                }
            }
            if (wantPureRaw && lens.supportsShadingModeOff) {
                builder.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_OFF)
            }

            session.setRepeatingRequest(builder.build(), captureCallback, cameraHandler)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update repeating CaptureRequest", e)
        }
    }

    private fun selectFpsRange(targetFps: Int): Range<Int> {
        val ranges = activeCharacteristics?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return Range(targetFps, targetFps)

        // Prefer fixed FPS range [fps, fps] for cinema cadence
        ranges.firstOrNull { it.lower == targetFps && it.upper == targetFps }?.let { return it }
        // Otherwise choose range whose upper == targetFps and highest lower bound
        ranges.filter { it.upper == targetFps }.maxByOrNull { it.lower }?.let { return it }
        // Otherwise any range containing targetFps
        ranges.firstOrNull { targetFps in it.lower..it.upper }?.let { return it }
        return ranges.firstOrNull() ?: Range(24, 30)
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
            if (ts != null) {
                synchronized(recentResults) {
                    recentResults[ts] = result
                }

                // Frame-drop watchdog based on sensor hardware timestamps
                if (lastSensorTimestampNs > 0L) {
                    val deltaNs = ts - lastSensorTimestampNs
                    val expectedNs = 1_000_000_000L / currentParams.targetFps.coerceAtLeast(1)
                    if (deltaNs > (expectedNs * 1.75).toLong()) {
                        val missed = ((deltaNs / expectedNs) - 1L).toInt().coerceIn(1, 10)
                        droppedFrameCount += missed
                        onFrameDropped(droppedFrameCount)
                    }
                }
                lastSensorTimestampNs = ts
            }

            val nowMs = System.currentTimeMillis()
            if (nowMs - lastTelemetryUpdateMs >= 200L) {
                lastTelemetryUpdateMs = nowMs
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: currentParams.isoValue
                val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: currentParams.shutterSpeedNs
                onLiveTelemetry(iso, exp)
            }
        }
    }
}
