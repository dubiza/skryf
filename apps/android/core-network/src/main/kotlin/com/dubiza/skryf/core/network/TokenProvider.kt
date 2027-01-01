package com.dubiza.skryf.core.network

import com.dubiza.skryf.core.model.StoredAuthSession

interface AuthSessionStore {
    suspend fun loadSession(): StoredAuthSession?
    suspend fun saveSession(session: StoredAuthSession)
    suspend fun clearSession()
}

interface TokenProvider {
    suspend fun currentServerUrl(): String?
    suspend fun getValidAccessToken(forceRefresh: Boolean = false): String?
}
