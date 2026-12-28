package com.dubiza.skryf

import androidx.compose.ui.text.TextRange
import androidx.lifecycle.SavedStateHandle
import com.dubiza.skryf.core.network.OAuth2PkceManager
import com.dubiza.skryf.core.network.SkryfApiClient
import com.dubiza.skryf.core.storage.InMemoryCredentialStore
import com.dubiza.skryf.core.storage.LocalVaultDatabase
import com.dubiza.skryf.core.storage.PosixVaultFileSystem
import com.dubiza.skryf.core.storage.VaultRepository
import com.dubiza.skryf.ui.DualPaneMode
import com.dubiza.skryf.ui.SkryfWorkspaceViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceViewModelContinuityTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var tempDir: File
    private lateinit var db: LocalVaultDatabase
    private lateinit var repo: VaultRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tempDir = Files.createTempDirectory("skryf-vm-test").toFile()
        db = LocalVaultDatabase(File(tempDir, "vm.db").absolutePath)
        repo = VaultRepository(PosixVaultFileSystem(File(tempDir, "vault")), db)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        db.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun savedStateHandlePreservesDraftCursorAndSplitPaneAcrossRecreate() = runTest {
        val store = InMemoryCredentialStore()
        val http = OkHttpClient()
        val oauth = OAuth2PkceManager(http, store)
        val api = SkryfApiClient(http, oauth)
        val savedState = SavedStateHandle()

        val vm1 = SkryfWorkspaceViewModel(savedState, repo, store, oauth, api, syncEngine = null)
        advanceUntilIdle()

        vm1.openPrimaryNote("Welcome to Skryf.md")
        advanceUntilIdle()
        vm1.updatePrimaryDraft("# Draft in progress\nUnfolded mid-sentence!", TextRange(19))
        vm1.openNoteBeside("Guides/Knowledge Graph.md")
        advanceUntilIdle()

        // Recreate ViewModel with same SavedStateHandle (simulating process/posture continuity)
        val vm2 = SkryfWorkspaceViewModel(savedState, repo, store, oauth, api, syncEngine = null)
        advanceUntilIdle()

        assertEquals("Welcome to Skryf.md", vm2.uiState.value.primaryNotePath)
        assertEquals("# Draft in progress\nUnfolded mid-sentence!", vm2.uiState.value.primaryDraftText)
        assertEquals(TextRange(19), vm2.uiState.value.primarySelection)
        assertEquals("Guides/Knowledge Graph.md", vm2.uiState.value.secondarySplitNotePath)
        assertEquals(DualPaneMode.SPLIT_NOTES, vm2.uiState.value.dualPaneMode)
    }
}
