package com.example.cinema.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.cinema.camera.ColorMath
import com.example.cinema.model.CinemaUiState
import com.example.cinema.model.HardwareTier
import com.example.cinema.model.HudControlTab
import com.example.cinema.ui.components.AudioVuMeterCard
import com.example.cinema.ui.components.CinemaSettingsOverlay
import com.example.cinema.ui.components.FramingGuidesOverlay
import com.example.cinema.ui.components.HardwareProfilerOverlay
import com.example.cinema.ui.components.LiquidGlassPill
import com.example.cinema.ui.components.LiveHistogramCard
import com.example.cinema.ui.components.RawBufferHealthGauge
import com.example.cinema.ui.components.RotaryCinemaSlider
import com.example.cinema.viewmodel.CinemaViewModel
import com.example.ui.theme.CinemaAmber
import com.example.ui.theme.CinemaCrimson
import com.example.ui.theme.CinemaCyan
import com.example.ui.theme.CinemaEmerald
import com.example.ui.theme.CinemaViolet
import com.example.ui.theme.GlassBorder
import com.example.ui.theme.GlassDarkFill
import com.example.ui.theme.ObsidianBase
import com.example.ui.theme.TelemetryMonoStyle
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.TimecodeMonoStyle
import kotlin.math.roundToInt

@Composable
fun CinemaHudScreen(
    state: CinemaUiState,
    viewModel: CinemaViewModel,
    onRequestPermissions: () -> Unit,
    onPickLutFile: () -> Unit,
    onPickExternalSsd: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBase)
    ) {
        if (!state.permissionsGranted) {
            PermissionOnboardingCard(onRequestPermissions = onRequestPermissions)
            return@Box
        }

        // 1. Live OpenGL ES 3.0 Cinema Viewfinder Surface (TextureView avoids SurfaceView Z-order & EGL_BAD_SURFACE races with Compose RenderThread)
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    isOpaque = true
                    var boundSurface: Surface? = null
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(
                            surfaceTexture: SurfaceTexture,
                            width: Int,
                            height: Int
                        ) {
                            boundSurface?.release()
                            val surf = Surface(surfaceTexture)
                            boundSurface = surf
                            viewModel.onPreviewSurfaceCreated(surf, width, height)
                        }

                        override fun onSurfaceTextureSizeChanged(
                            surfaceTexture: SurfaceTexture,
                            width: Int,
                            height: Int
                        ) {
                            viewModel.onPreviewSurfaceChanged(width, height)
                        }

                        override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                            viewModel.onPreviewSurfaceDestroyed()
                            boundSurface?.release()
                            boundSurface = null
                            return true
                        }

                        override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
                    }
                }
            }
        )

        // 2. Vector Framing Guides (2.39:1, 1.85:1, 16:9, 9:16 Safe Zone inside 4:3 Open Gate)
        FramingGuidesOverlay(
            guide = state.aspectGuide,
            showGrid = state.showGrid
        )

        // 3. Adaptive Frosted Liquid Glass Cinema HUD Overlay (Portrait & Landscape)
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            val isPortrait = maxHeight >= maxWidth

            if (isPortrait) {
                // PORTRAIT ERGONOMIC CINEMA HUD
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PortraitTopTelemetryBar(
                            state = state,
                            onOpenHardwareInspector = { viewModel.setShowHardwareSheet(true) },
                            onOpenSettings = { viewModel.setShowSettingsSheet(true) }
                        )

                        // Compact floating scopes tucked cleanly below telemetry bar
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            if (state.renderConfig.histogramEnabled) {
                                LiveHistogramCard(histogram = state.histogram)
                            }
                            AudioVuMeterCard(
                                audioMeter = state.audioMeter,
                                gainDb = state.micGainDb,
                                onClick = { viewModel.selectControlTab(HudControlTab.AUDIO) }
                            )
                            AnimatedVisibility(
                                visible = state.rawBufferHealth.isActive || state.rawCinemaDngEnabled,
                                enter = fadeIn(),
                                exit = fadeOut()
                            ) {
                                RawBufferHealthGauge(health = state.rawBufferHealth)
                            }
                        }

                        // Status / Thermal / Frame-Drop Toast
                        AnimatedVisibility(
                            visible = state.statusBannerMessage != null,
                            enter = fadeIn() + slideInVertically { -it / 2 },
                            exit = fadeOut() + slideOutVertically { -it / 2 }
                        ) {
                            state.statusBannerMessage?.let { msg ->
                                StatusBannerPill(msg = msg, onDismiss = { viewModel.dismissBanner() })
                            }
                        }
                    }

                    // Bottom Ergonomic Portrait Dock: Rotary Wheel + Controls + Lenses + Record Bar
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        BottomCinemaDock(
                            state = state,
                            viewModel = viewModel,
                            modifier = Modifier.fillMaxWidth()
                        )
                        PortraitShutterAndLensBar(
                            state = state,
                            onSelectLens = { viewModel.selectLens(it) },
                            onToggleRecord = { viewModel.toggleRecording() },
                            onPickLutFile = onPickLutFile,
                            onPickExternalSsd = onPickExternalSsd
                        )
                    }
                }
            } else {
                // LANDSCAPE CINEMA RIG HUD
                TopTelemetryBar(
                    state = state,
                    onOpenHardwareInspector = { viewModel.setShowHardwareSheet(true) },
                    onOpenSettings = { viewModel.setShowSettingsSheet(true) },
                    modifier = Modifier.align(Alignment.TopCenter)
                )

                // LEFT FLOATING SCOPES
                Column(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(vertical = 48.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (state.renderConfig.histogramEnabled) {
                        LiveHistogramCard(histogram = state.histogram)
                    }
                    AudioVuMeterCard(
                        audioMeter = state.audioMeter,
                        gainDb = state.micGainDb,
                        onClick = { viewModel.selectControlTab(HudControlTab.AUDIO) }
                    )
                    AnimatedVisibility(
                        visible = state.rawBufferHealth.isActive || state.rawCinemaDngEnabled,
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        RawBufferHealthGauge(health = state.rawBufferHealth)
                    }
                }

                // RIGHT ERGONOMIC RAIL
                RightControlRail(
                    state = state,
                    onSelectLens = { viewModel.selectLens(it) },
                    onToggleRecord = { viewModel.toggleRecording() },
                    onPickLutFile = onPickLutFile,
                    onPickExternalSsd = onPickExternalSsd,
                    modifier = Modifier.align(Alignment.CenterEnd)
                )

                // STATUS / THERMAL / FRAME-DROP BANNER TOAST
                AnimatedVisibility(
                    visible = state.statusBannerMessage != null,
                    enter = fadeIn() + slideInVertically { -it / 2 },
                    exit = fadeOut() + slideOutVertically { -it / 2 },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 48.dp)
                ) {
                    state.statusBannerMessage?.let { msg ->
                        StatusBannerPill(msg = msg, onDismiss = { viewModel.dismissBanner() })
                    }
                }

                // BOTTOM CONTROL DOCK + EXPANDABLE ROTARY WHEEL
                BottomCinemaDock(
                    state = state,
                    viewModel = viewModel,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(end = 84.dp)
                )
            }
        }

        // 4. Modal Overlays (Rig Settings & Hardware Capability Inspector)
        if (state.showSettingsSheet) {
            CinemaSettingsOverlay(
                state = state,
                viewModel = viewModel,
                onPickLutFile = onPickLutFile,
                onPickExternalSsd = onPickExternalSsd,
                onDismiss = { viewModel.setShowSettingsSheet(false) }
            )
        }

        if (state.showHardwareSheet) {
            HardwareProfilerOverlay(
                lenses = state.lenses,
                activeLens = state.activeLens,
                onSelectLens = { viewModel.selectLens(it) },
                onDismiss = { viewModel.setShowHardwareSheet(false) }
            )
        }
    }
}

@Composable
private fun StatusBannerPill(
    msg: String,
    onDismiss: () -> Unit
) {
    LiquidGlassPill(
        accentColor = if (msg.contains("Thermal", true) || msg.contains("drop", true)) {
            CinemaCrimson
        } else {
            CinemaCyan
        },
        isActive = true,
        onClick = onDismiss
    ) {
        Text(
            text = msg,
            style = TelemetryMonoStyle.copy(color = TextPrimary, fontSize = 11.sp)
        )
    }
}

@Composable
private fun PortraitTopTelemetryBar(
    state: CinemaUiState,
    onOpenHardwareInspector: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val lens = state.activeLens
    val tier = lens?.tier ?: HardwareTier.TIER_3_LOG_SIM
    val tierColor = when (tier) {
        HardwareTier.TIER_1_RAW -> CinemaViolet
        HardwareTier.TIER_2_10BIT -> CinemaCyan
        HardwareTier.TIER_3_LOG_SIM -> CinemaAmber
    }
    val modeTag = when {
        state.rawCinemaDngEnabled -> "DNG RAW"
        state.tenBitHlgEnabled -> "${state.selectedCodec.label} 10B ${state.bitrateMbps}M"
        state.renderConfig.applyLogShader -> "${state.selectedCodec.label} LOG ${state.bitrateMbps}M"
        else -> "${state.selectedCodec.label} ${state.bitrateMbps}M"
    }
    val resShort = if (state.openGateEnabled) {
        lens?.openGateSize?.let { "4:3 ${it.width}×${it.height}" } ?: "4:3 OPEN GATE"
    } else {
        lens?.video16x9Size?.let { "16:9 ${it.width}×${it.height}" } ?: "16:9 UHD"
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Row 1: Tier Badge + Open Gate + Settings Gear
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LiquidGlassPill(
                    accentColor = tierColor,
                    isActive = true,
                    onClick = onOpenHardwareInspector,
                    modifier = Modifier.testTag("tier_badge_button")
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(tierColor)
                    )
                    Text(
                        text = tier.shortBadge,
                        style = TelemetryMonoStyle.copy(color = tierColor, fontWeight = FontWeight.Bold)
                    )
                }
                LiquidGlassPill(onClick = onOpenSettings) {
                    Text(text = resShort, style = TelemetryMonoStyle.copy(color = TextPrimary))
                }
            }

            Spacer(modifier = Modifier.width(6.dp))

            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .size(40.dp)
                    .minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .background(GlassDarkFill)
                    .border(0.8.dp, GlassBorder, CircleShape)
                    .testTag("settings_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = stringResource(R.string.cd_settings_button),
                    tint = TextPrimary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        // Row 2: FPS/Codec + Thermal + Storage + Battery
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LiquidGlassPill(onClick = onOpenSettings) {
                Text(
                    text = "${state.selectedFps}P • $modeTag",
                    style = TelemetryMonoStyle.copy(color = CinemaCyan, fontSize = 10.sp)
                )
            }
            val thermalColor = if (state.thermalState.isWarning) CinemaCrimson else CinemaEmerald
            LiquidGlassPill(accentColor = thermalColor, isActive = state.thermalState.isWarning) {
                Icon(
                    imageVector = Icons.Default.Thermostat,
                    contentDescription = "Thermal status",
                    tint = thermalColor,
                    modifier = Modifier.size(12.dp)
                )
                Text(
                    text = state.thermalState.label,
                    style = TelemetryMonoStyle.copy(color = thermalColor, fontSize = 10.sp)
                )
            }
            val hasExternal = state.externalStorageUri != null
            LiquidGlassPill(accentColor = CinemaEmerald, isActive = hasExternal) {
                Icon(
                    imageVector = if (hasExternal) Icons.Default.Usb else Icons.Default.Storage,
                    contentDescription = "Storage target",
                    tint = if (hasExternal) CinemaEmerald else TextSecondary,
                    modifier = Modifier.size(12.dp)
                )
                Text(
                    text = if (hasExternal) stringResource(R.string.storage_external_ssd)
                    else String.format("%.1fGB", state.storageAvailableGb),
                    style = TelemetryMonoStyle.copy(
                        color = if (hasExternal) CinemaEmerald else TextPrimary,
                        fontSize = 10.sp
                    )
                )
            }
            val battColor = when {
                state.isCharging -> CinemaEmerald
                state.batteryPercent <= 15 -> CinemaCrimson
                else -> TextPrimary
            }
            LiquidGlassPill {
                Icon(
                    imageVector = if (state.isCharging) Icons.Default.BatteryChargingFull else Icons.Default.BatteryStd,
                    contentDescription = "Battery level",
                    tint = battColor,
                    modifier = Modifier.size(12.dp)
                )
                Text(
                    text = "${state.batteryPercent}%",
                    style = TelemetryMonoStyle.copy(color = battColor, fontSize = 10.sp)
                )
            }
        }
    }
}

@Composable
private fun PortraitShutterAndLensBar(
    state: CinemaUiState,
    onSelectLens: (com.example.cinema.model.LensProfile) -> Unit,
    onToggleRecord: () -> Unit,
    onPickLutFile: () -> Unit,
    onPickExternalSsd: () -> Unit
) {
    val innerCorner by animateDpAsState(
        targetValue = if (state.isRecording) 10.dp else 28.dp,
        animationSpec = spring(),
        label = "portrait_record_shape"
    )
    val innerSize by animateDpAsState(
        targetValue = if (state.isRecording) 26.dp else 52.dp,
        animationSpec = spring(),
        label = "portrait_record_size"
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Horizontal Lens Switcher Row
        if (state.lenses.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                state.lenses.take(4).forEach { lens ->
                    val isSelected = lens.cameraId == state.activeLens?.cameraId
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(width = 48.dp, height = 30.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isSelected) CinemaAmber.copy(alpha = 0.24f) else GlassDarkFill)
                            .border(
                                0.8.dp,
                                if (isSelected) CinemaAmber else GlassBorder,
                                RoundedCornerShape(10.dp)
                            )
                            .clickable { onSelectLens(lens) }
                            .testTag("lens_pill_${lens.cameraId}")
                    ) {
                        Text(
                            text = lens.shortLabel,
                            style = TelemetryMonoStyle.copy(
                                color = if (isSelected) CinemaAmber else TextPrimary,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                fontSize = 10.sp
                            )
                        )
                    }
                }
            }
        }

        // Main Shutter Action Bar: LUT shortcut | Record Trigger + Timecode | USB-C SSD shortcut
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(
                onClick = onPickLutFile,
                modifier = Modifier
                    .size(48.dp)
                    .minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .background(GlassDarkFill)
                    .border(0.8.dp, if (state.renderConfig.lutEnabled) CinemaCyan else GlassBorder, CircleShape)
                    .testTag("quick_lut_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Palette,
                    contentDescription = stringResource(R.string.cd_load_lut),
                    tint = if (state.renderConfig.lutEnabled) CinemaCyan else TextSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (state.isRecording) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(CinemaCrimson.copy(alpha = 0.22f))
                            .border(0.8.dp, CinemaCrimson, RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(CinemaCrimson)
                        )
                        Text(
                            text = state.recordingTimecode,
                            style = TimecodeMonoStyle.copy(color = TextPrimary, fontSize = 11.sp)
                        )
                    }
                }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(68.dp)
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .background(GlassDarkFill)
                        .border(
                            width = 2.5.dp,
                            color = if (state.isRecording) CinemaCrimson else Color.White.copy(alpha = 0.85f),
                            shape = CircleShape
                        )
                        .clickable(onClick = onToggleRecord)
                        .testTag("record_button")
                ) {
                    Box(
                        modifier = Modifier
                            .size(innerSize)
                            .clip(RoundedCornerShape(innerCorner))
                            .background(CinemaCrimson)
                    )
                }
            }

            IconButton(
                onClick = onPickExternalSsd,
                modifier = Modifier
                    .size(48.dp)
                    .minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .background(GlassDarkFill)
                    .border(0.8.dp, if (state.externalStorageUri != null) CinemaEmerald else GlassBorder, CircleShape)
                    .testTag("quick_ssd_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Usb,
                    contentDescription = stringResource(R.string.cd_select_storage),
                    tint = if (state.externalStorageUri != null) CinemaEmerald else TextSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun TopTelemetryBar(
    state: CinemaUiState,
    onOpenHardwareInspector: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val lens = state.activeLens
    val tier = lens?.tier ?: HardwareTier.TIER_3_LOG_SIM
    val tierColor = when (tier) {
        HardwareTier.TIER_1_RAW -> CinemaViolet
        HardwareTier.TIER_2_10BIT -> CinemaCyan
        HardwareTier.TIER_3_LOG_SIM -> CinemaAmber
    }
    val resLabel = if (state.openGateEnabled) {
        val sz = lens?.openGateSize
        if (sz != null) "4:3 OPEN GATE ${sz.width}×${sz.height}" else stringResource(R.string.open_gate_label)
    } else {
        val sz = lens?.video16x9Size
        if (sz != null) "16:9 ${sz.width}×${sz.height}" else stringResource(R.string.widescreen_label)
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Left Telemetry Cluster
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Active Tier Badge (opens Hardware Capability Inspector)
            LiquidGlassPill(
                accentColor = tierColor,
                isActive = true,
                onClick = onOpenHardwareInspector,
                modifier = Modifier.testTag("tier_badge_button")
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(tierColor)
                )
                Text(
                    text = tier.shortBadge,
                    style = TelemetryMonoStyle.copy(
                        color = tierColor,
                        fontWeight = FontWeight.Bold
                    )
                )
            }

            // Resolution & Open Gate Pill
            LiquidGlassPill(onClick = onOpenSettings) {
                Text(
                    text = resLabel,
                    style = TelemetryMonoStyle.copy(color = TextPrimary)
                )
            }

            // FPS + Codec + Bitrate Pill
            LiquidGlassPill(onClick = onOpenSettings) {
                val modeTag = when {
                    state.rawCinemaDngEnabled -> "DNG RAW"
                    state.tenBitHlgEnabled -> "${state.selectedCodec.label} 10B ${state.bitrateMbps}M"
                    state.renderConfig.applyLogShader -> "${state.selectedCodec.label} LOG ${state.bitrateMbps}M"
                    else -> "${state.selectedCodec.label} ${state.bitrateMbps}M"
                }
                Text(
                    text = "${state.selectedFps}P  •  $modeTag",
                    style = TelemetryMonoStyle.copy(color = CinemaCyan)
                )
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        // Right Hardware Health Cluster
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Thermal Indicator
            val thermalColor = if (state.thermalState.isWarning) CinemaCrimson else CinemaEmerald
            LiquidGlassPill(accentColor = thermalColor, isActive = state.thermalState.isWarning) {
                Icon(
                    imageVector = Icons.Default.Thermostat,
                    contentDescription = "Thermal status",
                    tint = thermalColor,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = state.thermalState.label,
                    style = TelemetryMonoStyle.copy(color = thermalColor, fontSize = 10.sp)
                )
            }

            // Storage Remaining / USB-C SSD Indicator
            val hasExternal = state.externalStorageUri != null
            LiquidGlassPill(accentColor = CinemaEmerald, isActive = hasExternal) {
                Icon(
                    imageVector = if (hasExternal) Icons.Default.Usb else Icons.Default.Storage,
                    contentDescription = "Storage target",
                    tint = if (hasExternal) CinemaEmerald else TextSecondary,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = if (hasExternal) {
                        stringResource(R.string.storage_external_ssd)
                    } else {
                        String.format("%.1fGB", state.storageAvailableGb)
                    },
                    style = TelemetryMonoStyle.copy(
                        color = if (hasExternal) CinemaEmerald else TextPrimary,
                        fontSize = 10.sp
                    )
                )
            }

            // Battery %
            val battColor = when {
                state.isCharging -> CinemaEmerald
                state.batteryPercent <= 15 -> CinemaCrimson
                else -> TextPrimary
            }
            LiquidGlassPill {
                Icon(
                    imageVector = if (state.isCharging) Icons.Default.BatteryChargingFull else Icons.Default.BatteryStd,
                    contentDescription = "Battery level",
                    tint = battColor,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = "${state.batteryPercent}%",
                    style = TelemetryMonoStyle.copy(color = battColor, fontSize = 10.sp)
                )
            }

            // Settings Button
            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .size(40.dp)
                    .minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .background(GlassDarkFill)
                    .border(0.8.dp, GlassBorder, CircleShape)
                    .testTag("settings_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = stringResource(R.string.cd_settings_button),
                    tint = TextPrimary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun RightControlRail(
    state: CinemaUiState,
    onSelectLens: (com.example.cinema.model.LensProfile) -> Unit,
    onToggleRecord: () -> Unit,
    onPickLutFile: () -> Unit,
    onPickExternalSsd: () -> Unit,
    modifier: Modifier = Modifier
) {
    val innerCorner by animateDpAsState(
        targetValue = if (state.isRecording) 10.dp else 28.dp,
        animationSpec = spring(),
        label = "record_shape"
    )
    val innerSize by animateDpAsState(
        targetValue = if (state.isRecording) 26.dp else 52.dp,
        animationSpec = spring(),
        label = "record_size"
    )

    Column(
        modifier = modifier
            .fillMaxHeight()
            .padding(top = 46.dp, bottom = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Lens Switcher Pills
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            state.lenses.take(4).forEach { lens ->
                val isSelected = lens.cameraId == state.activeLens?.cameraId
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(width = 44.dp, height = 30.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isSelected) CinemaAmber.copy(alpha = 0.24f) else GlassDarkFill)
                        .border(
                            0.8.dp,
                            if (isSelected) CinemaAmber else GlassBorder,
                            RoundedCornerShape(10.dp)
                        )
                        .clickable { onSelectLens(lens) }
                        .testTag("lens_pill_${lens.cameraId}")
                ) {
                    Text(
                        text = lens.shortLabel,
                        style = TelemetryMonoStyle.copy(
                            color = if (isSelected) CinemaAmber else TextPrimary,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 10.sp
                        )
                    )
                }
            }
        }

        // Cinema Record Trigger + SMPTE Timecode
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (state.isRecording) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(CinemaCrimson.copy(alpha = 0.22f))
                        .border(0.8.dp, CinemaCrimson, RoundedCornerShape(8.dp))
                        .padding(horizontal = 6.dp, vertical = 3.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(CinemaCrimson)
                    )
                    Text(
                        text = state.recordingTimecode,
                        style = TimecodeMonoStyle.copy(color = TextPrimary, fontSize = 10.sp)
                    )
                }
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(68.dp)
                    .minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .background(GlassDarkFill)
                    .border(
                        width = 2.5.dp,
                        color = if (state.isRecording) CinemaCrimson else Color.White.copy(alpha = 0.85f),
                        shape = CircleShape
                    )
                    .clickable(onClick = onToggleRecord)
                    .testTag("record_button")
            ) {
                Box(
                    modifier = Modifier
                        .size(innerSize)
                        .clip(RoundedCornerShape(innerCorner))
                        .background(CinemaCrimson)
                )
            }
        }

        // Quick LUT & External USB-C SSD Action Shortcuts
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            IconButton(
                onClick = onPickLutFile,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(GlassDarkFill)
                    .border(0.8.dp, if (state.renderConfig.lutEnabled) CinemaCyan else GlassBorder, CircleShape)
                    .testTag("quick_lut_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Palette,
                    contentDescription = stringResource(R.string.cd_load_lut),
                    tint = if (state.renderConfig.lutEnabled) CinemaCyan else TextSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
            IconButton(
                onClick = onPickExternalSsd,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(GlassDarkFill)
                    .border(0.8.dp, if (state.externalStorageUri != null) CinemaEmerald else GlassBorder, CircleShape)
                    .testTag("quick_ssd_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Usb,
                    contentDescription = stringResource(R.string.cd_select_storage),
                    tint = if (state.externalStorageUri != null) CinemaEmerald else TextSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun BottomCinemaDock(
    state: CinemaUiState,
    viewModel: CinemaViewModel,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.widthIn(max = 680.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Expandable Rotary Control Wheel for active manual parameter
        AnimatedVisibility(
            visible = state.activeControlTab != HudControlTab.NONE,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 }
        ) {
            ActiveRotaryControlPanel(state = state, viewModel = viewModel)
        }

        // Primary Exposure / Focus / WB Parameter Pills
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val shutterValue = if (state.autoExposure) {
                "AE ${ColorMath.formatShutterSpeed(state.liveShutterNs)}"
            } else if (state.shutterAngleLock180) {
                "180° (${ColorMath.formatShutterSpeed(state.shutterSpeedNs)})"
            } else {
                ColorMath.formatShutterSpeed(state.shutterSpeedNs)
            }
            ParameterPill(
                label = "SHUTTER",
                value = shutterValue,
                selected = state.activeControlTab == HudControlTab.SHUTTER,
                onClick = { viewModel.selectControlTab(HudControlTab.SHUTTER) },
                testTag = "param_shutter"
            )

            ParameterPill(
                label = "ISO",
                value = if (state.autoExposure) "A ${state.liveIsoValue}" else "${state.isoValue}",
                selected = state.activeControlTab == HudControlTab.ISO,
                onClick = { viewModel.selectControlTab(HudControlTab.ISO) },
                testTag = "param_iso"
            )

            ParameterPill(
                label = "WB",
                value = if (state.autoWhiteBalance) "AWB" else "${state.kelvinWb}K",
                selected = state.activeControlTab == HudControlTab.WB,
                onClick = { viewModel.selectControlTab(HudControlTab.WB) },
                testTag = "param_wb"
            )

            val focusText = if (state.autoFocus) {
                "AF-C"
            } else if (state.focusDistance <= 0.05f) {
                "MF ∞"
            } else {
                String.format("MF %.2fm", 1f / state.focusDistance.coerceAtLeast(0.1f))
            }
            ParameterPill(
                label = "FOCUS",
                value = focusText,
                selected = state.activeControlTab == HudControlTab.FOCUS,
                onClick = { viewModel.selectControlTab(HudControlTab.FOCUS) },
                testTag = "param_focus"
            )

            ParameterPill(
                label = "LOG",
                value = if (state.renderConfig.applyLogShader) "CINE-LOG" else "REC.709",
                selected = state.activeControlTab == HudControlTab.LOG,
                accent = CinemaCyan,
                onClick = { viewModel.selectControlTab(HudControlTab.LOG) },
                testTag = "param_log"
            )
        }

        // Quick Scope & Monitoring Toggles Row
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ScopeTogglePill(
                text = if (state.renderConfig.bakeLutIntoRecording) "LUT+BAKE" else "3D LUT",
                active = state.renderConfig.lutEnabled,
                accent = CinemaCyan,
                onClick = { viewModel.toggleLutMonitoring() },
                testTag = "toggle_lut"
            )
            ScopeTogglePill(
                text = "PEAK",
                active = state.renderConfig.focusPeakingEnabled,
                accent = Color(
                    state.renderConfig.peakingColor.r,
                    state.renderConfig.peakingColor.g,
                    state.renderConfig.peakingColor.b
                ),
                onClick = { viewModel.toggleFocusPeaking() },
                testTag = "toggle_peaking"
            )
            ScopeTogglePill(
                text = "ZEBRA ${state.renderConfig.zebraThresholdIre}%",
                active = state.renderConfig.zebrasEnabled,
                accent = CinemaAmber,
                onClick = { viewModel.toggleZebras() },
                testTag = "toggle_zebras"
            )
            ScopeTogglePill(
                text = "FALSE CLR",
                active = state.renderConfig.falseColorEnabled,
                accent = CinemaViolet,
                onClick = { viewModel.toggleFalseColor() },
                testTag = "toggle_false_color"
            )
            ScopeTogglePill(
                text = "HIST",
                active = state.renderConfig.histogramEnabled,
                accent = CinemaEmerald,
                onClick = { viewModel.toggleHistogram() },
                testTag = "toggle_histogram"
            )
            ScopeTogglePill(
                text = "ANAM ${state.anamorphicDesqueeze.label}",
                active = state.anamorphicDesqueeze.factor > 1.01f,
                accent = CinemaCyan,
                onClick = { viewModel.cycleAnamorphicDesqueeze() },
                testTag = "toggle_anamorphic"
            )
            ScopeTogglePill(
                text = "GUIDE ${state.aspectGuide.label}",
                active = state.aspectGuide.ratio != null,
                accent = TextPrimary,
                onClick = { viewModel.cycleAspectGuide() },
                testTag = "toggle_guide"
            )
        }
    }
}

@Composable
private fun ActiveRotaryControlPanel(
    state: CinemaUiState,
    viewModel: CinemaViewModel
) {
    when (state.activeControlTab) {
        HudControlTab.SHUTTER -> {
            val denoms = ColorMath.SHUTTER_DENOMINATORS
            val curDenom = (1_000_000_000.0 / state.shutterSpeedNs.coerceAtLeast(1L)).roundToInt()
            val nearestIdx = denoms.indices.minByOrNull { kotlin.math.abs(denoms[it] - curDenom) } ?: 3
            val norm = nearestIdx.toFloat() / (denoms.size - 1).coerceAtLeast(1)

            RotaryCinemaSlider(
                label = "SHUTTER SPEED / ANGLE",
                valueText = "${ColorMath.formatShutterSpeed(state.shutterSpeedNs)}  •  ${ColorMath.formatShutterAngle(state.shutterSpeedNs, state.selectedFps)}",
                normalizedValue = norm,
                onNormalizedChange = { n ->
                    val idx = (n * (denoms.size - 1)).roundToInt().coerceIn(0, denoms.lastIndex)
                    viewModel.setShutterDenominator(denoms[idx])
                },
                trailingAction = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LiquidGlassPill(
                            accentColor = CinemaAmber,
                            isActive = state.shutterAngleLock180 && !state.autoExposure,
                            onClick = { viewModel.toggleShutterAngle180Lock() }
                        ) {
                            Text("180° LOCK", style = TelemetryMonoStyle.copy(fontSize = 10.sp, color = TextPrimary))
                        }
                        LiquidGlassPill(
                            accentColor = CinemaCyan,
                            isActive = state.autoExposure,
                            onClick = { viewModel.setAutoExposure(!state.autoExposure) }
                        ) {
                            Text("AUTO AE", style = TelemetryMonoStyle.copy(fontSize = 10.sp, color = TextPrimary))
                        }
                    }
                }
            )
        }

        HudControlTab.ISO -> {
            val range = state.activeLens?.isoRange
            val minIso = range?.lower ?: 50
            val maxIso = (range?.upper ?: 6400).coerceAtLeast(minIso + 50)
            val norm = ((state.isoValue - minIso).toFloat() / (maxIso - minIso).toFloat()).coerceIn(0f, 1f)

            RotaryCinemaSlider(
                label = "SENSOR ISO ($minIso–$maxIso)",
                valueText = "ISO ${state.isoValue}",
                normalizedValue = norm,
                onNormalizedChange = { n ->
                    val raw = minIso + (n * (maxIso - minIso)).roundToInt()
                    val snapped = ((raw + 25) / 50) * 50
                    viewModel.setIso(snapped)
                },
                trailingAction = {
                    LiquidGlassPill(
                        accentColor = CinemaCyan,
                        isActive = state.autoExposure,
                        onClick = { viewModel.setAutoExposure(!state.autoExposure) }
                    ) {
                        Text("AUTO ISO", style = TelemetryMonoStyle.copy(fontSize = 10.sp, color = TextPrimary))
                    }
                }
            )
        }

        HudControlTab.WB -> {
            val kNorm = ((state.kelvinWb - 2000f) / 8000f).coerceIn(0f, 1f)
            val tNorm = ((state.tintWb + 50f) / 100f).coerceIn(0f, 1f)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                RotaryCinemaSlider(
                    label = "WHITE BALANCE KELVIN",
                    valueText = "${state.kelvinWb}K  •  TINT ${if (state.tintWb >= 0) "+${state.tintWb}" else "${state.tintWb}"}",
                    normalizedValue = kNorm,
                    accentColor = CinemaAmber,
                    onNormalizedChange = { n ->
                        val k = (2000 + (n * 8000f).roundToInt()) / 100 * 100
                        viewModel.setKelvinWb(k)
                    },
                    trailingAction = {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            LiquidGlassPill(onClick = { viewModel.setTintWb(((tNorm + 0.1f) % 1f * 100 - 50).roundToInt()) }) {
                                Text("TINT ${state.tintWb}", style = TelemetryMonoStyle.copy(fontSize = 10.sp, color = CinemaViolet))
                            }
                            LiquidGlassPill(
                                accentColor = CinemaCyan,
                                isActive = state.autoWhiteBalance,
                                onClick = { viewModel.setAutoWhiteBalance(!state.autoWhiteBalance) }
                            ) {
                                Text("AWB", style = TelemetryMonoStyle.copy(fontSize = 10.sp, color = TextPrimary))
                            }
                        }
                    }
                )
            }
        }

        HudControlTab.FOCUS -> {
            val maxDist = (state.activeLens?.minFocusDistance ?: 10f).coerceAtLeast(1f)
            val norm = (state.focusDistance / maxDist).coerceIn(0f, 1f)
            val labelDist = if (state.focusDistance <= 0.05f) "∞ INFINITY" else String.format("%.2f m", 1f / state.focusDistance)

            RotaryCinemaSlider(
                label = "MANUAL RACK FOCUS",
                valueText = if (state.autoFocus) "AF-C TRACKING" else labelDist,
                normalizedValue = norm,
                accentColor = CinemaCyan,
                onNormalizedChange = { n -> viewModel.setFocusDistance(n * maxDist) },
                trailingAction = {
                    LiquidGlassPill(
                        accentColor = CinemaCyan,
                        isActive = state.autoFocus,
                        onClick = { viewModel.setAutoFocus(!state.autoFocus) }
                    ) {
                        Text(if (state.autoFocus) "AF LOCKED" else "SWITCH AF", style = TelemetryMonoStyle.copy(fontSize = 10.sp, color = TextPrimary))
                    }
                }
            )
        }

        HudControlTab.LOG -> {
            val rolloffNorm = ((state.renderConfig.logHighlightRolloff - 0.4f) / 0.6f).coerceIn(0f, 1f)
            RotaryCinemaSlider(
                label = "LOG HIGHLIGHT ROLL-OFF / LIFT",
                valueText = String.format("KNEE %.0f%% • LIFT %.0f%%", state.renderConfig.logHighlightRolloff * 100f, state.renderConfig.logShadowLift * 100f),
                normalizedValue = rolloffNorm,
                accentColor = CinemaCyan,
                onNormalizedChange = { n -> viewModel.setLogHighlightRolloff(0.4f + n * 0.6f) },
                trailingAction = {
                    LiquidGlassPill(
                        accentColor = CinemaCyan,
                        isActive = state.renderConfig.applyLogShader,
                        onClick = { viewModel.toggleLogShader(!state.renderConfig.applyLogShader) }
                    ) {
                        Text(
                            if (state.renderConfig.applyLogShader) "LOG ON" else "LOG OFF",
                            style = TelemetryMonoStyle.copy(fontSize = 10.sp, color = TextPrimary)
                        )
                    }
                }
            )
        }

        HudControlTab.AUDIO -> {
            val norm = ((state.micGainDb + 12f) / 36f).coerceIn(0f, 1f)
            RotaryCinemaSlider(
                label = "STEREO PCM PREAMP GAIN",
                valueText = if (state.micGainDb >= 0f) "+${state.micGainDb.roundToInt()} dB" else "${state.micGainDb.roundToInt()} dB",
                normalizedValue = norm,
                accentColor = CinemaEmerald,
                onNormalizedChange = { n -> viewModel.setMicGainDb(-12f + n * 36f) }
            )
        }

        HudControlTab.NONE -> Unit
    }
}

@Composable
private fun ParameterPill(
    label: String,
    value: String,
    selected: Boolean,
    accent: Color = CinemaAmber,
    testTag: String,
    onClick: () -> Unit
) {
    LiquidGlassPill(
        accentColor = accent,
        isActive = selected,
        onClick = onClick,
        modifier = Modifier.testTag(testTag)
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = label,
                style = TelemetryMonoStyle.copy(color = TextMuted, fontSize = 8.sp)
            )
            Text(
                text = value,
                style = TelemetryMonoStyle.copy(
                    color = if (selected) accent else TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp
                )
            )
        }
    }
}

@Composable
private fun ScopeTogglePill(
    text: String,
    active: Boolean,
    accent: Color,
    testTag: String,
    onClick: () -> Unit
) {
    LiquidGlassPill(
        accentColor = accent,
        isActive = active,
        cornerRadius = 10.dp,
        onClick = onClick,
        modifier = Modifier.testTag(testTag)
    ) {
        Text(
            text = text,
            style = TelemetryMonoStyle.copy(
                color = if (active) accent else TextSecondary,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                fontSize = 10.sp
            )
        )
    }
}

@Composable
private fun PermissionOnboardingCard(onRequestPermissions: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF1A1B22), ObsidianBase)
                )
            )
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(GlassDarkFill)
                .border(0.8.dp, GlassBorder, RoundedCornerShape(24.dp))
                .padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(58.dp)
                    .clip(CircleShape)
                    .background(CinemaAmber.copy(alpha = 0.16f))
                    .border(1.dp, CinemaAmber.copy(alpha = 0.6f), CircleShape)
            ) {
                Icon(
                    imageVector = Icons.Default.CameraAlt,
                    contentDescription = null,
                    tint = CinemaAmber,
                    modifier = Modifier.size(28.dp)
                )
            }
            Text(
                text = stringResource(R.string.permission_camera_title),
                style = MaterialTheme.typography.headlineSmall,
                color = TextPrimary,
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.permission_camera_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
                textAlign = TextAlign.Center
            )
            Button(
                onClick = onRequestPermissions,
                colors = ButtonDefaults.buttonColors(
                    containerColor = CinemaAmber,
                    contentColor = ObsidianBase
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("grant_permissions_button")
            ) {
                Text(
                    text = stringResource(R.string.permission_grant_cta),
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}
