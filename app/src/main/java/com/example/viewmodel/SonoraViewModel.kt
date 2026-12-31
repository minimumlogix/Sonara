package com.example.viewmodel

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio.AudioEngine
import com.example.audio.ColorExtractor
import com.example.audio.FftSnapshot
import com.example.data.ProjectCodec
import com.example.data.SonoraDatabase
import com.example.data.SonoraRepository
import com.example.data.StudioPreferences
import com.example.export.ExportForegroundService
import com.example.export.ExportRenderer
import com.example.model.AspectRatioPreset
import com.example.model.BundledAsset
import com.example.model.ExportConfig
import com.example.model.ExportProgressState
import com.example.model.FxSettings
import com.example.model.LrcSrtParser
import com.example.model.LutPreset
import com.example.model.LyricAnimationStyle
import com.example.model.LyricFontChoice
import com.example.model.LyricLine
import com.example.model.LyricSettings
import com.example.model.MediaSettings
import com.example.model.ModTarget
import com.example.model.ModulationBinding
import com.example.model.ParticleType
import com.example.model.ProgressBarStyle
import com.example.model.SonoraProject
import com.example.model.SpectrumLayer
import com.example.model.SpectrumType
import com.example.model.TemplatePreset
import com.example.model.TurntableStyle
import com.example.model.WidgetSettings
import com.example.ui.screens.QuickStartKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class SonoraViewModel(application: Application) : AndroidViewModel(application) {
    private val db = SonoraDatabase.getInstance(application)
    private val repository = SonoraRepository(application, db.sonoraDao())
    private val audioEngine = AudioEngine(application)
    private val exportRenderer = ExportRenderer(application)

    val projects: StateFlow<List<SonoraProject>> = repository.projects
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val templates: StateFlow<List<TemplatePreset>> = repository.templates
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val preferences: StateFlow<StudioPreferences> = repository.preferences
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), StudioPreferences())

    private val _activeProject = MutableStateFlow<SonoraProject?>(null)
    val activeProject: StateFlow<SonoraProject?> = _activeProject.asStateFlow()

    val isPlaying: StateFlow<Boolean> = audioEngine.isPlaying
    val positionMs: StateFlow<Long> = audioEngine.positionMs
    val fft: StateFlow<FftSnapshot> = audioEngine.fft

    private val _timeSec = MutableStateFlow(0f)
    val timeSec: StateFlow<Float> = _timeSec.asStateFlow()

    private val undoStack = ArrayDeque<SonoraProject>()
    private val redoStack = ArrayDeque<SonoraProject>()
    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()
    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    private val _exportConfig = MutableStateFlow(ExportConfig())
    val exportConfig: StateFlow<ExportConfig> = _exportConfig.asStateFlow()

    private val _exportProgress = MutableStateFlow(ExportProgressState())
    val exportProgress: StateFlow<ExportProgressState> = _exportProgress.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    private var exportJob: Job? = null
    private var saveJob: Job? = null
    private var clockJob: Job? = null
    private var lastUndoPushMs = 0L

    private val _loopEnabled = MutableStateFlow(true)
    val loopEnabled: StateFlow<Boolean> = _loopEnabled.asStateFlow()

    init {
        viewModelScope.launch {
            repository.ensureSeeded()
        }
        viewModelScope.launch {
            audioEngine.spectrumTimeline.collect { timeline ->
                val cur = _activeProject.value
                if (timeline != null && cur != null && timeline.waveformPeaks.isNotEmpty()) {
                    _activeProject.value = cur.copy(
                        audio = cur.audio.copy(
                            waveformPeaks = timeline.waveformPeaks,
                            beatMarkersMs = timeline.beatMarkersMs.take(160),
                        ),
                    )
                }
            }
        }
        startStudioClock()
    }

    private fun startStudioClock() {
        clockJob?.cancel()
        clockJob = viewModelScope.launch {
            val start = System.currentTimeMillis()
            while (isActive) {
                val t = (System.currentTimeMillis() - start) / 1000f
                _timeSec.value = t
                if (!isPlaying.value) {
                    audioEngine.tickIdle(t.toDouble())
                }
                delay(32L)
            }
        }
    }

    fun consumeToast() {
        _toastMessage.value = null
    }

    fun showToast(msg: String) {
        _toastMessage.value = msg
    }

    fun openProject(project: SonoraProject) {
        undoStack.clear()
        redoStack.clear()
        updateUndoRedoFlags()
        _activeProject.value = project
        val fullSec = (project.audio.durationMs / 1000L).toInt().coerceAtLeast(5)
        _exportConfig.value = _exportConfig.value.copy(
            ratios = setOf(project.aspectRatio),
            previewDurationSec = fullSec,
        )
        audioEngine.loadAudioUri(project.audio.audioUri, project.audio.durationMs)
    }

    suspend fun createQuickStart(kind: QuickStartKind): SonoraProject {
        val now = System.currentTimeMillis()
        val project = when (kind) {
            QuickStartKind.BLANK -> SonoraProject(
                id = UUID.randomUUID().toString(),
                name = "New Session",
                createdAt = now,
                updatedAt = now,
                aspectRatio = AspectRatioPreset.RATIO_16_9,
                media = MediaSettings(
                    backgroundAssetId = BundledAsset.DARK_GRADIENT.id,
                    showCoverFrame = false,
                ),
                spectrumLayers = listOf(SpectrumLayer(type = SpectrumType.LINEAR_BARS, name = "Linear Spectrum")),
            )
            QuickStartKind.YOUTUBE_16_9 -> SonoraProject(
                id = UUID.randomUUID().toString(),
                name = "YouTube Visualizer",
                createdAt = now,
                updatedAt = now,
                aspectRatio = AspectRatioPreset.RATIO_16_9,
                media = MediaSettings(
                    backgroundAssetId = BundledAsset.OBSIDIAN_AURORA.id,
                    coverAssetId = BundledAsset.LOFI_VINYL.id,
                    showCoverFrame = true,
                ),
                spectrumLayers = listOf(
                    SpectrumLayer(name = "Radial Halo", type = SpectrumType.RADIAL_HALO, opacity = 0.5f, scale = 1.2f),
                    SpectrumLayer(name = "Circular Ring", type = SpectrumType.CIRCULAR_RING, opacity = 0.95f),
                ),
                fx = FxSettings(particleType = ParticleType.DUST, lutPreset = LutPreset.OBSIDIAN),
            )
            QuickStartKind.REELS_9_16 -> SonoraProject(
                id = UUID.randomUUID().toString(),
                name = "Reels Lyric Cut",
                createdAt = now,
                updatedAt = now,
                aspectRatio = AspectRatioPreset.RATIO_9_16,
                media = MediaSettings(
                    backgroundAssetId = BundledAsset.MIDNIGHT_RAIN.id,
                    showCoverFrame = false,
                    backgroundBlur = 0.16f,
                ),
                spectrumLayers = listOf(
                    SpectrumLayer(name = "Rain Bars", type = SpectrumType.MIRRORED_BARS, offsetY = 0.2f),
                ),
                fx = FxSettings(particleType = ParticleType.RAIN, particleDensity = 0.72f, lutPreset = LutPreset.MIDNIGHT),
                lyrics = LyricSettings(
                    enabled = true,
                    animation = LyricAnimationStyle.KARAOKE,
                    font = LyricFontChoice.PLAYFAIR,
                    showPillBackground = true,
                ),
            )
            QuickStartKind.LOFI_VINYL -> SonoraProject(
                id = UUID.randomUUID().toString(),
                name = "Lo-Fi Vinyl Loop",
                createdAt = now,
                updatedAt = now,
                aspectRatio = AspectRatioPreset.RATIO_1_1,
                media = MediaSettings(
                    backgroundAssetId = BundledAsset.SYNTH_HORIZON.id,
                    coverAssetId = BundledAsset.LOFI_VINYL.id,
                    showCoverFrame = false,
                ),
                spectrumLayers = listOf(
                    SpectrumLayer(name = "Bezier Wave", type = SpectrumType.BEZIER_WAVE, offsetY = 0.28f),
                ),
                fx = FxSettings(particleType = ParticleType.BOKEH, filmGrain = 0.25f, lutPreset = LutPreset.LOFI_WARM),
                widgets = WidgetSettings(
                    showTrackCard = true,
                    trackTitle = "Night Radio",
                    artistName = "Sonora Studio",
                    turntableStyle = TurntableStyle.VINYL,
                    progressBarStyle = ProgressBarStyle.CIRCULAR_ARC,
                ),
            )
        }
        repository.saveProject(project)
        openProject(project)
        return project
    }

    fun applyTemplate(template: TemplatePreset, onReady: (SonoraProject) -> Unit) {
        val decoded = ProjectCodec.decode(template.projectJson) ?: return
        val instance = decoded.copy(
            id = UUID.randomUUID().toString(),
            name = template.name,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
        )
        viewModelScope.launch {
            repository.saveProject(instance)
            openProject(instance)
            onReady(instance)
        }
    }

    fun duplicateProject(project: SonoraProject) {
        viewModelScope.launch {
            repository.duplicateProject(project)
            showToast("Duplicated \"${project.name}\"")
        }
    }

    fun renameProject(project: SonoraProject, newName: String) {
        viewModelScope.launch {
            val updated = project.copy(name = newName, updatedAt = System.currentTimeMillis())
            repository.saveProject(updated)
            if (_activeProject.value?.id == project.id) _activeProject.value = updated
        }
    }

    fun deleteProject(project: SonoraProject) {
        viewModelScope.launch {
            repository.deleteProject(project.id)
            showToast("Deleted \"${project.name}\"")
        }
    }

    fun exportProjectManifestJson(project: SonoraProject): String = ProjectCodec.encode(project)

    fun saveCurrentAsTemplate() {
        val proj = _activeProject.value ?: return
        viewModelScope.launch {
            repository.saveAsTemplate(
                project = proj,
                name = "${proj.name} Preset",
                subtitle = "${proj.aspectRatio.label} • ${proj.spectrumLayers.firstOrNull()?.type?.label ?: "Spectrum"}",
            )
            showToast("Saved template .sntpl locally")
        }
    }

    fun updateActiveProject(next: SonoraProject) {
        val current = _activeProject.value
        val now = System.currentTimeMillis()
        if (current != null && current != next) {
            if (now - lastUndoPushMs > 450L) {
                undoStack.addLast(current)
                if (undoStack.size > 40) undoStack.removeFirst()
                redoStack.clear()
                updateUndoRedoFlags()
                lastUndoPushMs = now
            }
        }
        _activeProject.value = next

        if (current?.audio?.speed != next.audio.speed || current.audio.pitchSemitones != next.audio.pitchSemitones) {
            audioEngine.applyPlaybackParams(next.audio.speed, next.audio.pitchSemitones)
        }

        // Debounced auto-save to local Room DB
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(500L)
            repository.saveProject(next)
        }
    }

    fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        _activeProject.value?.let { redoStack.addLast(it) }
        _activeProject.value = prev
        updateUndoRedoFlags()
        viewModelScope.launch { repository.saveProject(prev) }
    }

    fun redo() {
        val next = redoStack.removeLastOrNull() ?: return
        _activeProject.value?.let { undoStack.addLast(it) }
        _activeProject.value = next
        updateUndoRedoFlags()
        viewModelScope.launch { repository.saveProject(next) }
    }

    private fun updateUndoRedoFlags() {
        _canUndo.value = undoStack.isNotEmpty()
        _canRedo.value = redoStack.isNotEmpty()
    }

    fun saveModulation(binding: ModulationBinding) {
        val proj = _activeProject.value ?: return
        val filtered = proj.modulations.filterNot { it.target == binding.target }
        updateActiveProject(proj.copy(modulations = filtered + binding))
    }

    fun removeModulation(target: ModTarget) {
        val proj = _activeProject.value ?: return
        updateActiveProject(proj.copy(modulations = proj.modulations.filterNot { it.target == target }))
    }

    fun toggleLoop() {
        val next = !_loopEnabled.value
        _loopEnabled.value = next
        audioEngine.setLooping(next)
    }

    fun togglePlay() {
        if (audioEngine.isPlaying.value) {
            audioEngine.pause()
        } else {
            val mix = _activeProject.value?.audio?.ambientNoiseMix ?: 0.14f
            audioEngine.play(loop = _loopEnabled.value, ambientNoiseMix = mix)
        }
    }

    fun pauseAudio() = audioEngine.pause()

    fun seekTo(ms: Long) = audioEngine.seekTo(ms)

    fun setScrubbing(scrubbing: Boolean) = audioEngine.setScrubbing(scrubbing)

    fun previewScrubFft(ms: Long) = audioEngine.previewScrubFft(ms)

    fun importBackgroundUri(uri: Uri) {
        val proj = _activeProject.value ?: return
        updateActiveProject(proj.copy(media = proj.media.copy(customBackgroundUri = uri.toString())))
        showToast("Imported background image")
    }

    fun importCoverUri(uri: Uri) {
        val proj = _activeProject.value ?: return
        updateActiveProject(
            proj.copy(
                media = proj.media.copy(customCoverUri = uri.toString(), showCoverFrame = true),
            ),
        )
        showToast("Imported cover artwork")
    }

    fun importAudioUri(uri: Uri) {
        val proj = _activeProject.value ?: return
        viewModelScope.launch {
            val meta = audioEngine.extractMetadata(uri.toString())
            val displayName = resolveDisplayName(uri) ?: "Imported Audio"
            val updated = proj.copy(
                audio = proj.audio.copy(
                    audioUri = uri.toString(),
                    audioFileName = displayName,
                    durationMs = meta.durationMs,
                    trimEndMs = meta.durationMs,
                ),
                widgets = proj.widgets.copy(
                    trackTitle = meta.title?.takeIf { it.isNotBlank() } ?: displayName.substringBeforeLast('.'),
                    artistName = meta.artist?.takeIf { it.isNotBlank() } ?: proj.widgets.artistName,
                ),
                media = if (meta.coverFilePath != null) {
                    proj.media.copy(customCoverUri = "file://${meta.coverFilePath}", showCoverFrame = true)
                } else proj.media,
            )
            updateActiveProject(updated)
            _exportConfig.value = _exportConfig.value.copy(
                previewDurationSec = (meta.durationMs / 1000L).toInt().coerceAtLeast(5),
            )
            audioEngine.loadAudioUri(uri.toString(), meta.durationMs)
            showToast("Loaded audio & ID3 metadata offline")
        }
    }

    fun autoExtractPaletteForLayer(layerIndex: Int) {
        val proj = _activeProject.value ?: return
        val safeIdx = layerIndex.coerceIn(0, (proj.spectrumLayers.size - 1).coerceAtLeast(0))
        if (proj.spectrumLayers.isEmpty()) return
        viewModelScope.launch {
            val (c1, c2) = ColorExtractor.extractGradientColors(
                context = getApplication(),
                customBgUri = proj.media.customBackgroundUri,
                bgAssetId = proj.media.backgroundAssetId,
                customCoverUri = proj.media.customCoverUri,
                coverAssetId = proj.media.coverAssetId,
                preferCover = proj.media.backgroundHidden,
            )
            val latest = _activeProject.value ?: return@launch
            val updatedLayers = latest.spectrumLayers.mapIndexed { i, layer ->
                if (i == safeIdx) layer.copy(startColorHex = c1, endColorHex = c2) else layer
            }
            updateActiveProject(latest.copy(spectrumLayers = updatedLayers))
            showToast("Matched gradient to artwork")
        }
    }

    fun autoSyncLyrics() {
        val proj = _activeProject.value ?: return
        val lines = proj.lyrics.lines
        if (lines.isEmpty()) {
            generateSectionLyrics()
            return
        }
        val timeline = audioEngine.spectrumTimeline.value
        val dur = proj.audio.durationMs.coerceAtLeast(6_000L)
        val timestamps = timeline?.detectPhraseOnsets(lines.size)
            ?.takeIf { it.size == lines.size }
            ?: run {
                val startMs = (dur * 0.04f).toLong()
                val endMs = (dur * 0.92f).toLong().coerceAtLeast(startMs + 1000L)
                val step = (endMs - startMs) / lines.size.coerceAtLeast(1)
                List(lines.size) { i -> startMs + i * step }
            }
        val synced = lines.mapIndexed { i, line ->
            line.copy(timestampMs = timestamps[i].coerceIn(0L, dur))
        }
        updateActiveProject(proj.copy(lyrics = proj.lyrics.copy(lines = synced, enabled = true)))
        showToast("Auto-synced ${synced.size} lyric lines to audio onsets")
    }

    fun generateSectionLyrics() {
        val proj = _activeProject.value ?: return
        val dur = proj.audio.durationMs.coerceAtLeast(12_000L)
        val timeline = audioEngine.spectrumTimeline.value
        val sections = timeline?.detectTrackSections()?.takeIf { it.isNotEmpty() } ?: listOf(
            0L to "Intro — instrumental rise",
            (dur * 0.14f).toLong() to "Verse I — opening groove",
            (dur * 0.30f).toLong() to "Pre-Chorus — building energy",
            (dur * 0.44f).toLong() to "Chorus — main drop",
            (dur * 0.62f).toLong() to "Verse II — deep atmosphere",
            (dur * 0.78f).toLong() to "Final Chorus — full spectrum",
            (dur * 0.90f).toLong() to "Outro — fading out",
        )
        val generated = sections.map { (ts, text) -> LyricLine(timestampMs = ts, text = text) }
        updateActiveProject(proj.copy(lyrics = proj.lyrics.copy(lines = generated, enabled = true)))
        showToast("Generated ${generated.size} timed song sections offline")
    }

    fun spreadLyricsEvenly() {
        val proj = _activeProject.value ?: return
        val lines = proj.lyrics.lines
        if (lines.isEmpty()) return
        val dur = proj.audio.durationMs.coerceAtLeast(4_000L)
        val startMs = minOf(4_000L, (dur * 0.05f).toLong())
        val endMs = (dur - minOf(6_000L, (dur * 0.08f).toLong())).coerceAtLeast(startMs + 1000L)
        val step = if (lines.size > 1) (endMs - startMs) / (lines.size - 1) else 0L
        val spread = lines.mapIndexed { i, line ->
            line.copy(timestampMs = (startMs + i * step).coerceIn(0L, dur))
        }
        updateActiveProject(proj.copy(lyrics = proj.lyrics.copy(lines = spread, enabled = true)))
        showToast("Spread ${spread.size} lines evenly across track")
    }

    fun shiftAllLyrics(deltaMs: Long) {
        val proj = _activeProject.value ?: return
        if (proj.lyrics.lines.isEmpty()) return
        val dur = proj.audio.durationMs.coerceAtLeast(1_000L)
        val shifted = proj.lyrics.lines.map { line ->
            line.copy(timestampMs = (line.timestampMs + deltaMs).coerceIn(0L, dur))
        }
        updateActiveProject(proj.copy(lyrics = proj.lyrics.copy(lines = shifted)))
        val sign = if (deltaMs >= 0) "+" else ""
        showToast("Shifted all lyrics by $sign${deltaMs}ms")
    }

    fun importLyricsUri(uri: Uri) {
        val proj = _activeProject.value ?: return
        viewModelScope.launch {
            val raw = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
            }
            if (!raw.isNullOrBlank()) {
                val parsed = LrcSrtParser.parse(raw)
                updateActiveProject(proj.copy(lyrics = proj.lyrics.copy(lines = parsed, enabled = parsed.isNotEmpty())))
                showToast("Imported ${parsed.size} synced lyric lines")
            } else {
                showToast("Could not read lyric file")
            }
        }
    }

    fun updateExportConfig(config: ExportConfig) {
        _exportConfig.value = config
    }

    fun startExport() {
        val proj = _activeProject.value ?: return
        val cfg = _exportConfig.value
        val ctx = getApplication<Application>()

        audioEngine.pause()
        exportJob?.cancel()
        _exportProgress.value = ExportProgressState(
            isActive = true,
            progress = 0f,
            currentRatioLabel = cfg.ratios.firstOrNull()?.label ?: proj.aspectRatio.label,
            outputFormatLabel = cfg.format.extension.uppercase(),
        )

        exportJob = viewModelScope.launch {
            try {
                if (cfg.runInBackground && cfg.format == com.example.model.ExportFormat.VIDEO_MP4) {
                    ExportForegroundService.updateProgress(ctx, 0, "Sonora Studio Export", "Preparing encoder…")
                }
                val outputPath = exportRenderer.renderProject(
                    project = proj,
                    config = cfg,
                    snapshotTimeMs = positionMs.value,
                ) { update ->
                    _exportProgress.value = ExportProgressState(
                        isActive = true,
                        progress = update.progress,
                        currentRatioLabel = update.ratioLabel,
                        outputFormatLabel = update.formatLabel,
                        fps = update.fps,
                        speedMultiplier = update.speedMultiplier,
                        etaSeconds = update.etaSeconds,
                    )
                    if (cfg.runInBackground && cfg.format == com.example.model.ExportFormat.VIDEO_MP4) {
                        val pct = (update.progress * 100).toInt()
                        ExportForegroundService.updateProgress(
                            ctx,
                            pct,
                            "Exporting ${proj.name} (${update.ratioLabel})",
                            "$pct% • ${update.fps.toInt()} FPS • ETA ${update.etaSeconds}s",
                        )
                    }
                }
                _exportProgress.value = ExportProgressState(
                    isActive = false,
                    isCompleted = true,
                    progress = 1f,
                    outputFormatLabel = cfg.format.extension.uppercase(),
                    outputPath = outputPath,
                )
                showToast("Saved ${cfg.format.extension.uppercase()}: $outputPath")
            } catch (_: CancellationException) {
                _exportProgress.value = ExportProgressState()
            } catch (e: Exception) {
                _exportProgress.value = ExportProgressState(
                    isActive = false,
                    isFailed = true,
                    errorMessage = e.message ?: "Export failed",
                )
            } finally {
                ExportForegroundService.stop(ctx)
            }
        }
    }

    fun cancelExport() {
        exportJob?.cancel()
        ExportForegroundService.stop(getApplication())
        _exportProgress.value = ExportProgressState()
    }

    fun dismissExportProgress() {
        if (!_exportProgress.value.isActive) {
            _exportProgress.value = ExportProgressState()
        }
    }

    fun updateHaptics(enabled: Boolean) {
        viewModelScope.launch { repository.updateHaptics(enabled) }
    }

    fun updateAutoSave(enabled: Boolean) {
        viewModelScope.launch { repository.updateAutoSave(enabled) }
    }

    fun updateDefaultFps(fps: Int) {
        viewModelScope.launch { repository.updateDefaultFps(fps) }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            getApplication<Application>().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    override fun onCleared() {
        super.onCleared()
        clockJob?.cancel()
        exportJob?.cancel()
        audioEngine.stop()
    }
}
