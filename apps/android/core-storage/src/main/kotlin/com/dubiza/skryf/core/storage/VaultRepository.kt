package com.dubiza.skryf.core.storage

import com.dubiza.skryf.core.markdown.appendToSectionOrEnd
import com.dubiza.skryf.core.markdown.rewriteWikiLinksOnMove
import com.dubiza.skryf.core.markdown.toggleTaskCheckboxAtLine
import com.dubiza.skryf.core.markdown.updateFrontmatterContent
import com.dubiza.skryf.core.model.ConflictInfo
import com.dubiza.skryf.core.model.LocalGraphData
import com.dubiza.skryf.core.model.NoteDetail
import com.dubiza.skryf.core.model.NoteSummary
import com.dubiza.skryf.core.model.OfflineSearchHit
import com.dubiza.skryf.core.model.OpenTaskEntry
import com.dubiza.skryf.core.model.inferMimeType
import com.dubiza.skryf.core.model.isMarkdownPath
import com.dubiza.skryf.core.model.normalizeVaultPath
import com.dubiza.skryf.core.network.CryptoHelpers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Offline-first vault repository storing plain Obsidian-compatible Markdown files on POSIX storage
 * and maintaining instant FTS5 search, backlink, unlinked mention, and pending-op SQLite state.
 */
class VaultRepository(
    val fileSystem: PosixVaultFileSystem,
    val database: LocalVaultDatabase,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val _vaultChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    val vaultChanged: SharedFlow<Unit> = _vaultChanged.asSharedFlow()

    private fun emitChanged() {
        _vaultChanged.tryEmit(Unit)
    }

    suspend fun listNotes(folder: String? = null, tag: String? = null): List<NoteSummary> =
        withContext(Dispatchers.IO) { database.listNotes(folder, tag) }

    suspend fun searchOffline(
        query: String,
        folder: String? = null,
        tag: String? = null,
        limit: Int = 30,
    ): List<OfflineSearchHit> = withContext(Dispatchers.IO) {
        database.searchOffline(query, folder, tag, limit)
    }

    suspend fun getNoteDetail(pathOrTarget: String): NoteDetail? = withContext(Dispatchers.IO) {
        database.getNoteDetail(pathOrTarget) { resolved -> fileSystem.readText(resolved) }
    }

    suspend fun resolveNotePath(pathOrTarget: String): String? = withContext(Dispatchers.IO) {
        database.resolveNotePath(pathOrTarget)
    }

    suspend fun getLocalGraph(centerPath: String, maxDepth: Int = 1): LocalGraphData =
        withContext(Dispatchers.IO) { database.getLocalGraph(centerPath, maxDepth) }

    suspend fun listOrphanNotes(): List<NoteSummary> =
        withContext(Dispatchers.IO) { database.listOrphanNotes() }

    suspend fun listOpenTasks(): List<OpenTaskEntry> =
        withContext(Dispatchers.IO) { database.listOpenTasks() }

    suspend fun listAllTags(): List<Pair<String, Int>> =
        withContext(Dispatchers.IO) { database.listAllTags() }

    suspend fun readNoteText(path: String): String? = withContext(Dispatchers.IO) {
        fileSystem.readText(normalizeVaultPath(path))
    }

    suspend fun writeNote(
        rawPath: String,
        content: String,
        markDirty: Boolean = true,
    ): NoteDetail = withContext(Dispatchers.IO) {
        val normalized = normalizeVaultPath(rawPath)
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        val sha = CryptoHelpers.sha256Hex(bytes)
        val now = nowMs()

        val existing = database.getFileRow(normalized)
        if (existing != null && existing.diskSha256 == sha) {
            return@withContext database.getNoteDetail(normalized) { fileSystem.readText(it) }
                ?: error("Failed to reload unchanged note '$normalized'")
        }

        val mtime = fileSystem.writeBytesAtomic(normalized, bytes, now)
        if (markDirty) {
            fileSystem.cacheVersionSnapshot(sha, bytes)
        }
        val row = LocalFileRow(
            path = normalized,
            diskSha256 = sha,
            baseSha256 = existing?.baseSha256,
            size = bytes.size.toLong(),
            mimeType = inferMimeType(normalized),
            isMarkdown = isMarkdownPath(normalized),
            mtimeMs = mtime,
            updatedAt = now,
            dirtyOp = if (markDirty) "upsert" else existing?.dirtyOp,
            moveFromPath = existing?.moveFromPath,
            conflictCopyPath = existing?.conflictCopyPath,
            lastSeq = existing?.lastSeq ?: 0L,
        )
        database.upsertFileAndIndex(row, if (row.isMarkdown) content else null)
        if (markDirty) {
            database.enqueueOrCoalesceUpsert(normalized, existing?.baseSha256, now)
        }
        emitChanged()
        database.getNoteDetail(normalized) { fileSystem.readText(it) }
            ?: error("Note '$normalized' missing right after write")
    }

    suspend fun moveNote(
        rawFromPath: String,
        rawToPath: String,
        rewriteLinks: Boolean = true,
    ): List<String> = withContext(Dispatchers.IO) {
        val fromPath = normalizeVaultPath(rawFromPath)
        val toPath = normalizeVaultPath(rawToPath)
        if (fromPath == toPath) return@withContext emptyList()

        val existing = database.getFileRow(fromPath) ?: return@withContext emptyList()
        val referencing = if (rewriteLinks && isMarkdownPath(fromPath)) {
            database.findReferencingNotePaths(fromPath)
        } else {
            emptyList()
        }

        if (!fileSystem.moveFile(fromPath, toPath)) return@withContext emptyList()
        val now = nowMs()
        val rawText = if (isMarkdownPath(toPath)) fileSystem.readText(toPath).orEmpty() else null
        val selfRewritten = rawText?.let { rewriteWikiLinksOnMove(it, fromPath, toPath) }
        val finalText = if (selfRewritten != null && selfRewritten.rewrittenCount > 0) {
            fileSystem.writeTextAtomic(toPath, selfRewritten.content, now)
            selfRewritten.content
        } else {
            rawText
        }
        val finalBytes = finalText?.toByteArray(StandardCharsets.UTF_8) ?: fileSystem.readBytes(toPath) ?: ByteArray(0)
        val finalSha = CryptoHelpers.sha256Hex(finalBytes)

        database.deleteFileAndIndex(fromPath)
        database.upsertFileAndIndex(
            existing.copy(
                path = toPath,
                diskSha256 = finalSha,
                size = finalBytes.size.toLong(),
                mimeType = inferMimeType(toPath),
                isMarkdown = isMarkdownPath(toPath),
                mtimeMs = now,
                updatedAt = now,
                dirtyOp = "move",
                moveFromPath = existing.moveFromPath ?: fromPath,
            ),
            finalText,
        )
        database.enqueueOrCoalesceMove(
            fromPath = fromPath,
            toPath = toPath,
            expectedBaseSha256 = existing.baseSha256,
            wasSyncedOnServer = existing.baseSha256 != null,
            nowMs = now,
        )
        if (selfRewritten != null && selfRewritten.rewrittenCount > 0) {
            database.enqueueOrCoalesceUpsert(toPath, existing.baseSha256, now)
        }

        val updatedRefs = mutableListOf<String>()
        for (refPath in referencing) {
            if (refPath == fromPath || refPath == toPath) continue
            val refContent = fileSystem.readText(refPath) ?: continue
            val rewritten = rewriteWikiLinksOnMove(refContent, fromPath, toPath)
            if (rewritten.rewrittenCount > 0) {
                writeNote(refPath, rewritten.content, markDirty = true)
                updatedRefs.add(refPath)
            }
        }
        emitChanged()
        updatedRefs
    }

    suspend fun deleteNote(rawPath: String): Boolean = withContext(Dispatchers.IO) {
        val path = normalizeVaultPath(rawPath)
        val existing = database.getFileRow(path) ?: return@withContext false
        fileSystem.deleteFile(path)
        database.deleteFileAndIndex(path)
        database.enqueueOrCoalesceDelete(
            path = path,
            expectedBaseSha256 = existing.baseSha256,
            wasSyncedOnServer = existing.baseSha256 != null,
            nowMs = nowMs(),
        )
        emitChanged()
        true
    }

    fun dailyNotePath(
        date: LocalDate = LocalDate.now(ZoneId.systemDefault()),
        folder: String = "Daily",
    ): String = "${folder.trim('/')}/${date.format(DateTimeFormatter.ISO_LOCAL_DATE)}.md"

    suspend fun ensureDailyNote(
        date: LocalDate = LocalDate.now(ZoneId.systemDefault()),
        folder: String = "Daily",
    ): NoteDetail = withContext(Dispatchers.IO) {
        val path = dailyNotePath(date, folder)
        getNoteDetail(path) ?: run {
            val dateStr = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
            val starter = "---\ndate: $dateStr\ntags:\n  - daily\n---\n\n# $dateStr\n\n## Tasks\n\n## Notes\n"
            writeNote(path, starter, markDirty = true)
        }
    }

    suspend fun appendToDailyNote(
        text: String,
        asTask: Boolean = false,
        heading: String? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
        includeTimestamp: Boolean = true,
    ): NoteDetail = withContext(Dispatchers.IO) {
        val nowInstant = Instant.ofEpochMilli(nowMs())
        val date = nowInstant.atZone(zoneId).toLocalDate()
        val timeStr = nowInstant.atZone(zoneId).toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm"))
        val path = dailyNotePath(date)
        val current = fileSystem.readText(path) ?: run {
            val dateStr = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
            "---\ndate: $dateStr\ntags:\n  - daily\n---\n\n# $dateStr\n"
        }
        val cleanText = text.trim()
        val entry = when {
            asTask -> "- [ ] $cleanText"
            includeTimestamp -> "- $timeStr $cleanText"
            else -> "- $cleanText"
        }
        val targetHeading = heading ?: if (asTask) "Tasks" else "Notes"
        val updated = appendToSectionOrEnd(current, entry, targetHeading)
        writeNote(path, updated, markDirty = true)
    }

    suspend fun captureInboxNote(
        title: String? = null,
        text: String,
        tags: List<String> = listOf("inbox"),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): NoteDetail = withContext(Dispatchers.IO) {
        val nowInstant = Instant.ofEpochMilli(nowMs())
        val zdt = nowInstant.atZone(zoneId)
        val slug = (title?.takeIf { it.isNotBlank() } ?: "Capture ${zdt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm-ss"))}")
            .replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "-")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(80)
        val path = "Inbox/$slug.md"
        val cleanTags = tags.map { it.trimStart('#').trim() }.filter { it.isNotEmpty() }
        val tagsYaml = if (cleanTags.isNotEmpty()) {
            "tags:\n${cleanTags.joinToString("\n") { "  - $it" }}\n"
        } else {
            ""
        }
        val heading = title?.trim()?.takeIf { it.isNotEmpty() } ?: slug
        val content = "---\ncreated: ${nowInstant}\n$tagsYaml---\n\n# $heading\n\n${text.trim()}\n"
        writeNote(path, content, markDirty = true)
    }

    suspend fun toggleTaskAtLine(path: String, lineNumber: Int): NoteDetail? = withContext(Dispatchers.IO) {
        val current = fileSystem.readText(path) ?: return@withContext null
        val updated = toggleTaskCheckboxAtLine(current, lineNumber)
        if (updated == current) return@withContext getNoteDetail(path)
        writeNote(path, updated, markDirty = true)
    }

    suspend fun patchFrontmatter(path: String, patch: Map<String, Any?>): NoteDetail? = withContext(Dispatchers.IO) {
        val current = fileSystem.readText(path) ?: return@withContext null
        val updated = updateFrontmatterContent(current, patch)
        writeNote(path, updated, markDirty = true)
    }

    suspend fun linkUnlinkedMention(sourcePath: String, targetTitle: String): NoteDetail? =
        withContext(Dispatchers.IO) {
            val content = fileSystem.readText(sourcePath) ?: return@withContext null
            val escaped = Regex.escape(targetTitle)
            // Replace first unlinked occurrence outside wikilinks
            val regex = Regex("(?<!\\[\\[)\\b($escaped)\\b(?!\\]\\])", RegexOption.IGNORE_CASE)
            val match = regex.find(content) ?: return@withContext getNoteDetail(sourcePath)
            val updated = content.replaceRange(match.range, "[[${match.groupValues[1]}]]")
            if (updated == content) return@withContext getNoteDetail(sourcePath)
            writeNote(sourcePath, updated, markDirty = true)
        }

    suspend fun getConflictInfo(path: String): ConflictInfo? = withContext(Dispatchers.IO) {
        val row = database.getFileRow(path) ?: return@withContext null
        val conflictPath = row.conflictCopyPath ?: return@withContext null
        val currentText = fileSystem.readText(path) ?: return@withContext null
        val conflictText = fileSystem.readText(conflictPath) ?: return@withContext null
        ConflictInfo(
            notePath = path,
            conflictCopyPath = conflictPath,
            currentText = currentText,
            conflictText = conflictText,
        )
    }

    suspend fun resolveConflictKeepCurrent(path: String) = withContext(Dispatchers.IO) {
        val row = database.getFileRow(path) ?: return@withContext
        val conflictPath = row.conflictCopyPath ?: return@withContext
        database.setConflictCopyPath(path, null)
        deleteNote(conflictPath)
        emitChanged()
    }

    suspend fun resolveConflictUseCopy(path: String) = withContext(Dispatchers.IO) {
        val row = database.getFileRow(path) ?: return@withContext
        val conflictPath = row.conflictCopyPath ?: return@withContext
        val conflictText = fileSystem.readText(conflictPath) ?: return@withContext
        writeNote(path, conflictText, markDirty = true)
        database.setConflictCopyPath(path, null)
        deleteNote(conflictPath)
        emitChanged()
    }

    suspend fun rebuildIndexFromDisk(): Int = withContext(Dispatchers.IO) {
        val diskFiles = fileSystem.walkAllFiles()
        database.clearAllIndexTables()
        val now = nowMs()
        for (rel in diskFiles) {
            val bytes = fileSystem.readBytes(rel) ?: continue
            val sha = CryptoHelpers.sha256Hex(bytes)
            val mtime = fileSystem.lastModifiedMs(rel)
            val existing = database.getFileRow(rel)
            val isMd = isMarkdownPath(rel)
            database.upsertFileAndIndex(
                LocalFileRow(
                    path = rel,
                    diskSha256 = sha,
                    baseSha256 = existing?.baseSha256,
                    size = bytes.size.toLong(),
                    mimeType = inferMimeType(rel),
                    isMarkdown = isMd,
                    mtimeMs = mtime,
                    updatedAt = now,
                    dirtyOp = existing?.dirtyOp,
                    moveFromPath = existing?.moveFromPath,
                    conflictCopyPath = existing?.conflictCopyPath,
                    lastSeq = existing?.lastSeq ?: 0L,
                ),
                if (isMd) bytes.toString(StandardCharsets.UTF_8) else null,
            )
        }
        emitChanged()
        diskFiles.size
    }

    suspend fun seedStarterNotesIfEmpty() = withContext(Dispatchers.IO) {
        if (database.listNotes().isNotEmpty()) return@withContext
        val welcome = """
            ---
            title: Welcome to Skryf
            tags:
              - guide
              - skryf
            aliases:
              - Getting Started
            ---

            # Welcome to Skryf

            Skryf keeps your notes as **plain, Obsidian-compatible Markdown** files right on your device, indexed locally with bundled SQLite `FTS5` for instant offline search and backlinks.

            ## Try Foldable Split-View
            Unfold your device to write side-by-side across the hinge, inspect [[Knowledge Graph]] backlinks, or half-fold into Tabletop mode for hands-free voice capture.

            ## Quick Tasks
            - [ ] Explore Live Preview editing
            - [ ] Connect a Skryf Cloudflare Worker in Settings (OAuth 2.1 or PAT)
            - [ ] Optionally link an Obsidian Mobile shared folder via SAF

            See also: [[Knowledge Graph#Local Backlinks|How backlinks work]].
        """.trimIndent() + "\n"

        val graphNote = """
            ---
            title: Knowledge Graph
            tags:
              - guide
              - pkm
            ---

            # Knowledge Graph

            Every `[[wikilink]]` updates Skryf's local SQLite link graph in milliseconds.

            ## Local Backlinks
            Notes linking here appear automatically in the Context Inspector pane. Right now [[Welcome to Skryf]] points to this note.
        """.trimIndent() + "\n"

        writeNote("Welcome to Skryf.md", welcome, markDirty = false)
        writeNote("Guides/Knowledge Graph.md", graphNote, markDirty = false)
    }
}
