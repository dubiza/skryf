package com.dubiza.skryf.core.storage

import com.dubiza.skryf.core.markdown.threeWayMergeMarkdown
import com.dubiza.skryf.core.model.ChangeRecordDto
import com.dubiza.skryf.core.model.SyncSummary
import com.dubiza.skryf.core.model.inferMimeType
import com.dubiza.skryf.core.model.isMarkdownPath
import com.dubiza.skryf.core.network.CryptoHelpers
import com.dubiza.skryf.core.network.DownloadOutcome
import com.dubiza.skryf.core.network.PutOutcome
import com.dubiza.skryf.core.network.SkryfApiClient
import com.dubiza.skryf.core.network.SkryfHttpException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets

private const val SYNC_DOWNLOAD_CONCURRENCY = 6

/**
 * Coalesced delta sync engine implementing:
 * 1. Optional SAF Obsidian Mobile two-way import
 * 2. Initial live tree bootstrap (`GET /api/sync/tree`, 6 concurrent downloads)
 * 3. Coalesced delta feed pull (`GET /api/sync/changes?since=...`) with offline 3-way Markdown merge
 * 4. Ordered offline queue push (`move`, `upsert?merge=auto`, `delete`) with non-destructive conflict copies
 * 5. Optional SAF export
 */
class DeltaSyncEngine(
    private val fileSystem: PosixVaultFileSystem,
    private val database: LocalVaultDatabase,
    private val apiClient: SkryfApiClient,
    private val safMirrorProvider: () -> SafFolderMirror? = { null },
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val syncMutex = Mutex()

    suspend fun sync(): SyncSummary = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            var pulled = 0
            var pushed = 0
            var merged = 0
            var conflicts = 0
            var safImported = 0
            var safExported = 0

            val safMirror = safMirrorProvider()
            if (safMirror != null) {
                val report = safMirror.syncBothWays()
                safImported += report.imported
                safExported += report.exported
                conflicts += report.conflicts
            }

            val startSeq = database.getLastSeq()
            var latestCursor = startSeq

            if (startSeq == 0L) {
                val tree = apiClient.getTree(includeDeleted = false)
                val semaphore = Semaphore(SYNC_DOWNLOAD_CONCURRENCY)
                val outcomes = coroutineScope {
                    tree.files.map { remoteFile ->
                        async {
                            semaphore.withPermit {
                                pullSingleFile(
                                    path = remoteFile.path,
                                    expectedRemoteSha256 = remoteFile.sha256,
                                    remoteSeq = remoteFile.lastSeq,
                                )
                            }
                        }
                    }.awaitAll()
                }
                for (o in outcomes) {
                    pulled += o.pulled
                    merged += o.merged
                    conflicts += o.conflicts
                }
                latestCursor = tree.latestSeq
                database.setLastSeq(latestCursor)
            } else {
                val allChanges = mutableListOf<ChangeRecordDto>()
                var cursor = startSeq
                var hasMore = true
                while (hasMore) {
                    val page = apiClient.getChanges(sinceSeq = cursor, limit = 500)
                    allChanges.addAll(page.changes)
                    cursor = page.cursor
                    hasMore = page.hasMore
                }

                val (removedPaths, finalByPath) = coalesceChanges(allChanges)
                for (removedPath in removedPaths) {
                    val localRow = database.getFileRow(removedPath)
                    if (localRow != null && localRow.dirtyOp == null) {
                        fileSystem.deleteFile(removedPath)
                        database.deleteFileAndIndex(removedPath)
                        pulled++
                    }
                }

                val upserts = finalByPath.values.filter { it.op != "delete" }
                val semaphore = Semaphore(SYNC_DOWNLOAD_CONCURRENCY)
                val outcomes = coroutineScope {
                    upserts.map { ch ->
                        async {
                            semaphore.withPermit {
                                pullSingleFile(
                                    path = ch.path,
                                    expectedRemoteSha256 = ch.newSha256,
                                    remoteSeq = ch.seq,
                                )
                            }
                        }
                    }.awaitAll()
                }
                for (o in outcomes) {
                    pulled += o.pulled
                    merged += o.merged
                    conflicts += o.conflicts
                }
                latestCursor = cursor
                database.setLastSeq(latestCursor)
            }

            // Drain ordered offline pending operations queue
            val pending = database.listPendingOps()
            for (op in pending) {
                when (op.op) {
                    "move" -> {
                        val from = op.fromPath
                        if (from != null) {
                            try {
                                val res = apiClient.moveFile(fromPath = from, toPath = op.path, rewriteLinks = true)
                                if (res.seq > latestCursor) latestCursor = res.seq
                                val row = database.getFileRow(op.path)
                                if (row != null) {
                                    database.upsertFileAndIndex(
                                        row.copy(dirtyOp = null, moveFromPath = null, lastSeq = res.seq),
                                        null,
                                    )
                                }
                                pushed++
                            } catch (e: SkryfHttpException) {
                                if (e.statusCode != 404) throw e
                            }
                        }
                        database.removePendingOp(op.id)
                    }

                    "upsert" -> {
                        val localBytes = fileSystem.readBytes(op.path)
                        val localRow = database.getFileRow(op.path)
                        if (localBytes == null || localRow?.dirtyOp == null) {
                            database.removePendingOp(op.id)
                            continue
                        }
                        val baseSha = localRow.baseSha256 ?: op.expectedBaseSha256
                        val outcome = apiClient.putFile(
                            vaultPath = op.path,
                            bytes = localBytes,
                            mimeType = inferMimeType(op.path),
                            mtimeMs = localRow?.mtimeMs ?: nowMs(),
                            expectedBaseSha256 = baseSha,
                            autoMerge = true,
                        )
                        when (outcome) {
                            is PutOutcome.Saved -> {
                                val saved = outcome.response
                                var finalBytes = localBytes
                                var finalSha = saved.sha256
                                if (saved.merged) {
                                    when (val dl = apiClient.downloadFile(op.path)) {
                                        is DownloadOutcome.Downloaded -> {
                                            finalBytes = dl.bytes
                                            finalSha = dl.sha256
                                            fileSystem.writeBytesAtomic(op.path, finalBytes, dl.mtimeMs)
                                        }
                                        else -> Unit
                                    }
                                    merged++
                                }
                                fileSystem.cacheVersionSnapshot(finalSha, finalBytes)
                                val isMd = isMarkdownPath(op.path)
                                database.upsertFileAndIndex(
                                    LocalFileRow(
                                        path = op.path,
                                        diskSha256 = finalSha,
                                        baseSha256 = finalSha,
                                        size = finalBytes.size.toLong(),
                                        mimeType = inferMimeType(op.path, saved.mimeType),
                                        isMarkdown = isMd,
                                        mtimeMs = saved.mtimeMs,
                                        updatedAt = nowMs(),
                                        dirtyOp = null,
                                        moveFromPath = null,
                                        conflictCopyPath = localRow?.conflictCopyPath,
                                        lastSeq = saved.seq,
                                    ),
                                    if (isMd && saved.merged) finalBytes.toString(StandardCharsets.UTF_8) else null,
                                )
                                if (saved.seq > latestCursor) latestCursor = saved.seq
                                database.removePendingOp(op.id)
                                pushed++
                            }

                            is PutOutcome.Conflict -> {
                                val conflict = outcome.conflict
                                val conflictPath = SafFolderMirror.makeConflictCopyPath(op.path)
                                val conflictText = conflict.conflictMarkdown
                                    ?: localBytes.toString(StandardCharsets.UTF_8)
                                val conflictBytes = conflictText.toByteArray(StandardCharsets.UTF_8)
                                val conflictSha = CryptoHelpers.sha256Hex(conflictBytes)
                                fileSystem.writeBytesAtomic(conflictPath, conflictBytes, nowMs())
                                database.upsertFileAndIndex(
                                    LocalFileRow(
                                        path = conflictPath,
                                        diskSha256 = conflictSha,
                                        baseSha256 = null,
                                        size = conflictBytes.size.toLong(),
                                        mimeType = inferMimeType(conflictPath),
                                        isMarkdown = isMarkdownPath(conflictPath),
                                        mtimeMs = nowMs(),
                                        updatedAt = nowMs(),
                                        dirtyOp = "upsert",
                                        moveFromPath = null,
                                        conflictCopyPath = null,
                                        lastSeq = 0L,
                                    ),
                                    if (isMarkdownPath(conflictPath)) conflictText else null,
                                )
                                // Pull latest clean server version as the canonical base so future syncs stay unblocked
                                when (val remoteDl = apiClient.downloadFile(op.path)) {
                                    is DownloadOutcome.Downloaded -> {
                                        fileSystem.writeBytesAtomic(op.path, remoteDl.bytes, remoteDl.mtimeMs)
                                        fileSystem.cacheVersionSnapshot(remoteDl.sha256, remoteDl.bytes)
                                        val isMd = isMarkdownPath(op.path)
                                        database.upsertFileAndIndex(
                                            LocalFileRow(
                                                path = op.path,
                                                diskSha256 = remoteDl.sha256,
                                                baseSha256 = remoteDl.sha256,
                                                size = remoteDl.bytes.size.toLong(),
                                                mimeType = inferMimeType(op.path, remoteDl.mimeType),
                                                isMarkdown = isMd,
                                                mtimeMs = remoteDl.mtimeMs,
                                                updatedAt = nowMs(),
                                                dirtyOp = null,
                                                moveFromPath = null,
                                                conflictCopyPath = conflictPath,
                                                lastSeq = remoteDl.seq,
                                            ),
                                            if (isMd) remoteDl.bytes.toString(StandardCharsets.UTF_8) else null,
                                        )
                                    }
                                    else -> {
                                        database.setConflictCopyPath(op.path, conflictPath)
                                    }
                                }
                                // Keep conflict copy recorded locally for user resolution (never auto-overwrite server)
                                database.removePendingOp(op.id)
                                conflicts++
                            }
                        }
                    }

                    "delete" -> {
                        apiClient.deleteFile(op.path, op.expectedBaseSha256)
                        database.removePendingOp(op.id)
                        pushed++
                    }
                }
            }

            if (latestCursor > database.getLastSeq()) {
                database.setLastSeq(latestCursor)
            }
            database.setMeta("last_synced_at_ms", nowMs().toString())
            database.removeMeta("last_error")

            if (safMirror != null) {
                val report = safMirror.syncBothWays()
                safExported += report.exported
            }

            // Keep base snapshots referenced by local files while bounding cache growth
            val keepShas = database.getAllFileRows()
                .flatMap { listOfNotNull(it.baseSha256?.lowercase(), it.diskSha256.lowercase()) }
                .toSet()
            fileSystem.pruneUnreferencedVersions(keepShas, maxExtraFiles = 100)

            SyncSummary(
                pulled = pulled,
                pushed = pushed,
                merged = merged,
                conflicts = conflicts,
                safImported = safImported,
                safExported = safExported,
                cursor = latestCursor,
            )
        }
    }

    private data class PullResult(val pulled: Int = 0, val merged: Int = 0, val conflicts: Int = 0)

    private suspend fun pullSingleFile(
        path: String,
        expectedRemoteSha256: String?,
        remoteSeq: Long,
    ): PullResult {
        val localRow = database.getFileRow(path)
        val localBytes = fileSystem.readBytes(path)
        val localSha = localBytes?.let(CryptoHelpers::sha256Hex)

        if (expectedRemoteSha256 != null && localSha == expectedRemoteSha256) {
            if (localRow != null && localRow.baseSha256 != expectedRemoteSha256) {
                database.upsertFileAndIndex(
                    localRow.copy(baseSha256 = expectedRemoteSha256, dirtyOp = null, lastSeq = remoteSeq),
                    null,
                )
            }
            return PullResult()
        }

        val remote = when (val dl = apiClient.downloadFile(path, ifNoneMatchSha256 = localSha)) {
            is DownloadOutcome.Downloaded -> dl
            DownloadOutcome.NotModified, DownloadOutcome.NotFound -> return PullResult()
        }
        val now = nowMs()
        val isMd = isMarkdownPath(path)

        val isLocalDirty = localRow != null &&
            localBytes != null &&
            (localRow.dirtyOp != null || (localRow.baseSha256 != null && localSha != localRow.baseSha256))

        if (!isLocalDirty) {
            val mtime = fileSystem.writeBytesAtomic(path, remote.bytes, remote.mtimeMs)
            fileSystem.cacheVersionSnapshot(remote.sha256, remote.bytes)
            database.upsertFileAndIndex(
                LocalFileRow(
                    path = path,
                    diskSha256 = remote.sha256,
                    baseSha256 = remote.sha256,
                    size = remote.bytes.size.toLong(),
                    mimeType = inferMimeType(path, remote.mimeType),
                    isMarkdown = isMd,
                    mtimeMs = mtime,
                    updatedAt = now,
                    dirtyOp = null,
                    moveFromPath = null,
                    conflictCopyPath = localRow?.conflictCopyPath,
                    lastSeq = remote.seq,
                ),
                if (isMd) remote.bytes.toString(StandardCharsets.UTF_8) else null,
            )
            return PullResult(pulled = 1)
        }

        // Local file has unsynced edits -> attempt offline 3-way Markdown merge
        val baseSha = localRow.baseSha256
        val baseText = baseSha?.let { sha ->
            fileSystem.readVersionSnapshotText(sha)
                ?: apiClient.downloadVersion(sha)?.toString(StandardCharsets.UTF_8)
        }
        if (isMd && baseText != null) {
            val mergeResult = threeWayMergeMarkdown(
                baseText = baseText,
                oursText = localBytes.toString(StandardCharsets.UTF_8),
                theirsText = remote.bytes.toString(StandardCharsets.UTF_8),
            )
            if (mergeResult.clean) {
                val mergedBytes = mergeResult.merged.toByteArray(StandardCharsets.UTF_8)
                val mergedSha = CryptoHelpers.sha256Hex(mergedBytes)
                val mtime = fileSystem.writeBytesAtomic(path, mergedBytes, now)
                fileSystem.cacheVersionSnapshot(remote.sha256, remote.bytes)
                fileSystem.cacheVersionSnapshot(mergedSha, mergedBytes)
                database.upsertFileAndIndex(
                    LocalFileRow(
                        path = path,
                        diskSha256 = mergedSha,
                        baseSha256 = remote.sha256,
                        size = mergedBytes.size.toLong(),
                        mimeType = inferMimeType(path, remote.mimeType),
                        isMarkdown = true,
                        mtimeMs = mtime,
                        updatedAt = now,
                        dirtyOp = "upsert",
                        moveFromPath = null,
                        conflictCopyPath = localRow.conflictCopyPath,
                        lastSeq = remote.seq,
                    ),
                    mergeResult.merged,
                )
                database.enqueueOrCoalesceUpsert(path, remote.sha256, now)
                return PullResult(pulled = 1, merged = 1)
            }
        }

        // Overlapping conflict or missing base -> preserve local edits in conflict copy
        val conflictPath = SafFolderMirror.makeConflictCopyPath(path)
        fileSystem.writeBytesAtomic(conflictPath, localBytes, now)
        val conflictSha = localSha!!
        database.upsertFileAndIndex(
            LocalFileRow(
                path = conflictPath,
                diskSha256 = conflictSha,
                baseSha256 = null,
                size = localBytes.size.toLong(),
                mimeType = inferMimeType(conflictPath),
                isMarkdown = isMd,
                mtimeMs = now,
                updatedAt = now,
                dirtyOp = null,
                moveFromPath = null,
                conflictCopyPath = null,
                lastSeq = 0L,
            ),
            if (isMd) localBytes.toString(StandardCharsets.UTF_8) else null,
        )

        val mtime = fileSystem.writeBytesAtomic(path, remote.bytes, remote.mtimeMs)
        fileSystem.cacheVersionSnapshot(remote.sha256, remote.bytes)
        database.upsertFileAndIndex(
            LocalFileRow(
                path = path,
                diskSha256 = remote.sha256,
                baseSha256 = remote.sha256,
                size = remote.bytes.size.toLong(),
                mimeType = inferMimeType(path, remote.mimeType),
                isMarkdown = isMd,
                mtimeMs = mtime,
                updatedAt = now,
                dirtyOp = null,
                moveFromPath = null,
                conflictCopyPath = conflictPath,
                lastSeq = remote.seq,
            ),
            if (isMd) remote.bytes.toString(StandardCharsets.UTF_8) else null,
        )
        return PullResult(pulled = 1, conflicts = 1)
    }

    companion object {
        fun coalesceChanges(changes: List<ChangeRecordDto>): Pair<Set<String>, Map<String, ChangeRecordDto>> {
            val removedPaths = linkedSetOf<String>()
            val finalByPath = linkedMapOf<String, ChangeRecordDto>()

            for (ch in changes) {
                val oldPath = ch.oldPath
                if (ch.op == "move" && !oldPath.isNullOrBlank()) {
                    finalByPath.remove(oldPath)
                    removedPaths.add(oldPath)
                }
                if (ch.op == "delete") {
                    removedPaths.add(ch.path)
                } else {
                    removedPaths.remove(ch.path)
                }
                finalByPath[ch.path] = ch
            }
            return removedPaths to finalByPath
        }
    }
}
