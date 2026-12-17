package mihon.core.sync.auth

import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import mihon.core.sync.storage.AuthExpiredException
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class GoogleOAuthConfig(
    val clientId: String,
    val clientSecret: String? = null,
    val redirectUri: String,
)

data class PkceSession(
    val state: String,
    val codeVerifier: String,
    val authorizeUrl: String,
)

class GoogleOAuthClient(
    private val httpClient: OkHttpClient,
    private val tokenStore: SyncTokenStore,
    private val config: GoogleOAuthConfig,
    private val json: Json,
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
) {
    private val refreshMutex = Mutex()
    private val secureRandom = SecureRandom()

    fun createAuthSession(redirectUri: String = config.redirectUri): PkceSession {
        val state = randomUrlSafeToken(STATE_BYTE_LENGTH)
        val codeVerifier = randomUrlSafeToken(VERIFIER_BYTE_LENGTH)
        val codeChallenge = sha256UrlSafe(codeVerifier)

        val authorizeUrl = AUTHORIZE_ENDPOINT.toHttpUrl()
            .newBuilder()
            .addQueryParameter("client_id", config.clientId)
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("response_type", "code")
            .addQueryParameter("scope", OAUTH_SCOPES)
            .addQueryParameter("code_challenge", codeChallenge)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("state", state)
            // Offline + consent guarantees Google returns a refresh_token on re-authorization.
            .addQueryParameter("access_type", "offline")
            .addQueryParameter("prompt", "consent")
            .build()
            .toString()

        return PkceSession(
            state = state,
            codeVerifier = codeVerifier,
            authorizeUrl = authorizeUrl,
        )
    }

    suspend fun exchangeCode(
        code: String,
        codeVerifier: String,
        redirectUri: String = config.redirectUri,
    ): OAuthTokens {
        val formBody = newClientFormBuilder()
            .add("code", code)
            .add("code_verifier", codeVerifier)
            .add("redirect_uri", redirectUri)
            .add("grant_type", "authorization_code")
            .build()

        val issuedAtEpochMs = clockEpochMs()
        val tokenResponse = executeTokenRequest(
            formBody = formBody,
            clearStoreOnInvalidGrant = false,
        )
        val refreshToken = tokenResponse.refreshToken
            ?.takeIf { it.isNotBlank() }
            ?: throw IOException("Google OAuth token response did not include refresh_token")

        val accountEmail = fetchAccountEmail(tokenResponse.accessToken)
        val tokens = OAuthTokens(
            accessToken = tokenResponse.accessToken,
            refreshToken = refreshToken,
            expiresAtEpochMs = issuedAtEpochMs + tokenResponse.expiresIn * 1000L,
            accountEmail = accountEmail,
        )
        tokenStore.save(tokens)
        return tokens
    }

    suspend fun getValidAccessToken(forceRefresh: Boolean = false): String {
        return refreshMutex.withLock {
            val current = tokenStore.load()
                ?: throw AuthExpiredException("Google Drive account is not connected")

            val remainingMs = current.expiresAtEpochMs - clockEpochMs()
            if (!forceRefresh && current.accessToken.isNotBlank() && remainingMs > EXPIRY_BUFFER_MS) {
                return@withLock current.accessToken
            }

            if (current.refreshToken.isBlank()) {
                tokenStore.clear()
                throw AuthExpiredException("Missing refresh token for Google Drive account")
            }

            val formBody = newClientFormBuilder()
                .add("refresh_token", current.refreshToken)
                .add("grant_type", "refresh_token")
                .build()

            val issuedAtEpochMs = clockEpochMs()
            val refreshed = executeTokenRequest(
                formBody = formBody,
                clearStoreOnInvalidGrant = true,
            )

            val updatedTokens = current.copy(
                accessToken = refreshed.accessToken,
                refreshToken = refreshed.refreshToken?.takeIf { it.isNotBlank() } ?: current.refreshToken,
                expiresAtEpochMs = issuedAtEpochMs + refreshed.expiresIn * 1000L,
            )
            tokenStore.save(updatedTokens)
            updatedTokens.accessToken
        }
    }

    suspend fun disconnect() {
        refreshMutex.withLock {
            try {
                val tokens = tokenStore.load() ?: return@withLock
                val tokenToRevoke = tokens.refreshToken.ifBlank { tokens.accessToken }
                if (tokenToRevoke.isBlank()) return@withLock

                val request = Request.Builder()
                    .url(REVOKE_ENDPOINT)
                    .post(
                        FormBody.Builder()
                            .add("token", tokenToRevoke)
                            .build(),
                    )
                    .build()

                try {
                    withContext(Dispatchers.IO) {
                        httpClient.newCall(request).await().close()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Token revocation is best-effort; local credentials must still be cleared.
                }
            } finally {
                withContext(NonCancellable) {
                    tokenStore.clear()
                }
            }
        }
    }

    private fun newClientFormBuilder(): FormBody.Builder {
        return FormBody.Builder()
            .add("client_id", config.clientId)
            .apply {
                config.clientSecret?.takeIf { it.isNotBlank() }?.let { secret ->
                    add("client_secret", secret)
                }
            }
    }

    private suspend fun executeTokenRequest(
        formBody: FormBody,
        clearStoreOnInvalidGrant: Boolean,
    ): TokenResponse {
        val request = Request.Builder()
            .url(TOKEN_ENDPOINT)
            .post(formBody)
            .build()

        val (code, bodyText) = withContext(Dispatchers.IO) {
            httpClient.newCall(request).await().use { response ->
                response.code to response.body.string()
            }
        }

        if (code !in 200..299) {
            val oauthError = parseErrorResponse(bodyText)
            if (code == 400 && oauthError?.error == INVALID_GRANT_ERROR) {
                if (clearStoreOnInvalidGrant) {
                    tokenStore.clear()
                }
                val detail = oauthError.errorDescription?.takeIf { it.isNotBlank() }
                    ?: oauthError.error
                throw AuthExpiredException("Google OAuth invalid_grant: $detail")
            }
            val detail = oauthError?.errorDescription ?: oauthError?.error ?: bodyText
            throw IOException("Google OAuth token request failed ($code): $detail")
        }

        return try {
            json.decodeFromString(TokenResponse.serializer(), bodyText)
        } catch (e: SerializationException) {
            throw IOException("Failed to parse Google OAuth token response", e)
        }
    }

    private suspend fun fetchAccountEmail(accessToken: String): String? {
        val request = Request.Builder()
            .url(USERINFO_ENDPOINT)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

        return try {
            val (isSuccessful, bodyText) = withContext(Dispatchers.IO) {
                httpClient.newCall(request).await().use { response ->
                    response.isSuccessful to response.body.string()
                }
            }
            if (!isSuccessful) return null
            json.decodeFromString(UserInfoResponse.serializer(), bodyText)
                .email
                ?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun parseErrorResponse(bodyText: String): OAuthErrorResponse? {
        if (bodyText.isBlank()) return null
        return try {
            json.decodeFromString(OAuthErrorResponse.serializer(), bodyText)
        } catch (_: SerializationException) {
            null
        }
    }

    private fun randomUrlSafeToken(byteLength: Int): String {
        val bytes = ByteArray(byteLength)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun sha256UrlSafe(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    @Serializable
    private data class TokenResponse(
        @SerialName("access_token")
        val accessToken: String,
        @SerialName("refresh_token")
        val refreshToken: String? = null,
        @SerialName("expires_in")
        val expiresIn: Long,
    )

    @Serializable
    private data class OAuthErrorResponse(
        val error: String? = null,
        @SerialName("error_description")
        val errorDescription: String? = null,
    )

    @Serializable
    private data class UserInfoResponse(
        val email: String? = null,
    )

    companion object {
        private const val AUTHORIZE_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
        private const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
        private const val REVOKE_ENDPOINT = "https://oauth2.googleapis.com/revoke"
        private const val USERINFO_ENDPOINT = "https://www.googleapis.com/oauth2/v2/userinfo"
        private const val OAUTH_SCOPES =
            "https://www.googleapis.com/auth/drive.appdata https://www.googleapis.com/auth/userinfo.email"
        private const val INVALID_GRANT_ERROR = "invalid_grant"
        private const val EXPIRY_BUFFER_MS = 60_000L
        private const val STATE_BYTE_LENGTH = 24
        private const val VERIFIER_BYTE_LENGTH = 32
    }
}
