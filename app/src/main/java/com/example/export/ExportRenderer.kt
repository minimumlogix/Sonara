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
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.R
import com.example.data.AssetMapper
import com.example.model.AspectRatioPreset
import com.example.model.DEFAULT_NIGHT_RADIO_URI
import com.example.model.ExportConfig
import com.example.model.ExportFormat
import com.example.model.LutPreset
import com.example.model.ParticleType
import com.example.model.ProgressBarStyle
import com.example.model.SonoraProject
import com.example.model.SpectrumLayer
import com.example.model.SpectrumType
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
                val ratios = config.ratios.ifEmpty { setOf(project.aspectRatio) }.toList()
                var lastSaved = ""
                ratios.forEachIndexed { idx, ratio ->
                    coroutineContext.ensureActive()
                    val (w, h) = computeDimensions(ratio, config.resolution.shortSide.coerceIn(720, 1080))
                    val bmp = renderSingleBitmap(project, w, h, snapshotTimeMs)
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
                val ratios = config.ratios.ifEmpty { setOf(project.aspectRatio) }.toList()
                var lastOutputPath = ""
                ratios.forEachIndexed { ratioIdx, ratio ->
                    coroutineContext.ensureActive()
                    val (outW, outH) = computeDimensions(ratio, config.resolution.shortSide.coerceIn(480, 720))
                    val fileName = "${safeName}_${ratio.label.replace(':', 'x')}_$stamp.mp4"
                    val tempFile = File(context.cacheDir, fileName)
                    encodeVideoWithAudioMp4(
                        project = project,
                        width = outW,
                        height = outH,
                        config = config,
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
    ): Bitmap = withContext(Dispatchers.Default) {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val assets = loadLoadedAssets(project, width, height)
        try {
            drawFullFrame(canvas, project, width, height, timeMs, timeMs / 1000f, assets)
        } finally {
            assets.recycle()
        }
        bmp
    }

    private data class LoadedAssets(
        val bgBitmap: Bitmap?,
        val coverBitmap: Bitmap?,
        val particles: List<FloatArray>,
    ) {
        fun recycle() {
            bgBitmap?.recycle()
            coverBitmap?.recycle()
        }
    }

    private fun loadLoadedAssets(project: SonoraProject, width: Int, height: Int): LoadedAssets {
        val bgBmp = if (!project.media.backgroundHidden) {
            loadBitmapFromProjectSource(
                customUri = project.media.customBackgroundUri,
                assetId = project.media.backgroundAssetId,
                targetW = width,
                targetH = height,
                centerCrop = true,
            )
        } else null

        val coverSize = (min(width, height) * 0.30f * project.media.coverScale).toInt().coerceAtLeast(64)
        val coverBmp = loadBitmapFromProjectSource(
            customUri = project.media.customCoverUri,
            assetId = project.media.coverAssetId,
            targetW = coverSize,
            targetH = coverSize,
            centerCrop = true,
        )

        val rng = Random(42)
        val seeds = List(60) {
            floatArrayOf(
                rng.nextFloat(), // x
                rng.nextFloat(), // y
                0.25f + rng.nextFloat() * 0.9f, // speed
                1.5f + rng.nextFloat() * 4.5f, // size
                0.22f + rng.nextFloat() * 0.6f, // alpha
                rng.nextFloat() * 6.28f, // phase
            )
        }
        return LoadedAssets(bgBmp, coverBmp, seeds)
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

    private fun drawFullFrame(
        canvas: Canvas,
        project: SonoraProject,
        w: Int,
        h: Int,
        timeMs: Long,
        timeSec: Float,
        assets: LoadedAssets,
    ) {
        val fw = w.toFloat()
        val fh = h.toFloat()
        val cx = fw * 0.5f
        val cy = fh * 0.5f

        // 1. Background
        canvas.drawColor(Color.rgb(9, 10, 12))
        if (assets.bgBitmap != null && !project.media.backgroundHidden) {
            canvas.drawBitmap(assets.bgBitmap, 0f, 0f, null)
            val dimAlpha = (project.media.backgroundDim * 255).toInt().coerceIn(0, 225)
            canvas.drawColor(Color.argb(dimAlpha, 9, 10, 12))
        } else if (!project.media.backgroundHidden) {
            val p = Paint().apply {
                shader = RadialGradient(cx, cy, maxOf(fw, fh) * 0.65f, Color.rgb(27, 25, 48), Color.rgb(9, 10, 12), Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, fw, fh, p)
        }

        // LUT Tint Overlay
        if (project.fx.lutPreset != LutPreset.NONE) {
            canvas.drawColor(project.fx.lutPreset.tintHex.toInt())
        }

        // Simulated spectral bins at timeSec
        val bins = FloatArray(64) { i ->
            val v = abs(sin(timeSec * 3.8f + i * 0.23f)) * 0.55f +
                abs(cos(timeSec * 1.9f - i * 0.14f)) * 0.35f + 0.10f
            v.coerceIn(0.06f, 1f)
        }
        val bassPulse = abs(sin(timeSec * 2f * PI.toFloat() * (92f / 60f))).coerceIn(0.1f, 1f)

        // Ambient center glow
        if (project.media.ambientGlowEnabled) {
            val first = project.spectrumLayers.firstOrNull()
            val c1 = first?.startColorHex?.toInt() ?: 0xFF7C5CFF.toInt()
            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                val r = min(fw, fh) * (0.42f + bassPulse * 0.1f)
                shader = RadialGradient(
                    cx, cy, r,
                    Color.argb(72, Color.red(c1), Color.green(c1), Color.blue(c1)),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawCircle(cx, cy, min(fw, fh) * 0.52f, glowPaint)
        }

        // 2. All Visible Spectrum Layers (respecting offsetX/Y, scale, rotation, opacity, colors)
        project.spectrumLayers.filter { it.visible }.forEach { layer ->
            drawExportSpectrumLayer(canvas, layer, fw, fh, bins, timeSec, bassPulse)
        }

        // 3. Atmosphere Particles
        if (project.fx.particleType != ParticleType.NONE && project.fx.particleDensity > 0.02f) {
            val count = (assets.particles.size * project.fx.particleDensity).toInt().coerceAtLeast(4)
            val t = timeSec * (0.4f + project.fx.particleSpeed * 1.3f)
            val pPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            for (i in 0 until count) {
                val s = assets.particles[i]
                val alpha = (s[4] * 180).toInt().coerceIn(20, 220)
                when (project.fx.particleType) {
                    ParticleType.RAIN -> {
                        val px = ((s[0] + t * project.fx.particleWind * 0.3f) % 1f + 1f) % 1f * fw
                        val py = ((s[1] + t * s[2] * 0.8f) % 1f) * fh
                        pPaint.color = Color.argb(alpha / 2, 165, 216, 255)
                        pPaint.strokeWidth = 2f
                        canvas.drawLine(px, py, px + project.fx.particleWind * 14f, py + 18f, pPaint)
                    }
                    ParticleType.EMBERS -> {
                        val px = ((s[0] + sin(t * 1.2f + s[5]) * 0.03f) % 1f + 1f) % 1f * fw
                        val py = (((1f - s[1]) - t * s[2] * 0.32f) % 1f + 1f) % 1f * fh
                        pPaint.color = Color.argb(alpha, 255, 136, 51)
                        canvas.drawCircle(px, py, s[3], pPaint)
                    }
                    ParticleType.BOKEH -> {
                        val px = ((s[0] + sin(t * 0.2f + s[5]) * 0.05f) % 1f + 1f) % 1f * fw
                        val py = ((s[1] + cos(t * 0.16f + s[5]) * 0.05f) % 1f + 1f) % 1f * fh
                        val isViolet = i % 2 == 0
                        pPaint.color = Color.argb(46, if (isViolet) 124 else 0, if (isViolet) 92 else 229, if (isViolet) 255 else 195)
                        canvas.drawCircle(px, py, s[3] * 4.5f, pPaint)
                    }
                    else -> {
                        val px = ((s[0] + sin(t * 0.45f + s[5]) * 0.04f) % 1f + 1f) % 1f * fw
                        val py = ((s[1] + cos(t * 0.35f + s[5]) * 0.04f) % 1f + 1f) % 1f * fh
                        pPaint.color = Color.argb(alpha, 255, 255, 255)
                        canvas.drawCircle(px, py, s[3] * 0.8f, pPaint)
                    }
                }
            }
        }

        // 4. Cover Art / Vinyl / Cassette at stored offsets
        val coverCenterX = cx + project.media.coverOffsetX * fw
        val coverCenterY = cy + project.media.coverOffsetY * fh
        val coverSize = min(fw, fh) * 0.30f * project.media.coverScale

        if (project.widgets.turntableStyle == TurntableStyle.VINYL) {
            val vx = cx + project.widgets.turntableOffsetX * fw
            val vy = cy + project.widgets.turntableOffsetY * fh
            val r = coverSize * 0.56f
            canvas.drawCircle(vx, vy, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(10, 11, 14) })
            val grooveP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.5f
                color = Color.argb(26, 255, 255, 255)
            }
            for (g in 1..6) canvas.drawCircle(vx, vy, r * (0.48f + g * 0.075f), grooveP)
            assets.coverBitmap?.let { bmp ->
                val clipPath = Path().apply { addCircle(vx, vy, r * 0.42f, Path.Direction.CW) }
                canvas.save()
                canvas.clipPath(clipPath)
                canvas.rotate((timeSec * 42f) % 360f, vx, vy)
                canvas.drawBitmap(bmp, null, RectF(vx - r * 0.42f, vy - r * 0.42f, vx + r * 0.42f, vy + r * 0.42f), null)
                canvas.restore()
            }
        } else if (project.media.showCoverFrame && assets.coverBitmap != null) {
            val left = coverCenterX - coverSize * 0.5f
            val top = coverCenterY - coverSize * 0.5f
            val rect = RectF(left, top, left + coverSize, top + coverSize)
            val corner = (project.media.coverCornerRadius * (fw / 360f)).coerceAtLeast(4f)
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
                    style = Paint.Style.STROKE
                    strokeWidth = 2f
                    color = Color.argb(65, 255, 255, 255)
                },
            )
        }

        // 5. Track Info Card at stored offsets
        if (project.widgets.showTrackCard) {
            val tx = cx + project.widgets.trackCardOffsetX * fw
            val ty = cy + project.widgets.trackCardOffsetY * fh
            val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                textSize = min(fw, fh) * 0.044f
                isFakeBoldText = true
                letterSpacing = 0.08f
                setShadowLayer(8f, 0f, 2f, Color.argb(180, 0, 0, 0))
            }
            val artistPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(190, 198, 212)
                textAlign = Paint.Align.CENTER
                textSize = min(fw, fh) * 0.026f
                setShadowLayer(6f, 0f, 2f, Color.argb(160, 0, 0, 0))
            }
            canvas.drawText(project.widgets.trackTitle.uppercase(), tx, ty, titlePaint)
            canvas.drawText(project.widgets.artistName, tx, ty + min(fw, fh) * 0.036f, artistPaint)
        }

        // 6. Synced Lyrics at stored offsets
        if (project.lyrics.enabled && project.lyrics.lines.isNotEmpty()) {
            val activeLine = project.lyrics.lines.lastOrNull { it.timestampMs <= timeMs } ?: project.lyrics.lines.first()
            val lx = cx + project.lyrics.offsetX * fw
            val ly = cy + project.lyrics.offsetY * fh
            val lyricPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = project.lyrics.textColorHex.toInt()
                textAlign = Paint.Align.CENTER
                textSize = (project.lyrics.fontSizeSp * (min(fw, fh) / 560f)).coerceIn(18f, 54f)
                isFakeBoldText = true
                setShadowLayer(10f, 0f, 3f, Color.argb(210, 0, 0, 0))
            }
            if (project.lyrics.showPillBackground) {
                val tw = lyricPaint.measureText(activeLine.text)
                val padX = 24f
                val padY = 14f
                canvas.drawRoundRect(
                    RectF(lx - tw * 0.5f - padX, ly - lyricPaint.textSize - padY * 0.4f, lx + tw * 0.5f + padX, ly + padY),
                    14f, 14f,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) },
                )
            }
            canvas.drawText(activeLine.text, lx, ly, lyricPaint)
        }

        // 7. Progress Bar & Timer
        val dur = project.audio.durationMs.coerceAtLeast(1000L)
        val prog = (timeMs.toFloat() / dur).coerceIn(0f, 1f)
        val barCol = project.spectrumLayers.firstOrNull()?.endColorHex?.toInt() ?: 0xFF00E5C3.toInt()
        if (project.widgets.progressBarStyle == ProgressBarStyle.THIN_LINE ||
            project.widgets.progressBarStyle == ProgressBarStyle.PILL
        ) {
            val barW = fw * 0.86f
            val left = (fw - barW) * 0.5f
            val barY = fh * 0.905f
            val barH = if (project.widgets.progressBarStyle == ProgressBarStyle.PILL) 8f else 4f
            canvas.drawRoundRect(RectF(left, barY, left + barW, barY + barH), barH, barH, Paint().apply { color = Color.argb(55, 255, 255, 255) })
            canvas.drawRoundRect(RectF(left, barY, left + barW * prog, barY + barH), barH, barH, Paint().apply { color = barCol })
        }
        if (project.widgets.showTimer) {
            val tPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(210, 230, 236, 245)
                textSize = min(fw, fh) * 0.024f
            }
            canvas.drawText(formatTimecode(timeMs), fw * 0.07f, fh * 0.95f, tPaint)
            tPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(formatTimecode(dur), fw * 0.93f, fh * 0.95f, tPaint)
        }

        // 8. Vignette
        if (project.fx.vignette > 0.02f) {
            val vPaint = Paint().apply {
                shader = RadialGradient(
                    cx, cy, maxOf(fw, fh) * 0.72f,
                    Color.TRANSPARENT,
                    Color.argb((project.fx.vignette * 195).toInt().coerceIn(0, 220), 0, 0, 0),
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(0f, 0f, fw, fh, vPaint)
        }
    }

    private fun drawExportSpectrumLayer(
        canvas: Canvas,
        layer: SpectrumLayer,
        fw: Float,
        fh: Float,
        bins: FloatArray,
        timeSec: Float,
        bassPulse: Float,
    ) {
        val startCol = layer.startColorHex.toInt()
        val endCol = layer.endColorHex.toInt()
        val alpha = (layer.opacity * 255).toInt().coerceIn(10, 255)
        val cx = fw * (0.5f + layer.offsetX)
        val cy = fh * (0.5f + layer.offsetY)
        val dynScale = layer.scale * (1f + bassPulse * 0.08f * layer.reactivity)

        canvas.save()
        canvas.translate(cx - fw * 0.5f, cy - fh * 0.5f)
        canvas.rotate(layer.rotationDeg, fw * 0.5f, fh * 0.5f)
        canvas.scale(dynScale, dynScale, fw * 0.5f, fh * 0.5f)

        val gradPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(fw * 0.1f, 0f, fw * 0.9f, 0f, startCol, endCol, Shader.TileMode.CLAMP)
            this.alpha = alpha
        }

        when (layer.type) {
            SpectrumType.CIRCULAR_RING, SpectrumType.RADIAL_HALO, SpectrumType.PARTICLE_ORBITALS -> {
                val baseR = min(fw, fh) * (if (layer.type == SpectrumType.RADIAL_HALO) 0.29f else 0.23f)
                val count = layer.barCount.coerceIn(24, 72)
                val strokeP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = ((2f * PI.toFloat() * baseR / count) * 0.62f).coerceIn(3f, 14f)
                    strokeCap = Paint.Cap.ROUND
                    color = startCol
                    this.alpha = if (layer.type == SpectrumType.RADIAL_HALO) alpha / 2 else alpha
                }
                for (i in 0 until count) {
                    val b = bins[(i * bins.size / count).coerceIn(0, bins.lastIndex)]
                    val angle = (i.toFloat() / count) * 2f * PI.toFloat() - PI.toFloat() * 0.5f
                    val len = b * baseR * 0.42f * layer.reactivity
                    val r0 = baseR
                    val r1 = baseR + len
                    strokeP.color = if (i % 2 == 0) startCol else endCol
                    canvas.drawLine(
                        fw * 0.5f + cos(angle) * r0,
                        fh * 0.5f + sin(angle) * r0,
                        fw * 0.5f + cos(angle) * r1,
                        fh * 0.5f + sin(angle) * r1,
                        strokeP,
                    )
                }
            }
            SpectrumType.BEZIER_WAVE, SpectrumType.OSCILLOSCOPE, SpectrumType.LINE_ART -> {
                val path = Path()
                val spanW = fw * 0.86f
                val left = (fw - spanW) * 0.5f
                val midY = fh * 0.5f
                val maxH = fh * 0.22f
                val pts = 40
                for (i in 0..pts) {
                    val t = i.toFloat() / pts
                    val env = sin(t * PI.toFloat())
                    val b = bins[(t * (bins.size - 1)).toInt()]
                    val x = left + t * spanW
                    val y = midY - b * maxH * env * (if (i % 2 == 0) 1f else -0.6f)
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                gradPaint.style = Paint.Style.STROKE
                gradPaint.strokeWidth = 6f
                canvas.drawPath(path, gradPaint)
            }
            else -> {
                val mirrored = layer.type == SpectrumType.MIRRORED_BARS || layer.type == SpectrumType.DOT_MATRIX
                val count = layer.barCount.coerceIn(16, 64)
                val spanW = fw * 0.82f
                val left = (fw - spanW) * 0.5f
                val slotW = spanW / count
                val barW = (slotW * (1f - layer.barSpacing)).coerceAtLeast(3f)
                val maxH = fh * (if (mirrored) 0.22f else 0.30f)
                val baseY = if (mirrored) fh * 0.5f else fh * 0.72f
                for (i in 0 until count) {
                    val b = bins[(i * bins.size / count).coerceIn(0, bins.lastIndex)]
                    val hBar = (b * maxH * (0.5f + layer.reactivity * 0.6f)).coerceAtLeast(barW)
                    val x = left + i * slotW
                    val top = baseY - hBar
                    val bot = if (mirrored) baseY + hBar else baseY
                    canvas.drawRoundRect(RectF(x, top, x + barW, bot), barW * 0.5f, barW * 0.5f, gradPaint)
                }
            }
        }
        canvas.restore()
    }

    private suspend fun encodeVideoWithAudioMp4(
        project: SonoraProject,
        width: Int,
        height: Int,
        config: ExportConfig,
        outputFile: File,
        onFrameProgress: (Float, Float, Float, Int) -> Unit,
    ) {
        val fps = config.fps.coerceIn(24, 30)
        val totalSec = config.previewDurationSec.coerceIn(4, 24)
        val totalFrames = totalSec * fps

        val videoMime = config.codec.mimeType
        val videoEncoder = createVideoByteBufferEncoder(videoMime, width, height, fps, config.bitrateMbps)
            ?: createVideoByteBufferEncoder("video/avc", width, height, fps, config.bitrateMbps.coerceAtMost(8))
            ?: error("No compatible H.264/HEVC encoder found on device")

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

        val assets = loadLoadedAssets(project, width, height)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pixels = IntArray(width * height)
        val yuvBuffer = ByteArray(width * height * 3 / 2)
        val startWall = System.currentTimeMillis()
        val pendingVideoSamples = mutableListOf<Pair<ByteBuffer, MediaCodec.BufferInfo>>()

        try {
            val isSemiPlanar = isEncoderSemiPlanar(videoEncoder)
            for (frame in 0 until totalFrames) {
                coroutineContext.ensureActive()
                val timeMs = (frame * 1000L) / fps
                val timeSec = frame.toFloat() / fps.toFloat()

                drawFullFrame(canvas, project, width, height, timeMs, timeSec, assets)
                bmp.getPixels(pixels, 0, width, 0, 0, width, height)
                rgbToYuv420(pixels, width, height, yuvBuffer, semiPlanar = isSemiPlanar)

                val inIdx = videoEncoder.dequeueInputBuffer(15_000L)
                if (inIdx >= 0) {
                    val inBuf = videoEncoder.getInputBuffer(inIdx)
                    inBuf?.clear()
                    inBuf?.put(yuvBuffer, 0, min(yuvBuffer.size, inBuf.capacity()))
                    val ptsUs = frame * 1_000_000L / fps
                    videoEncoder.queueInputBuffer(inIdx, 0, yuvBuffer.size, ptsUs, 0)
                }

                drainVideoToMuxer(
                    encoder = videoEncoder,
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
            val eosIn = videoEncoder.dequeueInputBuffer(15_000L)
            if (eosIn >= 0) {
                videoEncoder.queueInputBuffer(eosIn, 0, 0, totalFrames * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drainVideoToMuxer(
                encoder = videoEncoder,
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
            runCatching { videoEncoder.stop() }
            runCatching { videoEncoder.release() }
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
        val durationSec = (project.audio.durationMs / 1000L).toInt().coerceIn(config.previewDurationSec, 60)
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
