package com.example.cinema.viewmodel

import android.app.Application
import android.graphics.SurfaceTexture
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.cinema.camera.Camera2Controller
import com.example.cinema.camera.CameraControlParams
import com.example.cinema.camera.ColorMath
import com.example.cinema.camera.DeviceCapabilityProfiler
import com.example.cinema.data.CinemaSettingsRepository
import com.example.cinema.gl.CinemaGLRenderer
import com.example.cinema.gl.CubeLut3D
import com.example.cinema.gl.CubeLutParser
import com.example.cinema.media.AudioMonitor
import com.example.cinema.media.CinemaVideoRecorder
import com.example.cinema.media.VideoRecordingConfig
import com.example.cinema.model.AnamorphicDesqueeze
import com.example.cinema.model.AspectGuide
import com.example.cinema.model.CinemaUiState
import com.example.cinema.model.HardwareTier
import com.example.cinema.model.HudControlTab
import com.example.cinema.model.LensFacing
import com.example.cinema.model.LensProfile
import com.example.cinema.model.LutPreset
import com.example.cinema.model.PeakingColor
import com.example.cinema.model.VideoCodec
import com.example.cinema.raw.CinemaDngRingBuffer
import com.example.cinema.system.DeviceTelemetryMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CinemaViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "CinemaViewModel"
    }

    private val appContext = application.applicationContext
    private val profiler = DeviceCapabilityProfiler(appContext)
    private val settingsRepo = CinemaSettingsRepository(appContext)
    private val rawRingBuffer = CinemaDngRingBuffer(appContext)
    private val videoRecorder = CinemaVideoRecorder(appContext)

    private val _uiState = MutableStateFlow(
        CinemaUiState(
            availableLuts = listOf(
                LutPreset("rec709_neutral", "CineLog → Rec.709", isBuiltIn = true),
                LutPreset("kodak_2383", "Kodak 2383 Print", isBuiltIn = true),
                LutPreset("teal_amber", "Anamorphic Teal/Amber", isBuiltIn = true)
            )
        )
    )
    val uiState: StateFlow<CinemaUiState> = _uiState.asStateFlow()

    private val lutCache = mutableMapOf<String, CubeLut3D>()
    private var glRenderer: CinemaGLRenderer? = null
    private var activeSurfaceTexture: SurfaceTexture? = null
    private var cameraWidth = 1440
    private var cameraHeight = 1080
    private var currentDisplayRotationDeg = 0
    private var recordingTimerJob: Job? = null
    private var bannerClearJob: Job? = null

    private val audioMonitor = AudioMonitor { meter ->
        _uiState.update { it.copy(audioMeter = meter) }
    }

    private val telemetryMonitor = DeviceTelemetryMonitor(appContext) { t ->
        _uiState.update { state ->
            val warnMsg = if (t.thermalState.isWarning && state.thermalState != t.thermalState) {
                "Thermal Guard: ${t.thermalState.label} — consider lowering bitrate or FPS"
            } else {
                state.statusBannerMessage
            }
            state.copy(
                batteryPercent = t.batteryPercent,
                isCharging = t.isCharging,
                storageAvailableGb = t.storageFreeGb,
                thermalState = t.thermalState,
                statusBannerMessage = warnMsg
            )
        }
    }

    private val cameraController = Camera2Controller(
        context = appContext,
        rawRingBuffer = rawRingBuffer,
        onCameraReady = { width, height ->
            cameraWidth = width
            cameraHeight = height
            glRenderer?.updateCameraBufferSize(width, height)
            _uiState.update { it.copy(isCameraReady = true) }
        },
        onLiveTelemetry = { iso, expNs ->
            _uiState.update { it.copy(liveIsoValue = iso, liveShutterNs = expNs) }
        },
        onFrameDropped = { dropped ->
            _uiState.update { it.copy(droppedFrames = dropped) }
            if (dropped == 1 || dropped % 10 == 0) {
                showBanner("Frame-Drop Guard: $dropped frames dropped")
            }
        },
        onError = { msg -> showBanner(msg) }
    )

    init {
        viewModelScope.launch(Dispatchers.Default) {
            val saved = settingsRepo.prefsFlow.first()
            val lenses = profiler.profileAllLenses()
            val primaryLens = lenses.firstOrNull()
            val initialFps = primaryLens?.supportedFpsList?.let { list ->
                if (saved.fps in list) saved.fps else list.first()
            } ?: saved.fps

            val initialShutterNs = ColorMath.exposureNsFromAngle(180f, initialFps)
            val initialApplyLog = primaryLens?.tier == HardwareTier.TIER_3_LOG_SIM ||
                primaryLens?.supports10BitHlg != true

            _uiState.update { state ->
                state.copy(
                    lenses = lenses,
                    activeLens = primaryLens,
                    selectedCodec = saved.codec,
                    bitrateMbps = saved.bitrateMbps,
                    selectedFps = initialFps,
                    openGateEnabled = saved.openGate,
                    tenBitHlgEnabled = primaryLens?.supports10BitHlg == true,
                    shutterSpeedNs = initialShutterNs,
                    isoValue = primaryLens?.isoRange?.let { 400.coerceIn(it.lower, it.upper) } ?: 400,
                    aspectGuide = saved.aspectGuide,
                    anamorphicDesqueeze = saved.anamorphic,
                    externalStorageUri = saved.externalStorageUri,
                    externalStorageName = saved.externalStorageName,
                    renderConfig = state.renderConfig.copy(
                        applyLogShader = initialApplyLog,
                        bakeLutIntoRecording = saved.bakeLut,
                        zebraThresholdIre = saved.zebraIre,
                        peakingColor = saved.peakingColor,
                        anamorphicFactor = saved.anamorphic.factor
                    )
                )
            }
            telemetryMonitor.start(viewModelScope)
            syncRendererOrientation()
            val readySt = activeSurfaceTexture
            if (_uiState.value.permissionsGranted && primaryLens != null && readySt != null) {
                openCameraWithState(primaryLens, readySt)
            }
        }
    }

    fun onPermissionsResult(granted: Boolean) {
        _uiState.update { it.copy(permissionsGranted = granted) }
        if (granted) {
            audioMonitor.start()
            val lens = _uiState.value.activeLens
            val st = activeSurfaceTexture
            if (lens != null && st != null) {
                openCameraWithState(lens, st)
            }
        }
    }

    fun onDisplayRotationChanged(rotationDegrees: Int) {
        currentDisplayRotationDeg = rotationDegrees
        syncRendererOrientation()
    }

    private fun syncRendererOrientation() {
        val lens = _uiState.value.activeLens ?: return
        glRenderer?.updateDisplayOrientation(
            sensorOrientation = lens.sensorOrientation,
            displayRotation = currentDisplayRotationDeg,
            frontFacing = lens.facing == LensFacing.FRONT
        )
    }

    fun onPreviewSurfaceCreated(surface: Surface, width: Int, height: Int) {
        glRenderer?.release()
        val renderer = CinemaGLRenderer(
            context = appContext,
            onSurfaceTextureReady = { st ->
                activeSurfaceTexture = st
                val state = _uiState.value
                val lens = state.activeLens
                if (state.permissionsGranted && lens != null) {
                    openCameraWithState(lens, st)
                }
            },
            onHistogramUpdated = { hist ->
                _uiState.update { it.copy(histogram = hist) }
            }
        )
        renderer.updateRenderConfig(_uiState.value.renderConfig)
        renderer.start(surface, width, height)
        glRenderer = renderer
        syncRendererOrientation()
    }

    fun onPreviewSurfaceChanged(width: Int, height: Int) {
        glRenderer?.resizeViewport(width, height)
    }

    fun onPreviewSurfaceDestroyed() {
        stopRecordingIfNeeded()
        cameraController.closeCamera()
        activeSurfaceTexture = null
        glRenderer?.release()
        glRenderer = null
    }

    fun selectLens(lens: LensProfile) {
        if (_uiState.value.isRecording) {
            showBanner("Stop recording before switching lenses")
            return
        }
        val fps = if (_uiState.value.selectedFps in lens.supportedFpsList) {
            _uiState.value.selectedFps
        } else {
            lens.supportedFpsList.firstOrNull() ?: 30
        }
        val shutterNs = if (_uiState.value.shutterAngleLock180) {
            ColorMath.exposureNsFromAngle(180f, fps)
        } else {
            _uiState.value.shutterSpeedNs
        }
        val clampedIso = _uiState.value.isoValue.coerceIn(lens.isoRange.lower, lens.isoRange.upper)
        val allowRaw = lens.tier == HardwareTier.TIER_1_RAW && lens.supportsRawSensor
        val allow10Bit = lens.supports10BitHlg
        val useLogShader = !allow10Bit || _uiState.value.renderConfig.applyLogShader

        _uiState.update { state ->
            state.copy(
                activeLens = lens,
                selectedFps = fps,
                shutterSpeedNs = shutterNs,
                isoValue = clampedIso,
                rawCinemaDngEnabled = if (allowRaw) state.rawCinemaDngEnabled else false,
                tenBitHlgEnabled = allow10Bit && state.tenBitHlgEnabled,
                renderConfig = state.renderConfig.copy(applyLogShader = useLogShader)
            )
        }
        glRenderer?.updateRenderConfig(_uiState.value.renderConfig)
        syncRendererOrientation()
        activeSurfaceTexture?.let { openCameraWithState(lens, it) }
    }

    fun toggleRecording() {
        if (_uiState.value.isRecording) {
            stopRecordingIfNeeded()
        } else {
            startRecording()
        }
    }

    private fun startRecording() {
        val state = _uiState.value
        val lens = state.activeLens ?: return
        val renderer = glRenderer ?: return

        cameraController.resetDroppedFrames()
        val extUri = state.externalStorageUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val isRawMode = state.rawCinemaDngEnabled &&
            lens.tier == HardwareTier.TIER_1_RAW &&
            lens.supportsRawSensor

        try {
            val destLabel: String
            if (isRawMode) {
                val rawSize = lens.rawSensorSize ?: lens.openGateSize
                val maxFrameBytes = rawSize.width * rawSize.height * 2 + 4096
                val seqName = "RAW_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                destLabel = rawRingBuffer.startSession(
                    sequenceName = seqName,
                    maxFrameBytes = maxFrameBytes,
                    externalTreeUri = extUri
                )
                _uiState.update {
                    it.copy(
                        isRecording = true,
                        droppedFrames = 0,
                        recordingDurationMs = 0L,
                        recordingTimecode = "00:00:00:00"
                    )
                }
                pushCameraParams(reconfigure = false)
            } else {
                val (outW, outH) = renderer.getOutputVideoSize()
                val config = VideoRecordingConfig(
                    width = outW,
                    height = outH,
                    fps = state.selectedFps,
                    bitrateMbps = state.bitrateMbps,
                    codec = state.selectedCodec,
                    tenBitProfile = state.tenBitHlgEnabled && lens.tier != HardwareTier.TIER_3_LOG_SIM,
                    externalTreeUri = extUri
                )
                val startResult = videoRecorder.start(config, audioMonitor)
                destLabel = startResult.destinationLabel
                renderer.attachEncoderSurface(startResult.inputSurface, startResult.width, startResult.height)
                _uiState.update {
                    it.copy(
                        isRecording = true,
                        droppedFrames = 0,
                        recordingDurationMs = 0L,
                        recordingTimecode = "00:00:00:00"
                    )
                }
            }

            startRecordingTicker(isRawMode)
            showBanner(if (isRawMode) "REC CinemaDNG RAW → $destLabel" else "REC → $destLabel")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            showBanner("Recording error: ${e.localizedMessage}")
            stopRecordingIfNeeded()
        }
    }

    private fun stopRecordingIfNeeded() {
        val wasRecording = _uiState.value.isRecording
        recordingTimerJob?.cancel()
        recordingTimerJob = null

        glRenderer?.attachEncoderSurface(null, 0, 0)
        videoRecorder.stop(audioMonitor)
        val rawStats = rawRingBuffer.getBufferHealth()
        rawRingBuffer.stopSession()

        _uiState.update {
            it.copy(
                isRecording = false,
                rawBufferHealth = it.rawBufferHealth.copy(isActive = false),
                lastRecordedSummary = if (wasRecording) {
                    if (it.rawCinemaDngEnabled) {
                        "Saved ${rawStats.framesWritten} CinemaDNG frames (${rawStats.framesDropped} dropped)"
                    } else {
                        "Saved ${it.recordingTimecode} ${it.selectedCodec.label} ${it.bitrateMbps}Mbps"
                    }
                } else {
                    it.lastRecordedSummary
                }
            )
        }
        if (wasRecording) {
            pushCameraParams(reconfigure = false)
            _uiState.value.lastRecordedSummary?.let { showBanner(it) }
        }
    }

    private fun startRecordingTicker(isRawMode: Boolean) {
        recordingTimerJob?.cancel()
        val startMs = System.currentTimeMillis()
        recordingTimerJob = viewModelScope.launch {
            while (isActive && _uiState.value.isRecording) {
                val elapsed = System.currentTimeMillis() - startMs
                val fps = _uiState.value.selectedFps
                val tc = ColorMath.formatSmpteTimecode(elapsed, fps)
                val health = if (isRawMode) rawRingBuffer.getBufferHealth() else _uiState.value.rawBufferHealth
                _uiState.update {
                    it.copy(
                        recordingDurationMs = elapsed,
                        recordingTimecode = tc,
                        rawBufferHealth = health
                    )
                }
                delay(80L)
            }
        }
    }

    // --- Manual Controls & Rig Toggles ---

    fun selectControlTab(tab: HudControlTab) {
        _uiState.update { state ->
            state.copy(activeControlTab = if (state.activeControlTab == tab) HudControlTab.NONE else tab)
        }
    }

    fun setAutoExposure(auto: Boolean) {
        _uiState.update { it.copy(autoExposure = auto) }
        pushCameraParams()
    }

    fun toggleShutterAngle180Lock() {
        _uiState.update { state ->
            val locked = !state.shutterAngleLock180
            val newNs = if (locked) {
                ColorMath.exposureNsFromAngle(180f, state.selectedFps)
            } else {
                state.shutterSpeedNs
            }
            state.copy(
                autoExposure = false,
                shutterAngleLock180 = locked,
                shutterAngleDeg = if (locked) 180f else state.shutterAngleDeg,
                shutterSpeedNs = newNs
            )
        }
        pushCameraParams()
    }

    fun setShutterAngle(angleDeg: Float) {
        val clamped = angleDeg.coerceIn(11.25f, 360f)
        _uiState.update { state ->
            state.copy(
                autoExposure = false,
                shutterAngleLock180 = false,
                shutterAngleDeg = clamped,
                shutterSpeedNs = ColorMath.exposureNsFromAngle(clamped, state.selectedFps)
            )
        }
        pushCameraParams()
    }

    fun setShutterDenominator(denominator: Int) {
        val ns = ColorMath.exposureNsFromDenominator(denominator)
        _uiState.update { state ->
            val angle = ((ns.toDouble() / 1_000_000_000.0) * state.selectedFps * 360.0).toFloat()
            state.copy(
                autoExposure = false,
                shutterAngleLock180 = false,
                shutterAngleDeg = angle.coerceIn(1f, 360f),
                shutterSpeedNs = ns
            )
        }
        pushCameraParams()
    }

    fun setIso(iso: Int) {
        val range = _uiState.value.activeLens?.isoRange
        val clamped = if (range != null) iso.coerceIn(range.lower, range.upper) else iso.coerceIn(50, 6400)
        _uiState.update { it.copy(autoExposure = false, isoValue = clamped) }
        pushCameraParams()
    }

    fun setAutoWhiteBalance(auto: Boolean) {
        _uiState.update { it.copy(autoWhiteBalance = auto) }
        pushCameraParams()
    }

    fun setKelvinWb(kelvin: Int) {
        _uiState.update { it.copy(autoWhiteBalance = false, kelvinWb = kelvin.coerceIn(2000, 10000)) }
        pushCameraParams()
    }

    fun setTintWb(tint: Int) {
        _uiState.update { it.copy(autoWhiteBalance = false, tintWb = tint.coerceIn(-50, 50)) }
        pushCameraParams()
    }

    fun setAutoFocus(auto: Boolean) {
        _uiState.update { it.copy(autoFocus = auto) }
        pushCameraParams()
    }

    fun setFocusDistance(distance: Float) {
        val maxDist = _uiState.value.activeLens?.minFocusDistance ?: 10f
        _uiState.update { it.copy(autoFocus = false, focusDistance = distance.coerceIn(0f, maxDist)) }
        pushCameraParams()
    }

    fun setMicGainDb(gainDb: Float) {
        val clamped = gainDb.coerceIn(-12f, 24f)
        audioMonitor.gainDb = clamped
        _uiState.update { it.copy(micGainDb = clamped) }
    }

    fun setLogShadowLift(lift: Float) {
        updateRenderConfig { it.copy(logShadowLift = lift.coerceIn(0f, 0.15f)) }
    }

    fun setLogHighlightRolloff(rolloff: Float) {
        updateRenderConfig { it.copy(logHighlightRolloff = rolloff.coerceIn(0.4f, 1.0f)) }
    }

    fun toggleLogShader(enabled: Boolean) {
        updateRenderConfig { it.copy(applyLogShader = enabled) }
    }

    fun toggleLutMonitoring() {
        val enabling = !_uiState.value.renderConfig.lutEnabled
        if (enabling) {
            ensureLutUploaded(_uiState.value.activeLutId)
        }
        updateRenderConfig { it.copy(lutEnabled = enabling) }
    }

    fun selectLutPreset(preset: LutPreset) {
        _uiState.update { it.copy(activeLutId = preset.id) }
        ensureLutUploaded(preset.id)
        updateRenderConfig { it.copy(lutEnabled = true) }
    }

    fun importCubeLutFromUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val stream = appContext.contentResolver.openInputStream(uri)
                    ?: error("Cannot open .cube stream")
                val parsed = stream.use { CubeLutParser.parse(it, "User .cube LUT") }
                val id = "custom_${System.currentTimeMillis()}"
                lutCache[id] = parsed
                val preset = LutPreset(id = id, name = parsed.title, isBuiltIn = false, uriString = uri.toString())
                _uiState.update { state ->
                    state.copy(
                        availableLuts = state.availableLuts + preset,
                        activeLutId = id
                    )
                }
                glRenderer?.loadLut(parsed)
                updateRenderConfig { it.copy(lutEnabled = true) }
                showBanner("Loaded 3D LUT: ${parsed.title} (${parsed.size}³)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed parsing .cube LUT", e)
                showBanner("Invalid .cube LUT: ${e.localizedMessage}")
            }
        }
    }

    fun toggleBakeLut(bake: Boolean) {
        updateRenderConfig { it.copy(bakeLutIntoRecording = bake) }
        viewModelScope.launch { settingsRepo.saveBakeLut(bake) }
    }

    fun toggleFocusPeaking() {
        updateRenderConfig { it.copy(focusPeakingEnabled = !it.focusPeakingEnabled) }
    }

    fun setPeakingColor(color: PeakingColor) {
        updateRenderConfig { it.copy(peakingColor = color) }
        viewModelScope.launch { settingsRepo.savePeakingColor(color) }
    }

    fun toggleZebras() {
        updateRenderConfig {
            it.copy(
                zebrasEnabled = !it.zebrasEnabled,
                falseColorEnabled = if (!it.zebrasEnabled) false else it.falseColorEnabled
            )
        }
    }

    fun setZebraThresholdIre(ire: Int) {
        updateRenderConfig { it.copy(zebraThresholdIre = ire) }
        viewModelScope.launch { settingsRepo.saveZebraIre(ire) }
    }

    fun toggleFalseColor() {
        updateRenderConfig {
            it.copy(
                falseColorEnabled = !it.falseColorEnabled,
                zebrasEnabled = if (!it.falseColorEnabled) false else it.zebrasEnabled
            )
        }
    }

    fun toggleHistogram() {
        updateRenderConfig { it.copy(histogramEnabled = !it.histogramEnabled) }
    }

    fun cycleAspectGuide() {
        val all = AspectGuide.entries
        val next = all[(all.indexOf(_uiState.value.aspectGuide) + 1) % all.size]
        setAspectGuide(next)
    }

    fun setAspectGuide(guide: AspectGuide) {
        _uiState.update { it.copy(aspectGuide = guide) }
        viewModelScope.launch { settingsRepo.saveAspectGuide(guide) }
    }

    fun cycleAnamorphicDesqueeze() {
        val all = AnamorphicDesqueeze.entries
        val next = all[(all.indexOf(_uiState.value.anamorphicDesqueeze) + 1) % all.size]
        setAnamorphicDesqueeze(next)
    }

    fun setAnamorphicDesqueeze(desqueeze: AnamorphicDesqueeze) {
        _uiState.update { it.copy(anamorphicDesqueeze = desqueeze) }
        updateRenderConfig { it.copy(anamorphicFactor = desqueeze.factor) }
        viewModelScope.launch { settingsRepo.saveAnamorphic(desqueeze) }
    }

    fun setVideoCodec(codec: VideoCodec) {
        _uiState.update { it.copy(selectedCodec = codec) }
        viewModelScope.launch { settingsRepo.saveCodec(codec) }
    }

    fun setBitrateMbps(mbps: Int) {
        _uiState.update { it.copy(bitrateMbps = mbps) }
        viewModelScope.launch { settingsRepo.saveBitrate(mbps) }
    }

    fun setFrameRate(fps: Int) {
        _uiState.update { state ->
            val newShutter = if (state.shutterAngleLock180) {
                ColorMath.exposureNsFromAngle(180f, fps)
            } else {
                state.shutterSpeedNs
            }
            state.copy(selectedFps = fps, shutterSpeedNs = newShutter)
        }
        viewModelScope.launch { settingsRepo.saveFps(fps) }
        pushCameraParams()
    }

    fun setOpenGateEnabled(enabled: Boolean) {
        _uiState.update { it.copy(openGateEnabled = enabled) }
        viewModelScope.launch { settingsRepo.saveOpenGate(enabled) }
        pushCameraParams(reconfigure = true)
    }

    fun setTenBitHlgEnabled(enabled: Boolean) {
        _uiState.update { it.copy(tenBitHlgEnabled = enabled) }
        pushCameraParams(reconfigure = true)
    }

    fun setRawCinemaDngEnabled(enabled: Boolean) {
        val lens = _uiState.value.activeLens
        if (enabled && (lens == null || lens.tier != HardwareTier.TIER_1_RAW || !lens.supportsRawSensor)) {
            showBanner("CinemaDNG RAW requires a Tier 1 RAW_SENSOR lens")
            return
        }
        _uiState.update { it.copy(rawCinemaDngEnabled = enabled) }
        pushCameraParams(reconfigure = true)
    }

    fun setRawLosslessCompression(enabled: Boolean) {
        _uiState.update { it.copy(rawLosslessCompression = enabled) }
        pushCameraParams()
    }

    fun setOisEnabled(enabled: Boolean) {
        _uiState.update { it.copy(oisEnabled = enabled) }
        pushCameraParams()
    }

    fun setEisEnabled(enabled: Boolean) {
        _uiState.update { it.copy(eisEnabled = enabled) }
        pushCameraParams()
    }

    fun setDisableOemProcessing(disabled: Boolean) {
        _uiState.update { it.copy(disableOemProcessing = disabled) }
        pushCameraParams()
    }

    fun setExternalStorageTreeUri(uri: Uri?) {
        val displayName = uri?.let {
            runCatching {
                DocumentsContract.getTreeDocumentId(it).substringAfterLast(':').ifBlank { "USB-C SSD" }
            }.getOrDefault("USB-C SSD")
        }
        _uiState.update {
            it.copy(
                externalStorageUri = uri?.toString(),
                externalStorageName = displayName
            )
        }
        viewModelScope.launch {
            settingsRepo.saveExternalStorage(uri?.toString(), displayName)
        }
        showBanner(if (uri != null) "External storage mounted: $displayName" else "Switched to Internal DCIM storage")
    }

    fun setShowSettingsSheet(show: Boolean) {
        _uiState.update { it.copy(showSettingsSheet = show) }
    }

    fun setShowHardwareSheet(show: Boolean) {
        _uiState.update { it.copy(showHardwareSheet = show) }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(statusBannerMessage = null) }
    }

    private fun ensureLutUploaded(lutId: String) {
        val lut = lutCache.getOrPut(lutId) { CubeLutParser.generateBuiltInLut(lutId) }
        glRenderer?.loadLut(lut)
    }

    private fun updateRenderConfig(transform: (com.example.cinema.model.RenderConfig) -> com.example.cinema.model.RenderConfig) {
        _uiState.update { state ->
            val updated = transform(state.renderConfig)
            glRenderer?.updateRenderConfig(updated)
            state.copy(renderConfig = updated)
        }
    }

    private fun openCameraWithState(lens: LensProfile, surfaceTexture: SurfaceTexture) {
        cameraController.openCamera(lens, surfaceTexture, buildControlParams())
    }

    private fun pushCameraParams(reconfigure: Boolean = false) {
        cameraController.updateControlParams(buildControlParams(), reconfigureSessionIfNeeded = reconfigure)
    }

    private fun buildControlParams(): CameraControlParams {
        val s = _uiState.value
        return CameraControlParams(
            openGateEnabled = s.openGateEnabled,
            tenBitHlgEnabled = s.tenBitHlgEnabled,
            rawCinemaDngEnabled = s.rawCinemaDngEnabled,
            rawLosslessCompression = s.rawLosslessCompression,
            isRawRecordingActive = s.isRecording && s.rawCinemaDngEnabled,
            targetFps = s.selectedFps,
            autoExposure = s.autoExposure,
            shutterSpeedNs = s.shutterSpeedNs,
            isoValue = s.isoValue,
            autoWhiteBalance = s.autoWhiteBalance,
            kelvinWb = s.kelvinWb,
            tintWb = s.tintWb,
            autoFocus = s.autoFocus,
            focusDistance = s.focusDistance,
            oisEnabled = s.oisEnabled,
            eisEnabled = s.eisEnabled,
            disableOemProcessing = s.disableOemProcessing
        )
    }

    private fun showBanner(message: String) {
        _uiState.update { it.copy(statusBannerMessage = message) }
        bannerClearJob?.cancel()
        bannerClearJob = viewModelScope.launch {
            delay(4000L)
            _uiState.update { if (it.statusBannerMessage == message) it.copy(statusBannerMessage = null) else it }
        }
    }

    override fun onCleared() {
        super.onCleared()
        stopRecordingIfNeeded()
        audioMonitor.stop()
        telemetryMonitor.stop()
        cameraController.stopThread()
        glRenderer?.release()
    }
}
