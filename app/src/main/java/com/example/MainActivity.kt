package com.example

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.model.SonoraProject
import com.example.ui.screens.ProjectHubScreen
import com.example.ui.screens.StudioEditorScreen
import com.example.ui.sheets.ExportModalSheet
import com.example.ui.sheets.ExportProgressDialog
import com.example.ui.sheets.SettingsDialog
import com.example.ui.theme.SonoraColors
import com.example.ui.theme.SonoraStudioTheme
import com.example.viewmodel.SonoraViewModel
import kotlinx.coroutines.launch

const val ROUTE_HUB = "hub"
const val ROUTE_EDITOR = "editor"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
        )
        setContent {
            SonoraStudioTheme {
                SonoraApp()
            }
        }
    }
}

@Composable
fun SonoraApp(vm: SonoraViewModel = viewModel()) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val projects by vm.projects.collectAsStateWithLifecycle()
    val templates by vm.templates.collectAsStateWithLifecycle()
    val preferences by vm.preferences.collectAsStateWithLifecycle()
    val activeProject by vm.activeProject.collectAsStateWithLifecycle()
    val isPlaying by vm.isPlaying.collectAsStateWithLifecycle()
    val loopEnabled by vm.loopEnabled.collectAsStateWithLifecycle()
    val positionMs by vm.positionMs.collectAsStateWithLifecycle()
    val fft by vm.fft.collectAsStateWithLifecycle()
    val timeSec by vm.timeSec.collectAsStateWithLifecycle()
    val canUndo by vm.canUndo.collectAsStateWithLifecycle()
    val canRedo by vm.canRedo.collectAsStateWithLifecycle()
    val exportConfig by vm.exportConfig.collectAsStateWithLifecycle()
    val exportProgress by vm.exportProgress.collectAsStateWithLifecycle()
    val toastMessage by vm.toastMessage.collectAsStateWithLifecycle()

    var showSettings by remember { mutableStateOf(false) }
    var showExportModal by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
    var pendingBundleProject by remember { mutableStateOf<SonoraProject?>(null) }

    // Zero-permission Android Photo Pickers (Play Policy Compliant)
    val bgPhotoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri -> uri?.let { vm.importBackgroundUri(it) } }

    val coverPhotoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri -> uri?.let { vm.importCoverUri(it) } }

    // SAF OpenDocument launchers for Audio & LRC/SRT
    val audioPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            vm.importAudioUri(uri)
        }
    }

    val lyricsPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let { vm.importLyricsUri(it) } }

    // SAF CreateDocument for portable .sonora manifest export
    val bundleExporter = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val target = pendingBundleProject
        if (uri != null && target != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                    it.write(vm.exportProjectManifestJson(target))
                }
                vm.showToast("Exported \"${target.name}.sonora\"")
            }
        }
        pendingBundleProject = null
    }

    // Notification permission for Android 13+ background export status notification
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        showExportModal = false
        showExportDialog = true
        vm.startExport()
    }

    LaunchedEffect(toastMessage) {
        toastMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            vm.consumeToast()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(SonoraColors.BgCanvas),
    ) {
        NavHost(navController = navController, startDestination = ROUTE_HUB) {
            composable(ROUTE_HUB) {
                ProjectHubScreen(
                    projects = projects,
                    templates = templates,
                    onOpenProject = { proj ->
                        vm.openProject(proj)
                        navController.navigate(ROUTE_EDITOR)
                    },
                    onQuickStart = { kind ->
                        scope.launch {
                            vm.createQuickStart(kind)
                            navController.navigate(ROUTE_EDITOR)
                        }
                    },
                    onApplyTemplate = { tpl ->
                        vm.applyTemplate(tpl) {
                            navController.navigate(ROUTE_EDITOR)
                        }
                    },
                    onDuplicateProject = vm::duplicateProject,
                    onRenameProject = vm::renameProject,
                    onExportBundle = { proj ->
                        pendingBundleProject = proj
                        bundleExporter.launch("${proj.name.replace(' ', '_')}.sonora.json")
                    },
                    onDeleteProject = vm::deleteProject,
                    onOpenSettings = { showSettings = true },
                )
            }

            composable(ROUTE_EDITOR) {
                val proj = activeProject
                if (proj != null) {
                    StudioEditorScreen(
                        project = proj,
                        fft = fft,
                        isPlaying = isPlaying,
                        loopEnabled = loopEnabled,
                        positionMs = positionMs,
                        timeSec = timeSec,
                        canUndo = canUndo,
                        canRedo = canRedo,
                        hapticsEnabled = preferences.hapticsEnabled,
                        onBack = {
                            vm.pauseAudio()
                            navController.popBackStack()
                        },
                        onUpdateProject = vm::updateActiveProject,
                        onUndo = vm::undo,
                        onRedo = vm::redo,
                        onTogglePlay = vm::togglePlay,
                        onToggleLoop = vm::toggleLoop,
                        onSeek = vm::seekTo,
                        onScrubStateChange = vm::setScrubbing,
                        onScrubPreview = vm::previewScrubFft,
                        onOpenExport = { showExportModal = true },
                        onPickBackgroundPhoto = {
                            bgPhotoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                        onPickCoverPhoto = {
                            coverPhotoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                        onImportAudioFile = {
                            audioPicker.launch(arrayOf("audio/*"))
                        },
                        onImportLrcFile = {
                            lyricsPicker.launch(arrayOf("text/*", "application/octet-stream"))
                        },
                        onSaveTemplate = vm::saveCurrentAsTemplate,
                        onSaveModulation = vm::saveModulation,
                        onRemoveModulation = vm::removeModulation,
                        onAutoExtractPalette = vm::autoExtractPaletteForLayer,
                        onAutoSyncLyrics = vm::autoSyncLyrics,
                        onGenerateSectionLyrics = vm::generateSectionLyrics,
                        onSpreadLyricsEvenly = vm::spreadLyricsEvenly,
                        onShiftAllLyrics = vm::shiftAllLyrics,
                    )
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 84.dp),
        )
    }

    if (showExportModal) {
        ExportModalSheet(
            config = exportConfig,
            durationSec = ((activeProject?.audio?.durationMs ?: com.example.model.DEFAULT_NIGHT_RADIO_DURATION_MS) / 1000L).toInt(),
            onConfigChange = vm::updateExportConfig,
            onStartExport = {
                val isVideoBg = exportConfig.format == com.example.model.ExportFormat.VIDEO_MP4 && exportConfig.runInBackground
                if (isVideoBg && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    showExportModal = false
                    showExportDialog = true
                    vm.startExport()
                }
            },
            onDismiss = { showExportModal = false },
        )
    }

    if (showExportDialog && (exportProgress.isActive || exportProgress.isCompleted || exportProgress.isFailed)) {
        ExportProgressDialog(
            state = exportProgress,
            onCancel = {
                vm.cancelExport()
                showExportDialog = false
            },
            onDismiss = {
                showExportDialog = false
                vm.dismissExportProgress()
            },
        )
    }

    if (showSettings) {
        SettingsDialog(
            preferences = preferences,
            onUpdateHaptics = vm::updateHaptics,
            onUpdateAutoSave = vm::updateAutoSave,
            onUpdateDefaultFps = vm::updateDefaultFps,
            onDismiss = { showSettings = false },
        )
    }
}
