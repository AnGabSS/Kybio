package eu.kanade.tachiyomi.data.sync

import android.net.Uri
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.core.sync.auth.GoogleOAuthClient
import mihon.core.sync.auth.GoogleOAuthConfig
import mihon.core.sync.auth.OAuthTokens
import mihon.core.sync.auth.SyncTokenStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLDecoder
import java.nio.file.Path

class AndroidGoogleAuthProviderTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `persists PKCE session across simulated process death and exchanges code successfully`() = runTest {
        val pkceFile = File(tempDir.toFile(), "kybio_sync_pkce.json")
        var nowEpochMs = 1_000_000L

        val initialTokenRequests = mutableListOf<Map<String, String>>()
        val initialOAuthClient = createOAuthClient(
            recordedTokenForms = initialTokenRequests,
            clockEpochMs = { nowEpochMs },
        )

        val originalProvider = AndroidGoogleAuthProvider(
            oauthClient = initialOAuthClient,
            isConfigured = true,
            pendingSessionStore = FilePendingPkceSessionStore(pkceFile, json),
            clockEpochMs = { nowEpochMs },
        )

        val session = originalProvider.startSignInSession()
        pkceFile.exists().shouldBeTrue()

        // Fresh provider + client instances simulate Android killing and recreating the process while in the browser.
        nowEpochMs += 60_000L
        val recreatedTokenRequests = mutableListOf<Map<String, String>>()
        val recreatedTokenStore = InMemorySyncTokenStore()
        val recreatedOAuthClient = createOAuthClient(
            recordedTokenForms = recreatedTokenRequests,
            tokenStore = recreatedTokenStore,
            clockEpochMs = { nowEpochMs },
        )
        val recreatedProvider = AndroidGoogleAuthProvider(
            oauthClient = recreatedOAuthClient,
            isConfigured = true,
            pendingSessionStore = FilePendingPkceSessionStore(pkceFile, json),
            clockEpochMs = { nowEpochMs },
        )

        val callbackUri = mockCallbackUri(code = "auth-code-999", state = session.state)
        val result = recreatedProvider.handleCallbackUri(callbackUri)

        result.isSuccess.shouldBeTrue()
        val tokens = result.getOrThrow()
        tokens.accessToken shouldBe "access-token"
        tokens.refreshToken shouldBe "refresh-token"
        tokens.accountEmail shouldBe "reader@example.com"
        recreatedTokenStore.saved shouldBe tokens
        recreatedTokenRequests.size shouldBe 1
        recreatedTokenRequests.single()["code"] shouldBe "auth-code-999"
        recreatedTokenRequests.single()["code_verifier"] shouldBe session.codeVerifier
        pkceFile.exists().shouldBeFalse()

        // Replaying the same callback must fail because the persisted session was cleared on consume.
        val replayResult = recreatedProvider.handleCallbackUri(callbackUri)
        replayResult.isFailure.shouldBeTrue()
        recreatedTokenRequests.size shouldBe 1
    }

    @Test
    fun `rejects expired persisted PKCE session after TTL and clears stored file`() = runTest {
        val pkceFile = File(tempDir.toFile(), "kybio_sync_pkce.json")
        var nowEpochMs = 5_000_000L
        val recordedTokenRequests = mutableListOf<Map<String, String>>()
        val oauthClient = createOAuthClient(
            recordedTokenForms = recordedTokenRequests,
            clockEpochMs = { nowEpochMs },
        )

        val originalProvider = AndroidGoogleAuthProvider(
            oauthClient = oauthClient,
            isConfigured = true,
            pendingSessionStore = FilePendingPkceSessionStore(pkceFile, json),
            sessionTtlMs = AndroidGoogleAuthProvider.DEFAULT_SESSION_TTL_MS,
            clockEpochMs = { nowEpochMs },
        )

        val session = originalProvider.startSignInSession()
        pkceFile.exists().shouldBeTrue()

        nowEpochMs += AndroidGoogleAuthProvider.DEFAULT_SESSION_TTL_MS + 1L
        val recreatedProvider = AndroidGoogleAuthProvider(
            oauthClient = oauthClient,
            isConfigured = true,
            pendingSessionStore = FilePendingPkceSessionStore(pkceFile, json),
            sessionTtlMs = AndroidGoogleAuthProvider.DEFAULT_SESSION_TTL_MS,
            clockEpochMs = { nowEpochMs },
        )

        val result = recreatedProvider.handleCallbackUri(
            mockCallbackUri(code = "late-code", state = session.state),
        )

        result.isFailure.shouldBeTrue()
        result.exceptionOrNull()?.message.orEmpty() shouldContain "expired"
        pkceFile.exists().shouldBeFalse()
        recordedTokenRequests.size shouldBe 0
    }

    @Test
    fun `mismatched state does not delete valid persisted PKCE session`() = runTest {
        val pkceFile = File(tempDir.toFile(), "kybio_sync_pkce.json")
        val recordedTokenRequests = mutableListOf<Map<String, String>>()
        val oauthClient = createOAuthClient(recordedTokenForms = recordedTokenRequests)

        val provider = AndroidGoogleAuthProvider(
            oauthClient = oauthClient,
            isConfigured = true,
            pendingSessionStore = FilePendingPkceSessionStore(pkceFile, json),
        )
        val session = provider.startSignInSession()

        val wrongStateResult = provider.handleCallbackUri(
            mockCallbackUri(code = "spoofed", state = "wrong-state"),
        )
        wrongStateResult.isFailure.shouldBeTrue()
        pkceFile.exists().shouldBeTrue()
        recordedTokenRequests.size shouldBe 0

        val validResult = provider.handleCallbackUri(
            mockCallbackUri(code = "valid-code", state = session.state),
        )
        validResult.isSuccess.shouldBeTrue()
        recordedTokenRequests.size shouldBe 1
        recordedTokenRequests.single()["code_verifier"] shouldBe session.codeVerifier
        pkceFile.exists().shouldBeFalse()
    }

    @Test
    fun `error callback clears persisted PKCE session`() = runTest {
        val pkceFile = File(tempDir.toFile(), "kybio_sync_pkce.json")
        val recordedTokenRequests = mutableListOf<Map<String, String>>()
        val oauthClient = createOAuthClient(recordedTokenForms = recordedTokenRequests)

        val provider = AndroidGoogleAuthProvider(
            oauthClient = oauthClient,
            isConfigured = true,
            pendingSessionStore = FilePendingPkceSessionStore(pkceFile, json),
        )
        val session = provider.startSignInSession()
        pkceFile.exists().shouldBeTrue()

        val result = provider.handleCallbackUri(
            mockCallbackUri(error = "access_denied", state = session.state),
        )

        result.isFailure.shouldBeTrue()
        result.exceptionOrNull()?.message.orEmpty() shouldContain "access_denied"
        pkceFile.exists().shouldBeFalse()
        recordedTokenRequests.size shouldBe 0
    }

    @Test
    fun `unsolicited error callback with missing or wrong state does not clear active PKCE session`() = runTest {
        val pkceFile = File(tempDir.toFile(), "kybio_sync_pkce.json")
        val recordedTokenRequests = mutableListOf<Map<String, String>>()
        val oauthClient = createOAuthClient(recordedTokenForms = recordedTokenRequests)

        val provider = AndroidGoogleAuthProvider(
            oauthClient = oauthClient,
            isConfigured = true,
            pendingSessionStore = FilePendingPkceSessionStore(pkceFile, json),
        )
        val session = provider.startSignInSession()

        val missingStateError = provider.handleCallbackUri(
            mockCallbackUri(error = "access_denied", state = null),
        )
        missingStateError.isFailure.shouldBeTrue()
        missingStateError.exceptionOrNull()?.message shouldBe "Invalid OAuth state"
        pkceFile.exists().shouldBeTrue()

        val wrongStateError = provider.handleCallbackUri(
            mockCallbackUri(error = "access_denied", state = "wrong-state"),
        )
        wrongStateError.isFailure.shouldBeTrue()
        wrongStateError.exceptionOrNull()?.message shouldBe "Invalid OAuth state"
        pkceFile.exists().shouldBeTrue()
        recordedTokenRequests.size shouldBe 0

        val genuineResult = provider.handleCallbackUri(
            mockCallbackUri(code = "valid-code", state = session.state),
        )
        genuineResult.isSuccess.shouldBeTrue()
        recordedTokenRequests.size shouldBe 1
        pkceFile.exists().shouldBeFalse()
    }

    private fun createOAuthClient(
        recordedTokenForms: MutableList<Map<String, String>>,
        tokenStore: SyncTokenStore = InMemorySyncTokenStore(),
        clockEpochMs: () -> Long = { 1_000_000L },
    ): GoogleOAuthClient {
        val httpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val url = request.url.toString()
                val bodyJson = when {
                    url.startsWith("https://oauth2.googleapis.com/token") -> {
                        val buffer = Buffer()
                        request.body?.writeTo(buffer)
                        recordedTokenForms += parseFormBody(buffer.readUtf8())
                        """{"access_token":"access-token","refresh_token":"refresh-token","expires_in":3600}"""
                    }
                    url.startsWith("https://www.googleapis.com/oauth2/v2/userinfo") -> {
                        """{"email":"reader@example.com"}"""
                    }
                    else -> error("Unexpected request URL: $url")
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        return GoogleOAuthClient(
            httpClient = httpClient,
            tokenStore = tokenStore,
            config = GoogleOAuthConfig(
                clientId = "12345-abc.apps.googleusercontent.com",
                redirectUri = "com.googleusercontent.apps.12345-abc:/oauth2redirect",
            ),
            json = json,
            clockEpochMs = clockEpochMs,
        )
    }

    private fun parseFormBody(encoded: String): Map<String, String> {
        if (encoded.isBlank()) return emptyMap()
        return encoded.split("&").associate { pair ->
            val parts = pair.split("=", limit = 2)
            val key = URLDecoder.decode(parts[0], "UTF-8")
            val value = URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            key to value
        }
    }

    private fun mockCallbackUri(
        code: String? = null,
        state: String? = null,
        error: String? = null,
    ): Uri {
        val uri = mockk<Uri>()
        every { uri.getQueryParameter("code") } returns code
        every { uri.getQueryParameter("state") } returns state
        every { uri.getQueryParameter("error") } returns error
        return uri
    }

    private class InMemorySyncTokenStore : SyncTokenStore {
        var saved: OAuthTokens? = null
        override suspend fun load(): OAuthTokens? = saved
        override suspend fun save(tokens: OAuthTokens) {
            saved = tokens
        }
        override suspend fun clear() {
            saved = null
        }
    }
}
