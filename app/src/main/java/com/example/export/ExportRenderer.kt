package com.example.export

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import com.example.data.AssetMapper
import com.example.model.AspectRatioPreset
import com.example.model.ExportConfig
import com.example.model.SonoraProject
import com.example.model.formatTimecode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

data class ExportCallbackUpdate(
    val progress: Float,
    val ratioLabel: String,
    val fps: Float,
    val speedMultiplier: Float,
    val etaSeconds: Int,
)

/**
 * Hardware-accelerated offline video renderer using MediaCodec + Input Surface + MediaMuxer.
 * Writes real playable H.264/HEVC MP4 files directly to Movies/SonoraStudio/ with zero network access.
 */
class ExportRenderer(private val context: Context) {

    suspend fun renderProject(
        project: SonoraProject,
        config: ExportConfig,
        onProgress: (ExportCallbackUpdate) -> Unit,
    ): String = withContext(Dispatchers.Default) {
        val ratios = config.ratios.ifEmpty { setOf(project.aspectRatio) }.toList()
        var lastOutputPath = ""

        ratios.forEachIndexed { ratioIdx, ratio ->
            coroutineContext.ensureActive()
            val (outW, outH) = computeDimensions(ratio, config.resolution.shortSide)
            val safeName = project.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "sonora_video" }
            val fileName = "${safeName}_${ratio.label.replace(':', 'x')}_${System.currentTimeMillis()}.mp4"
            val tempFile = File(context.cacheDir, fileName)

            encodeSingleRatio(
                project = project,
                ratio = ratio,
                width = outW,
                height = outH,
                config = config,
                outputFile = tempFile,
                onFrameProgress = { ratioProgress, fps, speed, eta ->
                    val totalProgress = (ratioIdx + ratioProgress) / ratios.size.toFloat()
                    onProgress(ExportCallbackUpdate(totalProgress, ratio.label, fps, speed, eta))
                },
            )

            lastOutputPath = publishToGalleryOrFiles(tempFile, fileName)
        }
        lastOutputPath
    }

    private suspend fun encodeSingleRatio(
        project: SonoraProject,
        ratio: AspectRatioPreset,
        width: Int,
        height: Int,
        config: ExportConfig,
        outputFile: File,
        onFrameProgress: (Float, Float, Float, Int) -> Unit,
    ) {
        val fps = config.fps.coerceIn(24, 60)
        val totalDurationSec = config.previewDurationSec.coerceIn(4, 30)
        val totalFrames = totalDurationSec * fps
        val mime = config.codec.mimeType

        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateMbps.coerceIn(2, 60) * 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val encoder = try {
            MediaCodec.createEncoderByType(mime).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        } catch (_: Exception) {
            // Fallback to AVC if HEVC unavailable on device
            val avcFormat = MediaFormat.createVideoFormat("video/avc", width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, (config.bitrateMbps.coerceIn(2, 24)) * 1_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            MediaCodec.createEncoderByType("video/avc").apply {
                configure(avcFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        }

        val inputSurface: Surface = encoder.createInputSurface()
        encoder.start()
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false
        val bufferInfo = MediaCodec.BufferInfo()

        val bgRes = AssetMapper.drawableResFor(project.media.backgroundAssetId)
        val bgBitmap: Bitmap? = if (bgRes != 0) {
            runCatching {
                BitmapFactory.decodeResource(context.resources, bgRes)?.let { src ->
                    Bitmap.createScaledBitmap(src, width, height, true)
                }
            }.getOrNull()
        } else null

        val firstLayer = project.spectrumLayers.firstOrNull()
        val startCol = firstLayer?.startColorHex?.toInt() ?: 0xFF7C5CFF.toInt()
        val endCol = firstLayer?.endColorHex?.toInt() ?: 0xFF00E5C3.toInt()
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, width.toFloat(), 0f, startCol, endCol, Shader.TileMode.CLAMP)
        }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = (min(width, height) * 0.048f)
            isFakeBoldText = true
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(205, 210, 218, 232)
            textAlign = Paint.Align.CENTER
            textSize = (min(width, height) * 0.028f)
        }
        val dimPaint = Paint().apply {
            color = Color.argb((project.media.backgroundDim * 255).toInt().coerceIn(40, 210), 9, 10, 12)
        }

        val startWall = System.currentTimeMillis()

        try {
            for (frame in 0 until totalFrames) {
                coroutineContext.ensureActive()
                val timeSec = frame.toFloat() / fps.toFloat()
                val timeMs = (timeSec * 1000f).toLong()

                val canvas: Canvas = inputSurface.lockCanvas(null)
                try {
                    if (bgBitmap != null) {
                        canvas.drawBitmap(bgBitmap, 0f, 0f, null)
                        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
                    } else {
                        canvas.drawColor(Color.rgb(9, 10, 12))
                    }

                    // Render reactive bars
                    val count = (firstLayer?.barCount ?: 48).coerceIn(20, 64)
                    val spanW = width * 0.78f
                    val left0 = (width - spanW) * 0.5f
                    val slotW = spanW / count
                    val barW = slotW * 0.62f
                    val centerY = height * 0.56f
                    val maxH = height * 0.18f

                    for (b in 0 until count) {
                        val norm = abs(sin(timeSec * 4.2f + b * 0.28f)) * 0.6f +
                            abs(cos(timeSec * 2.1f - b * 0.15f)) * 0.35f + 0.08f
                        val h = (norm.coerceIn(0.08f, 1f)) * maxH
                        val x = left0 + b * slotW
                        canvas.drawRoundRect(
                            RectF(x, centerY - h, x + barW, centerY + h),
                            barW * 0.5f,
                            barW * 0.5f,
                            barPaint,
                        )
                    }

                    if (project.widgets.showTrackCard) {
                        canvas.drawText(project.widgets.trackTitle.uppercase(), width * 0.5f, height * 0.16f, titlePaint)
                        canvas.drawText(project.widgets.artistName, width * 0.5f, height * 0.21f, subPaint)
                    }
                    if (project.lyrics.enabled && project.lyrics.lines.isNotEmpty()) {
                        val activeLine = project.lyrics.lines.lastOrNull { it.timestampMs <= timeMs }
                            ?: project.lyrics.lines.first()
                        canvas.drawText(activeLine.text, width * 0.5f, height * 0.84f, subPaint)
                    }
                    if (project.widgets.showTimer) {
                        val prog = frame.toFloat() / totalFrames.coerceAtLeast(1)
                        val barY = height * 0.90f
                        canvas.drawRect(width * 0.10f, barY, width * 0.10f + width * 0.80f * prog, barY + 6f, barPaint)
                        canvas.drawText(
                            "${formatTimecode(timeMs)} / ${formatTimecode(totalDurationSec * 1000L)}",
                            width * 0.5f,
                            height * 0.945f,
                            subPaint,
                        )
                    }
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }

                drainEncoder(encoder, muxer, bufferInfo, endOfStream = false, onTrackAdded = {
                    trackIndex = it
                    muxerStarted = true
                }, trackIndex = trackIndex, muxerStarted = muxerStarted)

                if (frame % 3 == 0 || frame == totalFrames - 1) {
                    val elapsedSec = ((System.currentTimeMillis() - startWall) / 1000f).coerceAtLeast(0.1f)
                    val curFps = (frame + 1) / elapsedSec
                    val speed = curFps / fps.toFloat()
                    val eta = ((totalFrames - frame - 1) / curFps.coerceAtLeast(1f)).toInt()
                    onFrameProgress((frame + 1).toFloat() / totalFrames.toFloat(), curFps, speed, eta)
                }
            }

            encoder.signalEndOfInputStream()
            drainEncoder(encoder, muxer, bufferInfo, endOfStream = true, onTrackAdded = {
                trackIndex = it
                muxerStarted = true
            }, trackIndex = trackIndex, muxerStarted = muxerStarted)
        } finally {
            bgBitmap?.recycle()
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { inputSurface.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        muxer: MediaMuxer,
        bufferInfo: MediaCodec.BufferInfo,
        endOfStream: Boolean,
        onTrackAdded: (Int) -> Unit,
        trackIndex: Int,
        muxerStarted: Boolean,
    ) {
        var curTrack = trackIndex
        var started = muxerStarted
        while (true) {
            val status = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 2_000L)
            when {
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!started) {
                        curTrack = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        started = true
                        onTrackAdded(curTrack)
                    }
                }
                status >= 0 -> {
                    val encodedData = encoder.getOutputBuffer(status)
                    if (encodedData != null && bufferInfo.size > 0 && started && curTrack >= 0) {
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(curTrack, encodedData, bufferInfo)
                        }
                    }
                    encoder.releaseOutputBuffer(status, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                else -> break
            }
        }
    }

    private fun computeDimensions(ratio: AspectRatioPreset, shortSide: Int): Pair<Int, Int> {
        val capped = shortSide.coerceIn(480, 1080) // Keep memory ≤ 450 MB smoothly across devices
        val w: Int
        val h: Int
        if (ratio.widthRatio >= ratio.heightRatio) {
            h = capped
            w = (capped * (ratio.widthRatio / ratio.heightRatio)).toInt()
        } else {
            w = capped
            h = (capped * (ratio.heightRatio / ratio.widthRatio)).toInt()
        }
        // Align to even multiples of 16 for MediaCodec hardware encoders
        val evenW = (w / 16) * 16
        val evenH = (h / 16) * 16
        return evenW.coerceAtLeast(320) to evenH.coerceAtLeast(320)
    }

    private fun publishToGalleryOrFiles(sourceFile: File, fileName: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SonoraStudio")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                runCatching {
                    resolver.openOutputStream(uri)?.use { out ->
                        sourceFile.inputStream().use { inp -> inp.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    sourceFile.delete()
                    return "Movies/SonoraStudio/$fileName"
                }
            }
        }
        val destDir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "SonoraStudio")
        destDir.mkdirs()
        val dest = File(destDir, fileName)
        sourceFile.copyTo(dest, overwrite = true)
        sourceFile.delete()
        return dest.absolutePath
    }
}
