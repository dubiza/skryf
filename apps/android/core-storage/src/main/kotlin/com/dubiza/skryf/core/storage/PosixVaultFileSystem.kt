package com.dubiza.skryf.core.storage

import com.dubiza.skryf.core.model.normalizeVaultPath
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Primary fast app-managed POSIX vault directory storing plain, unmodified Obsidian-compatible `.md` files
 * alongside a local `.skryf/versions/<sha256>` cache for offline 3-way Markdown merges.
 */
class PosixVaultFileSystem(val rootDir: File) {
    private val skryfMetaDir = File(rootDir, ".skryf")
    private val tmpDir = File(skryfMetaDir, "tmp")
    private val versionsDir = File(skryfMetaDir, "versions")

    init {
        rootDir.mkdirs()
        tmpDir.mkdirs()
        versionsDir.mkdirs()
    }

    fun resolveFile(vaultPath: String): File {
        val normalized = normalizeVaultPath(vaultPath)
        val target = File(rootDir, normalized).canonicalFile
        val rootCanonical = rootDir.canonicalFile
        require(target.path.startsWith(rootCanonical.path + File.separator)) {
            "Resolved path escapes vault root: $vaultPath"
        }
        return target
    }

    fun exists(vaultPath: String): Boolean = resolveFile(vaultPath).isFile

    fun readBytes(vaultPath: String): ByteArray? {
        val file = resolveFile(vaultPath)
        return if (file.isFile) file.readBytes() else null
    }

    fun readText(vaultPath: String): String? =
        readBytes(vaultPath)?.toString(StandardCharsets.UTF_8)

    fun lastModifiedMs(vaultPath: String): Long =
        resolveFile(vaultPath).takeIf { it.isFile }?.lastModified() ?: 0L

    /**
     * Atomically writes file bytes using temp file -> fsync -> atomic move/rename.
     */
    fun writeBytesAtomic(vaultPath: String, bytes: ByteArray, mtimeMs: Long? = null): Long {
        val target = resolveFile(vaultPath)
        target.parentFile?.mkdirs()

        tmpDir.mkdirs()
        val tempFile = File(tmpDir, "${UUID.randomUUID()}.tmp")
        FileOutputStream(tempFile).use { fos ->
            fos.write(bytes)
            fos.fd.sync()
        }

        try {
            Files.move(
                tempFile.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(tempFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        val effectiveMtime = mtimeMs ?: System.currentTimeMillis()
        target.setLastModified(effectiveMtime)
        return target.lastModified()
    }

    fun writeTextAtomic(vaultPath: String, text: String, mtimeMs: Long? = null): Long =
        writeBytesAtomic(vaultPath, text.toByteArray(StandardCharsets.UTF_8), mtimeMs)

    fun deleteFile(vaultPath: String): Boolean {
        val file = resolveFile(vaultPath)
        val deleted = file.delete()
        pruneEmptyParents(file.parentFile)
        return deleted
    }

    fun moveFile(fromPath: String, toPath: String): Boolean {
        val src = resolveFile(fromPath)
        if (!src.isFile) return false
        val dst = resolveFile(toPath)
        dst.parentFile?.mkdirs()
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        pruneEmptyParents(src.parentFile)
        return true
    }

    fun cacheVersionSnapshot(sha256: String, bytes: ByteArray) {
        if (!SHA256_REGEX.matches(sha256)) return
        versionsDir.mkdirs()
        val versionFile = File(versionsDir, sha256.lowercase())
        if (versionFile.isFile) return
        val tempFile = File(tmpDir, "ver-${UUID.randomUUID()}.tmp")
        FileOutputStream(tempFile).use { fos ->
            fos.write(bytes)
            fos.fd.sync()
        }
        Files.move(tempFile.toPath(), versionFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    fun readVersionSnapshot(sha256: String): ByteArray? {
        if (!SHA256_REGEX.matches(sha256)) return null
        val versionFile = File(versionsDir, sha256.lowercase())
        return if (versionFile.isFile) versionFile.readBytes() else null
    }

    fun readVersionSnapshotText(sha256: String): String? =
        readVersionSnapshot(sha256)?.toString(StandardCharsets.UTF_8)

    fun pruneUnreferencedVersions(keepSha256s: Set<String>, maxExtraFiles: Int = 100) {
        val files = versionsDir.listFiles()?.filter { it.isFile } ?: return
        val extra = files
            .filter { it.name.lowercase() !in keepSha256s }
            .sortedByDescending { it.lastModified() }
        if (extra.size <= maxExtraFiles) return
        for (stale in extra.drop(maxExtraFiles)) {
            stale.delete()
        }
    }

    fun walkAllFiles(): List<String> {
        val results = mutableListOf<String>()
        fun walk(dir: File) {
            val entries = dir.listFiles() ?: return
            for (entry in entries) {
                val rel = entry.relativeTo(rootDir).path.replace(File.separatorChar, '/')
                if (shouldIgnoreVaultRelativePath(rel)) continue
                if (entry.isDirectory) {
                    walk(entry)
                } else if (entry.isFile) {
                    results.add(rel)
                }
            }
        }
        walk(rootDir)
        return results.sorted()
    }

    private fun pruneEmptyParents(dir: File?) {
        var current = dir
        val rootCanonical = rootDir.canonicalFile
        while (current != null && current.canonicalFile != rootCanonical) {
            val children = current.listFiles()
            if (children == null || children.isNotEmpty()) break
            if (!current.delete()) break
            current = current.parentFile
        }
    }

    companion object {
        private val SHA256_REGEX = Regex("^[a-fA-F0-9]{64}$")

        fun shouldIgnoreVaultRelativePath(relPath: String): Boolean {
            val normalized = relPath.replace('\\', '/').trimStart('/')
            return normalized.isEmpty() ||
                normalized == ".skryf" || normalized.startsWith(".skryf/") ||
                normalized == ".skryf-sync.json" ||
                normalized == ".git" || normalized.startsWith(".git/") ||
                normalized == ".DS_Store" || normalized.endsWith("/.DS_Store") ||
                normalized.startsWith(".obsidian/workspace") ||
                normalized.endsWith(".tmp") || normalized.endsWith(".swp")
        }
    }
}
