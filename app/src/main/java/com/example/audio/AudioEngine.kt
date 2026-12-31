package com.example.audio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import com.example.R
import com.example.model.DEFAULT_NIGHT_RADIO_DURATION_MS
import com.example.model.DEFAULT_NIGHT_RADIO_URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

data class ExtractedAudioMetadata(
    val title: String?,
    val artist: String?,
    val durationMs: Long,
    val coverFilePath: String?,
)

/**
 * Offline Audio Engine supporting:
 * 1. Real local audio playback via MediaPlayer (with speed & pitch control).
 * 2. Real ID3 tag & album art extraction via MediaMetadataRetriever.
 * 3. Real PCM synthesized lo-fi studio preview track via AudioTrack when no local file is loaded,
 *    feeding the live FFT analyzer with real audio samples.
 */
class AudioEngine(private val context: Context) {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val fftAnalyzer = FftAnalyzer()

    private var mediaPlayer: MediaPlayer? = null
    private var synthTrack: AudioTrack? = null
    private var playbackJob: Job? = null
    private var analyzeJob: Job? = null
    private var currentUriString: String? = null
    private var usingRealFile = false

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(DEFAULT_NIGHT_RADIO_DURATION_MS)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _fft = MutableStateFlow(FftSnapshot())
    val fft: StateFlow<FftSnapshot> = _fft.asStateFlow()

    private val _spectrumTimeline = MutableStateFlow<SpectrumTimeline?>(null)
    val spectrumTimeline: StateFlow<SpectrumTimeline?> = _spectrumTimeline.asStateFlow()

    private val _isAnalyzing = MutableStateFlow(false)
    val isAnalyzing: StateFlow<Boolean> = _isAnalyzing.asStateFlow()

    private val liveBinsBuf = FloatArray(64)
    private val liveWaveBuf = FloatArray(64)

    @Volatile
    private var isScrubbing = false

    @Volatile
    private var lastSeekTargetMs = -1L

    @Volatile
    private var lastSeekWallMs = 0L

    private val sampleRate = 22050
    private var pcmPhase = 0L

    fun setScrubbing(scrubbing: Boolean) {
        isScrubbing = scrubbing
    }

    fun loadAudioUri(uriString: String?, durationFallbackMs: Long = DEFAULT_NIGHT_RADIO_DURATION_MS) {
        if (uriString == currentUriString && mediaPlayer != null) return
        stop()
        currentUriString = uriString
        _spectrumTimeline.value = null
        analyzeJob?.cancel()
        if (uriString.isNullOrBlank()) {
            usingRealFile = false
            _durationMs.value = durationFallbackMs
            _positionMs.value = 0L
            return
        }

        try {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                if (uriString == DEFAULT_NIGHT_RADIO_URI) {
                    val afd = context.resources.openRawResourceFd(R.raw.night_radio)
                    try {
                        setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    } finally {
                        afd.close()
                    }
                } else {
                    setDataSource(context, Uri.parse(uriString))
                }
                isLooping = true
                prepare()
            }
            mediaPlayer = player
            usingRealFile = true
            _durationMs.value = player.duration.toLong().coerceAtLeast(1000L)
            _positionMs.value = 0L
        } catch (_: Exception) {
            mediaPlayer?.release()
            mediaPlayer = null
            usingRealFile = false
            _durationMs.value = durationFallbackMs
        }

        // Decode real PCM spectrogram offline for frame-accurate Sub/Bass/Mid/High reactivity!
        analyzeJob = scope.launch {
            _isAnalyzing.value = true
            try {
                val analyzed = AudioSpectrumCache.getOrAnalyze(context, uriString, _durationMs.value)
                if (currentUriString == uriString && analyzed != null) {
                    _spectrumTimeline.value = analyzed
                    previewScrubFft(_positionMs.value)
                }
            } finally {
                if (currentUriString == uriString) _isAnalyzing.value = false
            }
        }
    }

    fun applyPlaybackParams(speed: Float, pitchSemitones: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pitchFactor = Math.pow(2.0, pitchSemitones / 12.0).toFloat().coerceIn(0.5f, 2.0f)
            runCatching {
                mediaPlayer?.playbackParams = PlaybackParams()
                    .setSpeed(speed.coerceIn(0.25f, 4.0f))
                    .setPitch(pitchFactor)
            }
        }
    }

    fun setLooping(loop: Boolean) {
        runCatching { mediaPlayer?.isLooping = loop }
    }

    fun play(loop: Boolean = true, ambientNoiseMix: Float = 0.14f) {
        if (_isPlaying.value) return
        _isPlaying.value = true

        if (usingRealFile && mediaPlayer != null) {
            mediaPlayer?.isLooping = loop
            runCatching { mediaPlayer?.start() }
        } else {
            initSynthTrack()
            runCatching { synthTrack?.play() }
        }

        playbackJob?.cancel()
        playbackJob = scope.launch {
            val pcmFrame = FloatArray(512)
            val shortOut = ShortArray(512)
            var tMs = _positionMs.value
            val startWall = System.currentTimeMillis()
            val startPos = tMs
            var frameIdx = 0

            while (isActive && _isPlaying.value) {
                val dur = _durationMs.value.coerceAtLeast(1000L)
                if (usingRealFile && mediaPlayer != null) {
                    val nowWall = System.currentTimeMillis()
                    if (!isScrubbing && nowWall - lastSeekWallMs > 180L) {
                        tMs = runCatching { mediaPlayer?.currentPosition?.toLong() ?: tMs }.getOrDefault(tMs)
                        if (!loop && tMs >= dur - 80L) {
                            pause()
                            break
                        }
                        _positionMs.value = tMs.coerceIn(0L, dur)
                    } else if (lastSeekTargetMs >= 0L) {
                        tMs = lastSeekTargetMs
                    }
                    val timeline = _spectrumTimeline.value
                    if (timeline != null) {
                        val snap = timeline.sampleAt(tMs, liveBinsBuf, liveWaveBuf)
                        _fft.value = FftSnapshot(
                            bins = snap.bins.copyOf(),
                            waveform = snap.waveform.copyOf(),
                            sub = snap.sub,
                            bass = snap.bass,
                            mid = snap.mid,
                            high = snap.high,
                            beatPulse = snap.beatPulse,
                            peakDb = snap.peakDb,
                            isClipping = snap.isClipping,
                        )
                    } else {
                        fillMusicalPreviewPcm(pcmFrame, tMs / 1000.0, ambientNoiseMix)
                        _fft.value = fftAnalyzer.processSamples(pcmFrame)
                    }
                    delay(16L)
                } else {
                    if (!isScrubbing) {
                        val elapsed = System.currentTimeMillis() - startWall
                        val nextPos = startPos + elapsed
                        tMs = if (loop) nextPos % dur else nextPos.coerceAtMost(dur)
                        if (!loop && nextPos >= dur) {
                            pause()
                            break
                        }
                        _positionMs.value = tMs
                    }
                    fillMusicalPreviewPcm(pcmFrame, tMs / 1000.0, ambientNoiseMix)
                    for (i in pcmFrame.indices) {
                        shortOut[i] = (pcmFrame[i] * 14000f).toInt().coerceIn(-32767, 32767).toShort()
                    }
                    runCatching { synthTrack?.write(shortOut, 0, shortOut.size, AudioTrack.WRITE_NON_BLOCKING) }
                    _fft.value = fftAnalyzer.processSamples(pcmFrame)
                    frameIdx++
                    delay(16L)
                }
            }
        }
    }

    fun pause() {
        _isPlaying.value = false
        playbackJob?.cancel()
        runCatching { if (mediaPlayer?.isPlaying == true) mediaPlayer?.pause() }
        runCatching { synthTrack?.pause() }
    }

    fun previewScrubFft(ms: Long) {
        val clamped = ms.coerceIn(0L, _durationMs.value.coerceAtLeast(1000L))
        val timeline = _spectrumTimeline.value
        if (timeline != null) {
            val snap = timeline.sampleAt(clamped, liveBinsBuf, liveWaveBuf)
            _fft.value = FftSnapshot(
                bins = snap.bins.copyOf(),
                waveform = snap.waveform.copyOf(),
                sub = snap.sub,
                bass = snap.bass,
                mid = snap.mid,
                high = snap.high,
                beatPulse = snap.beatPulse,
                peakDb = snap.peakDb,
                isClipping = snap.isClipping,
            )
        } else {
            val pcm = FloatArray(512)
            fillMusicalPreviewPcm(pcm, clamped / 1000.0, 0.04f)
            _fft.value = fftAnalyzer.processSamples(pcm, attack = 0.65f, release = 0.35f)
        }
    }

    fun seekTo(ms: Long) {
        val clamped = ms.coerceIn(0L, _durationMs.value.coerceAtLeast(1000L))
        lastSeekTargetMs = clamped
        lastSeekWallMs = System.currentTimeMillis()
        _positionMs.value = clamped
        if (usingRealFile) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    mediaPlayer?.seekTo(clamped, MediaPlayer.SEEK_CLOSEST)
                } else {
                    mediaPlayer?.seekTo(clamped.toInt())
                }
            }
        }
        previewScrubFft(clamped)
    }

    /** Computes an idle breathing FFT snapshot when paused so the canvas stays alive and tactile. */
    fun tickIdle(phaseSec: Double) {
        if (_isPlaying.value || isScrubbing) return
        val timeline = _spectrumTimeline.value
        if (timeline != null && _positionMs.value > 500L) {
            // When paused mid-track, gently breathe around the exact real audio spectrum frame
            val snap = timeline.sampleAt(_positionMs.value, liveBinsBuf, liveWaveBuf)
            val breath = 0.90f + 0.10f * sin(phaseSec * 1.8).toFloat()
            val b = FloatArray(snap.bins.size) { (snap.bins[it] * breath).coerceIn(0f, 1f) }
            _fft.value = FftSnapshot(
                bins = b,
                waveform = snap.waveform.copyOf(),
                sub = (snap.sub * breath).coerceIn(0f, 1f),
                bass = (snap.bass * breath).coerceIn(0f, 1f),
                mid = (snap.mid * breath).coerceIn(0f, 1f),
                high = (snap.high * breath).coerceIn(0f, 1f),
                beatPulse = snap.beatPulse * 0.45f,
                peakDb = snap.peakDb,
                isClipping = false,
            )
            return
        }
        val pcm = FloatArray(512)
        for (i in pcm.indices) {
            val t = phaseSec + i.toDouble() / sampleRate
            pcm[i] = (
                0.24 * sin(2.0 * PI * 52.0 * t) * (0.65 + 0.35 * sin(phaseSec * 1.4)) +
                    0.18 * sin(2.0 * PI * 185.0 * t) * (0.6 + 0.4 * sin(phaseSec * 2.1 + 1.0)) +
                    0.15 * sin(2.0 * PI * 980.0 * t) * (0.5 + 0.5 * sin(phaseSec * 3.1 + 0.5)) +
                    0.12 * sin(2.0 * PI * 5200.0 * t) * (0.45 + 0.55 * sin(phaseSec * 4.3))
                ).toFloat()
        }
        _fft.value = fftAnalyzer.processSamples(pcm, attack = 0.18f, release = 0.14f)
    }

    fun stop() {
        pause()
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        runCatching { synthTrack?.stop() }
        runCatching { synthTrack?.release() }
        synthTrack = null
    }

    private fun initSynthTrack() {
        if (synthTrack != null) return
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(2048)
        runCatching {
            synthTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }
    }

    /** Generates a real warm lo-fi ambient synth chord + kick/hihat pulse for offline preview. */
    private fun fillMusicalPreviewPcm(out: FloatArray, timeSec: Double, noiseMix: Float) {
        val bpm = if (currentUriString == DEFAULT_NIGHT_RADIO_URI) 108.0 else 92.0
        val beatDur = 60.0 / bpm
        val barIdx = ((timeSec / (beatDur * 4.0)).toInt()) % 4
        val roots = doubleArrayOf(110.0, 87.31, 130.81, 98.0) // Am - F - C - G
        val root = roots[barIdx]
        val third = root * 1.2599
        val fifth = root * 1.4983
        val seventh = root * 1.8877

        val beatPos = (timeSec % beatDur) / beatDur
        val kickEnv = exp(-beatPos * 10.5)
        val halfBeatPos = ((timeSec + beatDur * 0.5) % beatDur) / beatDur
        val hatEnv = exp(-halfBeatPos * 28.0)

        for (i in out.indices) {
            val t = timeSec + i.toDouble() / sampleRate
            val kickFreq = 48.0 + 75.0 * exp(-beatPos * 18.0)
            val kick = sin(2.0 * PI * kickFreq * t) * kickEnv * 0.58
            val pad = (
                sin(2.0 * PI * root * t) * 0.20 +
                    sin(2.0 * PI * third * t) * 0.14 +
                    sin(2.0 * PI * fifth * t) * 0.12 +
                    sin(2.0 * PI * seventh * t) * 0.08
                )
            val hat = (Random.nextFloat() * 2f - 1f) * hatEnv * 0.14
            val shimmer = sin(2.0 * PI * (fifth * 4.0) * t) * 0.05 * (0.5 + 0.5 * sin(t * 2.5))
            val crackle = if (noiseMix > 0.01f && Random.nextFloat() < 0.008f) {
                (Random.nextFloat() * 2f - 1f) * noiseMix * 0.32
            } else {
                0.0
            }
            out[i] = (kick + pad + hat + shimmer + crackle).toFloat().coerceIn(-0.98f, 0.98f)
        }
        pcmPhase += out.size
    }

    suspend fun extractMetadata(uriString: String): ExtractedAudioMetadata = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, Uri.parse(uriString))
            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 64_000L
            val artBytes = retriever.embeddedPicture
            val coverPath = if (artBytes != null && artBytes.isNotEmpty()) {
                val file = File(context.filesDir, "covers/cover_${uriString.hashCode().toUInt()}.jpg")
                file.parentFile?.mkdirs()
                val bmp = BitmapFactory.decodeByteArray(artBytes, 0, artBytes.size)
                if (bmp != null) {
                    FileOutputStream(file).use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                    }
                    bmp.recycle()
                    file.absolutePath
                } else null
            } else null
            ExtractedAudioMetadata(title, artist, dur.coerceAtLeast(1000L), coverPath)
        } catch (_: Exception) {
            ExtractedAudioMetadata(null, null, 64_000L, null)
        } finally {
            runCatching { retriever.release() }
        }
    }
}
