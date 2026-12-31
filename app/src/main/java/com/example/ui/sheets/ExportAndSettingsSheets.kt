package com.example.ui.sheets

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import com.example.data.StudioPreferences
import com.example.model.AspectRatioPreset
import com.example.model.ExportCodec
import com.example.model.ExportConfig
import com.example.model.ExportFormat
import com.example.model.ExportProgressState
import com.example.model.ExportResolution
import com.example.model.formatTimecode
import com.example.ui.components.PrecisionSlider
import com.example.ui.components.SectionHeader
import com.example.ui.components.SelectablePill
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.SonoraColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportModalSheet(
    config: ExportConfig,
    durationSec: Int,
    onConfigChange: (ExportConfig) -> Unit,
    onStartExport: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isVideo = config.format == ExportFormat.VIDEO_MP4
    val isAudio = config.format == ExportFormat.AUDIO_M4A
    val isImage = config.format == ExportFormat.IMAGE_PNG || config.format == ExportFormat.IMAGE_JPG

    val safeFullSec = durationSec.coerceAtLeast(5)
    val effectiveClipSec = config.previewDurationSec.coerceIn(5, safeFullSec)

    val estText = when (config.format) {
        ExportFormat.VIDEO_MP4 -> {
            val mb = (config.bitrateMbps * effectiveClipSec / 8f * config.ratios.size.coerceAtLeast(1))
            "~%.1f MB  ·  %s Video + AAC Audio  ·  %d ratio(s)".format(
                mb,
                formatTimecode(effectiveClipSec * 1000L),
                config.ratios.size,
            )
        }
        ExportFormat.AUDIO_M4A -> {
            val mb = (0.192f * safeFullSec / 8f)
            "~%.1f MB  ·  %s AAC M4A Audio".format(mb, formatTimecode(safeFullSec * 1000L))
        }
        ExportFormat.IMAGE_PNG, ExportFormat.IMAGE_JPG -> {
            "Snapshot ${config.format.extension.uppercase()}  ·  %d ratio(s)  ·  Pictures/SonoraStudio".format(config.ratios.size)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SonoraColors.BgElevated,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "Export Studio Output",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp,
                        color = SonoraColors.TextPrimary,
                    )
                    Text(
                        text = "Video (MP4 + Audio), Audio (M4A), or Snapshot (PNG/JPG)",
                        fontSize = 11.sp,
                        color = SonoraColors.TextMuted,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, "Close export", tint = SonoraColors.TextSecondary)
                }
            }

            SectionHeader(title = "Output Format")
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(ExportFormat.entries) { fmt ->
                    SelectablePill(
                        label = fmt.label,
                        selected = config.format == fmt,
                        accent = SonoraColors.AccentReactive,
                        onClick = { onConfigChange(config.copy(format = fmt)) },
                        testTag = "export_format_${fmt.extension}",
                    )
                }
            }

            if (!isAudio) {
                SectionHeader(title = "Aspect Ratios (Batch Queue)")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(AspectRatioPreset.entries) { ratio ->
                        val selected = ratio in config.ratios
                        SelectablePill(
                            label = "${ratio.label} ${ratio.platformHint}",
                            selected = selected,
                            onClick = {
                                val next = if (selected && config.ratios.size > 1) {
                                    config.ratios - ratio
                                } else {
                                    config.ratios + ratio
                                }
                                onConfigChange(config.copy(ratios = next))
                            },
                        )
                    }
                }

                SectionHeader(title = "Resolution")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(ExportResolution.entries.take(3)) { res ->
                        SelectablePill(
                            label = res.label,
                            selected = config.resolution == res,
                            onClick = { onConfigChange(config.copy(resolution = res)) },
                        )
                    }
                }
            }

            if (isVideo) {
                SectionHeader(title = "Frame Rate & Codec")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(24, 30).forEach { fps ->
                        SelectablePill(
                            label = "$fps FPS",
                            selected = config.fps == fps,
                            onClick = { onConfigChange(config.copy(fps = fps)) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ExportCodec.entries.forEach { codec ->
                        SelectablePill(
                            label = codec.label,
                            selected = config.codec == codec,
                            onClick = { onConfigChange(config.copy(codec = codec)) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                // Clip Length in MM:SS (defaulted to full track duration!)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Clip Length",
                            fontFamily = InterFontFamily,
                            fontSize = 12.sp,
                            color = SonoraColors.TextSecondary,
                        )
                        Text(
                            text = "${formatTimecode(effectiveClipSec * 1000L)} / ${formatTimecode(safeFullSec * 1000L)}",
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                            color = SonoraColors.AccentReactive,
                        )
                    }
                    Slider(
                        value = effectiveClipSec.toFloat(),
                        onValueChange = { onConfigChange(config.copy(previewDurationSec = it.toInt().coerceIn(5, safeFullSec))) },
                        valueRange = 5f..safeFullSec.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = SonoraColors.AccentReactive,
                            activeTrackColor = SonoraColors.AccentReactive,
                            inactiveTrackColor = SonoraColors.BgElevatedHigh,
                        ),
                        modifier = Modifier.testTag("export_duration_slider"),
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val presets = buildList {
                            if (safeFullSec >= 15) add("00:15" to 15)
                            if (safeFullSec >= 30) add("00:30" to 30)
                            if (safeFullSec >= 60) add("01:00" to 60)
                            add("Full (${formatTimecode(safeFullSec * 1000L)})" to safeFullSec)
                        }
                        items(presets) { (lbl, sec) ->
                            SelectablePill(
                                label = lbl,
                                selected = effectiveClipSec == sec,
                                accent = if (sec == safeFullSec) SonoraColors.AccentReactive else SonoraColors.AccentPrimary,
                                onClick = { onConfigChange(config.copy(previewDurationSec = sec)) },
                            )
                        }
                    }
                }

                PrecisionSlider(
                    label = "Video Bitrate",
                    value = config.bitrateMbps.toFloat(),
                    defaultValue = 10f,
                    range = 2f..24f,
                    unit = " Mbps",
                    decimals = 0,
                    onValueChange = { onConfigChange(config.copy(bitrateMbps = it.toInt())) },
                )
            }

            // Live Summary Pill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(SonoraColors.BgSurface)
                    .border(1.dp, SonoraColors.BorderHairline, RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = estText,
                    fontFamily = JetBrainsMonoFontFamily,
                    fontSize = 11.sp,
                    color = SonoraColors.AccentReactive,
                )
            }

            if (isVideo) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text("Keep Rendering in Background", fontSize = 13.sp, color = SonoraColors.TextPrimary)
                        Text("Runs as a foreground service with live notification", fontSize = 10.sp, color = SonoraColors.TextMuted)
                    }
                    Switch(
                        checked = config.runInBackground,
                        onCheckedChange = { onConfigChange(config.copy(runInBackground = it)) },
                        colors = SwitchDefaults.colors(checkedTrackColor = SonoraColors.AccentPrimary),
                    )
                }
            }

            val buttonLabel = when (config.format) {
                ExportFormat.VIDEO_MP4 -> "Export MP4 (${config.resolution.label} · ${config.fps} FPS)"
                ExportFormat.AUDIO_M4A -> "Export Audio Track (.m4a)"
                ExportFormat.IMAGE_PNG -> "Save Snapshot (.png)"
                ExportFormat.IMAGE_JPG -> "Save Snapshot (.jpg)"
            }
            Button(
                onClick = onStartExport,
                colors = ButtonDefaults.buttonColors(containerColor = SonoraColors.AccentPrimary),
                shape = CircleShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("start_export_button"),
            ) {
                Icon(Icons.Rounded.RocketLaunch, null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = buttonLabel,
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                )
            }
        }
    }
}

@Composable
fun ExportProgressDialog(
    state: ExportProgressState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = { if (state.isCompleted || state.isFailed) onDismiss() }) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = SonoraColors.BgElevated,
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, SonoraColors.BorderSubtle, RoundedCornerShape(22.dp)),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(modifier = Modifier.size(128.dp), contentAlignment = Alignment.Center) {
                    if (state.isCompleted) {
                        Icon(
                            imageVector = Icons.Outlined.CheckCircle,
                            contentDescription = "Export completed",
                            tint = SonoraColors.AccentReactive,
                            modifier = Modifier.size(78.dp),
                        )
                    } else {
                        Canvas(modifier = Modifier.size(120.dp)) {
                            drawArc(
                                color = SonoraColors.BgElevatedHigh,
                                startAngle = -90f,
                                sweepAngle = 360f,
                                useCenter = false,
                                style = Stroke(width = 10f, cap = StrokeCap.Round),
                            )
                            drawArc(
                                color = if (state.isFailed) SonoraColors.StatusError else SonoraColors.AccentPrimary,
                                startAngle = -90f,
                                sweepAngle = 360f * state.progress.coerceIn(0f, 1f),
                                useCenter = false,
                                style = Stroke(width = 10f, cap = StrokeCap.Round),
                            )
                        }
                        Text(
                            text = "${(state.progress * 100).toInt()}%",
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 24.sp,
                            color = SonoraColors.TextPrimary,
                        )
                    }
                }

                Text(
                    text = when {
                        state.isCompleted -> "Export Complete"
                        state.isFailed -> "Export Failed"
                        else -> "Exporting ${state.outputFormatLabel} (${state.currentRatioLabel})…"
                    },
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp,
                    color = SonoraColors.TextPrimary,
                )

                if (state.isCompleted && state.outputPath != null) {
                    Text(
                        text = "Saved to: ${state.outputPath}",
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 10.sp,
                        color = SonoraColors.AccentReactive,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (state.isFailed) {
                    Text(
                        text = state.errorMessage ?: "Encoder error occurred",
                        fontSize = 12.sp,
                        color = SonoraColors.StatusError,
                    )
                } else {
                    Text(
                        text = "%.1f× speed  ·  %.0f FPS  ·  ETA %ds".format(
                            state.speedMultiplier,
                            state.fps,
                            state.etaSeconds,
                        ),
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 11.sp,
                        color = SonoraColors.TextSecondary,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (state.isActive && !state.isCompleted) {
                        OutlinedButton(onClick = onCancel) {
                            Text("Cancel", color = SonoraColors.StatusError)
                        }
                        Button(
                            onClick = onDismiss,
                            colors = ButtonDefaults.buttonColors(containerColor = SonoraColors.BgElevatedHigh),
                        ) { Text("Background") }
                    } else {
                        Button(
                            onClick = onDismiss,
                            colors = ButtonDefaults.buttonColors(containerColor = SonoraColors.AccentPrimary),
                        ) { Text("Done") }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsDialog(
    preferences: StudioPreferences,
    onUpdateHaptics: (Boolean) -> Unit,
    onUpdateAutoSave: (Boolean) -> Unit,
    onUpdateDefaultFps: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = SonoraColors.BgElevated,
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, SonoraColors.BorderSubtle, RoundedCornerShape(20.dp)),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = "Studio Settings",
                    fontFamily = InterFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp,
                    color = SonoraColors.TextPrimary,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(SonoraColors.BgSurface)
                        .border(1.dp, SonoraColors.BorderHairline, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                ) {
                    Icon(Icons.Outlined.Shield, null, tint = SonoraColors.StatusOffline)
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text("100% Offline & Privacy-First", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = SonoraColors.TextPrimary)
                        Text("Zero INTERNET permission · Zero telemetry · Zero cloud calls", fontSize = 10.sp, color = SonoraColors.TextSecondary)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Tactile Haptics", fontSize = 13.sp, color = SonoraColors.TextPrimary)
                    Switch(
                        checked = preferences.hapticsEnabled,
                        onCheckedChange = onUpdateHaptics,
                        colors = SwitchDefaults.colors(checkedTrackColor = SonoraColors.AccentPrimary),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Auto-Save", fontSize = 13.sp, color = SonoraColors.TextPrimary)
                    Switch(
                        checked = preferences.autoSaveEnabled,
                        onCheckedChange = onUpdateAutoSave,
                        colors = SwitchDefaults.colors(checkedTrackColor = SonoraColors.AccentPrimary),
                    )
                }

                SectionHeader(title = "Default Export FPS")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(24, 30).forEach { fps ->
                        SelectablePill(
                            label = "$fps FPS",
                            selected = preferences.defaultFps == fps,
                            onClick = { onUpdateDefaultFps(fps) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) {
                        Text("Close", color = SonoraColors.AccentPrimary)
                    }
                }
            }
        }
    }
}
