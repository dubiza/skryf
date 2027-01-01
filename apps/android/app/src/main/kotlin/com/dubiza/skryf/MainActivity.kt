package com.dubiza.skryf

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.dubiza.skryf.core.storage.SyncScheduler
import com.dubiza.skryf.ui.SkryfAdaptiveApp
import com.dubiza.skryf.ui.SkryfWorkspaceViewModel
import com.dubiza.skryf.ui.adaptive.rememberDevicePosture
import com.dubiza.skryf.ui.theme.SkryfTheme
import java.io.File

class MainActivity : ComponentActivity() {

    private val viewModel: SkryfWorkspaceViewModel by viewModels {
        SkryfWorkspaceViewModel.factory(
            app = application as SkryfApplication,
            onScheduleSync = { SyncScheduler.enqueueImmediateSync(applicationContext) },
        )
    }

    private var isRecordingVoice by mutableStateOf(false)
    private var mediaRecorder: MediaRecorder? = null
    private var activeVoiceFile: File? = null

    private val safTreeLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { contentResolver.takePersistableUriPermission(uri, flags) }
            viewModel.setSafFolderUri(uri.toString())
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startVoiceRecording()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        handleOAuthIntent(intent)

        setContent {
            SkryfTheme {
                val state by viewModel.uiState.collectAsState()
                val posture by rememberDevicePosture(this)

                SkryfAdaptiveApp(
                    state = state,
                    posture = posture,
                    isRecordingVoice = isRecordingVoice,
                    onSelectNav = viewModel::selectNav,
                    onSetDualPaneMode = viewModel::setDualPaneMode,
                    onSetEditorMode = viewModel::setEditorMode,
                    onCloseCompactEditor = viewModel::closeCompactEditor,
                    onSelectFolder = viewModel::setFolderFilter,
                    onSelectTag = viewModel::setTagFilter,
                    onOpenNote = { viewModel.openPrimaryNote(it) },
                    onOpenNoteBeside = viewModel::openNoteBeside,
                    onCreateNote = viewModel::createNote,
                    onPrimaryEdit = viewModel::updatePrimaryDraft,
                    onSecondaryEdit = viewModel::updateSecondaryDraft,
                    onMovePrimaryNote = viewModel::movePrimaryNote,
                    onDeletePrimaryNote = viewModel::deletePrimaryNote,
                    onToggleTask = viewModel::toggleTaskOnNote,
                    onLinkMention = viewModel::linkMention,
                    onQuickCaptureDaily = viewModel::quickCaptureToDaily,
                    onToggleVoiceRecording = ::toggleVoiceRecording,
                    onSearchQueryChange = viewModel::updateSearchQuery,
                    onToggleSearchOnline = viewModel::toggleSearchOnlineMode,
                    onOpenConflictSheet = viewModel::openConflictSheet,
                    onDismissConflictSheet = viewModel::dismissConflictSheet,
                    onKeepCurrentConflict = viewModel::resolveConflictKeepCurrent,
                    onUseCopyConflict = viewModel::resolveConflictUseCopy,
                    onStartOAuth = { serverUrl ->
                        viewModel.startOAuthSignIn(serverUrl) { authUrl ->
                            CustomTabsIntent.Builder().build().launchUrl(this, Uri.parse(authUrl))
                        }
                    },
                    onConnectPat = viewModel::connectWithPat,
                    onSignOut = viewModel::signOut,
                    onSyncNow = viewModel::triggerManualSync,
                    onPickSafFolder = { safTreeLauncher.launch(null) },
                    onUnlinkSafFolder = { viewModel.setSafFolderUri(null) },
                    onRebuildIndex = viewModel::rebuildLocalIndex,
                    onClearStatusMessage = viewModel::clearStatusMessage,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOAuthIntent(intent)
    }

    private fun handleOAuthIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "com.dubiza.skryf" && data.host == "oauth2redirect") {
            viewModel.completeOAuthCallback(data.toString())
        }
    }

    private fun toggleVoiceRecording() {
        if (isRecordingVoice) {
            stopAndSubmitVoiceRecording()
            return
        }
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            startVoiceRecording()
        } else {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    @Suppress("DEPRECATION")
    private fun startVoiceRecording() {
        val outFile = File(cacheDir, "skryf-voice-${System.currentTimeMillis()}.m4a")
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            MediaRecorder()
        }
        runCatching {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setOutputFile(outFile.absolutePath)
            recorder.prepare()
            recorder.start()
            mediaRecorder = recorder
            activeVoiceFile = outFile
            isRecordingVoice = true
        }.onFailure {
            runCatching { recorder.release() }
            outFile.delete()
        }
    }

    private fun stopAndSubmitVoiceRecording() {
        val recorder = mediaRecorder
        val file = activeVoiceFile
        mediaRecorder = null
        activeVoiceFile = null
        isRecordingVoice = false

        runCatching {
            recorder?.stop()
            recorder?.release()
        }
        if (file != null && file.isFile && file.length() > 0) {
            val bytes = file.readBytes()
            file.delete()
            viewModel.captureVoiceAudio(bytes, fileName = "voice.m4a")
        }
    }

    override fun onDestroy() {
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
        activeVoiceFile?.delete()
        super.onDestroy()
    }
}
