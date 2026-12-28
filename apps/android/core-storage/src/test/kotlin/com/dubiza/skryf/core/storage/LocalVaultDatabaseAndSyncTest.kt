package com.dubiza.skryf.core.storage

import com.dubiza.skryf.core.model.AuthMode
import com.dubiza.skryf.core.model.StoredAuthSession
import com.dubiza.skryf.core.network.CryptoHelpers
import com.dubiza.skryf.core.network.OAuth2PkceManager
import com.dubiza.skryf.core.network.SkryfApiClient
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalVaultDatabaseAndSyncTest {
    private lateinit var tempDir: File
    private lateinit var posixFs: PosixVaultFileSystem
    private lateinit var db: LocalVaultDatabase
    private lateinit var repo: VaultRepository

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("skryf-storage-test").toFile()
        posixFs = PosixVaultFileSystem(File(tempDir, "vault"))
        db = LocalVaultDatabase(File(tempDir, "skryf.db").absolutePath)
        repo = VaultRepository(posixFs, db)
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        if (::tempDir.isInitialized) tempDir.deleteRecursively()
    }

    @Test
    fun offlineFts5BacklinksUnlinkedMentionsAndMoveRewriting() = runTest {
        repo.writeNote(
            "Projects/Skryf.md",
            "# Skryf\nBuilding offline search with [[Foldables]] and #android.\n- [ ] Ship beta\n",
        )
        repo.writeNote(
            "Journal/Idea.md",
            "# Idea\nSkryf keeps plain markdown files for Obsidian.\n",
        )
        // Creating Foldables AFTER Skryf must backfill Skryf's unresolved incoming wikilink!
        repo.writeNote("Guides/Foldables.md", "# Foldables\nSupport book and tabletop postures.\n")

        val hits = repo.searchOffline("obsidian markdown")
        assertEquals(listOf("Journal/Idea.md"), hits.map { it.path })

        val foldableDetail = repo.getNoteDetail("Guides/Foldables.md")!!
        assertEquals(listOf("Projects/Skryf.md"), foldableDetail.backlinks.map { it.sourcePath })

        val skryfDetail = repo.getNoteDetail("Projects/Skryf.md")!!
        assertTrue(skryfDetail.unlinkedMentions.any { it.sourcePath == "Journal/Idea.md" })

        val openTasks = repo.listOpenTasks()
        assertEquals(1, openTasks.size)
        assertEquals("Ship beta", openTasks.first().text)

        val rewritten = repo.moveNote("Guides/Foldables.md", "Guides/Foldable Devices.md", rewriteLinks = true)
        assertEquals(listOf("Projects/Skryf.md"), rewritten)
        val updatedSkryf = repo.readNoteText("Projects/Skryf.md")!!
        assertTrue(updatedSkryf.contains("[[Foldable Devices]]"))
    }

    @Test
    fun safMirrorTwoWaySyncImportsAndExportsWithMerge() = runTest {
        val safDir = File(tempDir, "obsidian-saf")
        val mirror = SafFolderMirror(posixFs, db, DirectoryExternalTreeStorage(safDir))

        repo.writeNote("Notes/Shared.md", "# Shared\n\n## Top\nLine A\n\n## Bottom\nLine B\n")
        val r1 = mirror.syncBothWays()
        assertEquals(1, r1.exported)
        assertTrue(File(safDir, "Notes/Shared.md").exists())

        // Simulate concurrent edits in Obsidian Mobile (Bottom) and Skryf (Top)
        File(safDir, "Notes/Shared.md").writeText("# Shared\n\n## Top\nLine A\n\n## Bottom\nLine B (obsidian)\n")
        repo.writeNote("Notes/Shared.md", "# Shared\n\n## Top\nLine A (skryf)\n\n## Bottom\nLine B\n")

        val r2 = mirror.syncBothWays()
        assertEquals(1, r2.imported)
        val merged = repo.readNoteText("Notes/Shared.md")!!
        assertTrue(merged.contains("Line A (skryf)"))
        assertTrue(merged.contains("Line B (obsidian)"))
    }

    @Test
    fun deltaSyncBootstrapsFromTreeAndHandlesOfflineThreeWayMerge() = runTest {
        val server = MockWebServer()
        val remoteFiles = mutableMapOf<String, String>()
        val baseText = "# Daily\n\n## Top\nalpha\n\n## Bottom\nbeta\n"
        remoteFiles["Daily/2026-12-28.md"] = baseText
        val baseSha = CryptoHelpers.sha256Hex(baseText)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/sync/tree") -> {
                        val sha = CryptoHelpers.sha256Hex(remoteFiles["Daily/2026-12-28.md"]!!)
                        MockResponse().setBody(
                            """{"latestSeq":1,"files":[{"path":"Daily/2026-12-28.md","sha256":"$sha","size":${remoteFiles["Daily/2026-12-28.md"]!!.length},"mime_type":"text/markdown; charset=utf-8","is_markdown":1,"mtime_ms":1000,"updated_at":1000,"deleted":0,"last_seq":1}]}""",
                        )
                    }
                    path.startsWith("/api/sync/changes?since=1") -> {
                        val sha = CryptoHelpers.sha256Hex(remoteFiles["Daily/2026-12-28.md"]!!)
                        MockResponse().setBody(
                            """{"cursor":2,"hasMore":false,"changes":[{"seq":2,"path":"Daily/2026-12-28.md","op":"upsert","old_path":null,"prev_sha256":"$baseSha","new_sha256":"$sha","actor":"other","created_at":2000}]}""",
                        )
                    }
                    request.method == "GET" && path == "/api/sync/file/Daily/2026-12-28.md" -> {
                        val text = remoteFiles["Daily/2026-12-28.md"]!!
                        MockResponse()
                            .setHeader("X-Skryf-Sha256", CryptoHelpers.sha256Hex(text))
                            .setHeader("X-Skryf-Seq", "2")
                            .setBody(text)
                    }
                    request.method == "PUT" && path.startsWith("/api/sync/file/Daily/2026-12-28.md") -> {
                        val body = request.body.readUtf8()
                        remoteFiles["Daily/2026-12-28.md"] = body
                        val sha = CryptoHelpers.sha256Hex(body)
                        MockResponse().setBody(
                            """{"path":"Daily/2026-12-28.md","sha256":"$sha","size":${body.length},"mimeType":"text/markdown; charset=utf-8","mtimeMs":3000,"seq":3,"merged":false,"unchanged":false}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            val store = InMemoryCredentialStore(
                StoredAuthSession(AuthMode.PERSONAL_ACCESS_TOKEN, baseUrl, accessToken = "skryf_pat_test"),
            )
            val api = SkryfApiClient(OkHttpClient(), OAuth2PkceManager(OkHttpClient(), store))
            val engine = DeltaSyncEngine(posixFs, db, api)

            val first = engine.sync()
            assertEquals(1, first.pulled)
            assertEquals(1L, first.cursor)
            assertNotNull(posixFs.readVersionSnapshotText(baseSha))

            // Concurrent non-overlapping edits on both local device and remote server
            repo.writeNote("Daily/2026-12-28.md", "# Daily\n\n## Top\nalpha (phone)\n\n## Bottom\nbeta\n")
            remoteFiles["Daily/2026-12-28.md"] = "# Daily\n\n## Top\nalpha\n\n## Bottom\nbeta (laptop)\n"

            val second = engine.sync()
            assertEquals(1, second.merged)
            assertEquals(1, second.pushed)
            val finalLocal = repo.readNoteText("Daily/2026-12-28.md")!!
            assertTrue(finalLocal.contains("alpha (phone)"))
            assertTrue(finalLocal.contains("beta (laptop)"))
            assertEquals(finalLocal, remoteFiles["Daily/2026-12-28.md"])
        } finally {
            server.shutdown()
        }
    }
}
