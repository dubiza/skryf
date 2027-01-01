package com.dubiza.skryf.ui

import androidx.compose.ui.text.TextRange
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import com.dubiza.skryf.SkryfApplication
import com.dubiza.skryf.core.model.AuthMode
import com.dubiza.skryf.core.model.ConflictInfo
import com.dubiza.skryf.core.model.LocalGraphData
import com.dubiza.skryf.core.model.NoteDetail
import com.dubiza.skryf.core.model.NoteSummary
import com.dubiza.skryf.core.model.OfflineSearchHit
import com.dubiza.skryf.core.model.OpenTaskEntry
import com.dubiza.skryf.core.model.StoredAuthSession
import com.dubiza.skryf.core.model.SyncStateSnapshot
import com.dubiza.skryf.core.network.AuthSessionStore
import com.dubiza.skryf.core.network.OAuth2PkceManager
import com.dubiza.skryf.core.network.PendingOAuthRequest
import com.dubiza.skryf.core.network.SkryfApiClient
import com.dubiza.skryf.core.storage.DeltaSyncEngine
import com.dubiza.skryf.core.storage.VaultRepository
import com.dubiza.skryf.feature.editor.EditorMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class NavDestination {
    VAULT,
    DAILY,
    SEARCH,
    TASKS_AND_GRAPH,
    SETTINGS,
}

enum class DualPaneMode {
    LIST_EDITOR,
    EDITOR_INSPECTOR,
    SPLIT_NOTES,
}

data class WorkspaceUiState(
    val navDestination: NavDestination = NavDestination.VAULT,
    val dualPaneMode: DualPaneMode = DualPaneMode.LIST_EDITOR,
    val editorMode: EditorMode = EditorMode.LIVE_PREVIEW,
    val notes: List<NoteSummary> = emptyList(),
    val tags: List<Pair<String, Int>> = emptyList(),
    val openTasks: List<OpenTaskEntry> = emptyList(),
    val orphanNotes: List<NoteSummary> = emptyList(),
    val selectedFolder: String? = null,
    val selectedTag: String? = null,
    val searchQuery: String = "",
    val searchOnlineMode: Boolean = false,
    val searchResults: List<OfflineSearchHit> = emptyList(),
    val primaryNotePath: String? = null,
    val primaryDraftText: String = "",
    val primarySelection: TextRange = TextRange.Zero,
    val primaryDetail: NoteDetail? = null,
    val primaryGraph: LocalGraphData? = null,
    val secondarySplitNotePath: String? = null,
    val secondaryDraftText: String = "",
    val secondarySelection: TextRange = TextRange.Zero,
    val secondaryDetail: NoteDetail? = null,
    val compactShowingEditor: Boolean = false,
    val conflictInfo: ConflictInfo? = null,
    val authSession: StoredAuthSession = StoredAuthSession(),
    val syncState: SyncStateSnapshot = SyncStateSnapshot(),
    val pendingOAuth: PendingOAuthRequest? = null,
    val statusMessage: String? = null,
)

class SkryfWorkspaceViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val repository: VaultRepository,
    private val sessionStore: AuthSessionStore,
    private val oauthManager: OAuth2PkceManager,
    private val apiClient: SkryfApiClient,
    private val syncEngine: DeltaSyncEngine?,
    private val onScheduleSync: () -> Unit = {},
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        WorkspaceUiState(
            primaryNotePath = savedStateHandle[KEY_PRIMARY_PATH],
            primaryDraftText = savedStateHandle[KEY_PRIMARY_DRAFT] ?: "",
            primarySelection = TextRange(
                savedStateHandle[KEY_PRIMARY_SEL_START] ?: 0,
                savedStateHandle[KEY_PRIMARY_SEL_END] ?: 0,
            ),
            secondarySplitNotePath = savedStateHandle[KEY_SECONDARY_PATH],
            secondaryDraftText = savedStateHandle[KEY_SECONDARY_DRAFT] ?: "",
            secondarySelection = TextRange(
                savedStateHandle[KEY_SECONDARY_SEL_START] ?: 0,
                savedStateHandle[KEY_SECONDARY_SEL_END] ?: 0,
            ),
            dualPaneMode = savedStateHandle.get<String>(KEY_DUAL_PANE_MODE)
                ?.let { runCatching { DualPaneMode.valueOf(it) }.getOrNull() }
                ?: DualPaneMode.LIST_EDITOR,
            editorMode = savedStateHandle.get<String>(KEY_EDITOR_MODE)
                ?.let { runCatching { EditorMode.valueOf(it) }.getOrNull() }
                ?: EditorMode.LIVE_PREVIEW,
        ),
    )
    val uiState: StateFlow<WorkspaceUiState> = _uiState.asStateFlow()

    private var primarySaveJob: Job? = null
    private var secondarySaveJob: Job? = null
    private var searchJob: Job? = null
    private var primaryLoadGeneration = 0
    private var secondaryLoadGeneration = 0

    init {
        viewModelScope.launch {
            repository.seedStarterNotesIfEmpty()
            refreshAuthAndSyncState()
            refreshVaultLists()

            if (primaryLoadGeneration == 0) {
                val restoredPath = _uiState.value.primaryNotePath
                if (restoredPath != null) {
                    loadPrimaryNote(
                        restoredPath,
                        preserveDraft = _uiState.value.primaryDraftText.isNotEmpty(),
                        expectedGeneration = 0,
                    )
                } else {
                    _uiState.value.notes.firstOrNull()?.path?.let {
                        loadPrimaryNote(it, expectedGeneration = 0)
                    }
                }
            }
            if (secondaryLoadGeneration == 0) {
                _uiState.value.secondarySplitNotePath?.let {
                    loadSecondaryNote(
                        it,
                        preserveDraft = _uiState.value.secondaryDraftText.isNotEmpty(),
                        expectedGeneration = 0,
                    )
                }
            }
        }

        viewModelScope.launch {
            repository.vaultChanged.collect {
                refreshVaultLists()
            }
        }
    }

    fun selectNav(dest: NavDestination) {
        _uiState.update { it.copy(navDestination = dest, compactShowingEditor = false) }
        if (dest == NavDestination.DAILY) {
            viewModelScope.launch {
                val daily = repository.ensureDailyNote()
                openPrimaryNote(daily.path, navigateToEditorOnCompact = true)
            }
        }
    }

    fun setDualPaneMode(mode: DualPaneMode) {
        savedStateHandle[KEY_DUAL_PANE_MODE] = mode.name
        _uiState.update { it.copy(dualPaneMode = mode) }
    }

    fun setEditorMode(mode: EditorMode) {
        savedStateHandle[KEY_EDITOR_MODE] = mode.name
        _uiState.update { it.copy(editorMode = mode) }
    }

    fun closeCompactEditor() {
        _uiState.update { it.copy(compactShowingEditor = false) }
    }

    fun setFolderFilter(folder: String?) {
        _uiState.update { it.copy(selectedFolder = folder) }
        viewModelScope.launch { refreshVaultLists() }
    }

    fun setTagFilter(tag: String?) {
        _uiState.update { it.copy(selectedTag = tag) }
        viewModelScope.launch { refreshVaultLists() }
    }

    fun openPrimaryNote(pathOrTarget: String, navigateToEditorOnCompact: Boolean = true) {
        val gen = ++primaryLoadGeneration
        viewModelScope.launch {
            val resolved = repository.resolveNotePath(pathOrTarget) ?: run {
                val sanitized = if (pathOrTarget.lowercase().endsWith(".md")) pathOrTarget else "$pathOrTarget.md"
                repository.writeNote(sanitized, "# ${pathOrTarget.substringAfterLast('/').removeSuffix(".md")}\n\n").path
            }
            if (gen != primaryLoadGeneration) return@launch
            loadPrimaryNote(resolved, preserveDraft = false, expectedGeneration = gen)
            if (gen == primaryLoadGeneration) {
                _uiState.update { it.copy(compactShowingEditor = navigateToEditorOnCompact) }
            }
        }
    }

    fun openNoteBeside(pathOrTarget: String) {
        val gen = ++secondaryLoadGeneration
        viewModelScope.launch {
            val resolved = repository.resolveNotePath(pathOrTarget) ?: run {
                val sanitized = if (pathOrTarget.lowercase().endsWith(".md")) pathOrTarget else "$pathOrTarget.md"
                repository.writeNote(sanitized, "# ${pathOrTarget.substringAfterLast('/').removeSuffix(".md")}\n\n").path
            }
            if (gen != secondaryLoadGeneration) return@launch
            loadSecondaryNote(resolved, preserveDraft = false, expectedGeneration = gen)
            if (gen == secondaryLoadGeneration) {
                savedStateHandle[KEY_DUAL_PANE_MODE] = DualPaneMode.SPLIT_NOTES.name
                _uiState.update { it.copy(dualPaneMode = DualPaneMode.SPLIT_NOTES) }
            }
        }
    }

    private suspend fun loadPrimaryNote(
        path: String,
        preserveDraft: Boolean = false,
        expectedGeneration: Int? = null,
    ) {
        val targetGen = expectedGeneration ?: ++primaryLoadGeneration
        val detail = repository.getNoteDetail(path) ?: return
        val graph = repository.getLocalGraph(detail.path, maxDepth = 1)
        if (targetGen != primaryLoadGeneration) return
        val draft = if (preserveDraft) _uiState.value.primaryDraftText else detail.content
        val sel = if (preserveDraft) _uiState.value.primarySelection else TextRange(0)

        savedStateHandle[KEY_PRIMARY_PATH] = detail.path
        savedStateHandle[KEY_PRIMARY_DRAFT] = draft
        savedStateHandle[KEY_PRIMARY_SEL_START] = sel.start
        savedStateHandle[KEY_PRIMARY_SEL_END] = sel.end

        _uiState.update {
            it.copy(
                primaryNotePath = detail.path,
                primaryDraftText = draft,
                primarySelection = sel,
                primaryDetail = detail,
                primaryGraph = graph,
                conflictInfo = null,
            )
        }
    }

    private suspend fun loadSecondaryNote(
        path: String,
        preserveDraft: Boolean = false,
        expectedGeneration: Int? = null,
    ) {
        val targetGen = expectedGeneration ?: ++secondaryLoadGeneration
        val detail = repository.getNoteDetail(path) ?: return
        if (targetGen != secondaryLoadGeneration) return
        val draft = if (preserveDraft) _uiState.value.secondaryDraftText else detail.content
        val sel = if (preserveDraft) _uiState.value.secondarySelection else TextRange(0)

        savedStateHandle[KEY_SECONDARY_PATH] = detail.path
        savedStateHandle[KEY_SECONDARY_DRAFT] = draft
        savedStateHandle[KEY_SECONDARY_SEL_START] = sel.start
        savedStateHandle[KEY_SECONDARY_SEL_END] = sel.end

        _uiState.update {
            it.copy(
                secondarySplitNotePath = detail.path,
                secondaryDraftText = draft,
                secondarySelection = sel,
                secondaryDetail = detail,
            )
        }
    }

    fun updatePrimaryDraft(text: String, selection: TextRange) {
        savedStateHandle[KEY_PRIMARY_DRAFT] = text
        savedStateHandle[KEY_PRIMARY_SEL_START] = selection.start
        savedStateHandle[KEY_PRIMARY_SEL_END] = selection.end
        _uiState.update { it.copy(primaryDraftText = text, primarySelection = selection) }

        val path = _uiState.value.primaryNotePath ?: return
        primarySaveJob?.cancel()
        primarySaveJob = viewModelScope.launch {
            delay(400)
            val saved = repository.writeNote(path, text, markDirty = true)
            val graph = repository.getLocalGraph(path, maxDepth = 1)
            _uiState.update { it.copy(primaryDetail = saved, primaryGraph = graph) }
            scheduleDebouncedSync()
        }
    }

    fun updateSecondaryDraft(text: String, selection: TextRange) {
        savedStateHandle[KEY_SECONDARY_DRAFT] = text
        savedStateHandle[KEY_SECONDARY_SEL_START] = selection.start
        savedStateHandle[KEY_SECONDARY_SEL_END] = selection.end
        _uiState.update { it.copy(secondaryDraftText = text, secondarySelection = selection) }

        val path = _uiState.value.secondarySplitNotePath ?: return
        secondarySaveJob?.cancel()
        secondarySaveJob = viewModelScope.launch {
            delay(400)
            val saved = repository.writeNote(path, text, markDirty = true)
            _uiState.update { it.copy(secondaryDetail = saved) }
            scheduleDebouncedSync()
        }
    }

    private var syncDebounceJob: Job? = null

    private fun scheduleDebouncedSync() {
        syncDebounceJob?.cancel()
        syncDebounceJob = viewModelScope.launch {
            delay(2000)
            if (_uiState.value.authSession.mode != AuthMode.OFFLINE_ONLY) {
                onScheduleSync()
            }
        }
    }

    fun createNote(rawPath: String, initialContent: String = "") {
        viewModelScope.launch {
            val normalizedPath = if (rawPath.lowercase().endsWith(".md")) rawPath.trim() else "${rawPath.trim()}.md"
            val title = normalizedPath.substringAfterLast('/').removeSuffix(".md")
            val body = initialContent.ifEmpty { "# $title\n\n" }
            val detail = repository.writeNote(normalizedPath, body, markDirty = true)
            refreshVaultLists()
            openPrimaryNote(detail.path, navigateToEditorOnCompact = true)
            scheduleDebouncedSync()
        }
    }

    fun movePrimaryNote(newPath: String) {
        val current = _uiState.value.primaryNotePath ?: return
        viewModelScope.launch {
            val updatedRefs = repository.moveNote(current, newPath, rewriteLinks = true)
            loadPrimaryNote(newPath, preserveDraft = false)
            refreshVaultLists()
            val msg = if (updatedRefs.isEmpty()) "Moved to $newPath" else "Moved & rewrote links in ${updatedRefs.size} note(s)"
            _uiState.update { it.copy(statusMessage = msg) }
            scheduleDebouncedSync()
        }
    }

    fun deletePrimaryNote() {
        val current = _uiState.value.primaryNotePath ?: return
        viewModelScope.launch {
            repository.deleteNote(current)
            refreshVaultLists()
            val nextPath = _uiState.value.notes.firstOrNull()?.path
            if (nextPath != null) {
                loadPrimaryNote(nextPath)
            } else {
                _uiState.update { it.copy(primaryNotePath = null, primaryDetail = null, primaryDraftText = "", compactShowingEditor = false) }
            }
            scheduleDebouncedSync()
        }
    }

    fun toggleTaskOnNote(path: String, lineNumber: Int) {
        viewModelScope.launch {
            val updated = repository.toggleTaskAtLine(path, lineNumber) ?: return@launch
            if (path == _uiState.value.primaryNotePath) {
                _uiState.update { it.copy(primaryDetail = updated, primaryDraftText = updated.content) }
                savedStateHandle[KEY_PRIMARY_DRAFT] = updated.content
            }
            refreshVaultLists()
            scheduleDebouncedSync()
        }
    }

    fun linkMention(sourcePath: String, targetTitle: String) {
        viewModelScope.launch {
            repository.linkUnlinkedMention(sourcePath, targetTitle)
            _uiState.value.primaryNotePath?.let { loadPrimaryNote(it, preserveDraft = false) }
            _uiState.update { it.copy(statusMessage = "Linked mention in $sourcePath") }
            scheduleDebouncedSync()
        }
    }

    fun quickCaptureToDaily(text: String, asTask: Boolean) {
        if (text.isBlank()) return
        viewModelScope.launch {
            val detail = repository.appendToDailyNote(text.trim(), asTask = asTask)
            if (_uiState.value.primaryNotePath == detail.path) {
                loadPrimaryNote(detail.path, preserveDraft = false)
            }
            refreshVaultLists()
            _uiState.update { it.copy(statusMessage = "Added to ${detail.path}") }
            scheduleDebouncedSync()
        }
    }

    fun captureVoiceAudio(audioBytes: ByteArray, fileName: String = "voice.m4a") {
        viewModelScope.launch {
            val session = _uiState.value.authSession
            if (session.mode != AuthMode.OFFLINE_ONLY && !session.accessToken.isNullOrBlank()) {
                runCatching {
                    apiClient.quickVoice(audioBytes, fileName = fileName, target = "daily")
                }.onSuccess { resp ->
                    _uiState.update { it.copy(statusMessage = "Voice transcribed: ${resp.transcript.orEmpty().take(60)}") }
                    triggerManualSync()
                    return@launch
                }.onFailure { err ->
                    _uiState.update { it.copy(statusMessage = "Voice upload failed (${err.message}); saved note locally") }
                }
            }
            val saved = repository.captureInboxNote(
                title = "Voice Memo ${java.time.LocalDateTime.now().toString().replace(':', '-').take(19)}",
                text = "Audio memo recorded offline (${audioBytes.size / 1024} KB). Connect to a Skryf Worker with Workers AI enabled for Whisper transcription.",
                tags = listOf("inbox", "voice"),
            )
            openPrimaryNote(saved.path, navigateToEditorOnCompact = true)
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(120)
            if (query.isBlank()) {
                _uiState.update { it.copy(searchResults = emptyList()) }
                return@launch
            }
            val online = _uiState.value.searchOnlineMode && _uiState.value.authSession.mode != AuthMode.OFFLINE_ONLY
            if (online) {
                runCatching {
                    val res = apiClient.searchOnline(
                        query = query,
                        mode = "hybrid",
                        folder = _uiState.value.selectedFolder,
                        tag = _uiState.value.selectedTag,
                    )
                    res.results.map {
                        OfflineSearchHit(
                            path = it.path,
                            title = it.title,
                            snippet = it.snippet,
                            rankScore = it.score,
                            tags = it.tags,
                            folder = it.path.substringBeforeLast('/', ""),
                            source = it.sources.joinToString("+"),
                        )
                    }
                }.onSuccess { hits ->
                    _uiState.update { it.copy(searchResults = hits) }
                    return@launch
                }
            }
            val offlineHits = repository.searchOffline(
                query = query,
                folder = _uiState.value.selectedFolder,
                tag = _uiState.value.selectedTag,
            )
            _uiState.update { it.copy(searchResults = offlineHits) }
        }
    }

    fun toggleSearchOnlineMode(enabled: Boolean) {
        _uiState.update { it.copy(searchOnlineMode = enabled) }
        updateSearchQuery(_uiState.value.searchQuery)
    }

    fun openConflictSheet(path: String) {
        viewModelScope.launch {
            val info = repository.getConflictInfo(path)
            _uiState.update { it.copy(conflictInfo = info) }
        }
    }

    fun dismissConflictSheet() {
        _uiState.update { it.copy(conflictInfo = null) }
    }

    fun resolveConflictKeepCurrent(path: String) {
        viewModelScope.launch {
            repository.resolveConflictKeepCurrent(path)
            loadPrimaryNote(path, preserveDraft = false)
            refreshVaultLists()
            _uiState.update { it.copy(conflictInfo = null, statusMessage = "Kept current note") }
            scheduleDebouncedSync()
        }
    }

    fun resolveConflictUseCopy(path: String) {
        viewModelScope.launch {
            repository.resolveConflictUseCopy(path)
            loadPrimaryNote(path, preserveDraft = false)
            refreshVaultLists()
            _uiState.update { it.copy(conflictInfo = null, statusMessage = "Applied conflict copy") }
            scheduleDebouncedSync()
        }
    }

    // --- Authentication, Sync & SAF Settings ---

    fun connectWithPat(serverUrl: String, pat: String) {
        viewModelScope.launch {
            val cleanUrl = serverUrl.trim().trimEnd('/')
            val cleanPat = pat.trim()
            if (cleanUrl.isEmpty() || cleanPat.isEmpty()) {
                _uiState.update { it.copy(statusMessage = "Enter both server URL and token") }
                return@launch
            }
            runCatching {
                apiClient.checkHealth(cleanUrl)
                val session = StoredAuthSession(
                    mode = AuthMode.PERSONAL_ACCESS_TOKEN,
                    serverUrl = cleanUrl,
                    accessToken = cleanPat,
                )
                sessionStore.saveSession(session)
                _uiState.update { it.copy(authSession = session, statusMessage = "Connected with PAT") }
            }.onFailure { err ->
                _uiState.update { it.copy(statusMessage = "Connection failed: ${err.message}") }
                return@launch
            }
            triggerManualSync()
        }
    }

    fun startOAuthSignIn(serverUrl: String, onOpenBrowser: (String) -> Unit) {
        viewModelScope.launch {
            runCatching {
                val pending = oauthManager.beginAuthorization(serverUrl.trim())
                _uiState.update { it.copy(pendingOAuth = pending, statusMessage = "Opening sign-in...") }
                onOpenBrowser(pending.authorizeUrl)
            }.onFailure { err ->
                _uiState.update { it.copy(statusMessage = "OAuth discovery failed: ${err.message}") }
            }
        }
    }

    fun completeOAuthCallback(callbackUrl: String) {
        val pending = _uiState.value.pendingOAuth ?: return
        viewModelScope.launch {
            runCatching {
                val session = oauthManager.exchangeAuthorizationCode(pending, callbackUrl)
                _uiState.update {
                    it.copy(
                        authSession = session,
                        pendingOAuth = null,
                        statusMessage = "Signed in via OAuth 2.1",
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(pendingOAuth = null, statusMessage = "OAuth sign-in failed: ${err.message}") }
                return@launch
            }
            triggerManualSync()
        }
    }

    fun signOut() {
        viewModelScope.launch {
            sessionStore.clearSession()
            _uiState.update {
                it.copy(authSession = StoredAuthSession(), pendingOAuth = null, statusMessage = "Disconnected (local vault preserved)")
            }
        }
    }

    fun setSafFolderUri(uriString: String?) {
        viewModelScope.launch {
            if (uriString == null) {
                repository.database.removeMeta(SkryfApplication.KEY_SAF_TREE_URI)
            } else {
                repository.database.setMeta(SkryfApplication.KEY_SAF_TREE_URI, uriString)
            }
            refreshAuthAndSyncState()
            _uiState.update {
                it.copy(statusMessage = if (uriString != null) "Linked Obsidian shared folder" else "Unlinked SAF folder")
            }
        }
    }

    fun triggerManualSync() {
        val engine = syncEngine ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(syncState = it.syncState.copy(isSyncing = true, lastError = null)) }
            runCatching {
                engine.sync()
            }.onSuccess { summary ->
                refreshAuthAndSyncState()
                refreshVaultLists()
                _uiState.value.primaryNotePath?.let { loadPrimaryNote(it, preserveDraft = false) }
                _uiState.update {
                    it.copy(
                        syncState = it.syncState.copy(isSyncing = false, lastError = null),
                        statusMessage = "Synced · ↓${summary.pulled} ↑${summary.pushed} ⇄${summary.merged} !${summary.conflicts}",
                    )
                }
            }.onFailure { err ->
                val message = err.message ?: "Sync error"
                repository.database.setMeta("last_error", message)
                _uiState.update {
                    it.copy(
                        syncState = it.syncState.copy(isSyncing = false, lastError = message),
                        statusMessage = "Sync failed: $message",
                    )
                }
            }
        }
    }

    fun rebuildLocalIndex() {
        viewModelScope.launch {
            val count = repository.rebuildIndexFromDisk()
            refreshVaultLists()
            _uiState.update { it.copy(statusMessage = "Rebuilt FTS5 index ($count files)") }
        }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    private suspend fun refreshAuthAndSyncState() {
        val session = sessionStore.loadSession() ?: StoredAuthSession()
        val lastSeq = repository.database.getLastSeq()
        val lastSyncedAt = repository.database.getMeta("last_synced_at_ms")?.toLongOrNull()
        val pendingCount = repository.database.countPendingOps()
        val conflictCount = repository.database.countConflicts()
        val lastError = repository.database.getMeta("last_error")
        val safUri = repository.database.getMeta(SkryfApplication.KEY_SAF_TREE_URI)
        _uiState.update {
            it.copy(
                authSession = session,
                syncState = SyncStateSnapshot(
                    lastSeq = lastSeq,
                    lastSyncedAtMs = lastSyncedAt,
                    pendingOpsCount = pendingCount,
                    conflictCount = conflictCount,
                    isSyncing = it.syncState.isSyncing,
                    lastError = lastError,
                    safFolderUri = safUri,
                ),
            )
        }
    }

    private suspend fun refreshVaultLists() {
        val state = _uiState.value
        val notes = repository.listNotes(folder = state.selectedFolder, tag = state.selectedTag)
        val tags = repository.listAllTags()
        val tasks = repository.listOpenTasks()
        val orphans = repository.listOrphanNotes()
        val pending = repository.database.countPendingOps()
        val conflicts = repository.database.countConflicts()
        _uiState.update {
            it.copy(
                notes = notes,
                tags = tags,
                openTasks = tasks,
                orphanNotes = orphans,
                syncState = it.syncState.copy(pendingOpsCount = pending, conflictCount = conflicts),
            )
        }
    }

    companion object {
        private const val KEY_PRIMARY_PATH = "primary_note_path"
        private const val KEY_PRIMARY_DRAFT = "primary_draft_text"
        private const val KEY_PRIMARY_SEL_START = "primary_sel_start"
        private const val KEY_PRIMARY_SEL_END = "primary_sel_end"
        private const val KEY_SECONDARY_PATH = "secondary_note_path"
        private const val KEY_SECONDARY_DRAFT = "secondary_draft_text"
        private const val KEY_SECONDARY_SEL_START = "secondary_sel_start"
        private const val KEY_SECONDARY_SEL_END = "secondary_sel_end"
        private const val KEY_DUAL_PANE_MODE = "dual_pane_mode"
        private const val KEY_EDITOR_MODE = "editor_mode"

        fun factory(app: SkryfApplication, onScheduleSync: () -> Unit): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(
                    modelClass: Class<T>,
                    extras: androidx.lifecycle.viewmodel.CreationExtras,
                ): T {
                    val savedStateHandle = extras.createSavedStateHandle()
                    return SkryfWorkspaceViewModel(
                        savedStateHandle = savedStateHandle,
                        repository = app.vaultRepository,
                        sessionStore = app.credentialStore,
                        oauthManager = app.oauthManager,
                        apiClient = app.apiClient,
                        syncEngine = app.syncEngine,
                        onScheduleSync = onScheduleSync,
                    ) as T
                }
            }
    }
}
