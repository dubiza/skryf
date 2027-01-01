package com.dubiza.skryf.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.outlined.ViewSidebar
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material.icons.outlined.VerticalSplit
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dubiza.skryf.core.model.AuthMode
import com.dubiza.skryf.feature.editor.EditorMode
import com.dubiza.skryf.feature.editor.MarkdownReadingView
import com.dubiza.skryf.feature.editor.SkryfNoteEditor
import com.dubiza.skryf.ui.adaptive.DevicePosture
import com.dubiza.skryf.ui.components.ConflictResolutionSheet
import com.dubiza.skryf.ui.components.KnowledgeInspectorPane
import com.dubiza.skryf.ui.components.TabletopCaptureDeck
import com.dubiza.skryf.ui.screens.SearchPane
import com.dubiza.skryf.ui.screens.SettingsScreen
import com.dubiza.skryf.ui.screens.TasksAndOrphansPane
import com.dubiza.skryf.ui.screens.VaultBrowserPane

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkryfAdaptiveApp(
    state: WorkspaceUiState,
    posture: DevicePosture,
    isRecordingVoice: Boolean,
    onSelectNav: (NavDestination) -> Unit,
    onSetDualPaneMode: (DualPaneMode) -> Unit,
    onSetEditorMode: (EditorMode) -> Unit,
    onCloseCompactEditor: () -> Unit,
    onSelectFolder: (String?) -> Unit,
    onSelectTag: (String?) -> Unit,
    onOpenNote: (String) -> Unit,
    onOpenNoteBeside: (String) -> Unit,
    onCreateNote: (String) -> Unit,
    onPrimaryEdit: (String, androidx.compose.ui.text.TextRange) -> Unit,
    onSecondaryEdit: (String, androidx.compose.ui.text.TextRange) -> Unit,
    onMovePrimaryNote: (String) -> Unit,
    onDeletePrimaryNote: () -> Unit,
    onToggleTask: (String, Int) -> Unit,
    onLinkMention: (String, String) -> Unit,
    onQuickCaptureDaily: (String, Boolean) -> Unit,
    onToggleVoiceRecording: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleSearchOnline: (Boolean) -> Unit,
    onOpenConflictSheet: (String) -> Unit,
    onDismissConflictSheet: () -> Unit,
    onKeepCurrentConflict: (String) -> Unit,
    onUseCopyConflict: (String) -> Unit,
    onStartOAuth: (String) -> Unit,
    onConnectPat: (String, String) -> Unit,
    onSignOut: () -> Unit,
    onSyncNow: () -> Unit,
    onPickSafFolder: () -> Unit,
    onUnlinkSafFolder: () -> Unit,
    onRebuildIndex: () -> Unit,
    onClearStatusMessage: () -> Unit,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    var showCompactInspectorSheet by remember { mutableStateOf(false) }
    var showMoveDialog by remember { mutableStateOf(false) }
    var moveTargetPath by remember { mutableStateOf("") }

    LaunchedEffect(state.statusMessage) {
        state.statusMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            onClearStatusMessage()
        }
    }

    val isDualPaneCapable = posture is DevicePosture.BookPosture || posture is DevicePosture.ExpandedLandscape

    NavigationSuiteScaffold(
        navigationSuiteItems = {
            item(
                selected = state.navDestination == NavDestination.VAULT,
                onClick = { onSelectNav(NavDestination.VAULT) },
                icon = { Icon(Icons.Outlined.Folder, contentDescription = "Vault") },
                label = { Text("Vault") },
            )
            item(
                selected = state.navDestination == NavDestination.DAILY,
                onClick = { onSelectNav(NavDestination.DAILY) },
                icon = { Icon(Icons.Outlined.Today, contentDescription = "Daily") },
                label = { Text("Daily") },
            )
            item(
                selected = state.navDestination == NavDestination.SEARCH,
                onClick = { onSelectNav(NavDestination.SEARCH) },
                icon = { Icon(Icons.Outlined.Search, contentDescription = "Search") },
                label = { Text("Search") },
            )
            item(
                selected = state.navDestination == NavDestination.TASKS_AND_GRAPH,
                onClick = { onSelectNav(NavDestination.TASKS_AND_GRAPH) },
                icon = { Icon(Icons.Outlined.CheckCircle, contentDescription = "Tasks") },
                label = { Text("Tasks") },
            )
            item(
                selected = state.navDestination == NavDestination.SETTINGS,
                onClick = { onSelectNav(NavDestination.SETTINGS) },
                icon = { Icon(Icons.Outlined.Settings, contentDescription = "Settings") },
                label = { Text("Settings") },
            )
        },
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = state.primaryDetail?.title ?: "Skryf",
                            maxLines = 1,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    navigationIcon = {
                        if (!isDualPaneCapable && posture !is DevicePosture.TabletopPosture && state.compactShowingEditor) {
                            IconButton(onClick = onCloseCompactEditor) {
                                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back to vault")
                            }
                        }
                    },
                    actions = {
                        if (isDualPaneCapable && state.navDestination != NavDestination.SETTINGS) {
                            FilterChip(
                                selected = state.dualPaneMode == DualPaneMode.LIST_EDITOR,
                                onClick = { onSetDualPaneMode(DualPaneMode.LIST_EDITOR) },
                                label = { Text("List") },
                            )
                            FilterChip(
                                selected = state.dualPaneMode == DualPaneMode.EDITOR_INSPECTOR,
                                onClick = { onSetDualPaneMode(DualPaneMode.EDITOR_INSPECTOR) },
                                label = { Icon(Icons.Outlined.Hub, contentDescription = "Inspector") },
                            )
                            FilterChip(
                                selected = state.dualPaneMode == DualPaneMode.SPLIT_NOTES,
                                onClick = { onSetDualPaneMode(DualPaneMode.SPLIT_NOTES) },
                                label = { Icon(Icons.Outlined.VerticalSplit, contentDescription = "Split notes") },
                            )
                        } else if (!isDualPaneCapable && state.compactShowingEditor && state.primaryDetail != null) {
                            IconButton(onClick = { showCompactInspectorSheet = true }) {
                                Icon(Icons.AutoMirrored.Outlined.ViewSidebar, contentDescription = "Inspect backlinks")
                            }
                        }
                        if (state.primaryDetail != null) {
                            IconButton(
                                onClick = {
                                    moveTargetPath = state.primaryDetail.path
                                    showMoveDialog = true
                                },
                            ) {
                                Icon(Icons.AutoMirrored.Outlined.DriveFileMove, contentDescription = "Move/rename note")
                            }
                            IconButton(onClick = onDeletePrimaryNote) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete note")
                            }
                        }
                        if (state.authSession.mode != AuthMode.OFFLINE_ONLY) {
                            IconButton(onClick = onSyncNow) {
                                Icon(Icons.Outlined.Sync, contentDescription = "Sync now")
                            }
                        }
                    },
                )
            },
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                when (posture) {
                    is DevicePosture.TabletopPosture -> {
                        TabletopWorkspace(
                            state = state,
                            posture = posture,
                            isRecordingVoice = isRecordingVoice,
                            onToggleRecording = onToggleVoiceRecording,
                            onQuickCaptureDaily = onQuickCaptureDaily,
                            onToggleTask = { line ->
                                state.primaryNotePath?.let { onToggleTask(it, line) }
                            },
                            onOpenNote = onOpenNote,
                            onTagClick = { tag ->
                                onSelectTag(tag)
                                onSelectNav(NavDestination.VAULT)
                            },
                            onOpenDaily = { onSelectNav(NavDestination.DAILY) },
                        )
                    }

                    is DevicePosture.BookPosture, DevicePosture.ExpandedLandscape -> {
                        DualPaneWorkspace(
                            state = state,
                            posture = posture,
                            onSelectFolder = onSelectFolder,
                            onSelectTag = onSelectTag,
                            onOpenNote = onOpenNote,
                            onOpenNoteBeside = onOpenNoteBeside,
                            onCreateNote = onCreateNote,
                            onPrimaryEdit = onPrimaryEdit,
                            onSecondaryEdit = onSecondaryEdit,
                            onSetEditorMode = onSetEditorMode,
                            onLinkMention = onLinkMention,
                            onToggleTask = onToggleTask,
                            onSearchQueryChange = onSearchQueryChange,
                            onToggleSearchOnline = onToggleSearchOnline,
                            onOpenConflictSheet = onOpenConflictSheet,
                            onStartOAuth = onStartOAuth,
                            onConnectPat = onConnectPat,
                            onSignOut = onSignOut,
                            onSyncNow = onSyncNow,
                            onPickSafFolder = onPickSafFolder,
                            onUnlinkSafFolder = onUnlinkSafFolder,
                            onRebuildIndex = onRebuildIndex,
                            onToggleVoiceRecording = onToggleVoiceRecording,
                        )
                    }

                    DevicePosture.NormalCompact -> {
                        BackHandler(enabled = state.compactShowingEditor) {
                            onCloseCompactEditor()
                        }
                        if (state.compactShowingEditor && state.primaryNotePath != null) {
                            Column(modifier = Modifier.fillMaxSize()) {
                                ConflictBannerIfPresent(state, onOpenConflictSheet)
                                SkryfNoteEditor(
                                    notePath = state.primaryNotePath,
                                    text = state.primaryDraftText,
                                    selection = state.primarySelection,
                                    mode = state.editorMode,
                                    allNotes = state.notes,
                                    allTags = state.tags,
                                    onTextAndSelectionChange = onPrimaryEdit,
                                    onModeChange = onSetEditorMode,
                                    onWikiLinkClick = onOpenNote,
                                    onTagClick = { tag ->
                                        onSelectTag(tag)
                                        onSelectNav(NavDestination.VAULT)
                                    },
                                    onVoiceCapture = onToggleVoiceRecording,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        } else {
                            NavPaneContent(
                                state = state,
                                canSplitBeside = false,
                                onSelectFolder = onSelectFolder,
                                onSelectTag = onSelectTag,
                                onOpenNote = onOpenNote,
                                onOpenNoteBeside = onOpenNoteBeside,
                                onCreateNote = onCreateNote,
                                onToggleTask = onToggleTask,
                                onSearchQueryChange = onSearchQueryChange,
                                onToggleSearchOnline = onToggleSearchOnline,
                                onStartOAuth = onStartOAuth,
                                onConnectPat = onConnectPat,
                                onSignOut = onSignOut,
                                onSyncNow = onSyncNow,
                                onPickSafFolder = onPickSafFolder,
                                onUnlinkSafFolder = onUnlinkSafFolder,
                                onRebuildIndex = onRebuildIndex,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showCompactInspectorSheet) {
        ModalBottomSheet(onDismissRequest = { showCompactInspectorSheet = false }) {
            KnowledgeInspectorPane(
                detail = state.primaryDetail,
                graph = state.primaryGraph,
                canSplitBeside = false,
                onOpenNote = {
                    showCompactInspectorSheet = false
                    onOpenNote(it)
                },
                onOpenBeside = { },
                onLinkMention = onLinkMention,
            )
        }
    }

    state.conflictInfo?.let { conflict ->
        ConflictResolutionSheet(
            conflict = conflict,
            sideBySide = isDualPaneCapable,
            onKeepCurrent = { onKeepCurrentConflict(conflict.notePath) },
            onUseConflictCopy = { onUseCopyConflict(conflict.notePath) },
            onOpenBeside = {
                onDismissConflictSheet()
                onOpenNoteBeside(conflict.conflictCopyPath)
            },
            onDismiss = onDismissConflictSheet,
        )
    }

    if (showMoveDialog) {
        AlertDialog(
            onDismissRequest = { showMoveDialog = false },
            title = { Text("Move / Rename Note") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Incoming [[wikilinks]] across your local vault will be rewritten automatically.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = moveTargetPath,
                        onValueChange = { moveTargetPath = it },
                        label = { Text("New vault path") },
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (moveTargetPath.isNotBlank()) {
                            onMovePrimaryNote(moveTargetPath.trim())
                            showMoveDialog = false
                        }
                    },
                ) { Text("Move") }
            },
            dismissButton = {
                TextButton(onClick = { showMoveDialog = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun ConflictBannerIfPresent(state: WorkspaceUiState, onOpenConflictSheet: (String) -> Unit) {
    val detail = state.primaryDetail ?: return
    if (detail.conflictCopyPath == null) return
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                Text("Conflict copy saved", style = MaterialTheme.typography.labelLarge)
            }
            TextButton(onClick = { onOpenConflictSheet(detail.path) }) {
                Text("Compare & Resolve")
            }
        }
    }
}

@Composable
private fun DualPaneWorkspace(
    state: WorkspaceUiState,
    posture: DevicePosture,
    onSelectFolder: (String?) -> Unit,
    onSelectTag: (String?) -> Unit,
    onOpenNote: (String) -> Unit,
    onOpenNoteBeside: (String) -> Unit,
    onCreateNote: (String) -> Unit,
    onPrimaryEdit: (String, androidx.compose.ui.text.TextRange) -> Unit,
    onSecondaryEdit: (String, androidx.compose.ui.text.TextRange) -> Unit,
    onSetEditorMode: (EditorMode) -> Unit,
    onLinkMention: (String, String) -> Unit,
    onToggleTask: (String, Int) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleSearchOnline: (Boolean) -> Unit,
    onOpenConflictSheet: (String) -> Unit,
    onStartOAuth: (String) -> Unit,
    onConnectPat: (String, String) -> Unit,
    onSignOut: () -> Unit,
    onSyncNow: () -> Unit,
    onPickSafFolder: () -> Unit,
    onUnlinkSafFolder: () -> Unit,
    onRebuildIndex: () -> Unit,
    onToggleVoiceRecording: () -> Unit,
) {
    if (state.navDestination == NavDestination.SETTINGS) {
        SettingsScreen(
            authSession = state.authSession,
            syncState = state.syncState,
            onStartOAuth = onStartOAuth,
            onConnectPat = onConnectPat,
            onSignOut = onSignOut,
            onSyncNow = onSyncNow,
            onPickSafFolder = onPickSafFolder,
            onUnlinkSafFolder = onUnlinkSafFolder,
            onRebuildIndex = onRebuildIndex,
        )
        return
    }

    val density = LocalDensity.current
    var containerWindowX by remember { mutableIntStateOf(0) }
    var containerWidthPx by remember { mutableIntStateOf(0) }

    val hingeSpacerWidthDp = if (posture is DevicePosture.BookPosture) {
        with(density) { posture.hingeBoundsPx.width.coerceAtLeast(16).toDp() }
    } else {
        1.dp
    }

    // Align the pane split strictly to the physical hinge when BookPosture provides bounds
    val leftWeight = if (posture is DevicePosture.BookPosture && containerWidthPx > 0) {
        val hingeLeftInContainer = (posture.hingeBoundsPx.left - containerWindowX).coerceIn(100, containerWidthPx - 100)
        val remaining = (containerWidthPx - posture.hingeBoundsPx.width).coerceAtLeast(1)
        (hingeLeftInContainer.toFloat() / remaining.toFloat()).coerceIn(0.25f, 0.75f)
    } else {
        when (state.dualPaneMode) {
            DualPaneMode.LIST_EDITOR -> 0.36f
            DualPaneMode.EDITOR_INSPECTOR -> 0.62f
            DualPaneMode.SPLIT_NOTES -> 0.5f
        }
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                containerWindowX = coords.positionInWindow().x.toInt()
                containerWidthPx = coords.size.width
            },
    ) {
        // Left Pane
        Box(modifier = Modifier.weight(leftWeight).fillMaxHeight()) {
            when (state.dualPaneMode) {
                DualPaneMode.LIST_EDITOR -> NavPaneContent(
                    state = state,
                    canSplitBeside = true,
                    onSelectFolder = onSelectFolder,
                    onSelectTag = onSelectTag,
                    onOpenNote = onOpenNote,
                    onOpenNoteBeside = onOpenNoteBeside,
                    onCreateNote = onCreateNote,
                    onToggleTask = onToggleTask,
                    onSearchQueryChange = onSearchQueryChange,
                    onToggleSearchOnline = onToggleSearchOnline,
                    onStartOAuth = onStartOAuth,
                    onConnectPat = onConnectPat,
                    onSignOut = onSignOut,
                    onSyncNow = onSyncNow,
                    onPickSafFolder = onPickSafFolder,
                    onUnlinkSafFolder = onUnlinkSafFolder,
                    onRebuildIndex = onRebuildIndex,
                )

                DualPaneMode.EDITOR_INSPECTOR, DualPaneMode.SPLIT_NOTES -> {
                    if (state.primaryNotePath != null) {
                        Column(modifier = Modifier.fillMaxSize()) {
                            ConflictBannerIfPresent(state, onOpenConflictSheet)
                            SkryfNoteEditor(
                                notePath = state.primaryNotePath,
                                text = state.primaryDraftText,
                                selection = state.primarySelection,
                                mode = state.editorMode,
                                allNotes = state.notes,
                                allTags = state.tags,
                                onTextAndSelectionChange = onPrimaryEdit,
                                onModeChange = onSetEditorMode,
                                onWikiLinkClick = onOpenNoteBeside,
                                onTagClick = { onSelectTag(it) },
                                onVoiceCapture = onToggleVoiceRecording,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        // Physical Hinge Avoidance Spacer / Divider
        if (posture is DevicePosture.BookPosture) {
            Box(modifier = Modifier.width(hingeSpacerWidthDp).fillMaxHeight(), contentAlignment = Alignment.Center) {
                VerticalDivider()
            }
        } else {
            VerticalDivider()
        }

        // Right Pane
        Box(modifier = Modifier.weight(1f - leftWeight).fillMaxHeight()) {
            when (state.dualPaneMode) {
                DualPaneMode.LIST_EDITOR -> {
                    if (state.primaryNotePath != null) {
                        Column(modifier = Modifier.fillMaxSize()) {
                            ConflictBannerIfPresent(state, onOpenConflictSheet)
                            SkryfNoteEditor(
                                notePath = state.primaryNotePath,
                                text = state.primaryDraftText,
                                selection = state.primarySelection,
                                mode = state.editorMode,
                                allNotes = state.notes,
                                allTags = state.tags,
                                onTextAndSelectionChange = onPrimaryEdit,
                                onModeChange = onSetEditorMode,
                                onWikiLinkClick = onOpenNoteBeside,
                                onTagClick = { onSelectTag(it) },
                                onVoiceCapture = onToggleVoiceRecording,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("Select or create a note to start writing.")
                        }
                    }
                }

                DualPaneMode.EDITOR_INSPECTOR -> KnowledgeInspectorPane(
                    detail = state.primaryDetail,
                    graph = state.primaryGraph,
                    canSplitBeside = true,
                    onOpenNote = onOpenNote,
                    onOpenBeside = onOpenNoteBeside,
                    onLinkMention = onLinkMention,
                    modifier = Modifier.fillMaxSize(),
                )

                DualPaneMode.SPLIT_NOTES -> {
                    val splitPath = state.secondarySplitNotePath
                    if (splitPath != null) {
                        SkryfNoteEditor(
                            notePath = splitPath,
                            text = state.secondaryDraftText,
                            selection = state.secondarySelection,
                            mode = state.editorMode,
                            allNotes = state.notes,
                            allTags = state.tags,
                            onTextAndSelectionChange = onSecondaryEdit,
                            onModeChange = onSetEditorMode,
                            onWikiLinkClick = onOpenNote,
                            onTagClick = { onSelectTag(it) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                            Text("Tap any [[wikilink]] or the split icon to open a second note across the fold.")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TabletopWorkspace(
    state: WorkspaceUiState,
    posture: DevicePosture.TabletopPosture,
    isRecordingVoice: Boolean,
    onToggleRecording: () -> Unit,
    onQuickCaptureDaily: (String, Boolean) -> Unit,
    onToggleTask: (Int) -> Unit,
    onOpenNote: (String) -> Unit,
    onTagClick: (String) -> Unit,
    onOpenDaily: () -> Unit,
) {
    val density = LocalDensity.current
    var containerWindowY by remember { mutableIntStateOf(0) }
    val topHeightDp = with(density) {
        (posture.hingeBoundsPx.top - containerWindowY).coerceAtLeast(180).toDp()
    }
    val hingeHeightDp = with(density) {
        posture.hingeBoundsPx.height.coerceAtLeast(12).toDp()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                containerWindowY = coords.positionInWindow().y.toInt()
            },
    ) {
        // Upper screen half: hands-free reading view above the crease
        Box(modifier = Modifier.fillMaxWidth().height(topHeightDp)) {
            MarkdownReadingView(
                markdown = state.primaryDraftText,
                onWikiLinkClick = onOpenNote,
                onTagClick = onTagClick,
                onToggleTask = onToggleTask,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(modifier = Modifier.height(hingeHeightDp))
        // Lower screen half: resting on desk with voice + quick capture controls
        TabletopCaptureDeck(
            note = state.primaryDetail,
            isRecording = isRecordingVoice,
            onToggleRecording = onToggleRecording,
            onQuickCapture = onQuickCaptureDaily,
            onToggleTask = onToggleTask,
            onOpenDaily = onOpenDaily,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun NavPaneContent(
    state: WorkspaceUiState,
    canSplitBeside: Boolean,
    onSelectFolder: (String?) -> Unit,
    onSelectTag: (String?) -> Unit,
    onOpenNote: (String) -> Unit,
    onOpenNoteBeside: (String) -> Unit,
    onCreateNote: (String) -> Unit,
    onToggleTask: (String, Int) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleSearchOnline: (Boolean) -> Unit,
    onStartOAuth: (String) -> Unit,
    onConnectPat: (String, String) -> Unit,
    onSignOut: () -> Unit,
    onSyncNow: () -> Unit,
    onPickSafFolder: () -> Unit,
    onUnlinkSafFolder: () -> Unit,
    onRebuildIndex: () -> Unit,
) {
    when (state.navDestination) {
        NavDestination.VAULT, NavDestination.DAILY -> VaultBrowserPane(
            notes = state.notes,
            allTags = state.tags,
            selectedFolder = state.selectedFolder,
            selectedTag = state.selectedTag,
            activeNotePath = state.primaryNotePath,
            canSplitBeside = canSplitBeside,
            onSelectFolder = onSelectFolder,
            onSelectTag = onSelectTag,
            onOpenNote = onOpenNote,
            onOpenBeside = onOpenNoteBeside,
            onCreateNote = onCreateNote,
        )

        NavDestination.SEARCH -> SearchPane(
            query = state.searchQuery,
            onlineHybrid = state.searchOnlineMode,
            canSearchOnline = state.authSession.mode != AuthMode.OFFLINE_ONLY,
            results = state.searchResults,
            canSplitBeside = canSplitBeside,
            onQueryChange = onSearchQueryChange,
            onToggleOnlineHybrid = onToggleSearchOnline,
            onOpenNote = onOpenNote,
            onOpenBeside = onOpenNoteBeside,
        )

        NavDestination.TASKS_AND_GRAPH -> TasksAndOrphansPane(
            openTasks = state.openTasks,
            orphans = state.orphanNotes,
            onToggleTask = onToggleTask,
            onOpenNote = onOpenNote,
        )

        NavDestination.SETTINGS -> SettingsScreen(
            authSession = state.authSession,
            syncState = state.syncState,
            onStartOAuth = onStartOAuth,
            onConnectPat = onConnectPat,
            onSignOut = onSignOut,
            onSyncNow = onSyncNow,
            onPickSafFolder = onPickSafFolder,
            onUnlinkSafFolder = onUnlinkSafFolder,
            onRebuildIndex = onRebuildIndex,
        )
    }
}
