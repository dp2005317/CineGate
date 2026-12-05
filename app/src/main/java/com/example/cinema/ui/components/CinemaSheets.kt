package com.example.cinema.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.cinema.model.CinemaUiState
import com.example.cinema.model.HardwareTier
import com.example.cinema.model.LensProfile
import com.example.cinema.model.PeakingColor
import com.example.cinema.model.VideoCodec
import com.example.cinema.viewmodel.CinemaViewModel
import com.example.ui.theme.CinemaAmber
import com.example.ui.theme.CinemaCrimson
import com.example.ui.theme.CinemaCyan
import com.example.ui.theme.CinemaEmerald
import com.example.ui.theme.CinemaViolet
import com.example.ui.theme.GlassBorder
import com.example.ui.theme.GlassFill
import com.example.ui.theme.ObsidianBase
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.TelemetryMonoStyle
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CinemaSettingsOverlay(
    state: CinemaUiState,
    viewModel: CinemaViewModel,
    onPickLutFile: () -> Unit,
    onPickExternalSsd: () -> Unit,
    onDismiss: () -> Unit
) {
    BackHandler(onBack = onDismiss)
    val activeLens = state.activeLens

    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.65f))
            .clickable(onClick = onDismiss)
    ) {
        val isPortrait = maxHeight >= maxWidth
        Column(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .widthIn(min = 300.dp, max = 440.dp)
                .fillMaxWidth(if (isPortrait) 0.92f else 0.55f)
                .background(ObsidianSurface.copy(alpha = 0.96f))
                .border(0.8.dp, GlassBorder)
                .clickable(enabled = false, onClick = {})
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 18.dp, vertical = 14.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.settings_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary
                    )
                    Text(
                        text = activeLens?.let { "${it.tier.shortBadge} • ${it.displayName}" } ?: "Sensor Rig",
                        style = TelemetryMonoStyle.copy(color = CinemaCyan, fontSize = 10.sp)
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("close_settings_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.cd_close_sheet),
                        tint = TextPrimary
                    )
                }
            }

            HorizontalDivider(color = GlassBorder, modifier = Modifier.padding(vertical = 8.dp))

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Section 1: Sensor & Format
                SectionTitle("CAPTURE FORMAT & CODEC")

                SettingToggleRow(
                    title = "4:3 Open Gate Sensor Readout",
                    subtitle = activeLens?.let {
                        val tag = if (it.isSimulatedOpenGate) "Simulated 4:3" else "Full Active Array"
                        "$tag (${it.openGateSize.width}×${it.openGateSize.height})"
                    } ?: "Full 4:3 readout",
                    checked = state.openGateEnabled,
                    onCheckedChange = { viewModel.setOpenGateEnabled(it) }
                )

                if (activeLens?.tier == HardwareTier.TIER_1_RAW && activeLens.supportsRawSensor) {
                    SettingToggleRow(
                        title = "CinemaDNG RAW Video (Tier 1)",
                        subtitle = "Uncompressed 16-bit Bayer DNG 1.4 sequence via ring buffer",
                        checked = state.rawCinemaDngEnabled,
                        accent = CinemaViolet,
                        onCheckedChange = { viewModel.setRawCinemaDngEnabled(it) }
                    )
                    if (state.rawCinemaDngEnabled) {
                        SettingToggleRow(
                            title = "Lossless DNG Packing",
                            subtitle = "Enable lossless flag on CinemaDNG frame stream",
                            checked = state.rawLosslessCompression,
                            accent = CinemaViolet,
                            onCheckedChange = { viewModel.setRawLosslessCompression(it) }
                        )
                    }
                }

                if (activeLens?.supports10BitHlg == true) {
                    SettingToggleRow(
                        title = "Native 10-Bit HLG Pipeline",
                        subtitle = "Android 13+ DynamicRangeProfiles HLG10 + HEVC Main10",
                        checked = state.tenBitHlgEnabled,
                        accent = CinemaCyan,
                        onCheckedChange = { viewModel.setTenBitHlgEnabled(it) }
                    )
                }

                // Codec Chips
                Text("ENCODER", style = TelemetryMonoStyle.copy(color = TextMuted, fontSize = 10.sp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VideoCodec.entries.forEach { codec ->
                        SelectableChip(
                            text = codec.label,
                            selected = state.selectedCodec == codec,
                            onClick = { viewModel.setVideoCodec(codec) }
                        )
                    }
                }

                // Bitrate Chips
                Text("TARGET BITRATE", style = TelemetryMonoStyle.copy(color = TextMuted, fontSize = 10.sp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(50, 80, 120, 150, 200).forEach { mbps ->
                        SelectableChip(
                            text = "$mbps Mbps",
                            selected = state.bitrateMbps == mbps,
                            onClick = { viewModel.setBitrateMbps(mbps) }
                        )
                    }
                }

                // FPS Chips
                Text("FRAME RATE (FPS)", style = TelemetryMonoStyle.copy(color = TextMuted, fontSize = 10.sp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (activeLens?.supportedFpsList ?: listOf(24, 25, 30, 60)).forEach { fps ->
                        SelectableChip(
                            text = "$fps FPS",
                            selected = state.selectedFps == fps,
                            onClick = { viewModel.setFrameRate(fps) }
                        )
                    }
                }

                HorizontalDivider(color = GlassBorder)

                // Section 2: Log & 3D LUT Color Pipeline
                SectionTitle("GLES 3.0 COLOR & 3D LUT")

                SettingToggleRow(
                    title = "Real-Time CineLog Gamma Shader",
                    subtitle = "Flattens Rec.709 into gradeable Log curve in FBO",
                    checked = state.renderConfig.applyLogShader,
                    accent = CinemaCyan,
                    onCheckedChange = { viewModel.toggleLogShader(it) }
                )

                SettingToggleRow(
                    title = "Bake 3D LUT Into Recording",
                    subtitle = "OFF monitors LUT live while recording clean Log file",
                    checked = state.renderConfig.bakeLutIntoRecording,
                    accent = CinemaAmber,
                    onCheckedChange = { viewModel.toggleBakeLut(it) }
                )

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.availableLuts.forEach { preset ->
                        SelectableChip(
                            text = preset.name,
                            selected = state.activeLutId == preset.id && state.renderConfig.lutEnabled,
                            accent = CinemaCyan,
                            onClick = { viewModel.selectLutPreset(preset) }
                        )
                    }
                }

                LiquidGlassPill(
                    accentColor = CinemaCyan,
                    isActive = true,
                    onClick = onPickLutFile,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("import_cube_lut_button")
                ) {
                    Icon(Icons.Default.Palette, contentDescription = null, tint = CinemaCyan)
                    Text(
                        text = "Load Custom .cube 3D LUT From Storage",
                        style = MaterialTheme.typography.labelLarge,
                        color = TextPrimary
                    )
                }

                HorizontalDivider(color = GlassBorder)

                // Section 3: Monitoring Scopes
                SectionTitle("SCOPES & ASSIST")

                Text("FOCUS PEAKING COLOR", style = TelemetryMonoStyle.copy(color = TextMuted, fontSize = 10.sp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PeakingColor.entries.forEach { color ->
                        SelectableChip(
                            text = color.label,
                            selected = state.renderConfig.peakingColor == color,
                            accent = Color(color.r, color.g, color.b),
                            onClick = { viewModel.setPeakingColor(color) }
                        )
                    }
                }

                Text("ZEBRA EXPOSURE THRESHOLD", style = TelemetryMonoStyle.copy(color = TextMuted, fontSize = 10.sp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(70, 80, 90, 95).forEach { ire ->
                        SelectableChip(
                            text = if (ire == 70) "70% Skin" else "$ire% IRE",
                            selected = state.renderConfig.zebraThresholdIre == ire,
                            onClick = { viewModel.setZebraThresholdIre(ire) }
                        )
                    }
                }

                HorizontalDivider(color = GlassBorder)

                // Section 4: Stabilization & HAL
                SectionTitle("OPTICS & HAL OVERRIDES")

                SettingToggleRow(
                    title = "Optical Stabilization (OIS)",
                    subtitle = if (activeLens?.supportsOis == true) "Hardware lens stabilization" else "Not reported on active lens",
                    checked = state.oisEnabled,
                    onCheckedChange = { viewModel.setOisEnabled(it) }
                )
                SettingToggleRow(
                    title = "Electronic Stabilization (EIS)",
                    subtitle = "Disable for maximum Open Gate FOV & zero crop",
                    checked = state.eisEnabled,
                    onCheckedChange = { viewModel.setEisEnabled(it) }
                )
                SettingToggleRow(
                    title = "Disable OEM Sharpening & NR",
                    subtitle = "Sets EDGE_MODE_OFF & NOISE_REDUCTION_MODE_OFF",
                    checked = state.disableOemProcessing,
                    onCheckedChange = { viewModel.setDisableOemProcessing(it) }
                )

                HorizontalDivider(color = GlassBorder)

                // Section 5: External USB-C SSD Storage (SAF)
                SectionTitle("STORAGE TARGET (INTERNAL / USB-C SSD)")

                LiquidGlassPill(
                    accentColor = CinemaEmerald,
                    isActive = state.externalStorageUri != null,
                    onClick = onPickExternalSsd,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("select_usb_ssd_button")
                ) {
                    Icon(
                        imageVector = if (state.externalStorageUri != null) Icons.Default.Usb else Icons.Default.FolderOpen,
                        contentDescription = null,
                        tint = if (state.externalStorageUri != null) CinemaEmerald else CinemaAmber
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.externalStorageName?.let { "Mounted: $it" }
                                ?: "Mount External USB-C SSD / Folder",
                            style = MaterialTheme.typography.labelLarge,
                            color = TextPrimary
                        )
                        Text(
                            text = "Storage Access Framework direct high-bitrate & RAW stream",
                            style = TelemetryMonoStyle.copy(fontSize = 9.sp, color = TextSecondary)
                        )
                    }
                }

                if (state.externalStorageUri != null) {
                    SelectableChip(
                        text = "Reset to Internal DCIM/CineGate",
                        selected = false,
                        accent = CinemaCrimson,
                        onClick = { viewModel.setExternalStorageTreeUri(null) }
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
fun HardwareProfilerOverlay(
    lenses: List<LensProfile>,
    activeLens: LensProfile?,
    onSelectLens: (LensProfile) -> Unit,
    onDismiss: () -> Unit
) {
    BackHandler(onBack = onDismiss)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.7f))
            .clickable(onClick = onDismiss)
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(min = 320.dp, max = 560.dp)
                .fillMaxWidth(0.86f)
                .fillMaxHeight(0.86f)
                .clip(RoundedCornerShape(22.dp))
                .background(ObsidianSurface.copy(alpha = 0.97f))
                .border(0.8.dp, GlassBorder, RoundedCornerShape(22.dp))
                .clickable(enabled = false, onClick = {})
                .padding(18.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.hardware_profile_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary
                    )
                    Text(
                        text = "${lenses.size} Camera2 logical/physical sensors profiled",
                        style = TelemetryMonoStyle.copy(color = TextSecondary, fontSize = 10.sp)
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.minimumInteractiveComponentSize()
                ) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cd_close_sheet), tint = TextPrimary)
                }
            }

            HorizontalDivider(color = GlassBorder, modifier = Modifier.padding(vertical = 8.dp))

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                lenses.forEach { lens ->
                    val isSelected = lens.cameraId == activeLens?.cameraId
                    val tierColor = when (lens.tier) {
                        HardwareTier.TIER_1_RAW -> CinemaViolet
                        HardwareTier.TIER_2_10BIT -> CinemaCyan
                        HardwareTier.TIER_3_LOG_SIM -> CinemaAmber
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (isSelected) tierColor.copy(alpha = 0.14f) else ObsidianBase)
                            .border(
                                width = if (isSelected) 1.2.dp else 0.8.dp,
                                color = if (isSelected) tierColor else GlassBorder,
                                shape = RoundedCornerShape(14.dp)
                            )
                            .clickable {
                                onSelectLens(lens)
                                onDismiss()
                            }
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "ID ${lens.cameraId} • ${lens.displayName}",
                                style = MaterialTheme.typography.titleSmall,
                                color = TextPrimary
                            )
                            Text(
                                text = lens.tier.shortBadge,
                                style = TelemetryMonoStyle.copy(
                                    color = tierColor,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp
                                )
                            )
                        }
                        Text(
                            text = "HAL: ${lens.hardwareLevelName}  |  Active Array: ${lens.activeArrayWidth}×${lens.activeArrayHeight}  |  Open Gate: ${lens.openGateSize.width}×${lens.openGateSize.height}",
                            style = TelemetryMonoStyle.copy(color = TextSecondary, fontSize = 10.sp)
                        )
                        Text(
                            text = "RAW_SENSOR: ${if (lens.supportsRawSensor) "YES (${lens.rawSensorSize?.width}×${lens.rawSensorSize?.height})" else "NO"}  |  10-Bit HLG: ${if (lens.supports10BitHlg) "YES" else "NO"}  |  ISO: ${lens.isoRange.lower}-${lens.isoRange.upper}",
                            style = TelemetryMonoStyle.copy(color = TextMuted, fontSize = 10.sp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        text = title,
        style = TelemetryMonoStyle.copy(
            color = CinemaAmber,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            letterSpacing = 1.sp
        )
    )
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    accent: Color = CinemaAmber,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
            Text(text = subtitle, style = TelemetryMonoStyle.copy(fontSize = 9.sp, color = TextSecondary))
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = ObsidianBase,
                checkedTrackColor = accent,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = GlassFill
            )
        )
    }
}

@Composable
private fun SelectableChip(
    text: String,
    selected: Boolean,
    accent: Color = CinemaAmber,
    onClick: () -> Unit
) {
    LiquidGlassPill(
        accentColor = accent,
        isActive = selected,
        cornerRadius = 10.dp,
        onClick = onClick,
        modifier = Modifier.minimumInteractiveComponentSize()
    ) {
        Text(
            text = text,
            style = TelemetryMonoStyle.copy(
                color = if (selected) accent else TextPrimary,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                fontSize = 11.sp
            )
        )
    }
}
