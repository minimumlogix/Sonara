package com.example.ui.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.EqPresets
import com.example.model.FadeCurve
import com.example.model.LrcSrtParser
import com.example.model.LyricAnimationStyle
import com.example.model.LyricFontChoice
import com.example.model.NoiseType
import com.example.model.SonoraProject
import com.example.model.formatTimecode
import com.example.ui.components.PrecisionSlider
import com.example.ui.components.SectionHeader
import com.example.ui.components.SelectablePill
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.SonoraColors

@Composable
fun LyricsToolSheet(
    project: SonoraProject,
    positionMs: Long,
    isPlaying: Boolean,
    hapticsEnabled: Boolean,
    onTogglePlay: () -> Unit,
    onImportLrcFile: () -> Unit,
    onUpdate: (SonoraProject) -> Unit,
) {
    var mode by remember { mutableIntStateOf(0) } // 0=Edit, 1=Sync, 2=Style
    var syncCursor by remember { mutableIntStateOf(0) }
    val haptic = LocalHapticFeedback.current
    val lrc = project.lyrics

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Segmented Control
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(SonoraColors.BgSurface)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            listOf("Edit Text", "Sync Timing", "Style").forEachIndexed { idx, label ->
                val selected = mode == idx
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) SonoraColors.AccentPrimary else SonoraColors.BgSurface)
                        .clickable { mode = idx }
                        .padding(vertical = 8.dp),
                ) {
                    Text(
                        text = label,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (selected) SonoraColors.TextPrimary else SonoraColors.TextSecondary,
                    )
                }
            }
        }

        when (mode) {
            0 -> {
                var rawText by remember(project.id) { mutableStateOf(LrcSrtParser.toLrc(lrc.lines)) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onImportLrcFile,
                        colors = ButtonDefaults.buttonColors(containerColor = SonoraColors.BgElevatedHigh),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Outlined.Subtitles, null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Import .LRC/.SRT", fontSize = 12.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (lrc.enabled) "On" else "Off", fontSize = 11.sp, color = SonoraColors.TextSecondary)
                        Spacer(modifier = Modifier.width(4.dp))
                        Switch(
                            checked = lrc.enabled,
                            onCheckedChange = { onUpdate(project.copy(lyrics = lrc.copy(enabled = it))) },
                            colors = SwitchDefaults.colors(checkedTrackColor = SonoraColors.AccentPrimary),
                        )
                    }
                }
                OutlinedTextField(
                    value = rawText,
                    onValueChange = { updatedText ->
                        rawText = updatedText
                        val parsed = LrcSrtParser.parse(updatedText)
                        onUpdate(
                            project.copy(
                                lyrics = lrc.copy(
                                    lines = parsed,
                                    enabled = parsed.isNotEmpty(),
                                ),
                            ),
                        )
                    },
                    label = { Text("Lyrics (.lrc, .srt, or plain lines — updates live)") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(148.dp)
                        .testTag("lyrics_live_editor"),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${lrc.lines.size} synced line${if (lrc.lines.size == 1) "" else "s"} • live preview",
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 10.sp,
                        color = SonoraColors.AccentReactive,
                    )
                    OutlinedButton(
                        onClick = {
                            rawText = LrcSrtParser.toLrc(lrc.lines)
                        },
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text("Format LRC", fontSize = 11.sp, color = SonoraColors.TextPrimary)
                    }
                }
            }

            1 -> {
                // Tap-to-Sync Mode
                val safeCursor = syncCursor.coerceIn(0, (lrc.lines.size - 1).coerceAtLeast(0))
                val activeLine = lrc.lines.getOrNull(safeCursor)
                val nextLine = lrc.lines.getOrNull(safeCursor + 1)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(SonoraColors.BgCanvas)
                        .border(1.dp, SonoraColors.BorderHairline, RoundedCornerShape(14.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "LINE ${safeCursor + 1} / ${lrc.lines.size}",
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = 10.sp,
                            color = SonoraColors.AccentReactive,
                        )
                        Text(
                            text = formatTimecode(positionMs, showMillis = true),
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = 10.sp,
                            color = SonoraColors.TextSecondary,
                        )
                    }
                    Text(
                        text = activeLine?.text ?: "Add lyric lines in Edit Text first",
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        color = SonoraColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (nextLine != null) {
                        Text(
                            text = nextLine.text,
                            fontSize = 12.sp,
                            color = SonoraColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // Giant tactile TAP LINE trigger
                Button(
                    onClick = {
                        if (lrc.lines.isNotEmpty()) {
                            if (hapticsEnabled) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            val updated = lrc.lines.toMutableList()
                            updated[safeCursor] = updated[safeCursor].copy(timestampMs = positionMs)
                            onUpdate(project.copy(lyrics = lrc.copy(lines = updated)))
                            syncCursor = (safeCursor + 1).coerceAtMost(lrc.lines.lastIndex)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = SonoraColors.AccentReactive),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .testTag("tap_sync_line_button"),
                ) {
                    Icon(Icons.Rounded.TouchApp, null, tint = SonoraColors.BgCanvas)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "TAP LINE",
                        fontFamily = JetBrainsMonoFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = SonoraColors.BgCanvas,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            if (lrc.lines.isNotEmpty()) {
                                val updated = lrc.lines.toMutableList()
                                updated[safeCursor] = updated[safeCursor].copy(
                                    timestampMs = (updated[safeCursor].timestampMs - 100L).coerceAtLeast(0L),
                                )
                                onUpdate(project.copy(lyrics = lrc.copy(lines = updated)))
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("-0.1s", fontFamily = JetBrainsMonoFontFamily, fontSize = 11.sp, color = SonoraColors.TextPrimary) }
                    OutlinedButton(
                        onClick = onTogglePlay,
                        modifier = Modifier.weight(1f),
                    ) { Text(if (isPlaying) "Pause" else "Play", fontSize = 12.sp, color = SonoraColors.AccentPrimary) }
                    OutlinedButton(
                        onClick = {
                            if (lrc.lines.isNotEmpty()) {
                                val updated = lrc.lines.toMutableList()
                                updated[safeCursor] = updated[safeCursor].copy(
                                    timestampMs = updated[safeCursor].timestampMs + 100L,
                                )
                                onUpdate(project.copy(lyrics = lrc.copy(lines = updated)))
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("+0.1s", fontFamily = JetBrainsMonoFontFamily, fontSize = 11.sp, color = SonoraColors.TextPrimary) }
                }
            }

            2 -> {
                SectionHeader(title = "Animation Style")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(LyricAnimationStyle.entries) { anim ->
                        SelectablePill(
                            label = anim.label,
                            selected = lrc.animation == anim,
                            onClick = { onUpdate(project.copy(lyrics = lrc.copy(animation = anim))) },
                        )
                    }
                }
                SectionHeader(title = "Typography")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(LyricFontChoice.entries) { f ->
                        SelectablePill(
                            label = f.label,
                            selected = lrc.font == f,
                            onClick = { onUpdate(project.copy(lyrics = lrc.copy(font = f))) },
                        )
                    }
                }
                PrecisionSlider(
                    label = "Font Size",
                    value = lrc.fontSizeSp,
                    defaultValue = 22f,
                    range = 14f..42f,
                    unit = "sp",
                    decimals = 0,
                    onValueChange = { onUpdate(project.copy(lyrics = lrc.copy(fontSizeSp = it))) },
                )
                PrecisionSlider(
                    label = "Vertical Position",
                    value = lrc.offsetY,
                    defaultValue = 0.30f,
                    range = -0.45f..0.45f,
                    onValueChange = { onUpdate(project.copy(lyrics = lrc.copy(offsetY = it))) },
                )
                PrecisionSlider(
                    label = "Tracking",
                    value = lrc.letterSpacing,
                    defaultValue = 0.02f,
                    range = -0.05f..0.25f,
                    onValueChange = { onUpdate(project.copy(lyrics = lrc.copy(letterSpacing = it))) },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Backdrop Pill", fontSize = 13.sp, color = SonoraColors.TextPrimary)
                    Switch(
                        checked = lrc.showPillBackground,
                        onCheckedChange = { onUpdate(project.copy(lyrics = lrc.copy(showPillBackground = it))) },
                        colors = SwitchDefaults.colors(checkedTrackColor = SonoraColors.AccentPrimary),
                    )
                }
            }
        }
    }
}

@Composable
fun AudioToolSheet(
    project: SonoraProject,
    onImportAudioFile: () -> Unit,
    onUpdate: (SonoraProject) -> Unit,
) {
    val a = project.audio
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Track Import Banner
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(SonoraColors.BgSurface)
                .border(1.dp, SonoraColors.BorderHairline, RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Icon(Icons.Outlined.AudioFile, null, tint = SonoraColors.AccentReactive)
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = a.audioFileName,
                        fontWeight = FontWeight.Medium,
                        fontSize = 12.sp,
                        color = SonoraColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${formatTimecode(a.durationMs)} • Offline PCM/ID3",
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 10.sp,
                        color = SonoraColors.TextMuted,
                    )
                }
            }
            Button(
                onClick = onImportAudioFile,
                colors = ButtonDefaults.buttonColors(containerColor = SonoraColors.AccentPrimary),
                shape = RoundedCornerShape(8.dp),
            ) { Text("Import", fontSize = 11.sp) }
        }

        PrecisionSlider(
            label = "Playback Speed",
            value = a.speed,
            defaultValue = 1.0f,
            range = 0.25f..2.5f,
            unit = "×",
            onValueChange = { onUpdate(project.copy(audio = a.copy(speed = it))) },
        )
        PrecisionSlider(
            label = "Pitch Shift",
            value = a.pitchSemitones.toFloat(),
            defaultValue = 0f,
            range = -12f..12f,
            unit = " st",
            decimals = 0,
            onValueChange = { onUpdate(project.copy(audio = a.copy(pitchSemitones = it.toInt()))) },
        )

        SectionHeader(title = "Fade Curves")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FadeCurve.entries.forEach { curve ->
                SelectablePill(
                    label = curve.label,
                    selected = a.fadeCurve == curve,
                    onClick = { onUpdate(project.copy(audio = a.copy(fadeCurve = curve))) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrecisionSlider(
                label = "Fade In",
                value = a.fadeInMs / 1000f,
                defaultValue = 1.5f,
                range = 0f..8f,
                unit = "s",
                decimals = 1,
                onValueChange = { onUpdate(project.copy(audio = a.copy(fadeInMs = (it * 1000).toLong()))) },
                modifier = Modifier.weight(1f),
            )
            PrecisionSlider(
                label = "Fade Out",
                value = a.fadeOutMs / 1000f,
                defaultValue = 2.5f,
                range = 0f..10f,
                unit = "s",
                decimals = 1,
                onValueChange = { onUpdate(project.copy(audio = a.copy(fadeOutMs = (it * 1000).toLong()))) },
                modifier = Modifier.weight(1f),
            )
        }

        SectionHeader(title = "10-Band Equalizer")
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(EqPresets.presets.keys.toList()) { preset ->
                SelectablePill(
                    label = preset,
                    selected = a.eqPreset == preset,
                    accent = SonoraColors.AccentReactive,
                    onClick = {
                        onUpdate(
                            project.copy(
                                audio = a.copy(
                                    eqPreset = preset,
                                    eqBands = EqPresets.presets[preset] ?: a.eqBands,
                                ),
                            ),
                        )
                    },
                )
            }
        }
        val bandLabels = listOf("32", "64", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(SonoraColors.BgCanvas)
                .padding(horizontal = 6.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            a.eqBands.forEachIndexed { idx, gain ->
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                    val norm = ((gain + 12f) / 24f).coerceIn(0.08f, 1f)
                    Box(
                        modifier = Modifier
                            .width(8.dp)
                            .height(48.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(SonoraColors.BgElevatedHigh)
                            .clickable {
                                val next = a.eqBands.toMutableList()
                                next[idx] = if (gain > 4f) -4f else gain + 2f
                                onUpdate(project.copy(audio = a.copy(eqBands = next, eqPreset = "Custom")))
                            },
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height((48f * norm).dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(SonoraColors.AccentReactive),
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = bandLabels.getOrElse(idx) { "" },
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 8.sp,
                        color = SonoraColors.TextMuted,
                    )
                }
            }
        }

        SectionHeader(title = "Ambient Texture Layer")
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(NoiseType.entries) { nt ->
                SelectablePill(
                    label = nt.label,
                    selected = a.ambientNoise == nt,
                    onClick = { onUpdate(project.copy(audio = a.copy(ambientNoise = nt))) },
                )
            }
        }
        if (a.ambientNoise != NoiseType.NONE) {
            PrecisionSlider(
                label = "Texture Mix",
                value = a.ambientNoiseMix,
                defaultValue = 0.14f,
                range = 0f..0.6f,
                onValueChange = { onUpdate(project.copy(audio = a.copy(ambientNoiseMix = it))) },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text("Loudness Normalizer", fontSize = 13.sp, color = SonoraColors.TextPrimary)
                Text("Target -14 LUFS for YouTube / Streaming", fontSize = 10.sp, color = SonoraColors.TextMuted)
            }
            Switch(
                checked = a.normalizeLufs,
                onCheckedChange = { onUpdate(project.copy(audio = a.copy(normalizeLufs = it))) },
                colors = SwitchDefaults.colors(checkedTrackColor = SonoraColors.AccentReactive),
            )
        }
    }
}
