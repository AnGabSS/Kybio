package mihon.desktop.sync

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import mihon.core.sync.auth.GoogleOAuthClient
import mihon.core.sync.auth.GoogleOAuthConfig
import mihon.core.sync.auth.OAuthTokens
import mihon.core.sync.auth.SyncTokenStore
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

class DesktopGoogleAuthProviderTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Test
    fun `DesktopSyncOAuthConfig loads bundled resource, lets env override, and returns null when blank`() {
        DesktopSyncOAuthConfig.load(
            env = emptyMap(),
            resourceStream = { null },
        ).shouldBeNull()

        DesktopSyncOAuthConfig.load(
            env = mapOf("KYBIO_GOOGLE_DESKTOP_CLIENT_ID" to "   "),
            resourceStream = { null },
        ).shouldBeNull()

        val resourceProps = """
            KYBIO_GOOGLE_DESKTOP_CLIENT_ID=bundled-client-id
            KYBIO_GOOGLE_DESKTOP_CLIENT_SECRET=bundled-secret
        """.trimIndent().toByteArray()

        val fromResource = DesktopSyncOAuthConfig.load(
            env = emptyMap(),
            resourceStream = { ByteArrayInputStream(resourceProps) },
        )
        fromResource.shouldNotBeNull()
        fromResource.clientId shouldBe "bundled-client-id"
        fromResource.clientSecret shouldBe "bundled-secret"

        val overridden = DesktopSyncOAuthConfig.load(
            env = mapOf(
                "KYBIO_GOOGLE_DESKTOP_CLIENT_ID" to "env-client-id",
                "KYBIO_GOOGLE_DESKTOP_CLIENT_SECRET" to "env-secret",
            ),
            resourceStream = { ByteArrayInputStream(resourceProps) },
        )
        overridden.shouldNotBeNull()
        overridden.clientId shouldBe "env-client-id"
        overridden.clientSecret shouldBe "env-secret"
    }

    @Test
    fun `signIn opens loopback callback, exchanges code, returns OAuthTokens, and closes server`() =
        runBlocking<Unit> {
            val tokenStore = InMemorySyncTokenStore()
            val oauthClient = createOAuthClient(tokenStore = tokenStore) { request ->
                when (request.url.encodedPath) {
                    "/token" -> jsonResponse(
                        request,
                        200,
                        """{"access_token":"access-ok","refresh_token":"refresh-ok","expires_in":3600}""",
                    )
                    "/oauth2/v2/userinfo" -> jsonResponse(
                        request,
                        200,
                        """{"email":"leitor@kybio.app"}""",
                    )
                    else -> error("Unexpected request: ${request.url}")
                }
            }

            val launchedUri = CompletableDeferred<URI>()
            val provider = DesktopGoogleAuthProvider(
                oauthClient = oauthClient,
                openBrowser = { uri -> launchedUri.complete(uri) },
            )

            val signInJob = async { provider.signIn(timeoutMs = 5_000L) }
            val authorizeUrl = launchedUri.await().toString().toHttpUrl()
            val redirectUri = authorizeUrl.queryParameter("redirect_uri")!!.toHttpUrl()
            val state = authorizeUrl.queryParameter("state")!!

            val callbackResponse = httpGet("$redirectUri?code=auth-code-123&state=$state")
            callbackResponse.code shouldBe 200
            callbackResponse.body shouldContain "Autentica"

            val result = signInJob.await()
            result.isSuccess.shouldBeTrue()
            result.getOrThrow() shouldBe OAuthTokens(
                accessToken = "access-ok",
                refreshToken = "refresh-ok",
                expiresAtEpochMs = 1_700_003_600_000L,
                accountEmail = "leitor@kybio.app",
            )
            tokenStore.load() shouldBe result.getOrThrow()
            isPortListening(redirectUri.port).shouldBeFalse()
        }

    @Test
    fun `signIn ignores unauthenticated state mismatch, error DoS, and malformed query until genuine callback`() =
        runBlocking<Unit> {
            val tokenStore = InMemorySyncTokenStore()
            val oauthClient = createOAuthClient(tokenStore = tokenStore) { request ->
                when (request.url.encodedPath) {
                    "/token" -> jsonResponse(
                        request,
                        200,
                        """{"access_token":"access-ok","refresh_token":"refresh-ok","expires_in":3600}""",
                    )
                    "/oauth2/v2/userinfo" -> jsonResponse(
                        request,
                        200,
                        """{"email":"leitor@kybio.app"}""",
                    )
                    else -> error("Unexpected request: ${request.url}")
                }
            }

            val launchedUri = CompletableDeferred<URI>()
            val provider = DesktopGoogleAuthProvider(
                oauthClient = oauthClient,
                openBrowser = { uri -> launchedUri.complete(uri) },
            )

            val signInJob = async { provider.signIn(timeoutMs = 5_000L) }
            val authorizeUrl = launchedUri.await().toString().toHttpUrl()
            val redirectUri = authorizeUrl.queryParameter("redirect_uri")!!.toHttpUrl()
            val state = authorizeUrl.queryParameter("state")!!

            // Stray unauthenticated callbacks must return HTTP 400 and leave the loopback server alive.
            httpGet("$redirectUri?code=spoofed&state=wrong-state").code shouldBe 400
            httpGet("$redirectUri?error=access_denied").code shouldBe 400
            httpGet("$redirectUri?error=access_denied&state=wrong-state").code shouldBe 400
            httpGet("$redirectUri?code=%ZZ&state=$state").code shouldBe 400
            isPortListening(redirectUri.port).shouldBeTrue()

            // The genuine callback with matching state still completes sign-in.
            val genuineResponse = httpGet("$redirectUri?code=auth-code-123&state=$state")
            genuineResponse.code shouldBe 200

            val result = signInJob.await()
            result.isSuccess.shouldBeTrue()
            tokenStore.load()?.accessToken shouldBe "access-ok"
            isPortListening(redirectUri.port).shouldBeFalse()
        }

    @Test
    fun `signIn returns failure without exchanging token when only mismatched state arrives`() = runBlocking<Unit> {
        val tokenExchangeCalls = AtomicInteger(0)
        val oauthClient = createOAuthClient {
            tokenExchangeCalls.incrementAndGet()
            error("Token endpoint must not be called on state mismatch")
        }

        val launchedUri = CompletableDeferred<URI>()
        val provider = DesktopGoogleAuthProvider(
            oauthClient = oauthClient,
            openBrowser = { uri -> launchedUri.complete(uri) },
        )

        val signInJob = async { provider.signIn(timeoutMs = 300L) }
        val authorizeUrl = launchedUri.await().toString().toHttpUrl()
        val redirectUri = authorizeUrl.queryParameter("redirect_uri")!!.toHttpUrl()

        val callbackResponse = httpGet("$redirectUri?code=auth-code-123&state=wrong-state")
        callbackResponse.code shouldBe 400

        val result = signInJob.await()
        result.isFailure.shouldBeTrue()
        tokenExchangeCalls.get() shouldBe 0
        isPortListening(redirectUri.port).shouldBeFalse()
    }

    @Test
    fun `signIn returns Result failure when loopback HttpServer bind fails`() = runBlocking<Unit> {
        val oauthClient = createOAuthClient {
            error("No HTTP calls expected")
        }
        val provider = DesktopGoogleAuthProvider(
            oauthClient = oauthClient,
            openBrowser = { error("Browser must not be opened on bind failure") },
            createHttpServer = { throw IOException("Port bind failed") },
        )

        val result = provider.signIn(timeoutMs = 1_000L)

        result.isFailure.shouldBeTrue()
        result.exceptionOrNull()?.message shouldBe "Port bind failed"
    }

    @Test
    fun `signIn returns failure on access_denied error callback and closes server`() = runBlocking<Unit> {
        val tokenExchangeCalls = AtomicInteger(0)
        val oauthClient = createOAuthClient {
            tokenExchangeCalls.incrementAndGet()
            error("Token endpoint must not be called on error callback")
        }

        val launchedUri = CompletableDeferred<URI>()
        val provider = DesktopGoogleAuthProvider(
            oauthClient = oauthClient,
            openBrowser = { uri -> launchedUri.complete(uri) },
        )

        val signInJob = async { provider.signIn(timeoutMs = 5_000L) }
        val authorizeUrl = launchedUri.await().toString().toHttpUrl()
        val redirectUri = authorizeUrl.queryParameter("redirect_uri")!!.toHttpUrl()
        val state = authorizeUrl.queryParameter("state")!!

        val callbackResponse = httpGet("$redirectUri?error=access_denied&state=$state")
        callbackResponse.code shouldBe 400

        val result = signInJob.await()
        result.isFailure.shouldBeTrue()
        tokenExchangeCalls.get() shouldBe 0
        isPortListening(redirectUri.port).shouldBeFalse()
    }

    @Test
    fun `signIn shuts down loopback server cleanly on timeout and cancellation`() = runBlocking<Unit> {
        val oauthClient = createOAuthClient {
            error("No HTTP calls expected")
        }

        val timeoutUri = CompletableDeferred<URI>()
        val timeoutProvider = DesktopGoogleAuthProvider(
            oauthClient = oauthClient,
            openBrowser = { uri -> timeoutUri.complete(uri) },
        )

        val timeoutResult = timeoutProvider.signIn(timeoutMs = 150L)
        timeoutResult.isFailure.shouldBeTrue()
        val timedOutPort = timeoutUri.await().toString().toHttpUrl().queryParameter("redirect_uri")!!.toHttpUrl().port
        isPortListening(timedOutPort).shouldBeFalse()

        val cancelUri = CompletableDeferred<URI>()
        val cancelProvider = DesktopGoogleAuthProvider(
            oauthClient = oauthClient,
            openBrowser = { uri -> cancelUri.complete(uri) },
        )
        val cancelledJob = async(start = CoroutineStart.DEFAULT) {
            cancelProvider.signIn(timeoutMs = 10_000L)
        }
        val cancelPort = cancelUri.await().toString().toHttpUrl().queryParameter("redirect_uri")!!.toHttpUrl().port
        cancelledJob.cancelAndJoin()
        isPortListening(cancelPort).shouldBeFalse()
    }

    private suspend fun httpGet(url: String): SimpleHttpResponse = withContext(Dispatchers.IO) {
        val client = OkHttpClient()
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            SimpleHttpResponse(
                code = response.code,
                body = response.body.string(),
            )
        }
    }

    private suspend fun isPortListening(port: Int): Boolean = withContext(Dispatchers.IO) {
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 200)
                true
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun createOAuthClient(
        tokenStore: SyncTokenStore = InMemorySyncTokenStore(),
        handler: (Request) -> Response,
    ): GoogleOAuthClient {
        val httpClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
        return GoogleOAuthClient(
            httpClient = httpClient,
            tokenStore = tokenStore,
            config = GoogleOAuthConfig(
                clientId = "test-client-id",
                clientSecret = "test-client-secret",
                redirectUri = "http://127.0.0.1/callback",
            ),
            json = json,
            clockEpochMs = { 1_700_000_000_000L },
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

    private data class SimpleHttpResponse(
        val code: Int,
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
