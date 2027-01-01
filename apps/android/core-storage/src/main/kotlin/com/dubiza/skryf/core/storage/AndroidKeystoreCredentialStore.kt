package com.dubiza.skryf.core.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.dubiza.skryf.core.model.StoredAuthSession
import com.dubiza.skryf.core.network.AuthSessionStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.skryfAuthDataStore: DataStore<Preferences> by preferencesDataStore(name = "skryf_auth_prefs")

/**
 * In-memory credential store for unit tests and ephemeral preview sessions.
 */
class InMemoryCredentialStore(private var session: StoredAuthSession? = null) : AuthSessionStore {
    override suspend fun loadSession(): StoredAuthSession? = session
    override suspend fun saveSession(session: StoredAuthSession) {
        this.session = session
    }
    override suspend fun clearSession() {
        session = null
    }
}

/**
 * Encrypts the serialized `StoredAuthSession` (PAT or OAuth 2.1 tokens) with an AES-256-GCM
 * key protected by `AndroidKeyStore` and persists ciphertext + IV in Jetpack DataStore.
 */
class AndroidKeystoreCredentialStore(
    private val context: Context,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : AuthSessionStore {

    private val keyCiphertext = stringPreferencesKey("auth_session_ct")
    private val keyIv = stringPreferencesKey("auth_session_iv")

    private fun getOrCreateMasterKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    override suspend fun loadSession(): StoredAuthSession? {
        val prefs = context.skryfAuthDataStore.data.first()
        val ctB64 = prefs[keyCiphertext] ?: return null
        val ivB64 = prefs[keyIv] ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(128, iv))
            val plaintext = cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP))
            json.decodeFromString<StoredAuthSession>(plaintext.toString(StandardCharsets.UTF_8))
        }.getOrNull()
    }

    override suspend fun saveSession(session: StoredAuthSession) {
        val plaintext = json.encodeToString(session).toByteArray(StandardCharsets.UTF_8)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
        val ct = cipher.doFinal(plaintext)
        val iv = cipher.iv
        context.skryfAuthDataStore.edit { prefs ->
            prefs[keyCiphertext] = Base64.encodeToString(ct, Base64.NO_WRAP)
            prefs[keyIv] = Base64.encodeToString(iv, Base64.NO_WRAP)
        }
    }

    override suspend fun clearSession() {
        context.skryfAuthDataStore.edit { prefs ->
            prefs.remove(keyCiphertext)
            prefs.remove(keyIv)
        }
    }

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "skryf_auth_master_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
