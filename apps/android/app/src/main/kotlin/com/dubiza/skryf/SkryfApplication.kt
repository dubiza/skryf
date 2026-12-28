package com.dubiza.skryf

import android.app.Application
import android.net.Uri
import com.dubiza.skryf.core.network.OAuth2PkceManager
import com.dubiza.skryf.core.network.SkryfApiClient
import com.dubiza.skryf.core.storage.AndroidKeystoreCredentialStore
import com.dubiza.skryf.core.storage.DeltaSyncEngine
import com.dubiza.skryf.core.storage.DocumentFileExternalTreeStorage
import com.dubiza.skryf.core.storage.LocalVaultDatabase
import com.dubiza.skryf.core.storage.PosixVaultFileSystem
import com.dubiza.skryf.core.storage.SafFolderMirror
import com.dubiza.skryf.core.storage.SkryfSyncEngineProvider
import com.dubiza.skryf.core.storage.SyncScheduler
import com.dubiza.skryf.core.storage.VaultRepository
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class SkryfApplication : Application(), SkryfSyncEngineProvider {
    lateinit var vaultFs: PosixVaultFileSystem
        private set
    lateinit var vaultDb: LocalVaultDatabase
        private set
    lateinit var credentialStore: AndroidKeystoreCredentialStore
        private set
    lateinit var httpClient: OkHttpClient
        private set
    lateinit var oauthManager: OAuth2PkceManager
        private set
    lateinit var apiClient: SkryfApiClient
        private set
    lateinit var vaultRepository: VaultRepository
        private set
    lateinit var syncEngine: DeltaSyncEngine
        private set

    override fun onCreate() {
        super.onCreate()
        val vaultRoot = File(filesDir, "vaults/default")
        val dbPath = File(filesDir, "skryf_vault_index.db").absolutePath

        vaultFs = PosixVaultFileSystem(vaultRoot)
        vaultDb = LocalVaultDatabase(dbPath)
        credentialStore = AndroidKeystoreCredentialStore(this)
        httpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
        oauthManager = OAuth2PkceManager(httpClient, credentialStore)
        apiClient = SkryfApiClient(httpClient, oauthManager)
        vaultRepository = VaultRepository(vaultFs, vaultDb)
        syncEngine = DeltaSyncEngine(
            fileSystem = vaultFs,
            database = vaultDb,
            apiClient = apiClient,
            safMirrorProvider = {
                val uriStr = runBlocking { vaultDb.getMeta(KEY_SAF_TREE_URI) }
                uriStr?.let {
                    SafFolderMirror(
                        posixFs = vaultFs,
                        db = vaultDb,
                        externalStorage = DocumentFileExternalTreeStorage(this, Uri.parse(it)),
                    )
                }
            },
        )
        SyncScheduler.schedulePeriodic(this)
    }

    override suspend fun runBackgroundSync(): Boolean {
        val session = credentialStore.loadSession() ?: return true
        if (session.serverUrl.isBlank() || session.accessToken.isNullOrBlank()) return true
        return runCatching {
            syncEngine.sync()
            true
        }.getOrElse { error ->
            vaultDb.setMeta("last_error", error.message ?: "Background sync failed")
            false
        }
    }

    companion object {
        const val KEY_SAF_TREE_URI = "saf_tree_uri"
    }
}
