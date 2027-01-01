package com.dubiza.skryf.core.network

import com.dubiza.skryf.core.model.AuthMode
import com.dubiza.skryf.core.model.StoredAuthSession
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class InMemorySessionStore(var current: StoredAuthSession? = null) : AuthSessionStore {
    override suspend fun loadSession(): StoredAuthSession? = current
    override suspend fun saveSession(session: StoredAuthSession) {
        current = session
    }
    override suspend fun clearSession() {
        current = null
    }
}

class SkryfNetworkTest {
    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun oauth2DiscoveryDcrExchangeTargetsApiAudience() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"resource":"$baseUrl/api","authorization_servers":["$baseUrl"]}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"issuer":"$baseUrl","authorization_endpoint":"$baseUrl/authorize","token_endpoint":"$baseUrl/oauth/token","registration_endpoint":"$baseUrl/oauth/register"}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(201).setBody("""{"client_id":"cid-123","client_name":"Skryf Android"}"""),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"access_token":"tok-1","refresh_token":"ref-1","expires_in":3600,"scope":"vault:read vault:write offline_access","resource":"$baseUrl/api"}""",
            ),
        )

        val store = InMemorySessionStore()
        val manager = OAuth2PkceManager(OkHttpClient(), store)
        val pending = manager.beginAuthorization(baseUrl)

        assertTrue("authorizeUrl must target /api audience", "resource=" in pending.authorizeUrl)
        assertTrue("authorizeUrl must use S256 PKCE", "code_challenge_method=S256" in pending.authorizeUrl)
        assertEquals("$baseUrl/oauth/mobile-callback", pending.redirectUri)

        // Drain discovery + DCR requests
        server.takeRequest()
        server.takeRequest()
        val dcrReq = server.takeRequest()
        assertTrue(dcrReq.body.readUtf8().contains("$baseUrl/oauth/mobile-callback"))

        val session = manager.exchangeAuthorizationCode(
            pending,
            "com.dubiza.skryf://oauth2redirect?code=authcode-xyz&state=${pending.state}",
        )
        assertEquals(AuthMode.OAUTH2_PKCE, session.mode)
        assertEquals("tok-1", session.accessToken)
        assertEquals("ref-1", session.refreshToken)

        val tokenReq = server.takeRequest()
        val form = tokenReq.body.readUtf8()
        assertTrue("token request must include code_verifier", "code_verifier=${pending.codeVerifier}" in form)
        assertTrue("token request must target /api resource", "resource=" in form)
    }

    @Test
    fun apiClientRefreshesOn401AndHandlesConflict409AndSpaceEncoding() = runTest {
        val store = InMemorySessionStore(
            StoredAuthSession(
                mode = AuthMode.OAUTH2_PKCE,
                serverUrl = baseUrl,
                accessToken = "expired-tok",
                refreshToken = "ref-old",
                expiresAtEpochMs = System.currentTimeMillis() + 600_000L,
                clientId = "cid-123",
                tokenEndpoint = "$baseUrl/oauth/token",
                scopes = listOf("vault:read", "vault:write", "offline_access"),
            ),
        )
        val manager = OAuth2PkceManager(OkHttpClient(), store)
        val api = SkryfApiClient(OkHttpClient(), manager)

        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(
            MockResponse().setBody(
                """{"access_token":"fresh-tok","refresh_token":"ref-new","expires_in":3600,"scope":"vault:read vault:write offline_access"}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"error":"Merge conflict","currentSha256":"abc","currentMtimeMs":123,"hasBaseVersion":true,"conflictMarkdown":"<<<<<<< local\na\n=======\nb\n>>>>>>> remote"}""",
            ),
        )

        val outcome = api.putFile("Projects/My Note.md", "hello".toByteArray(), expectedBaseSha256 = "base1")
        assertTrue(outcome is PutOutcome.Conflict)
        val conflict = (outcome as PutOutcome.Conflict).conflict
        assertEquals("abc", conflict.currentSha256)
        assertTrue(conflict.conflictMarkdown!!.contains("<<<<<<< local"))

        val firstPut = server.takeRequest()
        assertEquals("/api/sync/file/Projects/My%20Note.md?merge=auto", firstPut.path)
        assertEquals("Bearer expired-tok", firstPut.getHeader("Authorization"))

        server.takeRequest() // refresh request
        val retryPut = server.takeRequest()
        assertEquals("Bearer fresh-tok", retryPut.getHeader("Authorization"))
        assertEquals("ref-new", store.current?.refreshToken)
    }
}
