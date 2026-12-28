package com.dubiza.skryf.core.network

import com.dubiza.skryf.core.model.AuthMode
import com.dubiza.skryf.core.model.OAuthAuthorizationServerMetadata
import com.dubiza.skryf.core.model.OAuthDcrRequest
import com.dubiza.skryf.core.model.OAuthDcrResponse
import com.dubiza.skryf.core.model.OAuthProtectedResourceMetadata
import com.dubiza.skryf.core.model.OAuthTokenResponse
import com.dubiza.skryf.core.model.StoredAuthSession
import com.dubiza.skryf.core.model.VaultScopes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class PendingOAuthRequest(
    val authorizeUrl: String,
    val serverOrigin: String,
    val tokenEndpoint: String,
    val clientId: String,
    val redirectUri: String,
    val codeVerifier: String,
    val state: String,
    val resource: String,
)

class OAuth2PkceManager(
    private val httpClient: OkHttpClient,
    private val sessionStore: AuthSessionStore,
    private val json: Json = defaultSkryfJson(),
    private val clientName: String = "Skryf Android",
    private val nowMs: () -> Long = System::currentTimeMillis,
) : TokenProvider {

    private val refreshMutex = Mutex()
    private val registeredClientCache = mutableMapOf<String, String>()

    override suspend fun currentServerUrl(): String? =
        sessionStore.loadSession()?.serverUrl?.trimEnd('/')?.takeIf { it.isNotEmpty() }

    override suspend fun getValidAccessToken(forceRefresh: Boolean): String? {
        val session = sessionStore.loadSession() ?: return null
        return when (session.mode) {
            AuthMode.OFFLINE_ONLY -> null
            AuthMode.PERSONAL_ACCESS_TOKEN -> session.accessToken
            AuthMode.OAUTH2_PKCE -> {
                val expiresAt = session.expiresAtEpochMs
                val expiresSoon = expiresAt != null && nowMs() >= expiresAt - 60_000L
                if (!forceRefresh && !expiresSoon && !session.accessToken.isNullOrBlank()) {
                    session.accessToken
                } else {
                    refreshMutex.withLock {
                        val latest = sessionStore.loadSession() ?: return@withLock null
                        val latestExpiresAt = latest.expiresAtEpochMs
                        val stillExpiring = latestExpiresAt != null && nowMs() >= latestExpiresAt - 60_000L
                        if (!forceRefresh && !stillExpiring && !latest.accessToken.isNullOrBlank()) {
                            return@withLock latest.accessToken
                        }
                        val refreshed = performRefresh(latest)
                        refreshed.accessToken
                    }
                }
            }
        }
    }

    suspend fun discoverEndpoints(serverUrl: String): Pair<String, OAuthAuthorizationServerMetadata> =
        withContext(Dispatchers.IO) {
            val origin = normalizeOrigin(serverUrl)
            val prmUrl = "$origin/.well-known/oauth-protected-resource/api"
            val issuer = try {
                val prmReq = Request.Builder().url(prmUrl).get().build()
                httpClient.newCall(prmReq).execute().use { res ->
                    if (res.isSuccessful) {
                        val body = res.body?.string().orEmpty()
                        val prm = json.decodeFromString<OAuthProtectedResourceMetadata>(body)
                        prm.authorizationServers.firstOrNull()?.trimEnd('/') ?: origin
                    } else {
                        origin
                    }
                }
            } catch (_: Exception) {
                origin
            }

            val asUrl = "$issuer/.well-known/oauth-authorization-server"
            val asReq = Request.Builder().url(asUrl).get().build()
            val metadata = httpClient.newCall(asReq).execute().use { res ->
                if (!res.isSuccessful) {
                    throw IOException("OAuth discovery failed: HTTP ${res.code}")
                }
                val body = res.body?.string() ?: throw IOException("Empty OAuth metadata response")
                json.decodeFromString<OAuthAuthorizationServerMetadata>(body)
            }
            origin to metadata
        }

    suspend fun beginAuthorization(
        serverUrl: String,
        scopes: List<String> = VaultScopes.MOBILE_DEFAULT,
    ): PendingOAuthRequest = withContext(Dispatchers.IO) {
        val (origin, metadata) = discoverEndpoints(serverUrl)
        val redirectUri = "$origin/oauth/mobile-callback"
        val resource = "$origin/api"
        val clientId = ensureClientRegistered(origin, metadata, redirectUri)

        val (verifier, challenge) = CryptoHelpers.generatePkcePair()
        val state = CryptoHelpers.randomBase64Url(16)
        val scopeParam = scopes.joinToString(" ")

        val authUri = buildString {
            append(metadata.authorizationEndpoint)
            append(if ('?' in metadata.authorizationEndpoint) '&' else '?')
            append("response_type=code")
            append("&client_id=").append(enc(clientId))
            append("&redirect_uri=").append(enc(redirectUri))
            append("&scope=").append(enc(scopeParam))
            append("&state=").append(enc(state))
            append("&resource=").append(enc(resource))
            append("&code_challenge=").append(enc(challenge))
            append("&code_challenge_method=S256")
        }

        PendingOAuthRequest(
            authorizeUrl = authUri,
            serverOrigin = origin,
            tokenEndpoint = metadata.tokenEndpoint,
            clientId = clientId,
            redirectUri = redirectUri,
            codeVerifier = verifier,
            state = state,
            resource = resource,
        )
    }

    suspend fun exchangeAuthorizationCode(
        pending: PendingOAuthRequest,
        callbackUrl: String,
    ): StoredAuthSession = withContext(Dispatchers.IO) {
        val query = parseQueryParams(callbackUrl)
        val error = query["error"]
        if (error != null) {
            val desc = query["error_description"] ?: error
            throw IOException("OAuth sign-in denied: $desc")
        }
        val returnedState = query["state"]
        if (returnedState != pending.state) {
            throw SecurityException("OAuth state mismatch")
        }
        val code = query["code"]?.takeIf { it.isNotBlank() }
            ?: throw IOException("Missing OAuth authorization code")

        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", pending.redirectUri)
            .add("client_id", pending.clientId)
            .add("code_verifier", pending.codeVerifier)
            .add("resource", pending.resource)
            .build()

        val req = Request.Builder()
            .url(pending.tokenEndpoint)
            .post(form)
            .build()

        val tokenResp = httpClient.newCall(req).execute().use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw IOException("Token exchange failed: HTTP ${res.code} $body")
            }
            json.decodeFromString<OAuthTokenResponse>(body)
        }

        val session = StoredAuthSession(
            mode = AuthMode.OAUTH2_PKCE,
            serverUrl = pending.serverOrigin,
            accessToken = tokenResp.accessToken,
            refreshToken = tokenResp.refreshToken,
            expiresAtEpochMs = nowMs() + tokenResp.expiresIn * 1000L,
            clientId = pending.clientId,
            tokenEndpoint = pending.tokenEndpoint,
            scopes = tokenResp.scope.split(' ').filter { it.isNotBlank() },
        )
        sessionStore.saveSession(session)
        session
    }

    private suspend fun ensureClientRegistered(
        origin: String,
        metadata: OAuthAuthorizationServerMetadata,
        redirectUri: String,
    ): String {
        registeredClientCache[origin]?.let { return it }

        val existing = sessionStore.loadSession()
        val cachedClientId = existing?.clientId
        if (existing != null && existing.serverUrl.trimEnd('/') == origin && !cachedClientId.isNullOrBlank()) {
            registeredClientCache[origin] = cachedClientId
            return cachedClientId
        }

        val registrationEndpoint = metadata.registrationEndpoint
            ?: throw IOException("Server does not advertise OAuth dynamic client registration endpoint")

        val payload = json.encodeToString(
            OAuthDcrRequest(
                clientName = clientName,
                redirectUris = listOf(redirectUri),
            ),
        )
        val req = Request.Builder()
            .url(registrationEndpoint)
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val dcr = httpClient.newCall(req).execute().use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw IOException("OAuth client registration failed: HTTP ${res.code} $body")
            }
            json.decodeFromString<OAuthDcrResponse>(body)
        }

        registeredClientCache[origin] = dcr.clientId
        return dcr.clientId
    }

    private suspend fun performRefresh(session: StoredAuthSession): StoredAuthSession =
        withContext(Dispatchers.IO) {
            val refreshToken = session.refreshToken
                ?: throw IOException("No refresh token available; please sign in again")
            val tokenEndpoint = session.tokenEndpoint
                ?: throw IOException("Missing OAuth token endpoint; please sign in again")
            val clientId = session.clientId
                ?: throw IOException("Missing OAuth client ID; please sign in again")
            val origin = normalizeOrigin(session.serverUrl)

            val form = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", refreshToken)
                .add("client_id", clientId)
                .add("resource", "$origin/api")
                .build()

            val req = Request.Builder()
                .url(tokenEndpoint)
                .post(form)
                .build()

            val tokenResp = httpClient.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    throw IOException("Token refresh failed: HTTP ${res.code} $body")
                }
                json.decodeFromString<OAuthTokenResponse>(body)
            }

            val updated = session.copy(
                accessToken = tokenResp.accessToken,
                refreshToken = tokenResp.refreshToken ?: session.refreshToken,
                expiresAtEpochMs = nowMs() + tokenResp.expiresIn * 1000L,
                scopes = tokenResp.scope.split(' ').filter { it.isNotBlank() }.ifEmpty { session.scopes },
            )
            sessionStore.saveSession(updated)
            updated
        }

    companion object {
        fun normalizeOrigin(rawUrl: String): String {
            val trimmed = rawUrl.trim().trimEnd('/')
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase() ?: throw IllegalArgumentException("Server URL must include http:// or https://")
            val authority = uri.rawAuthority ?: throw IllegalArgumentException("Invalid server URL: $rawUrl")
            return "$scheme://$authority"
        }

        private fun enc(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name())

        internal fun parseQueryParams(url: String): Map<String, String> {
            val qIdx = url.indexOf('?')
            if (qIdx == -1) return emptyMap()
            val query = url.substring(qIdx + 1).substringBefore('#')
            if (query.isBlank()) return emptyMap()
            return buildMap {
                for (pair in query.split('&')) {
                    if (pair.isEmpty()) continue
                    val eq = pair.indexOf('=')
                    if (eq == -1) {
                        put(URLDecoder.decode(pair, StandardCharsets.UTF_8.name()), "")
                    } else {
                        val k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8.name())
                        val v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8.name())
                        put(k, v)
                    }
                }
            }
        }
    }
}
