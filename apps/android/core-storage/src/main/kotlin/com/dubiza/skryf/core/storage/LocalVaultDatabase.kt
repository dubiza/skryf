package com.dubiza.skryf.core.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.dubiza.skryf.core.markdown.buildKnownPathsIndex
import com.dubiza.skryf.core.markdown.getBasenameWithoutMd
import com.dubiza.skryf.core.markdown.parseMarkdownNote
import com.dubiza.skryf.core.markdown.resolveWikiLinkTarget
import com.dubiza.skryf.core.markdown.sanitizeFtsQuery
import com.dubiza.skryf.core.markdown.stripMdExtension
import com.dubiza.skryf.core.model.BacklinkEntry
import com.dubiza.skryf.core.model.LocalGraphData
import com.dubiza.skryf.core.model.LocalGraphEdge
import com.dubiza.skryf.core.model.LocalGraphNode
import com.dubiza.skryf.core.model.NoteDetail
import com.dubiza.skryf.core.model.NoteSummary
import com.dubiza.skryf.core.model.OfflineSearchHit
import com.dubiza.skryf.core.model.OpenTaskEntry
import com.dubiza.skryf.core.model.OutgoingLinkEntry
import com.dubiza.skryf.core.model.ParsedHeading
import com.dubiza.skryf.core.model.ParsedTask
import com.dubiza.skryf.core.model.UnlinkedMention
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.Closeable

data class LocalFileRow(
    val path: String,
    val diskSha256: String,
    val baseSha256: String?,
    val size: Long,
    val mimeType: String,
    val isMarkdown: Boolean,
    val mtimeMs: Long,
    val updatedAt: Long,
    val dirtyOp: String?,
    val moveFromPath: String?,
    val conflictCopyPath: String?,
    val lastSeq: Long,
)

data class PendingOpRow(
    val id: Long,
    val op: String,
    val path: String,
    val fromPath: String?,
    val expectedBaseSha256: String?,
    val createdAt: Long,
)

data class SafMirrorRow(
    val path: String,
    val lastMirroredSha256: String,
    val lastMirroredMtimeMs: Long,
)

private fun anyToJsonElement(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(value.entries.mapNotNull { (k, v) -> k?.toString()?.let { it to anyToJsonElement(v) } }.toMap())
    is Iterable<*> -> JsonArray(value.map(::anyToJsonElement))
    else -> JsonPrimitive(value.toString())
}

/**
 * Offline SQLite index & sync state store backed by `BundledSQLiteDriver` (SQLite 3.46+ with FTS5
 * `porter unicode61`, `bm25()`, and `snippet()`). Mirrors Phase 1 D1 schema 1:1.
 */
class LocalVaultDatabase(
    dbPath: String,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : Closeable {

    private val mutex = Mutex()
    private val connection: SQLiteConnection = BundledSQLiteDriver().open(dbPath)

    init {
        connection.execSQL("PRAGMA journal_mode = WAL;")
        connection.execSQL("PRAGMA foreign_keys = ON;")
        connection.execSQL("PRAGMA busy_timeout = 5000;")
        initSchema()
    }

    private fun initSchema() {
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS files_local (
              path TEXT PRIMARY KEY,
              disk_sha256 TEXT NOT NULL,
              base_sha256 TEXT,
              size INTEGER NOT NULL,
              mime_type TEXT NOT NULL,
              is_markdown INTEGER NOT NULL DEFAULT 1,
              mtime_ms INTEGER NOT NULL,
              updated_at INTEGER NOT NULL,
              dirty_op TEXT,
              move_from_path TEXT,
              conflict_copy_path TEXT,
              last_seq INTEGER NOT NULL DEFAULT 0
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pending_ops (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              op TEXT NOT NULL CHECK (op IN ('upsert', 'delete', 'move')),
              path TEXT NOT NULL,
              from_path TEXT,
              expected_base_sha256 TEXT,
              created_at INTEGER NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sync_meta (
              key TEXT PRIMARY KEY,
              value TEXT NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS saf_mirror_state (
              path TEXT PRIMARY KEY,
              last_mirrored_sha256 TEXT NOT NULL,
              last_mirrored_mtime_ms INTEGER NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS notes_meta (
              path TEXT PRIMARY KEY,
              title TEXT NOT NULL,
              basename TEXT NOT NULL,
              aliases_json TEXT NOT NULL DEFAULT '[]',
              frontmatter_json TEXT NOT NULL DEFAULT '{}',
              headings_json TEXT NOT NULL DEFAULT '[]',
              tasks_json TEXT NOT NULL DEFAULT '[]',
              word_count INTEGER NOT NULL DEFAULT 0
            );
            """.trimIndent(),
        )
        connection.execSQL("CREATE INDEX IF NOT EXISTS idx_notes_meta_basename ON notes_meta(LOWER(basename));")
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS note_links (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              source_path TEXT NOT NULL,
              target_raw TEXT NOT NULL,
              target_path TEXT,
              heading TEXT,
              alias TEXT,
              is_embed INTEGER NOT NULL DEFAULT 0,
              line_number INTEGER NOT NULL,
              snippet TEXT NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL("CREATE INDEX IF NOT EXISTS idx_note_links_source ON note_links(source_path);")
        connection.execSQL("CREATE INDEX IF NOT EXISTS idx_note_links_target ON note_links(target_path);")
        connection.execSQL("CREATE INDEX IF NOT EXISTS idx_note_links_target_raw ON note_links(LOWER(target_raw));")
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS note_tags (
              path TEXT NOT NULL,
              tag TEXT NOT NULL,
              PRIMARY KEY (path, tag)
            );
            """.trimIndent(),
        )
        connection.execSQL("CREATE INDEX IF NOT EXISTS idx_note_tags_tag ON note_tags(tag);")
        connection.execSQL(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS notes_fts USING fts5(
              path UNINDEXED,
              title,
              aliases,
              headings,
              tags,
              body,
              tokenize = 'porter unicode61'
            );
            """.trimIndent(),
        )
    }

    private inline fun <T> withTransaction(block: () -> T): T {
        connection.execSQL("BEGIN IMMEDIATE;")
        return try {
            val result = block()
            connection.execSQL("COMMIT;")
            result
        } catch (e: Throwable) {
            runCatching { connection.execSQL("ROLLBACK;") }
            throw e
        }
    }

    private fun execStmt(sql: String, bind: (SQLiteStatement) -> Unit = {}) {
        connection.prepare(sql).use { stmt ->
            bind(stmt)
            stmt.step()
        }
    }

    private fun SQLiteStatement.bindNullableText(index: Int, value: String?) {
        if (value == null) bindNull(index) else bindText(index, value)
    }

    private fun SQLiteStatement.getNullableText(index: Int): String? =
        if (isNull(index)) null else getText(index)

    private fun listAllLivePathsLocked(): List<String> {
        val paths = mutableListOf<String>()
        connection.prepare("SELECT path FROM files_local").use { stmt ->
            while (stmt.step()) {
                paths.add(stmt.getText(0))
            }
        }
        return paths
    }

    suspend fun getMeta(key: String): String? = mutex.withLock {
        connection.prepare("SELECT value FROM sync_meta WHERE key = ?").use { stmt ->
            stmt.bindText(1, key)
            if (stmt.step()) stmt.getText(0) else null
        }
    }

    suspend fun setMeta(key: String, value: String) = mutex.withLock {
        execStmt(
            "INSERT INTO sync_meta (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        ) { stmt ->
            stmt.bindText(1, key)
            stmt.bindText(2, value)
        }
    }

    suspend fun removeMeta(key: String) = mutex.withLock {
        execStmt("DELETE FROM sync_meta WHERE key = ?") { stmt -> stmt.bindText(1, key) }
    }

    suspend fun getLastSeq(): Long = getMeta("last_seq")?.toLongOrNull() ?: 0L

    suspend fun setLastSeq(seq: Long) = setMeta("last_seq", seq.toString())

    suspend fun getFileRow(path: String): LocalFileRow? = mutex.withLock {
        getFileRowLocked(path)
    }

    private fun getFileRowLocked(path: String): LocalFileRow? {
        connection.prepare(
            """
            SELECT path, disk_sha256, base_sha256, size, mime_type, is_markdown, mtime_ms,
                   updated_at, dirty_op, move_from_path, conflict_copy_path, last_seq
            FROM files_local WHERE path = ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, path)
            return if (stmt.step()) readLocalFileRow(stmt) else null
        }
    }

    suspend fun getAllFileRows(): List<LocalFileRow> = mutex.withLock {
        val list = mutableListOf<LocalFileRow>()
        connection.prepare(
            """
            SELECT path, disk_sha256, base_sha256, size, mime_type, is_markdown, mtime_ms,
                   updated_at, dirty_op, move_from_path, conflict_copy_path, last_seq
            FROM files_local ORDER BY path ASC
            """.trimIndent(),
        ).use { stmt ->
            while (stmt.step()) list.add(readLocalFileRow(stmt))
        }
        list
    }

    private fun readLocalFileRow(stmt: SQLiteStatement): LocalFileRow = LocalFileRow(
        path = stmt.getText(0),
        diskSha256 = stmt.getText(1),
        baseSha256 = stmt.getNullableText(2),
        size = stmt.getLong(3),
        mimeType = stmt.getText(4),
        isMarkdown = stmt.getInt(5) == 1,
        mtimeMs = stmt.getLong(6),
        updatedAt = stmt.getLong(7),
        dirtyOp = stmt.getNullableText(8),
        moveFromPath = stmt.getNullableText(9),
        conflictCopyPath = stmt.getNullableText(10),
        lastSeq = stmt.getLong(11),
    )

    suspend fun upsertFileAndIndex(
        row: LocalFileRow,
        markdownText: String?,
    ) = mutex.withLock {
        withTransaction {
            execStmt(
                """
                INSERT INTO files_local (
                  path, disk_sha256, base_sha256, size, mime_type, is_markdown, mtime_ms,
                  updated_at, dirty_op, move_from_path, conflict_copy_path, last_seq
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(path) DO UPDATE SET
                  disk_sha256 = excluded.disk_sha256,
                  base_sha256 = excluded.base_sha256,
                  size = excluded.size,
                  mime_type = excluded.mime_type,
                  is_markdown = excluded.is_markdown,
                  mtime_ms = excluded.mtime_ms,
                  updated_at = excluded.updated_at,
                  dirty_op = excluded.dirty_op,
                  move_from_path = excluded.move_from_path,
                  conflict_copy_path = excluded.conflict_copy_path,
                  last_seq = excluded.last_seq
                """.trimIndent(),
            ) { stmt ->
                stmt.bindText(1, row.path)
                stmt.bindText(2, row.diskSha256)
                stmt.bindNullableText(3, row.baseSha256)
                stmt.bindLong(4, row.size)
                stmt.bindText(5, row.mimeType)
                stmt.bindInt(6, if (row.isMarkdown) 1 else 0)
                stmt.bindLong(7, row.mtimeMs)
                stmt.bindLong(8, row.updatedAt)
                stmt.bindNullableText(9, row.dirtyOp)
                stmt.bindNullableText(10, row.moveFromPath)
                stmt.bindNullableText(11, row.conflictCopyPath)
                stmt.bindLong(12, row.lastSeq)
            }

            if (row.isMarkdown && markdownText != null) {
                indexMarkdownLocked(row.path, markdownText)
            }
        }
    }

    private fun indexMarkdownLocked(vaultPath: String, markdownText: String) {
        val parsed = parseMarkdownNote(vaultPath, markdownText)
        val allPaths = listAllLivePathsLocked().let {
            if (vaultPath in it) it else it + vaultPath
        }
        val pathIndex = buildKnownPathsIndex(allPaths)

        execStmt("DELETE FROM note_links WHERE source_path = ?") { it.bindText(1, vaultPath) }
        execStmt("DELETE FROM note_tags WHERE path = ?") { it.bindText(1, vaultPath) }
        execStmt("DELETE FROM notes_fts WHERE path = ?") { it.bindText(1, vaultPath) }

        val frontmatterJson = anyToJsonElement(parsed.frontmatter).toString()
        execStmt(
            """
            INSERT INTO notes_meta (
              path, title, basename, aliases_json, frontmatter_json, headings_json, tasks_json, word_count
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(path) DO UPDATE SET
              title = excluded.title,
              basename = excluded.basename,
              aliases_json = excluded.aliases_json,
              frontmatter_json = excluded.frontmatter_json,
              headings_json = excluded.headings_json,
              tasks_json = excluded.tasks_json,
              word_count = excluded.word_count
            """.trimIndent(),
        ) { stmt ->
            stmt.bindText(1, vaultPath)
            stmt.bindText(2, parsed.title)
            stmt.bindText(3, parsed.basename)
            stmt.bindText(4, json.encodeToString(parsed.aliases))
            stmt.bindText(5, frontmatterJson)
            stmt.bindText(6, json.encodeToString(parsed.headings))
            stmt.bindText(7, json.encodeToString(parsed.tasks))
            stmt.bindInt(8, parsed.wordCount)
        }

        execStmt(
            "INSERT INTO notes_fts (path, title, aliases, headings, tags, body) VALUES (?, ?, ?, ?, ?, ?)",
        ) { stmt ->
            stmt.bindText(1, vaultPath)
            stmt.bindText(2, parsed.title)
            stmt.bindText(3, parsed.aliases.joinToString(" "))
            stmt.bindText(4, parsed.headings.joinToString(" ") { it.text })
            stmt.bindText(5, parsed.tags.joinToString(" "))
            stmt.bindText(6, parsed.body)
        }

        for (tag in parsed.tags) {
            execStmt("INSERT OR IGNORE INTO note_tags (path, tag) VALUES (?, ?)") { stmt ->
                stmt.bindText(1, vaultPath)
                stmt.bindText(2, tag)
            }
        }

        for (link in parsed.links) {
            val targetPath = resolveWikiLinkTarget(link.targetRaw, vaultPath, pathIndex)
            execStmt(
                """
                INSERT INTO note_links (
                  source_path, target_raw, target_path, heading, alias, is_embed, line_number, snippet
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ) { stmt ->
                stmt.bindText(1, vaultPath)
                stmt.bindText(2, link.targetRaw)
                stmt.bindNullableText(3, targetPath)
                stmt.bindNullableText(4, link.heading)
                stmt.bindNullableText(5, link.alias)
                stmt.bindInt(6, if (link.isEmbed) 1 else 0)
                stmt.bindInt(7, link.lineNumber)
                stmt.bindText(8, link.snippet)
            }
        }

        // Backfill previously unresolved incoming wikilinks matching this newly indexed note
        val lowerPath = vaultPath.lowercase()
        val lowerNoExt = stripMdExtension(vaultPath).lowercase()
        val lowerBase = parsed.basename.lowercase()
        execStmt(
            """
            UPDATE note_links
            SET target_path = ?
            WHERE target_path IS NULL
              AND (LOWER(target_raw) = ? OR LOWER(target_raw) = ? OR LOWER(target_raw) = ?)
            """.trimIndent(),
        ) { stmt ->
            stmt.bindText(1, vaultPath)
            stmt.bindText(2, lowerPath)
            stmt.bindText(3, lowerNoExt)
            stmt.bindText(4, lowerBase)
        }
    }

    suspend fun deleteFileAndIndex(path: String) = mutex.withLock {
        withTransaction {
            execStmt("DELETE FROM files_local WHERE path = ?") { it.bindText(1, path) }
            execStmt("DELETE FROM notes_meta WHERE path = ?") { it.bindText(1, path) }
            execStmt("DELETE FROM note_links WHERE source_path = ?") { it.bindText(1, path) }
            execStmt("DELETE FROM note_tags WHERE path = ?") { it.bindText(1, path) }
            execStmt("DELETE FROM notes_fts WHERE path = ?") { it.bindText(1, path) }
            execStmt("UPDATE note_links SET target_path = NULL WHERE target_path = ?") { it.bindText(1, path) }
        }
    }

    suspend fun setConflictCopyPath(path: String, conflictCopyPath: String?) = mutex.withLock {
        execStmt("UPDATE files_local SET conflict_copy_path = ? WHERE path = ?") { stmt ->
            stmt.bindNullableText(1, conflictCopyPath)
            stmt.bindText(2, path)
        }
    }

    suspend fun findReferencingNotePaths(targetPath: String): List<String> = mutex.withLock {
        val noExt = stripMdExtension(targetPath).lowercase()
        val base = getBasenameWithoutMd(targetPath).lowercase()
        val result = mutableListOf<String>()
        connection.prepare(
            """
            SELECT DISTINCT source_path FROM note_links
            WHERE target_path = ? OR LOWER(target_raw) = ? OR LOWER(target_raw) = ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, targetPath)
            stmt.bindText(2, noExt)
            stmt.bindText(3, base)
            while (stmt.step()) result.add(stmt.getText(0))
        }
        result
    }

    suspend fun clearAllIndexTables() = mutex.withLock {
        withTransaction {
            connection.execSQL("DELETE FROM notes_meta;")
            connection.execSQL("DELETE FROM note_links;")
            connection.execSQL("DELETE FROM note_tags;")
            connection.execSQL("DELETE FROM notes_fts;")
        }
    }

    // --- Pending Offline Mutation Queue ---

    suspend fun listPendingOps(): List<PendingOpRow> = mutex.withLock {
        val list = mutableListOf<PendingOpRow>()
        connection.prepare(
            "SELECT id, op, path, from_path, expected_base_sha256, created_at FROM pending_ops ORDER BY id ASC",
        ).use { stmt ->
            while (stmt.step()) {
                list.add(
                    PendingOpRow(
                        id = stmt.getLong(0),
                        op = stmt.getText(1),
                        path = stmt.getText(2),
                        fromPath = stmt.getNullableText(3),
                        expectedBaseSha256 = stmt.getNullableText(4),
                        createdAt = stmt.getLong(5),
                    ),
                )
            }
        }
        list
    }

    suspend fun countPendingOps(): Int = mutex.withLock {
        connection.prepare("SELECT COUNT(*) FROM pending_ops").use { stmt ->
            if (stmt.step()) stmt.getInt(0) else 0
        }
    }

    suspend fun enqueueOrCoalesceUpsert(path: String, expectedBaseSha256: String?, nowMs: Long = System.currentTimeMillis()) =
        mutex.withLock {
            withTransaction {
                val existingId = connection.prepare(
                    "SELECT id FROM pending_ops WHERE op = 'upsert' AND path = ? ORDER BY id DESC LIMIT 1",
                ).use { stmt ->
                    stmt.bindText(1, path)
                    if (stmt.step()) stmt.getLong(0) else null
                }
                if (existingId != null) return@withTransaction

                execStmt(
                    "INSERT INTO pending_ops (op, path, from_path, expected_base_sha256, created_at) VALUES ('upsert', ?, NULL, ?, ?)",
                ) { stmt ->
                    stmt.bindText(1, path)
                    stmt.bindNullableText(2, expectedBaseSha256)
                    stmt.bindLong(3, nowMs)
                }
            }
        }

    suspend fun enqueueOrCoalesceMove(
        fromPath: String,
        toPath: String,
        expectedBaseSha256: String?,
        wasSyncedOnServer: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) = mutex.withLock {
        withTransaction {
            // Rewrite any pending upsert for fromPath to point to toPath
            execStmt("UPDATE pending_ops SET path = ? WHERE op = 'upsert' AND path = ?") { stmt ->
                stmt.bindText(1, toPath)
                stmt.bindText(2, fromPath)
            }
            if (wasSyncedOnServer) {
                execStmt(
                    "INSERT INTO pending_ops (op, path, from_path, expected_base_sha256, created_at) VALUES ('move', ?, ?, ?, ?)",
                ) { stmt ->
                    stmt.bindText(1, toPath)
                    stmt.bindText(2, fromPath)
                    stmt.bindNullableText(3, expectedBaseSha256)
                    stmt.bindLong(4, nowMs)
                }
            }
        }
    }

    suspend fun enqueueOrCoalesceDelete(
        path: String,
        expectedBaseSha256: String?,
        wasSyncedOnServer: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) = mutex.withLock {
        withTransaction {
            execStmt("DELETE FROM pending_ops WHERE op = 'upsert' AND path = ?") { it.bindText(1, path) }
            if (wasSyncedOnServer) {
                execStmt(
                    "INSERT INTO pending_ops (op, path, from_path, expected_base_sha256, created_at) VALUES ('delete', ?, NULL, ?, ?)",
                ) { stmt ->
                    stmt.bindText(1, path)
                    stmt.bindNullableText(2, expectedBaseSha256)
                    stmt.bindLong(3, nowMs)
                }
            }
        }
    }

    suspend fun removePendingOp(id: Long) = mutex.withLock {
        execStmt("DELETE FROM pending_ops WHERE id = ?") { it.bindLong(1, id) }
    }

    // --- SAF Mirror Tracking ---

    suspend fun getAllSafMirrorRows(): Map<String, SafMirrorRow> = mutex.withLock {
        val map = mutableMapOf<String, SafMirrorRow>()
        connection.prepare(
            "SELECT path, last_mirrored_sha256, last_mirrored_mtime_ms FROM saf_mirror_state",
        ).use { stmt ->
            while (stmt.step()) {
                val row = SafMirrorRow(stmt.getText(0), stmt.getText(1), stmt.getLong(2))
                map[row.path] = row
            }
        }
        map
    }

    suspend fun upsertSafMirrorRow(row: SafMirrorRow) = mutex.withLock {
        execStmt(
            """
            INSERT INTO saf_mirror_state (path, last_mirrored_sha256, last_mirrored_mtime_ms)
            VALUES (?, ?, ?)
            ON CONFLICT(path) DO UPDATE SET
              last_mirrored_sha256 = excluded.last_mirrored_sha256,
              last_mirrored_mtime_ms = excluded.last_mirrored_mtime_ms
            """.trimIndent(),
        ) { stmt ->
            stmt.bindText(1, row.path)
            stmt.bindText(2, row.lastMirroredSha256)
            stmt.bindLong(3, row.lastMirroredMtimeMs)
        }
    }

    suspend fun deleteSafMirrorRow(path: String) = mutex.withLock {
        execStmt("DELETE FROM saf_mirror_state WHERE path = ?") { it.bindText(1, path) }
    }

    // --- Offline Queries (FTS5, Graph, Backlinks, Tasks, Tags) ---

    suspend fun listNotes(folder: String? = null, tag: String? = null): List<NoteSummary> = mutex.withLock {
        val cleanFolder = folder?.trim('/')?.takeIf { it.isNotEmpty() }
        val cleanTag = tag?.trimStart('#')?.lowercase()?.takeIf { it.isNotEmpty() }
        val clauses = mutableListOf("f.is_markdown = 1")
        val binds = mutableListOf<String>()
        if (cleanFolder != null) {
            clauses.add("f.path LIKE ?")
            binds.add("$cleanFolder/%")
        }
        if (cleanTag != null) {
            clauses.add("EXISTS (SELECT 1 FROM note_tags t WHERE t.path = f.path AND (t.tag = ? OR t.tag LIKE ?))")
            binds.add(cleanTag)
            binds.add("$cleanTag/%")
        }

        val rows = mutableListOf<NoteSummary>()
        val sql = """
            SELECT f.path, COALESCE(m.title, f.path), COALESCE(m.basename, f.path),
                   COALESCE(m.aliases_json, '[]'), COALESCE(m.word_count, 0),
                   f.mtime_ms, f.disk_sha256, f.dirty_op, f.conflict_copy_path
            FROM files_local f
            LEFT JOIN notes_meta m ON m.path = f.path
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY f.mtime_ms DESC
        """.trimIndent()
        connection.prepare(sql).use { stmt ->
            binds.forEachIndexed { idx, value -> stmt.bindText(idx + 1, value) }
            while (stmt.step()) {
                val path = stmt.getText(0)
                val aliasesJson = stmt.getText(3)
                val aliases = runCatching { json.decodeFromString<List<String>>(aliasesJson) }.getOrDefault(emptyList())
                val conflictCopy = stmt.getNullableText(8)
                rows.add(
                    NoteSummary(
                        path = path,
                        title = stmt.getText(1),
                        basename = stmt.getText(2),
                        folder = path.substringBeforeLast('/', ""),
                        tags = emptyList(),
                        aliases = aliases,
                        wordCount = stmt.getInt(4),
                        mtimeMs = stmt.getLong(5),
                        sha256 = stmt.getText(6),
                        dirty = stmt.getNullableText(7) != null,
                        hasConflict = conflictCopy != null,
                        conflictCopyPath = conflictCopy,
                    ),
                )
            }
        }

        rows.map { summary ->
            val tags = getTagsForPathLocked(summary.path)
            summary.copy(tags = tags)
        }
    }

    private fun getTagsForPathLocked(path: String): List<String> {
        val tags = mutableListOf<String>()
        connection.prepare("SELECT tag FROM note_tags WHERE path = ? ORDER BY tag ASC").use { stmt ->
            stmt.bindText(1, path)
            while (stmt.step()) tags.add(stmt.getText(0))
        }
        return tags
    }

    suspend fun searchOffline(
        query: String,
        folder: String? = null,
        tag: String? = null,
        limit: Int = 30,
    ): List<OfflineSearchHit> = mutex.withLock {
        val safeMatch = sanitizeFtsQuery(query) ?: return@withLock emptyList()
        val cleanFolder = folder?.trim('/')?.takeIf { it.isNotEmpty() }
        val cleanTag = tag?.trimStart('#')?.lowercase()?.takeIf { it.isNotEmpty() }
        val clauses = mutableListOf("notes_fts MATCH ?")
        val binds = mutableListOf(safeMatch)

        if (cleanFolder != null) {
            clauses.add("notes_fts.path LIKE ?")
            binds.add("$cleanFolder/%")
        }
        if (cleanTag != null) {
            clauses.add("EXISTS (SELECT 1 FROM note_tags t WHERE t.path = notes_fts.path AND (t.tag = ? OR t.tag LIKE ?))")
            binds.add(cleanTag)
            binds.add("$cleanTag/%")
        }

        val hits = mutableListOf<OfflineSearchHit>()
        val sql = """
            SELECT notes_fts.path,
                   COALESCE(m.title, notes_fts.title),
                   snippet(notes_fts, 5, '[', ']', '…', 24),
                   bm25(notes_fts, 5.0, 3.0, 2.0, 2.0, 1.0) AS rank_score
            FROM notes_fts
            LEFT JOIN notes_meta m ON m.path = notes_fts.path
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY rank_score ASC
            LIMIT ?
        """.trimIndent()
        connection.prepare(sql).use { stmt ->
            binds.forEachIndexed { idx, value -> stmt.bindText(idx + 1, value) }
            stmt.bindInt(binds.size + 1, limit.coerceIn(1, 100))
            while (stmt.step()) {
                val path = stmt.getText(0)
                hits.add(
                    OfflineSearchHit(
                        path = path,
                        title = stmt.getText(1),
                        snippet = stmt.getText(2),
                        rankScore = stmt.getDouble(3),
                        tags = emptyList(),
                        folder = path.substringBeforeLast('/', ""),
                    ),
                )
            }
        }
        hits.map { it.copy(tags = getTagsForPathLocked(it.path)) }
    }

    suspend fun resolveNotePath(pathOrTarget: String): String? = mutex.withLock {
        val trimmed = pathOrTarget.trim()
        if (trimmed.isEmpty()) return@withLock null
        val allPaths = listAllLivePathsLocked()
        val index = buildKnownPathsIndex(allPaths)
        resolveWikiLinkTarget(trimmed, "", index)
    }

    suspend fun getNoteDetail(pathOrTarget: String, contentLoader: (String) -> String?): NoteDetail? = mutex.withLock {
        val allPaths = listAllLivePathsLocked()
        val index = buildKnownPathsIndex(allPaths)
        val resolvedPath = resolveWikiLinkTarget(pathOrTarget.trim(), "", index) ?: return@withLock null
        val fileRow = getFileRowLocked(resolvedPath) ?: return@withLock null
        val content = contentLoader(resolvedPath) ?: return@withLock null

        var title = getBasenameWithoutMd(resolvedPath)
        var basename = getBasenameWithoutMd(resolvedPath)
        var aliases = emptyList<String>()
        var frontmatterJson = "{}"
        var headings = emptyList<ParsedHeading>()
        var tasks = emptyList<ParsedTask>()

        connection.prepare(
            "SELECT title, basename, aliases_json, frontmatter_json, headings_json, tasks_json FROM notes_meta WHERE path = ?",
        ).use { stmt ->
            stmt.bindText(1, resolvedPath)
            if (stmt.step()) {
                title = stmt.getText(0)
                basename = stmt.getText(1)
                aliases = runCatching { json.decodeFromString<List<String>>(stmt.getText(2)) }.getOrDefault(emptyList())
                frontmatterJson = stmt.getText(3)
                headings = runCatching { json.decodeFromString<List<ParsedHeading>>(stmt.getText(4)) }.getOrDefault(emptyList())
                tasks = runCatching { json.decodeFromString<List<ParsedTask>>(stmt.getText(5)) }.getOrDefault(emptyList())
            }
        }

        val tags = getTagsForPathLocked(resolvedPath)

        val outgoing = mutableListOf<OutgoingLinkEntry>()
        connection.prepare(
            "SELECT target_raw, target_path, heading, alias, is_embed, line_number, snippet FROM note_links WHERE source_path = ? ORDER BY line_number ASC",
        ).use { stmt ->
            stmt.bindText(1, resolvedPath)
            while (stmt.step()) {
                outgoing.add(
                    OutgoingLinkEntry(
                        targetRaw = stmt.getText(0),
                        targetPath = stmt.getNullableText(1),
                        heading = stmt.getNullableText(2),
                        alias = stmt.getNullableText(3),
                        isEmbed = stmt.getInt(4) == 1,
                        lineNumber = stmt.getInt(5),
                        snippet = stmt.getText(6),
                    ),
                )
            }
        }

        val backlinks = mutableListOf<BacklinkEntry>()
        connection.prepare(
            """
            SELECT l.source_path, COALESCE(m.title, l.source_path), l.line_number, l.snippet, l.heading, l.is_embed
            FROM note_links l
            LEFT JOIN notes_meta m ON m.path = l.source_path
            WHERE l.target_path = ? AND l.source_path != ?
            ORDER BY l.source_path ASC, l.line_number ASC
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, resolvedPath)
            stmt.bindText(2, resolvedPath)
            while (stmt.step()) {
                backlinks.add(
                    BacklinkEntry(
                        sourcePath = stmt.getText(0),
                        sourceTitle = stmt.getText(1),
                        lineNumber = stmt.getInt(2),
                        snippet = stmt.getText(3),
                        heading = stmt.getNullableText(4),
                        isEmbed = stmt.getInt(5) == 1,
                    ),
                )
            }
        }

        val linkedSources = backlinks.map { it.sourcePath }.toSet()
        val unlinkedMentions = mutableListOf<UnlinkedMention>()
        if (basename.length >= 3) {
            val safePhrase = "\"${basename.replace("\"", "\"\"")}\""
            runCatching {
                connection.prepare(
                    """
                    SELECT notes_fts.path, COALESCE(m.title, notes_fts.title),
                           snippet(notes_fts, 5, '[', ']', '…', 20)
                    FROM notes_fts
                    LEFT JOIN notes_meta m ON m.path = notes_fts.path
                    WHERE notes_fts MATCH ? AND notes_fts.path != ?
                    LIMIT 20
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.bindText(1, safePhrase)
                    stmt.bindText(2, resolvedPath)
                    while (stmt.step()) {
                        val src = stmt.getText(0)
                        if (src !in linkedSources) {
                            unlinkedMentions.add(
                                UnlinkedMention(
                                    sourcePath = src,
                                    sourceTitle = stmt.getText(1),
                                    snippet = stmt.getText(2),
                                ),
                            )
                        }
                    }
                }
            }
        }

        NoteDetail(
            path = resolvedPath,
            title = title,
            basename = basename,
            content = content,
            sha256 = fileRow.diskSha256,
            mtimeMs = fileRow.mtimeMs,
            tags = tags,
            aliases = aliases,
            frontmatterJson = frontmatterJson,
            headings = headings,
            tasks = tasks,
            outgoingLinks = outgoing,
            backlinks = backlinks,
            unlinkedMentions = unlinkedMentions,
            dirty = fileRow.dirtyOp != null,
            conflictCopyPath = fileRow.conflictCopyPath,
        )
    }

    suspend fun getLocalGraph(centerPath: String, maxDepth: Int = 1): LocalGraphData = mutex.withLock {
        val visited = linkedMapOf<String, Int>(centerPath to 0)
        val edges = linkedSetOf<LocalGraphEdge>()
        var frontier = listOf(centerPath)
        val depthLimit = maxDepth.coerceIn(1, 2)

        for (hop in 1..depthLimit) {
            val nextFrontier = mutableListOf<String>()
            for (node in frontier) {
                connection.prepare(
                    "SELECT DISTINCT target_path FROM note_links WHERE source_path = ? AND target_path IS NOT NULL AND target_path != ?",
                ).use { stmt ->
                    stmt.bindText(1, node)
                    stmt.bindText(2, node)
                    while (stmt.step()) {
                        val target = stmt.getText(0)
                        edges.add(LocalGraphEdge(node, target))
                        if (target !in visited) {
                            visited[target] = hop
                            nextFrontier.add(target)
                        }
                    }
                }
                connection.prepare(
                    "SELECT DISTINCT source_path FROM note_links WHERE target_path = ? AND source_path != ?",
                ).use { stmt ->
                    stmt.bindText(1, node)
                    stmt.bindText(2, node)
                    while (stmt.step()) {
                        val src = stmt.getText(0)
                        edges.add(LocalGraphEdge(src, node))
                        if (src !in visited) {
                            visited[src] = hop
                            nextFrontier.add(src)
                        }
                    }
                }
            }
            frontier = nextFrontier
        }

        val nodes = visited.map { (path, hop) ->
            val label = connection.prepare("SELECT title FROM notes_meta WHERE path = ?").use { stmt ->
                stmt.bindText(1, path)
                if (stmt.step()) stmt.getText(0) else getBasenameWithoutMd(path)
            }
            LocalGraphNode(path = path, label = label, hop = hop)
        }
        LocalGraphData(centerPath = centerPath, nodes = nodes, edges = edges.toList())
    }

    suspend fun listOrphanNotes(): List<NoteSummary> = mutex.withLock {
        val result = mutableListOf<NoteSummary>()
        connection.prepare(
            """
            SELECT f.path, COALESCE(m.title, f.path), COALESCE(m.basename, f.path),
                   COALESCE(m.word_count, 0), f.mtime_ms, f.disk_sha256, f.dirty_op, f.conflict_copy_path
            FROM files_local f
            LEFT JOIN notes_meta m ON m.path = f.path
            WHERE f.is_markdown = 1
              AND NOT EXISTS (SELECT 1 FROM note_links l WHERE l.source_path = f.path AND l.target_path IS NOT NULL AND l.target_path != f.path)
              AND NOT EXISTS (SELECT 1 FROM note_links l WHERE l.target_path = f.path AND l.source_path != f.path)
            ORDER BY f.mtime_ms DESC
            """.trimIndent(),
        ).use { stmt ->
            while (stmt.step()) {
                val path = stmt.getText(0)
                val conflictCopy = stmt.getNullableText(7)
                result.add(
                    NoteSummary(
                        path = path,
                        title = stmt.getText(1),
                        basename = stmt.getText(2),
                        folder = path.substringBeforeLast('/', ""),
                        tags = emptyList(),
                        aliases = emptyList(),
                        wordCount = stmt.getInt(3),
                        mtimeMs = stmt.getLong(4),
                        sha256 = stmt.getText(5),
                        dirty = stmt.getNullableText(6) != null,
                        hasConflict = conflictCopy != null,
                        conflictCopyPath = conflictCopy,
                    ),
                )
            }
        }
        result
    }

    suspend fun listOpenTasks(): List<OpenTaskEntry> = mutex.withLock {
        val openTasks = mutableListOf<OpenTaskEntry>()
        connection.prepare("SELECT path, title, tasks_json FROM notes_meta ORDER BY title ASC").use { stmt ->
            while (stmt.step()) {
                val path = stmt.getText(0)
                val title = stmt.getText(1)
                val tasks = runCatching { json.decodeFromString<List<ParsedTask>>(stmt.getText(2)) }.getOrDefault(emptyList())
                for (task in tasks) {
                    if (!task.completed) {
                        openTasks.add(
                            OpenTaskEntry(
                                path = path,
                                noteTitle = title,
                                text = task.text,
                                completed = false,
                                lineNumber = task.lineNumber,
                            ),
                        )
                    }
                }
            }
        }
        openTasks
    }

    suspend fun listAllTags(): List<Pair<String, Int>> = mutex.withLock {
        val tags = mutableListOf<Pair<String, Int>>()
        connection.prepare("SELECT tag, COUNT(*) AS cnt FROM note_tags GROUP BY tag ORDER BY cnt DESC, tag ASC").use { stmt ->
            while (stmt.step()) {
                tags.add(stmt.getText(0) to stmt.getInt(1))
            }
        }
        tags
    }

    suspend fun countConflicts(): Int = mutex.withLock {
        connection.prepare("SELECT COUNT(*) FROM files_local WHERE conflict_copy_path IS NOT NULL").use { stmt ->
            if (stmt.step()) stmt.getInt(0) else 0
        }
    }

    override fun close() {
        connection.close()
    }
}
