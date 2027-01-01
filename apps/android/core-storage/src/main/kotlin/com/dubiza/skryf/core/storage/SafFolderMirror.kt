package com.dubiza.skryf.core.storage

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.dubiza.skryf.core.markdown.threeWayMergeMarkdown
import com.dubiza.skryf.core.model.inferMimeType
import com.dubiza.skryf.core.model.isMarkdownPath
import com.dubiza.skryf.core.network.CryptoHelpers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.LocalDate

data class ExternalTreeFile(
    val path: String,
    val mtimeMs: Long,
    val size: Long,
)

interface ExternalTreeStorage {
    fun listFiles(): List<ExternalTreeFile>
    fun readBytes(path: String): ByteArray?
    fun writeBytes(path: String, bytes: ByteArray, mimeType: String)
    fun deleteFile(path: String): Boolean
}

/**
 * Pure directory-backed implementation used for deterministic JVM unit tests.
 */
class DirectoryExternalTreeStorage(private val rootDir: File) : ExternalTreeStorage {
    init {
        rootDir.mkdirs()
    }

    override fun listFiles(): List<ExternalTreeFile> {
        val list = mutableListOf<ExternalTreeFile>()
        fun walk(dir: File) {
            dir.listFiles()?.forEach { entry ->
                val rel = entry.relativeTo(rootDir).path.replace(File.separatorChar, '/')
                if (PosixVaultFileSystem.shouldIgnoreVaultRelativePath(rel)) return@forEach
                if (entry.isDirectory) walk(entry) else if (entry.isFile) {
                    list.add(ExternalTreeFile(rel, entry.lastModified(), entry.length()))
                }
            }
        }
        walk(rootDir)
        return list
    }

    override fun readBytes(path: String): ByteArray? {
        val file = File(rootDir, path)
        return if (file.isFile) file.readBytes() else null
    }

    override fun writeBytes(path: String, bytes: ByteArray, mimeType: String) {
        val file = File(rootDir, path)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
    }

    override fun deleteFile(path: String): Boolean = File(rootDir, path).delete()
}

/**
 * Production Android SAF `DocumentFile` implementation enabling optional two-way interop
 * with an Obsidian Mobile shared vault folder on-device.
 */
class DocumentFileExternalTreeStorage(
    private val context: Context,
    private val treeUri: Uri,
) : ExternalTreeStorage {

    private fun rootDoc(): DocumentFile? = DocumentFile.fromTreeUri(context, treeUri)

    override fun listFiles(): List<ExternalTreeFile> {
        val root = rootDoc() ?: return emptyList()
        val results = mutableListOf<ExternalTreeFile>()
        fun walk(dir: DocumentFile, prefix: String) {
            for (child in dir.listFiles()) {
                val name = child.name ?: continue
                val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                if (PosixVaultFileSystem.shouldIgnoreVaultRelativePath(rel)) continue
                if (child.isDirectory) {
                    walk(child, rel)
                } else if (child.isFile) {
                    results.add(ExternalTreeFile(rel, child.lastModified(), child.length()))
                }
            }
        }
        walk(root, "")
        return results
    }

    private fun findFile(path: String): DocumentFile? {
        var current = rootDoc() ?: return null
        val segments = path.split('/').filter { it.isNotEmpty() }
        for (seg in segments) {
            current = current.findFile(seg) ?: return null
        }
        return current
    }

    override fun readBytes(path: String): ByteArray? {
        val doc = findFile(path) ?: return null
        return context.contentResolver.openInputStream(doc.uri)?.use { it.readBytes() }
    }

    override fun writeBytes(path: String, bytes: ByteArray, mimeType: String) {
        var current = rootDoc() ?: return
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return
        for (dirName in segments.dropLast(1)) {
            current = current.findFile(dirName) ?: current.createDirectory(dirName) ?: return
        }
        val fileName = segments.last()
        val target = current.findFile(fileName) ?: current.createFile(mimeType, fileName) ?: return
        context.contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(bytes) }
    }

    override fun deleteFile(path: String): Boolean = findFile(path)?.delete() ?: false
}

data class SafMirrorReport(val imported: Int, val exported: Int, val conflicts: Int)

/**
 * Two-way incremental mirror between the fast local POSIX vault and an optional user-picked
 * SAF Obsidian Mobile folder. Concurrent edits on both sides run 3-way Markdown merge first,
 * falling back to a non-destructive conflict copy if overlapping.
 */
class SafFolderMirror(
    private val posixFs: PosixVaultFileSystem,
    private val db: LocalVaultDatabase,
    private val externalStorage: ExternalTreeStorage,
) {
    suspend fun syncBothWays(): SafMirrorReport = withContext(Dispatchers.IO) {
        var imported = 0
        var exported = 0
        var conflicts = 0
        val now = System.currentTimeMillis()

        val mirrorState = db.getAllSafMirrorRows()
        val localRows = db.getAllFileRows().associateBy { it.path }
        val externalFiles = externalStorage.listFiles().associateBy { it.path }
        val allPaths = (mirrorState.keys + localRows.keys + externalFiles.keys).sorted()

        for (path in allPaths) {
            val prev = mirrorState[path]
            val localRow = localRows[path]
            val extMeta = externalFiles[path]

            val localBytes = posixFs.readBytes(path)
            val localSha = localBytes?.let(CryptoHelpers::sha256Hex) ?: localRow?.diskSha256
            val extBytes = if (extMeta != null) externalStorage.readBytes(path) else null
            val extSha = extBytes?.let(CryptoHelpers::sha256Hex)

            when {
                // Both sides match
                localSha != null && extSha != null && localSha == extSha -> {
                    db.upsertSafMirrorRow(SafMirrorRow(path, localSha, extMeta!!.mtimeMs))
                }
                // Only exists in external SAF folder (new note created in Obsidian Mobile)
                localBytes == null && extBytes != null && prev == null -> {
                    val mtime = posixFs.writeBytesAtomic(path, extBytes, extMeta!!.mtimeMs)
                    val mime = inferMimeType(path)
                    val isMd = isMarkdownPath(path)
                    val text = if (isMd) extBytes.toString(StandardCharsets.UTF_8) else null
                    db.upsertFileAndIndex(
                        LocalFileRow(
                            path = path,
                            diskSha256 = extSha!!,
                            baseSha256 = null,
                            size = extBytes.size.toLong(),
                            mimeType = mime,
                            isMarkdown = isMd,
                            mtimeMs = mtime,
                            updatedAt = now,
                            dirtyOp = "upsert",
                            moveFromPath = null,
                            conflictCopyPath = null,
                            lastSeq = 0L,
                        ),
                        text,
                    )
                    db.enqueueOrCoalesceUpsert(path, null, now)
                    db.upsertSafMirrorRow(SafMirrorRow(path, extSha, extMeta.mtimeMs))
                    imported++
                }
                // Only exists locally -> export to external folder (or honor external deletion if unchanged locally)
                localBytes != null && extBytes == null -> {
                    if (prev != null && localSha == prev.lastMirroredSha256) {
                        posixFs.deleteFile(path)
                        db.deleteFileAndIndex(path)
                        db.enqueueOrCoalesceDelete(path, localRow?.baseSha256, localRow?.baseSha256 != null, now)
                        db.deleteSafMirrorRow(path)
                        imported++
                    } else {
                        externalStorage.writeBytes(path, localBytes, inferMimeType(path))
                        db.upsertSafMirrorRow(SafMirrorRow(path, localSha!!, localRow?.mtimeMs ?: now))
                        exported++
                    }
                }
                // Deleted locally since last mirror
                localBytes == null && extBytes != null && prev != null -> {
                    if (extSha == prev.lastMirroredSha256) {
                        externalStorage.deleteFile(path)
                        db.deleteSafMirrorRow(path)
                        exported++
                    } else {
                        // Edited in Obsidian Mobile after local deletion -> preserve it
                        val mtime = posixFs.writeBytesAtomic(path, extBytes, extMeta!!.mtimeMs)
                        val isMd = isMarkdownPath(path)
                        db.upsertFileAndIndex(
                            LocalFileRow(
                                path = path,
                                diskSha256 = extSha!!,
                                baseSha256 = null,
                                size = extBytes.size.toLong(),
                                mimeType = inferMimeType(path),
                                isMarkdown = isMd,
                                mtimeMs = mtime,
                                updatedAt = now,
                                dirtyOp = "upsert",
                                moveFromPath = null,
                                conflictCopyPath = null,
                                lastSeq = 0L,
                            ),
                            if (isMd) extBytes.toString(StandardCharsets.UTF_8) else null,
                        )
                        db.enqueueOrCoalesceUpsert(path, null, now)
                        db.upsertSafMirrorRow(SafMirrorRow(path, extSha, extMeta.mtimeMs))
                        imported++
                    }
                }
                // Both exist with different contents
                localBytes != null && extBytes != null && localSha != extSha -> {
                    val localChanged = prev == null || localSha != prev.lastMirroredSha256
                    val extChanged = prev == null || extSha != prev.lastMirroredSha256
                    if (extChanged && !localChanged) {
                        val mtime = posixFs.writeBytesAtomic(path, extBytes, extMeta!!.mtimeMs)
                        val isMd = isMarkdownPath(path)
                        db.upsertFileAndIndex(
                            LocalFileRow(
                                path = path,
                                diskSha256 = extSha!!,
                                baseSha256 = localRow?.baseSha256,
                                size = extBytes.size.toLong(),
                                mimeType = inferMimeType(path),
                                isMarkdown = isMd,
                                mtimeMs = mtime,
                                updatedAt = now,
                                dirtyOp = "upsert",
                                moveFromPath = null,
                                conflictCopyPath = localRow?.conflictCopyPath,
                                lastSeq = localRow?.lastSeq ?: 0L,
                            ),
                            if (isMd) extBytes.toString(StandardCharsets.UTF_8) else null,
                        )
                        db.enqueueOrCoalesceUpsert(path, localRow?.baseSha256, now)
                        db.upsertSafMirrorRow(SafMirrorRow(path, extSha, extMeta.mtimeMs))
                        imported++
                    } else if (localChanged && !extChanged) {
                        externalStorage.writeBytes(path, localBytes, inferMimeType(path))
                        db.upsertSafMirrorRow(SafMirrorRow(path, localSha!!, localRow?.mtimeMs ?: now))
                        exported++
                    } else {
                        // Both changed since last mirror -> try 3-way merge using cached snapshot
                        val baseText = prev?.lastMirroredSha256?.let(posixFs::readVersionSnapshotText)
                        val isMd = isMarkdownPath(path)
                        if (isMd && baseText != null) {
                            val merged = threeWayMergeMarkdown(
                                baseText = baseText,
                                oursText = localBytes.toString(StandardCharsets.UTF_8),
                                theirsText = extBytes.toString(StandardCharsets.UTF_8),
                            )
                            if (merged.clean) {
                                val mergedBytes = merged.merged.toByteArray(StandardCharsets.UTF_8)
                                val mergedSha = CryptoHelpers.sha256Hex(mergedBytes)
                                val mtime = posixFs.writeBytesAtomic(path, mergedBytes, now)
                                posixFs.cacheVersionSnapshot(mergedSha, mergedBytes)
                                externalStorage.writeBytes(path, mergedBytes, inferMimeType(path))
                                db.upsertFileAndIndex(
                                    LocalFileRow(
                                        path = path,
                                        diskSha256 = mergedSha,
                                        baseSha256 = localRow?.baseSha256,
                                        size = mergedBytes.size.toLong(),
                                        mimeType = inferMimeType(path),
                                        isMarkdown = true,
                                        mtimeMs = mtime,
                                        updatedAt = now,
                                        dirtyOp = "upsert",
                                        moveFromPath = null,
                                        conflictCopyPath = localRow?.conflictCopyPath,
                                        lastSeq = localRow?.lastSeq ?: 0L,
                                    ),
                                    merged.merged,
                                )
                                db.enqueueOrCoalesceUpsert(path, localRow?.baseSha256, now)
                                db.upsertSafMirrorRow(SafMirrorRow(path, mergedSha, now))
                                imported++
                                continue
                            }
                        }
                        // Fallback: save external copy as conflict copy without data loss
                        val conflictPath = makeConflictCopyPath(path)
                        posixFs.writeBytesAtomic(conflictPath, extBytes, extMeta!!.mtimeMs)
                        externalStorage.writeBytes(conflictPath, extBytes, inferMimeType(conflictPath))
                        val conflictSha = extSha!!
                        db.upsertFileAndIndex(
                            LocalFileRow(
                                path = conflictPath,
                                diskSha256 = conflictSha,
                                baseSha256 = null,
                                size = extBytes.size.toLong(),
                                mimeType = inferMimeType(conflictPath),
                                isMarkdown = isMd,
                                mtimeMs = extMeta.mtimeMs,
                                updatedAt = now,
                                dirtyOp = "upsert",
                                moveFromPath = null,
                                conflictCopyPath = null,
                                lastSeq = 0L,
                            ),
                            if (isMd) extBytes.toString(StandardCharsets.UTF_8) else null,
                        )
                        db.enqueueOrCoalesceUpsert(conflictPath, null, now)
                        db.setConflictCopyPath(path, conflictPath)
                        conflicts++
                    }
                }
            }
        }

        SafMirrorReport(imported = imported, exported = exported, conflicts = conflicts)
    }

    companion object {
        fun makeConflictCopyPath(relPath: String, date: LocalDate = LocalDate.now()): String {
            val dot = relPath.lastIndexOf('.')
            return if (dot > relPath.lastIndexOf('/')) {
                "${relPath.substring(0, dot)} (Conflict $date)${relPath.substring(dot)}"
            } else {
                "$relPath (Conflict $date)"
            }
        }
    }
}
