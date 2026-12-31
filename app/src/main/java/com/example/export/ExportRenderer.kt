package com.example.export

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.audio.AudioSpectrumCache
import com.example.audio.FftSnapshot
import com.example.audio.SpectrumTimeline
import com.example.data.AssetMapper
import com.example.model.AspectRatioPreset
import com.example.model.DEFAULT_NIGHT_RADIO_URI
import com.example.model.ExportConfig
import com.example.model.ExportFormat
import com.example.model.LutPreset
import com.example.model.LyricAnimationStyle
import com.example.model.LyricFontChoice
import com.example.model.ModTarget
import com.example.model.ParticleType
import com.example.model.ProgressBarStyle
import com.example.model.SonoraProject
import com.example.model.TurntableStyle
import com.example.model.formatTimecode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

data class ExportCallbackUpdate(
    val progress: Float,
    val ratioLabel: String,
    val formatLabel: String,
    val fps: Float,
    val speedMultiplier: Float,
    val etaSeconds: Int,
)

/**
 * Full-fidelity offline exporter supporting:
 * - VIDEO_MP4 (H.264 / HEVC video + real AAC audio muxed into MP4 using YUV420 ByteBuffer path
 *   that works reliably on both real devices and emulators)
 * - AUDIO_M4A (real AAC audio track copied from imported audio or synthesized studio PCM)
 * - IMAGE_PNG / IMAGE_JPG (exact composed high-res frame with custom images, all spectrum layers,
 *   particles, lyrics, widgets, and stored element transforms)
 */
class ExportRenderer(private val context: Context) {

    suspend fun renderProject(
        project: SonoraProject,
        config: ExportConfig,
        snapshotTimeMs: Long = 0L,
        onProgress: (ExportCallbackUpdate) -> Unit,
    ): String = withContext(Dispatchers.Default) {
        val safeName = project.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "sonora" }
        val stamp = System.currentTimeMillis()

        when (config.format) {
            ExportFormat.IMAGE_PNG, ExportFormat.IMAGE_JPG -> {
                val timeline = AudioSpectrumCache.getOrAnalyze(
                    context = context,
                    uriString = project.audio.audioUri,
                    durationFallbackMs = project.audio.durationMs,
                )
                val ratios = config.ratios.ifEmpty { setOf(project.aspectRatio) }.toList()
                var lastSaved = ""
                ratios.forEachIndexed { idx, ratio ->
                    coroutineContext.ensureActive()
                    val (w, h) = computeDimensions(ratio, config.resolution.shortSide.coerceIn(720, 1080))
                    val bmp = renderSingleBitmap(project, w, h, snapshotTimeMs, timeline)
                    val fileName = "${safeName}_${ratio.label.replace(':', 'x')}_$stamp.${config.format.extension}"
                    val tempFile = File(context.cacheDir, fileName)
                    FileOutputStream(tempFile).use { out ->
                        val fmt = if (config.format == ExportFormat.IMAGE_PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                        bmp.compress(fmt, 94, out)
                    }
                    bmp.recycle()
                    lastSaved = publishMedia(tempFile, fileName, config.format)
                    onProgress(
                        ExportCallbackUpdate(
                            progress = (idx + 1f) / ratios.size.toFloat(),
                            ratioLabel = ratio.label,
                            formatLabel = config.format.extension.uppercase(),
                            fps = 1f,
                            speedMultiplier = 1f,
                            etaSeconds = 0,
                        ),
                    )
                }
                lastSaved
            }

            ExportFormat.AUDIO_M4A -> {
                val fileName = "${safeName}_audio_$stamp.m4a"
                val tempFile = File(context.cacheDir, fileName)
                exportAudioOnlyM4a(project, config, tempFile) { p ->
                    onProgress(
                        ExportCallbackUpdate(
                            progress = p,
                            ratioLabel = "AUDIO",
                            formatLabel = "M4A",
                            fps = 0f,
                            speedMultiplier = 2.5f,
                            etaSeconds = ((1f - p) * 4f).toInt(),
                        ),
                    )
                }
                publishMedia(tempFile, fileName, ExportFormat.AUDIO_M4A)
            }

            ExportFormat.VIDEO_MP4 -> {
                val timeline = AudioSpectrumCache.getOrAnalyze(
                    context = context,
                    uriString = project.audio.audioUri,
                    durationFallbackMs = project.audio.durationMs,
                )
                val ratios = config.ratios.ifEmpty { setOf(project.aspectRatio) }.toList()
                var lastOutputPath = ""
                ratios.forEachIndexed { ratioIdx, ratio ->
                    coroutineContext.ensureActive()
                    val requestedShort = config.resolution.shortSide.coerceIn(480, 1080)
                    val (outW, outH) = computeDimensions(ratio, requestedShort)
                    val fileName = "${safeName}_${ratio.label.replace(':', 'x')}_$stamp.mp4"
                    val tempFile = File(context.cacheDir, fileName)
                    encodeVideoWithAudioMp4(
                        project = project,
                        ratio = ratio,
                        width = outW,
                        height = outH,
                        config = config,
                        timeline = timeline,
                        outputFile = tempFile,
                    ) { rp, fps, speed, eta ->
                        val totalP = (ratioIdx + rp) / ratios.size.toFloat()
                        onProgress(
                            ExportCallbackUpdate(
                                progress = totalP,
                                ratioLabel = ratio.label,
                                formatLabel = config.codec.label,
                                fps = fps,
                                speedMultiplier = speed,
                                etaSeconds = eta,
                            ),
                        )
                    }
                    lastOutputPath = publishMedia(tempFile, fileName, ExportFormat.VIDEO_MP4)
                }
                lastOutputPath
            }
        }
    }

    private suspend fun renderSingleBitmap(
        project: SonoraProject,
        width: Int,
        height: Int,
        timeMs: Long,
        timeline: SpectrumTimeline?,
    ): Bitmap = withContext(Dispatchers.Default) {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val assets = loadLoadedAssets(project, width, height)
        val binsBuf = FloatArray(64)
        val waveBuf = FloatArray(64)
        try {
            val fft = sampleFftForFrame(timeline, timeMs, timeMs / 1000f, binsBuf, waveBuf)
            drawFullFrame(canvas, project, width, height, timeMs, timeMs / 1000f, fft, assets)
        } finally {
            assets.recycle()
        }
        bmp
    }

    private fun sampleFftForFrame(
        timeline: SpectrumTimeline?,
        timeMs: Long,
        timeSec: Float,
        binsBuf: FloatArray,
        waveBuf: FloatArray,
    ): FftSnapshot {
        if (timeline != null) {
            return timeline.sampleAt(timeMs, binsBuf, waveBuf)
        }
        var subSum = 0f; var bassSum = 0f; var midSum = 0f; var highSum = 0f
        for (i in 0 until 64) {
            val v = (abs(sin(timeSec * 3.8f + i * 0.23f)) * 0.55f +
                abs(cos(timeSec * 1.9f - i * 0.14f)) * 0.35f + 0.10f).coerceIn(0.06f, 1f)
            binsBuf[i] = v
            waveBuf[i] = sin(timeSec * 12f + i * 0.35f) * v * 0.7f
            when {
                i < 6 -> subSum += v
                i < 18 -> bassSum += v
                i < 44 -> midSum += v
                else -> highSum += v
            }
        }
        val beatPulse = abs(sin(timeSec * 2f * PI.toFloat() * (108f / 60f))).coerceIn(0.1f, 1f)
        return FftSnapshot(
            bins = binsBuf,
            waveform = waveBuf,
            sub = (subSum / 6f).coerceIn(0f, 1f),
            bass = (bassSum / 12f).coerceIn(0f, 1f),
            mid = (midSum / 26f).coerceIn(0f, 1f),
            high = (highSum / 20f).coerceIn(0f, 1f),
            beatPulse = beatPulse,
        )
    }

    private data class LoadedAssets(
        val bgBitmap: Bitmap?,
        val coverBitmap: Bitmap?,
        val particles: List<FloatArray>,
        val interTypeface: Typeface,
        val spaceGroteskTypeface: Typeface,
        val playfairTypeface: Typeface,
        val jetbrainsMonoTypeface: Typeface,
    ) {
        fun typefaceFor(choice: LyricFontChoice): Typeface = when (choice) {
            LyricFontChoice.INTER -> interTypeface
            LyricFontChoice.SPACE_GROTESK -> spaceGroteskTypeface
            LyricFontChoice.PLAYFAIR -> playfairTypeface
            LyricFontChoice.JETBRAINS_MONO -> jetbrainsMonoTypeface
        }

        fun recycle() {
            bgBitmap?.recycle()
            coverBitmap?.recycle()
        }
    }

    private fun loadLoadedAssets(project: SonoraProject, width: Int, height: Int): LoadedAssets {
        val rawBg = if (!project.media.backgroundHidden) {
            loadBitmapFromProjectSource(
                customUri = project.media.customBackgroundUri,
                assetId = project.media.backgroundAssetId,
                targetW = width,
                targetH = height,
                centerCrop = true,
            )
        } else null

        val bgBmp = if (rawBg != null && project.media.backgroundBlur > 0.04f) {
            applySoftBlur(rawBg, project.media.backgroundBlur)
        } else rawBg

        val coverSize = (min(width, height) * 0.30f * project.media.coverScale).toInt().coerceAtLeast(64)
        val coverBmp = loadBitmapFromProjectSource(
            customUri = project.media.customCoverUri,
            assetId = project.media.coverAssetId,
            targetW = coverSize,
            targetH = coverSize,
            centerCrop = true,
        )

        val rng = Random(42)
        val seeds = List(72) {
            floatArrayOf(
                rng.nextFloat(), // x
                rng.nextFloat(), // y
                0.25f + rng.nextFloat() * 0.95f, // speed
                1.5f + rng.nextFloat() * 5.2f, // size
                0.20f + rng.nextFloat() * 0.65f, // alpha
                rng.nextFloat() * 6.28f, // phase
            )
        }

        val inter = runCatching { ResourcesCompat.getFont(context, R.font.inter) }.getOrNull() ?: Typeface.SANS_SERIF
        val space = runCatching { ResourcesCompat.getFont(context, R.font.space_grotesk) }.getOrNull() ?: Typeface.SANS_SERIF
        val playfair = runCatching { ResourcesCompat.getFont(context, R.font.playfair_display) }.getOrNull() ?: Typeface.SERIF
        val mono = runCatching { ResourcesCompat.getFont(context, R.font.jetbrains_mono) }.getOrNull() ?: Typeface.MONOSPACE

        return LoadedAssets(bgBmp, coverBmp, seeds, inter, space, playfair, mono)
    }

    /** Fast multi-pass downscale/upscale blur that matches Compose Modifier.blur without RenderScript. */
    private fun applySoftBlur(src: Bitmap, blurAmount: Float): Bitmap {
        val w = src.width
        val h = src.height
        val factor = (1f / (1f + blurAmount.coerceIn(0f, 1f) * 16f)).coerceIn(0.055f, 0.85f)
        val smallW = (w * factor).toInt().coerceAtLeast(16)
        val smallH = (h * factor).toInt().coerceAtLeast(16)
        val midW = ((w + smallW) / 2).coerceAtLeast(smallW)
        val midH = ((h + smallH) / 2).coerceAtLeast(smallH)

        val pass1 = Bitmap.createScaledBitmap(src, midW, midH, true)
        val pass2 = Bitmap.createScaledBitmap(pass1, smallW, smallH, true)
        if (pass1 != src && pass1 != pass2) pass1.recycle()
        val out = Bitmap.createScaledBitmap(pass2, w, h, true)
        if (pass2 != out) pass2.recycle()
        if (src != out) src.recycle()
        return out
    }

    private fun loadBitmapFromProjectSource(
        customUri: String?,
        assetId: String,
        targetW: Int,
        targetH: Int,
        centerCrop: Boolean,
    ): Bitmap? {
        val raw: Bitmap? = if (!customUri.isNullOrBlank()) {
            runCatching {
                val uri = Uri.parse(customUri)
                if (uri.scheme == "file") {
                    BitmapFactory.decodeFile(uri.path)
                } else {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                }
            }.getOrNull()
        } else {
            val res = AssetMapper.drawableResFor(assetId)
            if (res != 0) runCatching { BitmapFactory.decodeResource(context.resources, res) }.getOrNull() else null
        }

        raw ?: return null
        if (!centerCrop) return raw

        val srcRatio = raw.width.toFloat() / raw.height.coerceAtLeast(1)
        val dstRatio = targetW.toFloat() / targetH.coerceAtLeast(1)
        val srcRect = if (srcRatio > dstRatio) {
            val cropW = (raw.height * dstRatio).toInt()
            val x = (raw.width - cropW) / 2
            Rect(x, 0, x + cropW, raw.height)
        } else {
            val cropH = (raw.width / dstRatio).toInt()
            val y = (raw.height - cropH) / 2
            Rect(0, y, raw.width, y + cropH)
        }
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(raw, srcRect, Rect(0, 0, targetW, targetH), Paint(Paint.FILTER_BITMAP_FLAG))
        if (out != raw) raw.recycle()
        return out
    }

    private fun lerpArgb(c1: Int, c2: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val a = (Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * k).toInt().coerceIn(0, 255)
        val r = (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * k).toInt().coerceIn(0, 255)
        val g = (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * k).toInt().coerceIn(0, 255)
        val b = (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * k).toInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }

    private fun drawFullFrame(
        canvas: Canvas,
        project: SonoraProject,
        w: Int,
        h: Int,
        timeMs: Long,
        timeSec: Float,
        fft: FftSnapshot,
        assets: LoadedAssets,
    ) {
        val fw = w.toFloat()
        val fh = h.toFloat()
        val cx = fw * 0.5f
        val cy = fh * 0.5f
        val uiScale = min(fw, fh) / 360f

        fun modValue(target: ModTarget): Float = project.modulations
            .filter { it.target == target }
            .sumOf { (fft.energyFor(it.band) * it.amount).toDouble() }
            .toFloat()

        val beatZoomScale = (1f + (project.fx.beatZoom * 0.08f * fft.sub) + modValue(ModTarget.BG_SCALE) * 0.07f +
            (if (project.fx.kenBurnsEnabled) sin(timeSec * 0.22f) * 0.025f else 0f)).coerceAtLeast(1.04f)
        val shakePower = project.fx.cameraShake * 8f + abs(modValue(ModTarget.SHAKE)) * 14f
        val shakeX = if (shakePower > 0.2f) sin(timeSec * 37f) * fft.beatPulse * shakePower * uiScale else 0f
        val shakeY = if (shakePower > 0.2f) cos(timeSec * 41f) * fft.beatPulse * shakePower * uiScale else 0f
        val bloomBoost = modValue(ModTarget.BLOOM).coerceIn(0f, 0.7f) + project.fx.bloom * 0.5f
        val specModScale = modValue(ModTarget.SPECTRUM_SCALE) * 0.22f
        val albumPulse = 1f + modValue(ModTarget.ALBUM_PULSE) * 0.08f + fft.bass * 0.04f

        canvas.save()
        canvas.translate(shakeX, shakeY)

        // 1. Background (with Beat Zoom & Ken Burns scaling)
        canvas.drawColor(Color.rgb(9, 10, 12))
        if (assets.bgBitmap != null && !project.media.backgroundHidden) {
            canvas.save()
            canvas.scale(beatZoomScale, beatZoomScale, cx, cy)
            canvas.drawBitmap(assets.bgBitmap, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
            canvas.restore()
            val dimAlpha = (project.media.backgroundDim.coerceIn(0f, 0.85f) * 255).toInt().coerceIn(0, 225)
            canvas.drawColor(Color.argb(dimAlpha, 9, 10, 12))
        } else if (!project.media.backgroundHidden) {
            val p = Paint().apply {
                shader = RadialGradient(cx, cy, maxOf(fw, fh) * 0.65f, Color.rgb(27, 25, 48), Color.rgb(9, 10, 12), Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, fw, fh, p)
        }

        // LUT & Temperature Tint Overlays
        if (project.fx.lutPreset != LutPreset.NONE) {
            canvas.drawColor(project.fx.lutPreset.tintHex.toInt())
        }
        when {
            project.fx.temperature > 0.05f ->
                canvas.drawColor(Color.argb((project.fx.temperature * 0.16f * 255).toInt().coerceIn(0, 80), 255, 169, 77))
            project.fx.temperature < -0.05f ->
                canvas.drawColor(Color.argb((-project.fx.temperature * 0.16f * 255).toInt().coerceIn(0, 80), 77, 171, 247))
        }

        // Dual Ambient Radial Glow matching LiveStudioCanvas
        if (project.media.ambientGlowEnabled) {
            val first = project.spectrumLayers.firstOrNull()
            val c1 = first?.startColorHex?.toInt() ?: 0xFF7C5CFF.toInt()
            val c2 = first?.endColorHex?.toInt() ?: 0xFF00E5C3.toInt()
            val pulseR = min(fw, fh) * (0.42f + fft.bass * 0.14f)
            val glowAlpha1 = (0.22f * bloomBoost.coerceAtMost(1f) * 255).toInt().coerceIn(0, 120)
            val glowAlpha2 = (0.14f * bloomBoost.coerceAtMost(1f) * 255).toInt().coerceIn(0, 90)
            val gPaint1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    cx, cy, pulseR,
                    Color.argb(glowAlpha1, Color.red(c1), Color.green(c1), Color.blue(c1)),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawCircle(cx, cy, pulseR, gPaint1)
            val gPaint2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    fw * 0.65f, fh * 0.45f, pulseR * 0.8f,
                    Color.argb(glowAlpha2, Color.red(c2), Color.green(c2), Color.blue(c2)),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawCircle(fw * 0.65f, fh * 0.45f, pulseR * 0.8f, gPaint2)
        }

        // 2. All Visible Spectrum Layers (Full 12-engine parity via ExportSpectrumDrawers.kt)
        project.spectrumLayers.filter { it.visible }.forEach { layer ->
            drawExportSpectrumLayerParity(canvas, layer, fw, fh, fft, timeSec, bloomBoost, specModScale)
        }

        // 3. Atmosphere Particles (All 7 types matching LiveStudioCanvas)
        if (project.fx.particleType != ParticleType.NONE && project.fx.particleDensity > 0.02f) {
            val active = (assets.particles.size * project.fx.particleDensity.coerceIn(0f, 1f)).toInt().coerceAtLeast(4)
            val pSpeed = project.fx.particleSpeed * (1f + abs(modValue(ModTarget.PARTICLE_SPEED)) * 0.8f)
            val t = timeSec * (0.4f + pSpeed * 1.4f)
            val pPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            for (i in 0 until active) {
                val s = assets.particles[i]
                when (project.fx.particleType) {
                    ParticleType.RAIN -> {
                        val px = ((s[0] + t * project.fx.particleWind * 0.35f) % 1f + 1f) % 1f * fw
                        val py = ((s[1] + t * s[2] * 0.85f) % 1f) * fh
                        pPaint.color = Color.argb((s[4] * 0.48f * 255).toInt().coerceIn(0, 255), 165, 216, 255)
                        pPaint.strokeWidth = 1.4f * uiScale
                        pPaint.strokeCap = Paint.Cap.ROUND
                        canvas.drawLine(px, py, px + project.fx.particleWind * 14f * uiScale, py + (14f + s[3] * 3.5f) * uiScale, pPaint)
                    }
                    ParticleType.SNOW -> {
                        val px = ((s[0] + sin(t * 0.7f + s[5]) * 0.04f + t * project.fx.particleWind * 0.1f) % 1f + 1f) % 1f * fw
                        val py = ((s[1] + t * s[2] * 0.22f) % 1f) * fh
                        pPaint.color = Color.argb((s[4] * 0.65f * 255).toInt().coerceIn(0, 255), 255, 255, 255)
                        canvas.drawCircle(px, py, s[3] * 0.9f * uiScale, pPaint)
                    }
                    ParticleType.EMBERS -> {
                        val px = ((s[0] + sin(t * 1.4f + s[5]) * 0.03f) % 1f + 1f) % 1f * fw
                        val py = (((1f - s[1]) - t * s[2] * 0.35f) % 1f + 1f) % 1f * fh
                        val emA = (s[4] * (0.7f + fft.high * 0.3f) * 255).toInt().coerceIn(0, 255)
                        pPaint.color = Color.argb(emA, 255, 136, 51)
                        canvas.drawCircle(px, py, s[3] * 0.9f * uiScale, pPaint)
                    }
                    ParticleType.BOKEH -> {
                        val px = ((s[0] + sin(t * 0.2f + s[5]) * 0.05f) % 1f + 1f) % 1f * fw
                        val py = ((s[1] + cos(t * 0.16f + s[5]) * 0.05f) % 1f + 1f) % 1f * fh
                        val isViolet = i % 2 == 0
                        pPaint.color = Color.argb((s[4] * 0.18f * 255).toInt().coerceIn(0, 120), if (isViolet) 124 else 0, if (isViolet) 92 else 229, if (isViolet) 255 else 195)
                        canvas.drawCircle(px, py, s[3] * 4.2f * uiScale, pPaint)
                    }
                    ParticleType.PETALS -> {
                        val px = ((s[0] + sin(t * 0.9f + s[5]) * 0.06f + t * project.fx.particleWind * 0.15f) % 1f + 1f) % 1f * fw
                        val py = ((s[1] + t * s[2] * 0.28f) % 1f) * fh
                        pPaint.color = Color.argb((s[4] * 0.65f * 255).toInt().coerceIn(0, 255), 255, 157, 184)
                        val pw = s[3] * 2.2f * uiScale
                        val ph = s[3] * 1.2f * uiScale
                        canvas.drawRoundRect(RectF(px, py, px + pw, py + ph), 4f * uiScale, 4f * uiScale, pPaint)
                    }
                    ParticleType.SMOKE -> {
                        val px = ((s[0] + sin(t * 0.3f + s[5]) * 0.06f) % 1f + 1f) % 1f * fw
                        val py = (((1f - s[1]) - t * s[2] * 0.12f) % 1f + 1f) % 1f * fh
                        pPaint.color = Color.argb((s[4] * 0.07f * 255).toInt().coerceIn(0, 60), 255, 255, 255)
                        canvas.drawCircle(px, py, s[3] * 9f * uiScale, pPaint)
                    }
                    ParticleType.DUST -> {
                        val px = ((s[0] + sin(t * 0.45f + s[5]) * 0.04f) % 1f + 1f) % 1f * fw
                        val py = ((s[1] + cos(t * 0.35f + s[5]) * 0.04f) % 1f + 1f) % 1f * fh
                        pPaint.color = Color.argb((s[4] * 0.55f * 255).toInt().coerceIn(0, 255), 255, 255, 255)
                        canvas.drawCircle(px, py, s[3] * 0.55f * uiScale, pPaint)
                    }
                    ParticleType.NONE -> Unit
                }
            }
        }

        // 4. Cover Art / Vinyl / Cassette at stored offsets (with albumPulse)
        val coverCenterX = cx + project.media.coverOffsetX * fw
        val coverCenterY = cy + project.media.coverOffsetY * fh
        val coverSize = min(fw, fh) * 0.30f * project.media.coverScale

        when (project.widgets.turntableStyle) {
            TurntableStyle.VINYL -> {
                val vx = cx + project.widgets.turntableOffsetX * fw
                val vy = cy + project.widgets.turntableOffsetY * fh
                val vr = coverSize * 1.18f * 0.46f * albumPulse
                canvas.drawCircle(vx, vy, vr, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(10, 11, 14) })
                val grooveP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 1.2f * uiScale
                }
                for (g in 1..6) {
                    grooveP.color = Color.argb(if (g % 2 == 0) 22 else 10, 255, 255, 255)
                    canvas.drawCircle(vx, vy, vr * (0.48f + g * 0.075f), grooveP)
                }
                // Rotating glossy sheen arc
                canvas.save()
                canvas.rotate((timeSec * 36f) % 360f, vx, vy)
                val sheenP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = vr * 0.22f
                    color = Color.argb(36, 255, 255, 255)
                }
                canvas.drawArc(RectF(vx - vr * 0.82f, vy - vr * 0.82f, vx + vr * 0.82f, vy + vr * 0.82f), -20f, 45f, false, sheenP)
                canvas.restore()
                assets.coverBitmap?.let { bmp ->
                    val labelR = vr * 0.45f
                    val clipPath = Path().apply { addCircle(vx, vy, labelR, Path.Direction.CW) }
                    canvas.save()
                    canvas.clipPath(clipPath)
                    canvas.rotate((timeSec * 42f) % 360f, vx, vy)
                    canvas.drawBitmap(bmp, null, RectF(vx - labelR, vy - labelR, vx + labelR, vy + labelR), Paint(Paint.FILTER_BITMAP_FLAG))
                    canvas.restore()
                    canvas.drawCircle(
                        vx, vy, labelR,
                        Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            style = Paint.Style.STROKE; strokeWidth = 2f * uiScale; color = Color.argb(52, 255, 255, 255)
                        },
                    )
                }
                // Center spindle hole
                canvas.drawCircle(vx, vy, 4f * uiScale, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(9, 10, 12) })
                canvas.drawCircle(
                    vx, vy, 4f * uiScale,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE; strokeWidth = 1f * uiScale; color = Color.argb(102, 255, 255, 255)
                    },
                )
            }
            TurntableStyle.CASSETTE -> {
                val tx = cx + project.widgets.turntableOffsetX * fw
                val ty = cy + project.widgets.turntableOffsetY * fh
                val cw = 144f * uiScale * albumPulse
                val ch = 92f * uiScale * albumPulse
                val body = RectF(tx - cw * 0.5f, ty - ch * 0.5f, tx + cw * 0.5f, ty + ch * 0.5f)
                canvas.drawRoundRect(body, 10f * uiScale, 10f * uiScale, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(216, 21, 24, 31) })
                canvas.drawRoundRect(
                    body, 10f * uiScale, 10f * uiScale,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE; strokeWidth = 1f * uiScale; color = Color.argb(46, 255, 255, 255)
                    },
                )
                val labelP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    typeface = assets.jetbrainsMonoTypeface
                    textAlign = Paint.Align.CENTER
                    textSize = 8f * uiScale
                }
                canvas.drawText(project.widgets.trackTitle.uppercase().take(20), tx, body.top + 18f * uiScale, labelP)
                val win = RectF(body.left + 10f * uiScale, body.top + 28f * uiScale, body.right - 10f * uiScale, body.bottom - 24f * uiScale)
                canvas.drawRoundRect(win, 6f * uiScale, 6f * uiScale, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(10, 11, 14) })
                val spokeP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; strokeWidth = 1.8f * uiScale; color = Color.argb(153, 255, 255, 255)
                }
                val reelR = 11.5f * uiScale
                listOf(win.left + win.width() * 0.30f, win.left + win.width() * 0.70f).forEach { rx ->
                    val ry = win.centerY()
                    canvas.save()
                    canvas.rotate((timeSec * 90f) % 360f, rx, ry)
                    canvas.drawCircle(rx, ry, reelR, spokeP)
                    for (k in 0 until 6) {
                        val a = k * PI.toFloat() / 3f
                        canvas.drawLine(rx + cos(a) * reelR * 0.4f, ry + sin(a) * reelR * 0.4f, rx + cos(a) * reelR, ry + sin(a) * reelR, spokeP)
                    }
                    canvas.restore()
                }
                val slotW = cw * 0.65f
                canvas.drawRoundRect(
                    RectF(tx - slotW * 0.5f, body.bottom - 14f * uiScale, tx + slotW * 0.5f, body.bottom - 8f * uiScale),
                    3f * uiScale, 3f * uiScale,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(30, 255, 255, 255) },
                )
            }
            TurntableStyle.NONE -> if (project.media.showCoverFrame && assets.coverBitmap != null) {
                val s = coverSize * albumPulse
                val left = coverCenterX - s * 0.5f
                val top = coverCenterY - s * 0.5f
                val rect = RectF(left, top, left + s, top + s)
                val corner = (project.media.coverCornerRadius * uiScale).coerceAtLeast(4f)
                val clipPath = Path().apply { addRoundRect(rect, corner, corner, Path.Direction.CW) }
                canvas.save()
                canvas.clipPath(clipPath)
                val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    alpha = (project.media.coverOpacity * 255).toInt().coerceIn(0, 255)
                }
                canvas.drawBitmap(assets.coverBitmap, null, rect, bmpPaint)
                canvas.restore()
                canvas.drawRoundRect(
                    rect, corner, corner,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE; strokeWidth = 1.2f * uiScale; color = Color.argb(56, 255, 255, 255)
                    },
                )
            }
        }

        // 5. Track Info Card at stored offsets (matching Space Grotesk + Inter)
        if (project.widgets.showTrackCard) {
            val tx = cx + project.widgets.trackCardOffsetX * fw
            val ty = cy + project.widgets.trackCardOffsetY * fh
            val titleSize = (if (project.aspectRatio == AspectRatioPreset.RATIO_9_16) 15f else 13f) * uiScale
            val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                typeface = Typeface.create(assets.spaceGroteskTypeface, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
                textSize = titleSize
                letterSpacing = 0.14f
                setShadowLayer(8f * uiScale, 0f, 2f * uiScale, Color.argb(180, 0, 0, 0))
            }
            val artistPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(186, 194, 208)
                typeface = assets.interTypeface
                textAlign = Paint.Align.CENTER
                textSize = 10f * uiScale
                letterSpacing = 0.08f
                setShadowLayer(6f * uiScale, 0f, 2f * uiScale, Color.argb(160, 0, 0, 0))
            }
            canvas.drawText(project.widgets.trackTitle.uppercase(), tx, ty, titlePaint)
            canvas.drawText(project.widgets.artistName, tx, ty + 14f * uiScale, artistPaint)
        }

        // 6. Synced Lyrics with exact Font, Karaoke, Typewriter, Fade, Slide, Letter Spacing, Pill & Shadow
        if (project.lyrics.enabled && project.lyrics.lines.isNotEmpty()) {
            val lines = project.lyrics.lines
            val activeIdx = lines.indexOfLast { it.timestampMs <= timeMs }.coerceAtLeast(0)
            val current = lines[activeIdx]
            val nextTime = lines.getOrNull(activeIdx + 1)?.timestampMs ?: project.audio.durationMs
            val lineDur = (nextTime - current.timestampMs).coerceAtLeast(600L)
            val lineProgress = ((timeMs - current.timestampMs).toFloat() / lineDur).coerceIn(0f, 1f)

            val displayText = when (project.lyrics.animation) {
                LyricAnimationStyle.TYPEWRITER -> {
                    val count = (current.text.length * (lineProgress * 1.4f).coerceIn(0f, 1f)).toInt().coerceAtLeast(1)
                    current.text.take(count)
                }
                else -> current.text
            }

            val animAlpha = when (project.lyrics.animation) {
                LyricAnimationStyle.FADE, LyricAnimationStyle.BLUR_IN ->
                    (lineProgress * 5f).coerceIn(0.15f, 1f) * ((1f - lineProgress) * 5f).coerceIn(0.25f, 1f)
                else -> 1f
            }
            val slideY = if (project.lyrics.animation == LyricAnimationStyle.SLIDE) {
                (1f - (lineProgress * 6f).coerceIn(0f, 1f)) * 12f * uiScale
            } else 0f

            val baseColor = project.lyrics.textColorHex.toInt()
            val textColor = if (project.lyrics.animation == LyricAnimationStyle.KARAOKE && lineProgress > 0.08f) {
                lerpArgb(baseColor, project.lyrics.highlightColorHex.toInt(), (lineProgress * 1.2f).coerceIn(0f, 1f))
            } else baseColor

            val lx = cx + project.lyrics.offsetX * fw
            val ly = cy + project.lyrics.offsetY * fh + slideY
            val fontSizePx = (project.lyrics.fontSizeSp * 0.62f * uiScale).coerceAtLeast(12f)
            val lyricPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(
                    (Color.alpha(textColor) * animAlpha).toInt().coerceIn(0, 255),
                    Color.red(textColor), Color.green(textColor), Color.blue(textColor),
                )
                typeface = Typeface.create(assets.typefaceFor(project.lyrics.font), Typeface.BOLD)
                textAlign = Paint.Align.CENTER
                textSize = fontSizePx
                letterSpacing = (project.lyrics.letterSpacing / 16f).coerceIn(-0.08f, 0.35f)
                if (project.lyrics.dropShadow) {
                    setShadowLayer(8f * uiScale, 0f, 2f * uiScale, Color.argb((215 * animAlpha).toInt(), 0, 0, 0))
                }
            }
            val maxTextW = fw * 0.84f
            val wrappedLines = wrapTextToTwoLines(displayText, lyricPaint, maxTextW)
            val lineHeight = fontSizePx * 1.24f
            val blockTop = ly - (wrappedLines.size - 1) * lineHeight * 0.5f
            if (project.lyrics.showPillBackground) {
                val widest = wrappedLines.maxOfOrNull { lyricPaint.measureText(it) } ?: 0f
                val padX = 12f * uiScale
                val padY = 6f * uiScale
                val top = blockTop - fontSizePx - padY * 0.35f
                val bot = blockTop + (wrappedLines.size - 1) * lineHeight + padY * 1.4f
                canvas.drawRoundRect(
                    RectF(lx - widest * 0.5f - padX, top, lx + widest * 0.5f + padX, bot),
                    10f * uiScale, 10f * uiScale,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb((142 * animAlpha).toInt(), 0, 0, 0) },
                )
            }
            wrappedLines.forEachIndexed { i, ln ->
                canvas.drawText(ln, lx, blockTop + i * lineHeight, lyricPaint)
            }
        }

        // 7. Progress Bar (Circular Arc / Pill / Thin Line) & Timer (with remaining toggle)
        val dur = project.audio.durationMs.coerceAtLeast(1000L)
        val prog = (timeMs.toFloat() / dur).coerceIn(0f, 1f)
        val barCol = project.spectrumLayers.firstOrNull()?.endColorHex?.toInt() ?: 0xFF00E5C3.toInt()
        if (project.widgets.progressBarStyle == ProgressBarStyle.CIRCULAR_ARC) {
            val arcR = coverSize * 1.48f * 0.5f
            val arcRect = RectF(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
            val bgArcP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 3f * uiScale; strokeCap = Paint.Cap.ROUND; color = Color.argb(36, 255, 255, 255)
            }
            val fgArcP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 3.5f * uiScale; strokeCap = Paint.Cap.ROUND; color = barCol
            }
            canvas.drawArc(arcRect, -90f, 360f, false, bgArcP)
            canvas.drawArc(arcRect, -90f, 360f * prog, false, fgArcP)
        }
        val padH = 18f * uiScale
        val padB = 10f * uiScale
        if (project.widgets.progressBarStyle == ProgressBarStyle.THIN_LINE ||
            project.widgets.progressBarStyle == ProgressBarStyle.PILL
        ) {
            val barW = (fw - padH * 2f).coerceAtLeast(40f)
            val barH = (if (project.widgets.progressBarStyle == ProgressBarStyle.PILL) 4f else 2f) * uiScale
            val barY = fh - padB - (if (project.widgets.showTimer) 16f * uiScale else 0f) - barH
            canvas.drawRoundRect(RectF(padH, barY, padH + barW, barY + barH), barH, barH, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(46, 255, 255, 255) })
            canvas.drawRoundRect(RectF(padH, barY, padH + barW * prog, barY + barH), barH, barH, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = barCol })
        }
        if (project.widgets.showTimer) {
            val tPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = assets.jetbrainsMonoTypeface
                color = Color.argb(204, 240, 243, 248)
                textSize = 9f * uiScale
            }
            val ty = fh - padB
            canvas.drawText(formatTimecode(timeMs), padH, ty, tPaint)
            tPaint.textAlign = Paint.Align.RIGHT
            tPaint.color = Color.argb(216, 160, 169, 184)
            val rightText = if (project.widgets.showRemainingTime) {
                "-${formatTimecode((dur - timeMs).coerceAtLeast(0L))}"
            } else {
                formatTimecode(dur)
            }
            canvas.drawText(rightText, fw - padH, ty, tPaint)
        }

        // 8. Optics FX Overlays (Vignette, VHS Scanlines, Film Grain, Chromatic Aberration)
        if (project.fx.vignette > 0.02f) {
            val vPaint = Paint().apply {
                shader = RadialGradient(
                    cx, cy, maxOf(fw, fh) * 0.68f,
                    Color.TRANSPARENT,
                    Color.argb((project.fx.vignette * 0.82f * 255).toInt().coerceIn(0, 220), 0, 0, 0),
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(0f, 0f, fw, fh, vPaint)
        }
        if (project.fx.vhsScanlines > 0.02f) {
            val sPaint = Paint().apply {
                color = Color.argb((project.fx.vhsScanlines * 0.25f).coerceAtMost(0.32f).let { (it * 255).toInt() }, 0, 0, 0)
                strokeWidth = 1.5f * uiScale
            }
            var y = 0f
            val step = 5f * uiScale
            while (y < fh) {
                canvas.drawLine(0f, y, fw, y, sPaint)
                y += step
            }
        }
        if (project.fx.filmGrain > 0.03f) {
            val dots = (project.fx.filmGrain * 180).toInt()
            val rng = Random((timeSec * 12f).toInt())
            val gPaint = Paint().apply {
                color = Color.argb((project.fx.filmGrain * 0.14f * 255).toInt().coerceIn(4, 65), 255, 255, 255)
            }
            for (i in 0 until dots) {
                canvas.drawCircle(rng.nextFloat() * fw, rng.nextFloat() * fh, 1.1f * uiScale, gPaint)
            }
        }
        if (project.fx.chromaticAberration > 0.08f) {
            val off = project.fx.chromaticAberration * 5f * (0.4f + fft.beatPulse * 0.8f) * uiScale
            val cPaint = Paint().apply {
                style = Paint.Style.STROKE
                strokeWidth = 4f * uiScale
            }
            val ca = (0.06f * project.fx.chromaticAberration * 255).toInt().coerceIn(6, 50)
            cPaint.color = Color.argb(ca, 255, 77, 106)
            canvas.drawRect(-off, 0f, fw - off, fh, cPaint)
            cPaint.color = Color.argb(ca, 0, 229, 195)
            canvas.drawRect(off, 0f, fw + off, fh, cPaint)
        }

        canvas.restore()
    }

    private fun wrapTextToTwoLines(text: String, paint: Paint, maxWidth: Float): List<String> {
        if (paint.measureText(text) <= maxWidth || !text.contains(' ')) return listOf(text)
        val words = text.split(' ')
        var bestSplit = words.size / 2
        var bestDiff = Float.MAX_VALUE
        for (i in 1 until words.size) {
            val w1 = paint.measureText(words.subList(0, i).joinToString(" "))
            val w2 = paint.measureText(words.subList(i, words.size).joinToString(" "))
            val diff = abs(w1 - w2)
            if (diff < bestDiff) {
                bestDiff = diff
                bestSplit = i
            }
        }
        return listOf(
            words.subList(0, bestSplit).joinToString(" "),
            words.subList(bestSplit, words.size).joinToString(" "),
        )
    }

    private suspend fun encodeVideoWithAudioMp4(
        project: SonoraProject,
        ratio: AspectRatioPreset,
        width: Int,
        height: Int,
        config: ExportConfig,
        timeline: SpectrumTimeline?,
        outputFile: File,
        onFrameProgress: (Float, Float, Float, Int) -> Unit,
    ) {
        val fps = config.fps.coerceIn(24, 30)
        val maxTrackSec = (project.audio.durationMs / 1000L).toInt().coerceAtLeast(5)
        val totalSec = config.previewDurationSec.coerceIn(5, maxTrackSec)
        val totalFrames = totalSec * fps

        var encW = width
        var encH = height
        val videoMime = config.codec.mimeType
        var videoEncoder = createVideoByteBufferEncoder(videoMime, encW, encH, fps, config.bitrateMbps)
            ?: createVideoByteBufferEncoder("video/avc", encW, encH, fps, config.bitrateMbps.coerceAtMost(10))
        if (videoEncoder == null && min(encW, encH) > 720) {
            // Safe hardware fallback to 720p preserving exact aspect ratio
            val (fbW, fbH) = computeDimensions(ratio, 720)
            encW = fbW
            encH = fbH
            videoEncoder = createVideoByteBufferEncoder("video/avc", encW, encH, fps, config.bitrateMbps.coerceAtMost(8))
        }
        val activeEncoder = videoEncoder ?: error("No compatible H.264/HEVC encoder found on device")

        val videoInfo = MediaCodec.BufferInfo()
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var videoTrackIdx = -1
        var audioTrackIdx = -1
        var muxerStarted = false

        // Pre-prepare real audio track file (.m4a) so muxing is deterministic and race-free!
        val audioTempFile = File(context.cacheDir, "tmp_aud_${System.currentTimeMillis()}.m4a")
        val hasAudio = runCatching {
            prepareAudioTrackFile(project, totalSec, audioTempFile)
            audioTempFile.exists() && audioTempFile.length() > 128L
        }.getOrDefault(false)

        val audioExtractor = if (hasAudio) {
            runCatching {
                MediaExtractor().apply { setDataSource(audioTempFile.absolutePath) }
            }.getOrNull()
        } else null
        var audioSourceTrack = -1
        var audioFormat: MediaFormat? = null
        if (audioExtractor != null) {
            for (t in 0 until audioExtractor.trackCount) {
                val f = audioExtractor.getTrackFormat(t)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    audioSourceTrack = t
                    audioFormat = f
                    audioExtractor.selectTrack(t)
                    break
                }
            }
        }

        val assets = loadLoadedAssets(project, encW, encH)
        val bmp = Bitmap.createBitmap(encW, encH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pixels = IntArray(encW * encH)
        val yuvBuffer = ByteArray(encW * encH * 3 / 2)
        val binsBuf = FloatArray(64)
        val waveBuf = FloatArray(64)
        val startWall = System.currentTimeMillis()
        val pendingVideoSamples = mutableListOf<Pair<ByteBuffer, MediaCodec.BufferInfo>>()

        try {
            val isSemiPlanar = isEncoderSemiPlanar(activeEncoder)
            for (frame in 0 until totalFrames) {
                coroutineContext.ensureActive()
                val timeMs = (frame * 1000L) / fps
                val timeSec = frame.toFloat() / fps.toFloat()

                val fft = sampleFftForFrame(timeline, timeMs, timeSec, binsBuf, waveBuf)
                drawFullFrame(canvas, project, encW, encH, timeMs, timeSec, fft, assets)
                bmp.getPixels(pixels, 0, encW, 0, 0, encW, encH)
                rgbToYuv420(pixels, encW, encH, yuvBuffer, semiPlanar = isSemiPlanar)

                val inIdx = activeEncoder.dequeueInputBuffer(15_000L)
                if (inIdx >= 0) {
                    val inBuf = activeEncoder.getInputBuffer(inIdx)
                    inBuf?.clear()
                    inBuf?.put(yuvBuffer, 0, min(yuvBuffer.size, inBuf.capacity()))
                    val ptsUs = frame * 1_000_000L / fps
                    activeEncoder.queueInputBuffer(inIdx, 0, yuvBuffer.size, ptsUs, 0)
                }

                drainVideoToMuxer(
                    encoder = activeEncoder,
                    bufferInfo = videoInfo,
                    endOfStream = false,
                    onFormatReady = { vf ->
                        if (!muxerStarted) {
                            videoTrackIdx = muxer.addTrack(vf)
                            if (audioFormat != null) {
                                audioTrackIdx = muxer.addTrack(audioFormat)
                            }
                            muxer.start()
                            muxerStarted = true
                            pendingVideoSamples.forEach { (b, info) ->
                                muxer.writeSampleData(videoTrackIdx, b, info)
                            }
                            pendingVideoSamples.clear()
                        }
                    },
                    onSample = { buf, info ->
                        if (muxerStarted && videoTrackIdx >= 0) {
                            muxer.writeSampleData(videoTrackIdx, buf, info)
                        } else {
                            val copy = ByteBuffer.allocateDirect(info.size)
                            copy.put(buf)
                            copy.flip()
                            val infoCopy = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
                            pendingVideoSamples.add(copy to infoCopy)
                        }
                    },
                )

                if (frame % 3 == 0 || frame == totalFrames - 1) {
                    val elapsed = ((System.currentTimeMillis() - startWall) / 1000f).coerceAtLeast(0.1f)
                    val curFps = (frame + 1) / elapsed
                    val eta = ((totalFrames - frame - 1) / curFps.coerceAtLeast(0.5f)).toInt()
                    onFrameProgress((frame + 1f) / totalFrames.toFloat() * 0.92f, curFps, curFps / fps, eta)
                }
            }

            // Signal EOS
            val eosIn = activeEncoder.dequeueInputBuffer(15_000L)
            if (eosIn >= 0) {
                activeEncoder.queueInputBuffer(eosIn, 0, 0, totalFrames * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drainVideoToMuxer(
                encoder = activeEncoder,
                bufferInfo = videoInfo,
                endOfStream = true,
                onFormatReady = { vf ->
                    if (!muxerStarted) {
                        videoTrackIdx = muxer.addTrack(vf)
                        if (audioFormat != null) audioTrackIdx = muxer.addTrack(audioFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                },
                onSample = { buf, info ->
                    if (muxerStarted && videoTrackIdx >= 0) {
                        muxer.writeSampleData(videoTrackIdx, buf, info)
                    }
                },
            )

            // Mux real audio track samples alongside video!
            if (muxerStarted && audioTrackIdx >= 0 && audioExtractor != null && audioSourceTrack >= 0) {
                val maxAudioUs = totalSec * 1_000_000L
                val buf = ByteBuffer.allocateDirect(64 * 1024)
                val info = MediaCodec.BufferInfo()
                while (true) {
                    val sz = audioExtractor.readSampleData(buf, 0)
                    if (sz < 0) break
                    val pts = audioExtractor.sampleTime
                    if (pts > maxAudioUs) break
                    info.set(0, sz, pts.coerceAtLeast(0L), audioExtractor.sampleFlags)
                    muxer.writeSampleData(audioTrackIdx, buf, info)
                    audioExtractor.advance()
                }
            }
            onFrameProgress(1f, fps.toFloat(), 1f, 0)
        } finally {
            assets.recycle()
            bmp.recycle()
            audioExtractor?.release()
            audioTempFile.delete()
            runCatching { activeEncoder.stop() }
            runCatching { activeEncoder.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun createVideoByteBufferEncoder(mime: String, width: Int, height: Int, fps: Int, bitrateMbps: Int): MediaCodec? {
        return runCatching {
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateMbps.coerceIn(2, 16) * 1_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            MediaCodec.createEncoderByType(mime).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        }.getOrNull()
    }

    private fun isEncoderSemiPlanar(encoder: MediaCodec): Boolean {
        val caps = runCatching {
            encoder.codecInfo.getCapabilitiesForType(encoder.outputFormat.getString(MediaFormat.KEY_MIME) ?: "video/avc")
        }.getOrNull()
        val formats = caps?.colorFormats ?: return true
        return formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
    }

    private fun drainVideoToMuxer(
        encoder: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        endOfStream: Boolean,
        onFormatReady: (MediaFormat) -> Unit,
        onSample: (ByteBuffer, MediaCodec.BufferInfo) -> Unit,
    ) {
        var attempts = 0
        while (attempts < 80) {
            val status = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 1_500L)
            when {
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    attempts++
                }
                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onFormatReady(encoder.outputFormat)
                }
                status >= 0 -> {
                    val outBuf = encoder.getOutputBuffer(status)
                    if (outBuf != null && bufferInfo.size > 0 && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        onSample(outBuf, bufferInfo)
                    }
                    encoder.releaseOutputBuffer(status, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                else -> break
            }
        }
    }

    /** Exports real AAC audio track into an M4A container (used standalone OR muxed into MP4). */
    private suspend fun exportAudioOnlyM4a(
        project: SonoraProject,
        config: ExportConfig,
        outputFile: File,
        onProgress: (Float) -> Unit,
    ) = withContext(Dispatchers.Default) {
        val fullSec = (project.audio.durationMs / 1000L).toInt().coerceAtLeast(1)
        val durationSec = config.previewDurationSec.coerceIn(1, fullSec)
        onProgress(0.2f)
        prepareAudioTrackFile(project, durationSec, outputFile)
        onProgress(1f)
    }

    private fun prepareAudioTrackFile(project: SonoraProject, durationSec: Int, outputFile: File) {
        val uriStr = project.audio.audioUri
        if (!uriStr.isNullOrBlank()) {
            // 1. Direct lossless remux if source is already AAC/M4A
            val copied = runCatching {
                val extractor = createMediaExtractor(uriStr) ?: return@runCatching false
                try {
                    var aTrack = -1
                    var aFormat: MediaFormat? = null
                    for (i in 0 until extractor.trackCount) {
                        val fmt = extractor.getTrackFormat(i)
                        val m = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                        if (m == "audio/mp4a-latm") {
                            aTrack = i
                            aFormat = fmt
                            break
                        }
                    }
                    if (aTrack >= 0 && aFormat != null) {
                        extractor.selectTrack(aTrack)
                        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        val outTrack = muxer.addTrack(aFormat)
                        muxer.start()
                        val buf = ByteBuffer.allocateDirect(64 * 1024)
                        val info = MediaCodec.BufferInfo()
                        val maxUs = durationSec * 1_000_000L
                        while (true) {
                            val sz = extractor.readSampleData(buf, 0)
                            if (sz < 0) break
                            val pts = extractor.sampleTime
                            if (pts > maxUs) break
                            info.set(0, sz, pts.coerceAtLeast(0L), extractor.sampleFlags)
                            muxer.writeSampleData(outTrack, buf, info)
                            extractor.advance()
                        }
                        muxer.stop()
                        muxer.release()
                        true
                    } else {
                        false
                    }
                } finally {
                    extractor.release()
                }
            }.getOrDefault(false)
            if (copied) return

            // 2. Transcode MP3 / OGG / WAV / FLAC -> AAC M4A so Night Radio & imported audio export cleanly
            val transcoded = runCatching {
                transcodeAudioToAac(uriStr, durationSec, outputFile)
            }.getOrDefault(false)
            if (transcoded) return
        }

        // 3. Fallback: synthesize real ambient studio audio PCM and encode to AAC M4A
        encodeSynthPcmToAac(durationSec, project.audio.ambientNoiseMix, outputFile)
    }

    private fun createMediaExtractor(uriStr: String): MediaExtractor? {
        return runCatching {
            MediaExtractor().apply {
                if (uriStr == DEFAULT_NIGHT_RADIO_URI) {
                    val afd = context.resources.openRawResourceFd(R.raw.night_radio)
                    try {
                        setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    } finally {
                        afd.close()
                    }
                } else {
                    setDataSource(context, Uri.parse(uriStr), null)
                }
            }
        }.getOrNull()
    }

    private fun transcodeAudioToAac(uriStr: String, durationSec: Int, outputFile: File): Boolean {
        val extractor = createMediaExtractor(uriStr) ?: return false
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            var aTrack = -1
            var inFormat: MediaFormat? = null
            var inMime: String? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val m = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (m.startsWith("audio/")) {
                    aTrack = i
                    inFormat = fmt
                    inMime = m
                    break
                }
            }
            if (aTrack < 0 || inFormat == null || inMime == null) return false

            extractor.selectTrack(aTrack)
            val sampleRate = if (inFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 44100
            val channels = if (inFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            } else 2

            decoder = MediaCodec.createDecoderByType(inMime).apply {
                configure(inFormat, null, null, 0)
                start()
            }

            val outFormat = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, if (channels == 2) 192_000 else 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32 * 1024)
            }
            encoder = MediaCodec.createEncoderByType("audio/mp4a-latm").apply {
                configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var outTrack = -1
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val maxUs = durationSec * 1_000_000L

            var extractorDone = false
            var decoderDone = false
            var encoderDone = false
            var pendingPcm = ByteArray(0)
            var pendingOffset = 0
            var encodedSamples = 0L

            while (!encoderDone) {
                if (!extractorDone) {
                    val inIdx = decoder.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        val pts = extractor.sampleTime
                        if (sampleSize < 0 || pts > maxUs) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            extractorDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, pts.coerceAtLeast(0L), 0)
                            extractor.advance()
                        }
                    }
                }

                if (!decoderDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 5_000L)
                    if (outIdx >= 0) {
                        val decBuf = decoder.getOutputBuffer(outIdx)
                        if (decBuf != null && decInfo.size > 0) {
                            decBuf.position(decInfo.offset)
                            decBuf.limit(decInfo.offset + decInfo.size)
                            val chunk = ByteArray(decInfo.size)
                            decBuf.get(chunk)
                            val remaining = pendingPcm.size - pendingOffset
                            val merged = ByteArray(remaining + chunk.size)
                            if (remaining > 0) {
                                System.arraycopy(pendingPcm, pendingOffset, merged, 0, remaining)
                            }
                            System.arraycopy(chunk, 0, merged, remaining, chunk.size)
                            pendingPcm = merged
                            pendingOffset = 0
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            decoderDone = true
                        }
                    }
                }

                // Feed PCM to AAC encoder only when audio data is ready or decoder finished
                val available = pendingPcm.size - pendingOffset
                if (available > 0 || decoderDone) {
                    val encInIdx = encoder.dequeueInputBuffer(5_000L)
                    if (encInIdx >= 0) {
                        val encInBuf = encoder.getInputBuffer(encInIdx)!!
                        encInBuf.clear()
                        val bytesPerSample = 2 * channels
                        val toCopy = min(available, encInBuf.capacity()).let { it - (it % bytesPerSample) }
                        if (toCopy > 0) {
                            val ptsUs = (encodedSamples * 1_000_000L) / sampleRate
                            encInBuf.put(pendingPcm, pendingOffset, toCopy)
                            encoder.queueInputBuffer(encInIdx, 0, toCopy, ptsUs, 0)
                            pendingOffset += toCopy
                            encodedSamples += (toCopy / bytesPerSample)
                        } else if (decoderDone) {
                            val ptsUs = (encodedSamples * 1_000_000L) / sampleRate
                            encoder.queueInputBuffer(encInIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        }
                    }
                }

                // Drain AAC output to muxer
                while (true) {
                    val encOutIdx = encoder.dequeueOutputBuffer(encInfo, 2_000L)
                    when {
                        encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                outTrack = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        encOutIdx >= 0 -> {
                            val encOutBuf = encoder.getOutputBuffer(encOutIdx)
                            if (encOutBuf != null && encInfo.size > 0 && muxerStarted && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)) {
                                encOutBuf.position(encInfo.offset)
                                encOutBuf.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(outTrack, encOutBuf, encInfo)
                            }
                            encoder.releaseOutputBuffer(encOutIdx, false)
                            if (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                encoderDone = true
                                break
                            }
                        }
                        else -> break
                    }
                }
            }
            return muxerStarted && outputFile.exists() && outputFile.length() > 128L
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun encodeSynthPcmToAac(durationSec: Int, noiseMix: Float, outputFile: File) {
        val sampleRate = 44100
        val channels = 1
        val bitrate = 128_000
        val format = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType("audio/mp4a-latm").apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIdx = -1
        var muxerStarted = false
        val info = MediaCodec.BufferInfo()
        val totalSamples = durationSec * sampleRate
        val chunkSamples = 1024
        var samplePos = 0

        val bpm = 92.0
        val beatDur = 60.0 / bpm
        val roots = doubleArrayOf(110.0, 87.31, 130.81, 98.0)

        try {
            var inputDone = false
            while (true) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        val remaining = totalSamples - samplePos
                        if (remaining <= 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, (samplePos * 1_000_000L) / sampleRate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val count = min(chunkSamples, remaining)
                            for (i in 0 until count) {
                                val t = (samplePos + i).toDouble() / sampleRate
                                val barIdx = ((t / (beatDur * 4.0)).toInt()) % 4
                                val root = roots[barIdx]
                                val beatPos = (t % beatDur) / beatDur
                                val kick = sin(2.0 * PI * (48.0 + 70.0 * exp(-beatPos * 18.0)) * t) * exp(-beatPos * 10.0) * 0.52
                                val pad = sin(2.0 * PI * root * t) * 0.18 + sin(2.0 * PI * root * 1.2599 * t) * 0.12 + sin(2.0 * PI * root * 1.4983 * t) * 0.10
                                val crackle = if (noiseMix > 0.01f && Random.nextFloat() < 0.005f) (Random.nextFloat() * 2f - 1f) * noiseMix * 0.25 else 0.0
                                val pcm = ((kick + pad + crackle) * 18000.0).toInt().coerceIn(-32767, 32767).toShort()
                                inBuf.putShort(pcm)
                            }
                            codec.queueInputBuffer(inIdx, 0, count * 2, (samplePos * 1_000_000L) / sampleRate, 0)
                            samplePos += count
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIdx = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && muxerStarted && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            muxer.writeSampleData(trackIdx, outBuf, info)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone -> break
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun rgbToYuv420(argb: IntArray, width: Int, height: Int, out: ByteArray, semiPlanar: Boolean) {
        val frameSize = width * height
        var yIdx = 0
        var uIdx = frameSize
        var vIdx = frameSize + frameSize / 4
        var uvIdx = frameSize
        var idx = 0

        for (j in 0 until height) {
            for (i in 0 until width) {
                val p = argb[idx++]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                out[yIdx++] = y.coerceIn(0, 255).toByte()
                if (j % 2 == 0 && i % 2 == 0) {
                    val u = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
                    val v = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
                    if (semiPlanar) {
                        out[uvIdx++] = u
                        out[uvIdx++] = v
                    } else {
                        out[uIdx++] = u
                        out[vIdx++] = v
                    }
                }
            }
        }
    }

    private fun computeDimensions(ratio: AspectRatioPreset, shortSide: Int): Pair<Int, Int> {
        val w: Int
        val h: Int
        if (ratio.widthRatio >= ratio.heightRatio) {
            h = shortSide
            w = (shortSide * (ratio.widthRatio / ratio.heightRatio)).toInt()
        } else {
            w = shortSide
            h = (shortSide * (ratio.heightRatio / ratio.widthRatio)).toInt()
        }
        return ((w / 16) * 16).coerceAtLeast(320) to ((h / 16) * 16).coerceAtLeast(320)
    }

    private fun publishMedia(sourceFile: File, fileName: String, format: ExportFormat): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val (collection, dirName) = when (format) {
                ExportFormat.VIDEO_MP4 -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MOVIES
                ExportFormat.AUDIO_M4A -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MUSIC
                ExportFormat.IMAGE_PNG, ExportFormat.IMAGE_JPG -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_PICTURES
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, format.mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$dirName/SonoraStudio")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values)
            if (uri != null) {
                runCatching {
                    resolver.openOutputStream(uri)?.use { out ->
                        sourceFile.inputStream().use { inp -> inp.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    sourceFile.delete()
                    return "$dirName/SonoraStudio/$fileName"
                }
            }
        }
        val baseDir = when (format) {
            ExportFormat.VIDEO_MP4 -> Environment.DIRECTORY_MOVIES
            ExportFormat.AUDIO_M4A -> Environment.DIRECTORY_MUSIC
            else -> Environment.DIRECTORY_PICTURES
        }
        val destDir = File(context.getExternalFilesDir(baseDir), "SonoraStudio")
        destDir.mkdirs()
        val dest = File(destDir, fileName)
        sourceFile.copyTo(dest, overwrite = true)
        sourceFile.delete()
        return dest.absolutePath
    }
}
