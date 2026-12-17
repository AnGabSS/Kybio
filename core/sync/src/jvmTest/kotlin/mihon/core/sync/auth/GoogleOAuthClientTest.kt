package mihon.core.sync.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.core.sync.storage.AuthExpiredException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class GoogleOAuthClientTest {

    private val json = Json {
        ignoreUnknownKeys = true
    }

    private val config = GoogleOAuthConfig(
        clientId = "test-client-id",
        clientSecret = "test-client-secret",
        redirectUri = "http://127.0.0.1:45678/callback",
    )

    @Test
    fun `createAuthSession generates RFC 7636 S256 code_challenge, state, and drive appdata + userinfo email scopes`() {
        val client = createClient(handler = { error("No HTTP calls expected") })

        val session1 = client.createAuthSession()
        val session2 = client.createAuthSession()

        session1.state shouldNotBe session2.state
        session1.codeVerifier shouldNotBe session2.codeVerifier
        session1.codeVerifier shouldMatch Regex("^[A-Za-z0-9\\-._~]{43,128}$")

        val expectedChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(session1.codeVerifier.toByteArray(StandardCharsets.US_ASCII)),
        )

        val url = session1.authorizeUrl.toHttpUrl()
        url.scheme shouldBe "https"
        url.host shouldBe "accounts.google.com"
        url.encodedPath shouldBe "/o/oauth2/v2/auth"
        url.queryParameter("client_id") shouldBe config.clientId
        url.queryParameter("redirect_uri") shouldBe config.redirectUri
        url.queryParameter("response_type") shouldBe "code"
        url.queryParameter("code_challenge") shouldBe expectedChallenge
        url.queryParameter("code_challenge_method") shouldBe "S256"
        url.queryParameter("state") shouldBe session1.state
        url.queryParameter("access_type") shouldBe "offline"
        url.queryParameter("prompt") shouldBe "consent"

        val scopes = url.queryParameter("scope").orEmpty().split(' ').toSet()
        scopes shouldBe setOf(
            "https://www.googleapis.com/auth/drive.appdata",
            "https://www.googleapis.com/auth/userinfo.email",
        )
    }

    @Test
    fun `exchangeCode stores access token, refresh token, expiry, and fetches email from userinfo endpoint`() =
        runTest {
            var nowEpochMs = 1_700_000_000_000L
            val tokenStore = InMemorySyncTokenStore()
            val recordedRequests = mutableListOf<RecordedRequest>()

            val client = createClient(
                tokenStore = tokenStore,
                clockEpochMs = { nowEpochMs },
                handler = { request ->
                    val bodyText = readRequestBody(request)
                    recordedRequests += RecordedRequest(request, bodyText)
                    when (request.url.encodedPath) {
                        "/token" -> jsonResponse(
                            request = request,
                            code = 200,
                            body = """
                            {
                              "access_token": "access-123",
                              "refresh_token": "refresh-456",
                              "expires_in": 3600,
                              "token_type": "Bearer"
                            }
                            """.trimIndent(),
                        )
                        "/oauth2/v2/userinfo" -> {
                            request.header("Authorization") shouldBe "Bearer access-123"
                            jsonResponse(
                                request = request,
                                code = 200,
                                body = """{"email":"reader@example.com"}""",
                            )
                        }
                        else -> error("Unexpected path: ${request.url}")
                    }
                },
            )

            val tokens = client.exchangeCode(
                code = "auth-code-789",
                codeVerifier = "verifier-xyz",
            )

            recordedRequests shouldHaveSize 2
            val formParams = parseFormBody(recordedRequests[0].body)
            formParams["client_id"] shouldBe config.clientId
            formParams["client_secret"] shouldBe config.clientSecret
            formParams["code"] shouldBe "auth-code-789"
            formParams["code_verifier"] shouldBe "verifier-xyz"
            formParams["redirect_uri"] shouldBe config.redirectUri
            formParams["grant_type"] shouldBe "authorization_code"

            val expected = OAuthTokens(
                accessToken = "access-123",
                refreshToken = "refresh-456",
                expiresAtEpochMs = nowEpochMs + 3_600_000L,
                accountEmail = "reader@example.com",
            )
            tokens shouldBe expected
            tokenStore.load() shouldBe expected
        }

    @Test
    fun `getValidAccessToken returns cached token when not expiring within 60s`() = runTest {
        val nowEpochMs = 1_700_000_000_000L
        val tokenStore = InMemorySyncTokenStore(
            OAuthTokens(
                accessToken = "cached-access",
                refreshToken = "refresh-456",
                expiresAtEpochMs = nowEpochMs + 61_000L,
                accountEmail = "reader@example.com",
            ),
        )
        val httpCalls = AtomicInteger(0)
        val client = createClient(
            tokenStore = tokenStore,
            clockEpochMs = { nowEpochMs },
            handler = {
                httpCalls.incrementAndGet()
                error("No HTTP calls expected")
            },
        )

        val token = client.getValidAccessToken()

        token shouldBe "cached-access"
        httpCalls.get() shouldBe 0
    }

    @Test
    fun `getValidAccessToken refreshes automatically when expired or forced and persists updated token`() = runTest {
        var nowEpochMs = 1_700_000_000_000L
        val tokenStore = InMemorySyncTokenStore(
            OAuthTokens(
                accessToken = "expiring-access",
                refreshToken = "refresh-456",
                expiresAtEpochMs = nowEpochMs + 30_000L,
                accountEmail = "reader@example.com",
            ),
        )
        val refreshCalls = AtomicInteger(0)
        val client = createClient(
            tokenStore = tokenStore,
            clockEpochMs = { nowEpochMs },
            handler = { request ->
                val count = refreshCalls.incrementAndGet()
                val formParams = parseFormBody(readRequestBody(request))
                formParams["grant_type"] shouldBe "refresh_token"
                formParams["refresh_token"] shouldBe "refresh-456"
                formParams["client_id"] shouldBe config.clientId
                formParams["client_secret"] shouldBe config.clientSecret

                jsonResponse(
                    request = request,
                    code = 200,
                    body = """
                        {
                          "access_token": "refreshed-access-$count",
                          "expires_in": 3600,
                          "token_type": "Bearer"
                        }
                    """.trimIndent(),
                )
            },
        )

        val concurrentTokens = (1..4).map {
            async { client.getValidAccessToken() }
        }.awaitAll()

        concurrentTokens shouldBe listOf(
            "refreshed-access-1",
            "refreshed-access-1",
            "refreshed-access-1",
            "refreshed-access-1",
        )
        refreshCalls.get() shouldBe 1
        tokenStore.load() shouldBe OAuthTokens(
            accessToken = "refreshed-access-1",
            refreshToken = "refresh-456",
            expiresAtEpochMs = nowEpochMs + 3_600_000L,
            accountEmail = "reader@example.com",
        )

        nowEpochMs += 10_000L
        val forced = client.getValidAccessToken(forceRefresh = true)
        forced shouldBe "refreshed-access-2"
        refreshCalls.get() shouldBe 2
        tokenStore.load() shouldBe OAuthTokens(
            accessToken = "refreshed-access-2",
            refreshToken = "refresh-456",
            expiresAtEpochMs = nowEpochMs + 3_600_000L,
            accountEmail = "reader@example.com",
        )
    }

    @Test
    fun `getValidAccessToken throws AuthExpiredException on HTTP 400 invalid_grant`() = runTest {
        val nowEpochMs = 1_700_000_000_000L
        val tokenStore = InMemorySyncTokenStore(
            OAuthTokens(
                accessToken = "stale-access",
                refreshToken = "revoked-refresh",
                expiresAtEpochMs = nowEpochMs - 1_000L,
                accountEmail = "reader@example.com",
            ),
        )
        val client = createClient(
            tokenStore = tokenStore,
            clockEpochMs = { nowEpochMs },
            handler = { request ->
                jsonResponse(
                    request = request,
                    code = 400,
                    body = """
                        {
                          "error": "invalid_grant",
                          "error_description": "Token has been expired or revoked."
                        }
                    """.trimIndent(),
                )
            },
        )

        val exception = shouldThrow<AuthExpiredException> {
            client.getValidAccessToken()
        }
        exception.message.orEmpty() shouldContain "invalid_grant"
        tokenStore.load().shouldBeNull()
    }

    @Test
    fun `getValidAccessToken keeps tokens on transient server error`() = runTest {
        val nowEpochMs = 1_700_000_000_000L
        val initialTokens = OAuthTokens(
            accessToken = "stale-access",
            refreshToken = "valid-refresh",
            expiresAtEpochMs = nowEpochMs - 1_000L,
            accountEmail = "reader@example.com",
        )
        val tokenStore = InMemorySyncTokenStore(initialTokens)
        val client = createClient(
            tokenStore = tokenStore,
            clockEpochMs = { nowEpochMs },
            handler = { request ->
                jsonResponse(
                    request = request,
                    code = 503,
                    body = """{"error":"temporarily_unavailable"}""",
                )
            },
        )

        shouldThrow<IOException> {
            client.getValidAccessToken()
        }
        tokenStore.load() shouldBe initialTokens
    }

    @Test
    fun `disconnect revokes token best-effort and always clears SyncTokenStore`() = runTest {
        val tokenStore = InMemorySyncTokenStore(
            OAuthTokens(
                accessToken = "access-123",
                refreshToken = "refresh-456",
                expiresAtEpochMs = 1_700_003_600_000L,
                accountEmail = "reader@example.com",
            ),
        )
        val revokeRequests = mutableListOf<RecordedRequest>()
        val client = createClient(
            tokenStore = tokenStore,
            handler = { request ->
                revokeRequests += RecordedRequest(request, readRequestBody(request))
                jsonResponse(request = request, code = 200, body = "{}")
            },
        )

        client.disconnect()

        revokeRequests shouldHaveSize 1
        revokeRequests[0].request.url.encodedPath shouldBe "/revoke"
        parseFormBody(revokeRequests[0].body)["token"] shouldBe "refresh-456"
        tokenStore.load().shouldBeNull()

        val failingStore = InMemorySyncTokenStore(
            OAuthTokens(
                accessToken = "access-999",
                refreshToken = "refresh-999",
                expiresAtEpochMs = 1_700_003_600_000L,
            ),
        )
        val failingClient = createClient(
            tokenStore = failingStore,
            handler = { throw IOException("Network offline") },
        )

        failingClient.disconnect()
        failingStore.load().shouldBeNull()
    }

    private fun createClient(
        tokenStore: SyncTokenStore = InMemorySyncTokenStore(),
        clockEpochMs: () -> Long = { 1_700_000_000_000L },
        handler: (Request) -> Response,
    ): GoogleOAuthClient {
        val httpClient = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    handler(chain.request())
                },
            )
            .build()
        return GoogleOAuthClient(
            httpClient = httpClient,
            tokenStore = tokenStore,
            config = config,
            json = json,
            clockEpochMs = clockEpochMs,
        )
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()
    }

    private fun readRequestBody(request: Request): String {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    private fun parseFormBody(body: String): Map<String, String> {
        if (body.isBlank()) return emptyMap()
        return body.split('&').associate { pair ->
            val parts = pair.split('=', limit = 2)
            val key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8)
            val value = if (parts.size > 1) URLDecoder.decode(parts[1], StandardCharsets.UTF_8) else ""
            key to value
        }
    }

    private data class RecordedRequest(
        val request: Request,
        val body: String,
    )

    private class InMemorySyncTokenStore(
        private var tokens: OAuthTokens? = null,
    ) : SyncTokenStore {
        override suspend fun load(): OAuthTokens? = tokens

        override suspend fun save(tokens: OAuthTokens) {
            this.tokens = tokens
        }

        override suspend fun clear() {
            this.tokens = null
        }
    }
}
