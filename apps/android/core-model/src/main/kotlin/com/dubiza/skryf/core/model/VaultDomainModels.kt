package com.dubiza.skryf.core.model

import kotlinx.serialization.Serializable

data class NoteSummary(
    val path: String,
    val title: String,
    val basename: String,
    val folder: String,
    val tags: List<String>,
    val aliases: List<String>,
    val wordCount: Int,
    val mtimeMs: Long,
    val sha256: String,
    val dirty: Boolean,
    val hasConflict: Boolean,
    val conflictCopyPath: String?,
)

data class BacklinkEntry(
    val sourcePath: String,
    val sourceTitle: String,
    val lineNumber: Int,
    val snippet: String,
    val heading: String?,
    val isEmbed: Boolean,
)

data class OutgoingLinkEntry(
    val targetRaw: String,
    val targetPath: String?,
    val heading: String?,
    val alias: String?,
    val isEmbed: Boolean,
    val lineNumber: Int,
    val snippet: String,
)

data class UnlinkedMention(
    val sourcePath: String,
    val sourceTitle: String,
    val snippet: String,
)

data class NoteDetail(
    val path: String,
    val title: String,
    val basename: String,
    val content: String,
    val sha256: String,
    val mtimeMs: Long,
    val tags: List<String>,
    val aliases: List<String>,
    val frontmatterJson: String,
    val headings: List<ParsedHeading>,
    val tasks: List<ParsedTask>,
    val outgoingLinks: List<OutgoingLinkEntry>,
    val backlinks: List<BacklinkEntry>,
    val unlinkedMentions: List<UnlinkedMention>,
    val dirty: Boolean,
    val conflictCopyPath: String?,
)

data class OpenTaskEntry(
    val path: String,
    val noteTitle: String,
    val text: String,
    val completed: Boolean,
    val lineNumber: Int,
)

data class OfflineSearchHit(
    val path: String,
    val title: String,
    val snippet: String,
    val rankScore: Double,
    val tags: List<String>,
    val folder: String,
    val source: String = "keyword",
)

data class LocalGraphNode(
    val path: String,
    val label: String,
    val hop: Int,
)

data class LocalGraphEdge(
    val sourcePath: String,
    val targetPath: String,
)

data class LocalGraphData(
    val centerPath: String,
    val nodes: List<LocalGraphNode>,
    val edges: List<LocalGraphEdge>,
)

data class SyncStateSnapshot(
    val lastSeq: Long = 0L,
    val lastSyncedAtMs: Long? = null,
    val pendingOpsCount: Int = 0,
    val conflictCount: Int = 0,
    val isSyncing: Boolean = false,
    val lastError: String? = null,
    val safFolderUri: String? = null,
)

data class ConflictInfo(
    val notePath: String,
    val conflictCopyPath: String,
    val currentText: String,
    val conflictText: String,
)

@Serializable
enum class AuthMode {
    OFFLINE_ONLY,
    PERSONAL_ACCESS_TOKEN,
    OAUTH2_PKCE,
}

@Serializable
data class StoredAuthSession(
    val mode: AuthMode = AuthMode.OFFLINE_ONLY,
    val serverUrl: String = "",
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val expiresAtEpochMs: Long? = null,
    val clientId: String? = null,
    val tokenEndpoint: String? = null,
    val scopes: List<String> = emptyList(),
)

data class SyncSummary(
    val pulled: Int = 0,
    val pushed: Int = 0,
    val merged: Int = 0,
    val conflicts: Int = 0,
    val safImported: Int = 0,
    val safExported: Int = 0,
    val cursor: Long = 0L,
)
