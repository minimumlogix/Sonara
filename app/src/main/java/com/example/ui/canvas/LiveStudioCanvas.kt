package com.example.ui.canvas

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.audio.FftSnapshot
import com.example.data.AssetMapper
import com.example.model.AspectRatioPreset
import com.example.model.LutPreset
import com.example.model.LyricAnimationStyle
import com.example.model.LyricFontChoice
import com.example.model.ModTarget
import com.example.model.ParticleType
import com.example.model.ProgressBarStyle
import com.example.model.SonoraProject
import com.example.model.TurntableStyle
import com.example.model.formatTimecode
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.PlayfairDisplayFontFamily
import com.example.ui.theme.SonoraColors
import com.example.ui.theme.SpaceGroteskFontFamily
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

private data class ParticleSeed(
    val x: Float,
    val y: Float,
    val speed: Float,
    val size: Float,
    val alpha: Float,
    val phase: Float,
)

@Composable
fun LiveStudioCanvas(
    project: SonoraProject,
    fft: FftSnapshot,
    positionMs: Long,
    timeSec: Float,
    showGrid: Boolean = false,
    showSafeZones: Boolean = false,
    interactive: Boolean = false,
    hapticsEnabled: Boolean = true,
    onDragCover: ((Float, Float) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val particles = remember {
        val rng = Random(42)
        List(72) {
            ParticleSeed(
                x = rng.nextFloat(),
                y = rng.nextFloat(),
                speed = 0.25f + rng.nextFloat() * 0.95f,
                size = 1.5f + rng.nextFloat() * 5.2f,
                alpha = 0.2f + rng.nextFloat() * 0.65f,
                phase = rng.nextFloat() * 6.28f,
            )
        }
    }

    // Evaluate Modulation Matrix bindings
    fun modValue(target: ModTarget): Float = project.modulations
        .filter { it.target == target }
        .sumOf { (fft.energyFor(it.band) * it.amount).toDouble() }
        .toFloat()

    val beatZoomScale = 1f + (project.fx.beatZoom * 0.08f * fft.sub) + modValue(ModTarget.BG_SCALE) * 0.07f +
        (if (project.fx.kenBurnsEnabled) sin(timeSec * 0.22f) * 0.025f else 0f)
    val shakePower = project.fx.cameraShake * 8f + abs(modValue(ModTarget.SHAKE)) * 14f
    val shakeX = if (shakePower > 0.2f) sin(timeSec * 37f) * fft.beatPulse * shakePower else 0f
    val shakeY = if (shakePower > 0.2f) cos(timeSec * 41f) * fft.beatPulse * shakePower else 0f
    val bloomBoost = modValue(ModTarget.BLOOM).coerceIn(0f, 0.7f) + project.fx.bloom * 0.5f
    val specModScale = modValue(ModTarget.SPECTRUM_SCALE) * 0.22f
    val albumPulse = 1f + modValue(ModTarget.ALBUM_PULSE) * 0.08f + fft.bass * 0.04f

    var snapCenterX by remember { mutableStateOf(false) }
    var snapCenterY by remember { mutableStateOf(false) }
    val bgRes = AssetMapper.drawableResFor(project.media.backgroundAssetId)
    val coverRes = AssetMapper.drawableResFor(project.media.coverAssetId)
    val bgModel: Any? = project.media.customBackgroundUri ?: bgRes.takeIf { it != 0 }
    val coverModel: Any? = project.media.customCoverUri ?: coverRes.takeIf { it != 0 }
    val isInspection = LocalInspectionMode.current

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val ratio = project.aspectRatio.widthRatio / project.aspectRatio.heightRatio
        Box(
            modifier = Modifier
                .aspectRatio(ratio, matchHeightConstraintsFirst = maxWidth / maxHeight > ratio)
                .clip(RoundedCornerShape(12.dp))
                .background(SonoraColors.BgCanvas)
                .border(1.dp, SonoraColors.BorderHairline, RoundedCornerShape(12.dp))
                .graphicsLayer {
                    translationX = shakeX
                    translationY = shakeY
                },
        ) {
            // 1. Background Layer (Smart Blur + Ken Burns + Beat Zoom)
            if (bgModel != null) {
                val previewPainter = if (isInspection && bgRes != 0) painterResource(bgRes) else null
                AsyncImage(
                    model = bgModel,
                    contentDescription = "Canvas background artwork",
                    placeholder = previewPainter,
                    error = previewPainter,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = beatZoomScale.coerceAtLeast(1.04f)
                            scaleY = beatZoomScale.coerceAtLeast(1.04f)
                        }
                        .then(
                            if (project.media.backgroundBlur > 0.04f) {
                                Modifier.blur((project.media.backgroundBlur * 26f).dp)
                            } else Modifier,
                        ),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.radialGradient(
                                listOf(Color(0xFF1B1930), SonoraColors.BgCanvas),
                            ),
                        ),
                )
            }

            // Dim & Color Grade LUT Overlay
            val lutColor = if (project.fx.lutPreset != LutPreset.NONE) {
                Color(project.fx.lutPreset.tintHex)
            } else Color.Transparent
            val tempColor = when {
                project.fx.temperature > 0.05f -> Color(0xFFFFA94D).copy(alpha = project.fx.temperature * 0.16f)
                project.fx.temperature < -0.05f -> Color(0xFF4DABF7).copy(alpha = -project.fx.temperature * 0.16f)
                else -> Color.Transparent
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = project.media.backgroundDim.coerceIn(0f, 0.85f)))
                    .background(lutColor)
                    .background(tempColor),
            )

            // Chromatic shimmer & Ambient center glow
            if (project.media.ambientGlowEnabled) {
                val firstLayer = project.spectrumLayers.firstOrNull()
                val glowA = firstLayer?.let { Color(it.startColorHex) } ?: SonoraColors.AccentPrimary
                val glowB = firstLayer?.let { Color(it.endColorHex) } ?: SonoraColors.AccentReactive
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val pulseR = min(size.width, size.height) * (0.42f + fft.bass * 0.14f)
                    drawCircle(
                        brush = Brush.radialGradient(
                            listOf(glowA.copy(alpha = 0.22f * bloomBoost.coerceAtMost(1f)), Color.Transparent),
                            center = center,
                            radius = pulseR,
                        ),
                        radius = pulseR,
                        center = center,
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            listOf(glowB.copy(alpha = 0.14f * bloomBoost.coerceAtMost(1f)), Color.Transparent),
                            center = Offset(size.width * 0.65f, size.height * 0.45f),
                            radius = pulseR * 0.8f,
                        ),
                        radius = pulseR * 0.8f,
                        center = Offset(size.width * 0.65f, size.height * 0.45f),
                    )
                }
            }

            // 2. Stacked Audio Spectrum Visualizer Layers
            Canvas(modifier = Modifier.fillMaxSize()) {
                project.spectrumLayers.forEach { layer ->
                    drawSpectrumLayer(
                        layer = layer,
                        fft = fft,
                        timeSec = timeSec,
                        bloomBoost = bloomBoost,
                        modScale = specModScale,
                    )
                }
            }

            // 3. GPU-style Atmosphere Particle System
            if (project.fx.particleType != ParticleType.NONE && project.fx.particleDensity > 0.02f) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawAtmosphereParticles(
                        type = project.fx.particleType,
                        seeds = particles,
                        density = project.fx.particleDensity,
                        speed = project.fx.particleSpeed * (1f + abs(modValue(ModTarget.PARTICLE_SPEED)) * 0.8f),
                        wind = project.fx.particleWind,
                        timeSec = timeSec,
                        beatPulse = fft.high,
                    )
                }
            }

            // 4. Optional Vinyl Turntable / Cassette Widget OR Rounded Album Cover Art
            val canvasShort = minOf(this@BoxWithConstraints.maxWidth.value, this@BoxWithConstraints.maxHeight.value).coerceAtLeast(120f)
            val coverSizeDp = (canvasShort * 0.30f * project.media.coverScale).dp

            if (project.widgets.turntableStyle == TurntableStyle.VINYL) {
                VinylTurntableWidget(
                    coverModel = coverModel,
                    coverRes = coverRes,
                    timeSec = timeSec,
                    isInspection = isInspection,
                    modifier = Modifier
                        .size(coverSizeDp * 1.18f)
                        .align(Alignment.Center)
                        .graphicsLayer {
                            scaleX = albumPulse
                            scaleY = albumPulse
                        },
                )
            } else if (project.widgets.turntableStyle == TurntableStyle.CASSETTE) {
                CassetteReelWidget(
                    title = project.widgets.trackTitle,
                    timeSec = timeSec,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .graphicsLayer {
                            scaleX = albumPulse
                            scaleY = albumPulse
                        },
                )
            } else if (project.media.showCoverFrame && coverModel != null) {
                val previewPainter = if (isInspection && coverRes != 0) painterResource(coverRes) else null
                val coverModifier = Modifier
                    .align(Alignment.Center)
                    .offset {
                        IntOffset(
                            (project.media.coverOffsetX * 320f).roundToInt(),
                            (project.media.coverOffsetY * 320f).roundToInt(),
                        )
                    }
                    .then(
                        if (interactive && onDragCover != null) {
                            Modifier.pointerInput(Unit) {
                                detectDragGestures(
                                    onDragEnd = {
                                        snapCenterX = false
                                        snapCenterY = false
                                    },
                                    onDragCancel = {
                                        snapCenterX = false
                                        snapCenterY = false
                                    },
                                ) { change, dragAmount ->
                                    change.consume()
                                    val nx = (project.media.coverOffsetX + dragAmount.x / 320f).coerceIn(-0.45f, 0.45f)
                                    val ny = (project.media.coverOffsetY + dragAmount.y / 320f).coerceIn(-0.45f, 0.45f)
                                    val snappedX = if (abs(nx) < 0.03f) 0f else nx
                                    val snappedY = if (abs(ny) < 0.03f) 0f else ny
                                    if (hapticsEnabled && ((snappedX == 0f && !snapCenterX) || (snappedY == 0f && !snapCenterY))) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                    snapCenterX = snappedX == 0f
                                    snapCenterY = snappedY == 0f
                                    onDragCover(snappedX, snappedY)
                                }
                            }
                        } else Modifier,
                    )
                    .size(coverSizeDp)
                    .graphicsLayer {
                        scaleX = albumPulse
                        scaleY = albumPulse
                        alpha = project.media.coverOpacity
                    }
                    .clip(RoundedCornerShape(project.media.coverCornerRadius.dp))
                    .border(
                        width = 1.dp,
                        color = Color.White.copy(alpha = 0.22f),
                        shape = RoundedCornerShape(project.media.coverCornerRadius.dp),
                    )
                AsyncImage(
                    model = coverModel,
                    contentDescription = "Album artwork frame",
                    placeholder = previewPainter,
                    error = previewPainter,
                    contentScale = ContentScale.Crop,
                    modifier = coverModifier,
                )
            }

            // 5. Track Info Card Widget
            if (project.widgets.showTrackCard) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 18.dp, start = 16.dp, end = 16.dp),
                ) {
                    Text(
                        text = project.widgets.trackTitle.uppercase(),
                        fontFamily = SpaceGroteskFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = if (project.aspectRatio == AspectRatioPreset.RATIO_9_16) 16.sp else 13.sp,
                        letterSpacing = 2.sp,
                        color = SonoraColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = project.widgets.artistName,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 10.sp,
                        letterSpacing = 0.8.sp,
                        color = SonoraColors.TextSecondary,
                        maxLines = 1,
                    )
                }
            }

            // 6. Synced Lyrics Overlay
            if (project.lyrics.enabled && project.lyrics.lines.isNotEmpty()) {
                SyncedLyricOverlay(
                    project = project,
                    positionMs = positionMs,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 36.dp, start = 20.dp, end = 20.dp),
                )
            }

            // 7. Playback Progress Bar & Song Timer Widget
            if (project.widgets.progressBarStyle != ProgressBarStyle.NONE || project.widgets.showTimer) {
                val dur = project.audio.durationMs.coerceAtLeast(1000L)
                val progress = (positionMs.toFloat() / dur).coerceIn(0f, 1f)
                val firstLayer = project.spectrumLayers.firstOrNull()
                val barColor = firstLayer?.let { Color(it.endColorHex) } ?: SonoraColors.AccentReactive

                if (project.widgets.progressBarStyle == ProgressBarStyle.CIRCULAR_ARC) {
                    Canvas(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(coverSizeDp * 1.48f),
                    ) {
                        drawArc(
                            color = Color.White.copy(alpha = 0.14f),
                            startAngle = -90f,
                            sweepAngle = 360f,
                            useCenter = false,
                            style = Stroke(width = 3f, cap = StrokeCap.Round),
                        )
                        drawArc(
                            color = barColor,
                            startAngle = -90f,
                            sweepAngle = 360f * progress,
                            useCenter = false,
                            style = Stroke(width = 3.5f, cap = StrokeCap.Round),
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                ) {
                    if (project.widgets.progressBarStyle == ProgressBarStyle.THIN_LINE ||
                        project.widgets.progressBarStyle == ProgressBarStyle.PILL
                    ) {
                        val h = if (project.widgets.progressBarStyle == ProgressBarStyle.PILL) 4.dp else 2.dp
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(h)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.18f)),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(progress)
                                    .height(h)
                                    .clip(CircleShape)
                                    .background(barColor),
                            )
                        }
                    }
                    if (project.widgets.showTimer) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = formatTimecode(positionMs),
                                fontFamily = JetBrainsMonoFontFamily,
                                fontSize = 9.sp,
                                color = SonoraColors.TextPrimary.copy(alpha = 0.8f),
                            )
                            Text(
                                text = if (project.widgets.showRemainingTime) {
                                    "-${formatTimecode((dur - positionMs).coerceAtLeast(0L))}"
                                } else {
                                    formatTimecode(dur)
                                },
                                fontFamily = JetBrainsMonoFontFamily,
                                fontSize = 9.sp,
                                color = SonoraColors.TextSecondary.copy(alpha = 0.85f),
                            )
                        }
                    }
                }
            }

            // 8. Optics FX Overlay: Vignette, VHS Scanlines, Film Grain, Chromatic Edge
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (project.fx.vignette > 0.02f) {
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = project.fx.vignette * 0.82f)),
                            center = center,
                            radius = size.maxDimension * 0.68f,
                        ),
                    )
                }
                if (project.fx.vhsScanlines > 0.02f) {
                    val alpha = (project.fx.vhsScanlines * 0.25f).coerceAtMost(0.32f)
                    var y = 0f
                    while (y < size.height) {
                        drawLine(Color.Black.copy(alpha = alpha), Offset(0f, y), Offset(size.width, y), strokeWidth = 1.5f)
                        y += 5f
                    }
                }
                if (project.fx.filmGrain > 0.03f) {
                    val dots = (project.fx.filmGrain * 180).toInt()
                    val frameSeed = (timeSec * 12f).toInt()
                    val rng = Random(frameSeed)
                    for (i in 0 until dots) {
                        val px = rng.nextFloat() * size.width
                        val py = rng.nextFloat() * size.height
                        drawCircle(
                            color = Color.White.copy(alpha = project.fx.filmGrain * 0.14f),
                            radius = 1.1f,
                            center = Offset(px, py),
                        )
                    }
                }
                if (project.fx.chromaticAberration > 0.08f) {
                    val off = project.fx.chromaticAberration * 5f * (0.4f + fft.beatPulse * 0.8f)
                    drawRect(
                        color = Color(0xFFFF4D6A).copy(alpha = 0.06f * project.fx.chromaticAberration),
                        topLeft = Offset(-off, 0f),
                        size = size,
                        style = Stroke(width = 4f),
                    )
                    drawRect(
                        color = Color(0xFF00E5C3).copy(alpha = 0.06f * project.fx.chromaticAberration),
                        topLeft = Offset(off, 0f),
                        size = size,
                        style = Stroke(width = 4f),
                    )
                }

                // Rule of Thirds Grid & Center Snap Guides
                if (showGrid) {
                    val guideColor = Color.White.copy(alpha = 0.18f)
                    drawLine(guideColor, Offset(size.width / 3f, 0f), Offset(size.width / 3f, size.height), 1f)
                    drawLine(guideColor, Offset(size.width * 2f / 3f, 0f), Offset(size.width * 2f / 3f, size.height), 1f)
                    drawLine(guideColor, Offset(0f, size.height / 3f), Offset(size.width, size.height / 3f), 1f)
                    drawLine(guideColor, Offset(0f, size.height * 2f / 3f), Offset(size.width, size.height * 2f / 3f), 1f)
                }
                if (snapCenterX) {
                    drawLine(SonoraColors.AccentReactive, Offset(center.x, 0f), Offset(center.x, size.height), 2f)
                }
                if (snapCenterY) {
                    drawLine(SonoraColors.AccentReactive, Offset(0f, center.y), Offset(size.width, center.y), 2f)
                }

                // Safe-Zone Overlay for YouTube / Reels / TikTok
                if (showSafeZones) {
                    val dash = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                    val safeColor = SonoraColors.StatusWarning.copy(alpha = 0.72f)
                    if (project.aspectRatio == AspectRatioPreset.RATIO_9_16) {
                        // Top & bottom & right action column dead zones
                        drawRect(safeColor.copy(alpha = 0.12f), Offset.Zero, Size(size.width, size.height * 0.12f))
                        drawRect(safeColor.copy(alpha = 0.12f), Offset(0f, size.height * 0.78f), Size(size.width, size.height * 0.22f))
                        drawRect(safeColor.copy(alpha = 0.12f), Offset(size.width * 0.82f, size.height * 0.42f), Size(size.width * 0.18f, size.height * 0.36f))
                        drawRect(
                            safeColor,
                            Offset(size.width * 0.06f, size.height * 0.12f),
                            Size(size.width * 0.76f, size.height * 0.66f),
                            style = Stroke(width = 1.5f, pathEffect = dash),
                        )
                    } else {
                        drawRect(
                            safeColor,
                            Offset(size.width * 0.08f, size.height * 0.08f),
                            Size(size.width * 0.84f, size.height * 0.84f),
                            style = Stroke(width = 1.5f, pathEffect = dash),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SyncedLyricOverlay(
    project: SonoraProject,
    positionMs: Long,
    modifier: Modifier = Modifier,
) {
    val lines = project.lyrics.lines
    val activeIdx = lines.indexOfLast { it.timestampMs <= positionMs }.coerceAtLeast(0)
    val current = lines[activeIdx]
    val nextTime = lines.getOrNull(activeIdx + 1)?.timestampMs ?: project.audio.durationMs
    val lineDur = (nextTime - current.timestampMs).coerceAtLeast(600L)
    val lineProgress = ((positionMs - current.timestampMs).toFloat() / lineDur).coerceIn(0f, 1f)

    val displayText = when (project.lyrics.animation) {
        LyricAnimationStyle.TYPEWRITER -> {
            val count = (current.text.length * (lineProgress * 1.4f).coerceIn(0f, 1f)).toInt().coerceAtLeast(1)
            current.text.take(count)
        }
        else -> current.text
    }

    val fontFamily = when (project.lyrics.font) {
        LyricFontChoice.INTER -> InterFontFamily
        LyricFontChoice.SPACE_GROTESK -> SpaceGroteskFontFamily
        LyricFontChoice.PLAYFAIR -> PlayfairDisplayFontFamily
        LyricFontChoice.JETBRAINS_MONO -> JetBrainsMonoFontFamily
    }

    val animAlpha = when (project.lyrics.animation) {
        LyricAnimationStyle.FADE, LyricAnimationStyle.BLUR_IN ->
            (lineProgress * 5f).coerceIn(0.15f, 1f) * ((1f - lineProgress) * 5f).coerceIn(0.25f, 1f)
        else -> 1f
    }
    val slideY = if (project.lyrics.animation == LyricAnimationStyle.SLIDE) {
        ((1f - (lineProgress * 6f).coerceIn(0f, 1f)) * 12f).dp
    } else 0.dp

    val textColor = if (project.lyrics.animation == LyricAnimationStyle.KARAOKE && lineProgress > 0.08f) {
        lerpColor(Color(project.lyrics.textColorHex), Color(project.lyrics.highlightColorHex), (lineProgress * 1.2f).coerceIn(0f, 1f))
    } else Color(project.lyrics.textColorHex)

    Box(
        modifier = modifier
            .offset(y = slideY)
            .alpha(animAlpha)
            .then(
                if (project.lyrics.showPillBackground) {
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black.copy(alpha = 0.56f))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                } else Modifier,
            ),
    ) {
        Text(
            text = displayText,
            style = TextStyle(
                fontFamily = fontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = (project.lyrics.fontSizeSp * 0.62f).sp,
                letterSpacing = project.lyrics.letterSpacing.sp,
                color = textColor,
                textAlign = TextAlign.Center,
                shadow = if (project.lyrics.dropShadow) {
                    Shadow(color = Color.Black.copy(alpha = 0.85f), offset = Offset(0f, 2f), blurRadius = 8f)
                } else null,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun VinylTurntableWidget(
    coverModel: Any?,
    coverRes: Int,
    timeSec: Float,
    isInspection: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val r = min(size.width, size.height) * 0.46f
            drawCircle(Color(0xFF0A0B0E), r, center)
            // Grooves
            for (i in 1..6) {
                drawCircle(
                    color = Color.White.copy(alpha = if (i % 2 == 0) 0.08f else 0.03f),
                    radius = r * (0.48f + i * 0.075f),
                    center = center,
                    style = Stroke(width = 1.2f),
                )
            }
            // Tonearm sheen
            rotate(degrees = (timeSec * 36f) % 360f, pivot = center) {
                drawArc(
                    color = Color.White.copy(alpha = 0.14f),
                    startAngle = -20f,
                    sweepAngle = 45f,
                    useCenter = false,
                    topLeft = Offset(center.x - r * 0.82f, center.y - r * 0.82f),
                    size = Size(r * 1.64f, r * 1.64f),
                    style = Stroke(width = r * 0.22f),
                )
            }
        }
        if (coverModel != null) {
            val previewPainter = if (isInspection && coverRes != 0) painterResource(coverRes) else null
            AsyncImage(
                model = coverModel,
                contentDescription = "Spinning vinyl center label",
                placeholder = previewPainter,
                error = previewPainter,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize(0.42f)
                    .graphicsLayer { rotationZ = (timeSec * 42f) % 360f }
                    .clip(CircleShape)
                    .border(2.dp, Color.White.copy(alpha = 0.2f), CircleShape),
            )
        }
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(SonoraColors.BgCanvas)
                .border(1.dp, Color.White.copy(alpha = 0.4f), CircleShape),
        )
    }
}

@Composable
private fun CassetteReelWidget(
    title: String,
    timeSec: Float,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .width(144.dp)
            .height(92.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xD815181F))
            .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(10.dp))
            .padding(10.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = title.uppercase(),
                fontFamily = JetBrainsMonoFontFamily,
                fontSize = 8.sp,
                color = SonoraColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF0A0B0E)),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(2) {
                    Canvas(
                        modifier = Modifier
                            .size(26.dp)
                            .graphicsLayer { rotationZ = (timeSec * 90f) % 360f },
                    ) {
                        val r = size.minDimension * 0.45f
                        drawCircle(Color.White.copy(alpha = 0.6f), r, center, style = Stroke(width = 2f))
                        for (k in 0 until 6) {
                            val a = k * PI.toFloat() / 3f
                            drawLine(
                                Color.White.copy(alpha = 0.6f),
                                Offset(center.x + cos(a) * r * 0.4f, center.y + sin(a) * r * 0.4f),
                                Offset(center.x + cos(a) * r, center.y + sin(a) * r),
                                strokeWidth = 2f,
                            )
                        }
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.75f)
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Color.White.copy(alpha = 0.12f)),
            )
        }
    }
}

private fun DrawScope.drawAtmosphereParticles(
    type: ParticleType,
    seeds: List<ParticleSeed>,
    density: Float,
    speed: Float,
    wind: Float,
    timeSec: Float,
    beatPulse: Float,
) {
    val active = (seeds.size * density.coerceIn(0f, 1f)).toInt().coerceAtLeast(4)
    val t = timeSec * (0.4f + speed * 1.4f)
    for (i in 0 until active) {
        val s = seeds[i]
        when (type) {
            ParticleType.RAIN -> {
                val x = ((s.x + t * wind * 0.35f) % 1f + 1f) % 1f * size.width
                val y = ((s.y + t * s.speed * 0.85f) % 1f) * size.height
                drawLine(
                    color = Color(0xFFA5D8FF).copy(alpha = s.alpha * 0.48f),
                    start = Offset(x, y),
                    end = Offset(x + wind * 14f, y + 14f + s.size * 3.5f),
                    strokeWidth = 1.4f,
                    cap = StrokeCap.Round,
                )
            }
            ParticleType.SNOW -> {
                val x = ((s.x + sin(t * 0.7f + s.phase) * 0.04f + t * wind * 0.1f) % 1f + 1f) % 1f * size.width
                val y = ((s.y + t * s.speed * 0.22f) % 1f) * size.height
                drawCircle(Color.White.copy(alpha = s.alpha * 0.65f), s.size * 0.9f, Offset(x, y))
            }
            ParticleType.EMBERS -> {
                val x = ((s.x + sin(t * 1.4f + s.phase) * 0.03f) % 1f + 1f) % 1f * size.width
                val y = (((1f - s.y) - t * s.speed * 0.35f) % 1f + 1f) % 1f * size.height
                drawCircle(Color(0xFFFF8833).copy(alpha = s.alpha * (0.7f + beatPulse * 0.3f)), s.size * 0.9f, Offset(x, y))
            }
            ParticleType.BOKEH -> {
                val x = ((s.x + sin(t * 0.2f + s.phase) * 0.05f) % 1f + 1f) % 1f * size.width
                val y = ((s.y + cos(t * 0.16f + s.phase) * 0.05f) % 1f + 1f) % 1f * size.height
                val col = if (i % 2 == 0) SonoraColors.AccentPrimary else SonoraColors.AccentReactive
                drawCircle(col.copy(alpha = s.alpha * 0.18f), s.size * 4.2f, Offset(x, y))
            }
            ParticleType.PETALS -> {
                val x = ((s.x + sin(t * 0.9f + s.phase) * 0.06f + t * wind * 0.15f) % 1f + 1f) % 1f * size.width
                val y = ((s.y + t * s.speed * 0.28f) % 1f) * size.height
                drawRoundRect(
                    color = Color(0xFFFF9DB8).copy(alpha = s.alpha * 0.65f),
                    topLeft = Offset(x, y),
                    size = Size(s.size * 2.2f, s.size * 1.2f),
                    cornerRadius = CornerRadius(4f, 4f),
                )
            }
            ParticleType.SMOKE -> {
                val x = ((s.x + sin(t * 0.3f + s.phase) * 0.06f) % 1f + 1f) % 1f * size.width
                val y = (((1f - s.y) - t * s.speed * 0.12f) % 1f + 1f) % 1f * size.height
                drawCircle(Color.White.copy(alpha = s.alpha * 0.07f), s.size * 9f, Offset(x, y))
            }
            ParticleType.DUST -> {
                val x = ((s.x + sin(t * 0.45f + s.phase) * 0.04f) % 1f + 1f) % 1f * size.width
                val y = ((s.y + cos(t * 0.35f + s.phase) * 0.04f) % 1f + 1f) % 1f * size.height
                drawCircle(Color.White.copy(alpha = s.alpha * 0.55f), s.size * 0.55f, Offset(x, y))
            }
            ParticleType.NONE -> Unit
        }
    }
}
