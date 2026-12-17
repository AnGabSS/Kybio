package eu.kanade.tachiyomi.data.sync

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import mihon.core.sync.auth.GoogleOAuthClient
import mihon.core.sync.auth.OAuthTokens
import mihon.core.sync.auth.PkceSession
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

object AndroidGoogleAuthCallbackParser {

    const val FALLBACK_REDIRECT_SCHEME = "io.github.angabss.kybio.syncauth"
    private const val GOOGLE_CLIENT_ID_SUFFIX = ".apps.googleusercontent.com"
    private const val REDIRECT_PATH = "/oauth2redirect"

    sealed interface CallbackResult {
        data class Code(val code: String) : CallbackResult
        data class Error(val reason: String) : CallbackResult
    }

    fun parse(
        code: String?,
        state: String?,
        error: String?,
        expectedState: String?,
    ): CallbackResult {
        val oauthError = error?.trim()?.takeIf { it.isNotEmpty() }
        if (oauthError != null) {
            return CallbackResult.Error("Google OAuth error: $oauthError")
        }

        val expected = expectedState?.trim()?.takeIf { it.isNotEmpty() }
            ?: return CallbackResult.Error("No active Google sign-in session")

        val receivedState = state?.trim()?.takeIf { it.isNotEmpty() }
        if (receivedState == null || !constantTimeEquals(receivedState, expected)) {
            return CallbackResult.Error("Invalid OAuth state")
        }

        val authCode = code?.trim()?.takeIf { it.isNotEmpty() }
            ?: return CallbackResult.Error("Missing authorization code")

        return CallbackResult.Code(authCode)
    }

    fun redirectSchemeForClientId(clientId: String): String {
        val trimmed = clientId.trim()
        if (!trimmed.endsWith(GOOGLE_CLIENT_ID_SUFFIX)) {
            return FALLBACK_REDIRECT_SCHEME
        }
        val prefix = trimmed.removeSuffix(GOOGLE_CLIENT_ID_SUFFIX)
        if (prefix.isBlank() || prefix.any { !(it.isLetterOrDigit() || it == '-' || it == '_') }) {
            return FALLBACK_REDIRECT_SCHEME
        }
        return "com.googleusercontent.apps.$prefix"
    }

    fun redirectUriForClientId(clientId: String): String {
        return "${redirectSchemeForClientId(clientId)}:$REDIRECT_PATH"
    }

    private fun constantTimeEquals(first: String, second: String): Boolean {
        return MessageDigest.isEqual(
            first.toByteArray(Charsets.UTF_8),
            second.toByteArray(Charsets.UTF_8),
        )
    }
}

class AndroidGoogleAuthProvider(
    private val oauthClient: GoogleOAuthClient,
    val isConfigured: Boolean,
) {

    private val pendingSession = AtomicReference<PkceSession?>(null)

    fun buildSignInIntent(context: Context): Intent {
        check(isConfigured) { "Google Drive sync is not configured in this build" }
        val session = oauthClient.createAuthSession()
        pendingSession.set(session)
        return Intent(Intent.ACTION_VIEW, session.authorizeUrl.toUri()).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    suspend fun handleCallbackUri(uri: Uri): Result<OAuthTokens> {
        val code = uri.getQueryParameter("code")
        val state = uri.getQueryParameter("state")
        val error = uri.getQueryParameter("error")
        val session = pendingSession.get()

        val parsed = AndroidGoogleAuthCallbackParser.parse(
            code = code,
            state = state,
            error = error,
            expectedState = session?.state,
        )

        return when (parsed) {
            is AndroidGoogleAuthCallbackParser.CallbackResult.Error -> {
                if (!error.isNullOrBlank() || (session != null && state == session.state)) {
                    val _ = pendingSession.compareAndSet(session, null)
                }
                Result.failure(IllegalStateException(parsed.reason))
            }
            is AndroidGoogleAuthCallbackParser.CallbackResult.Code -> {
                if (session == null || !pendingSession.compareAndSet(session, null)) {
                    return Result.failure(IllegalStateException("Google sign-in session is no longer active"))
                }
                try {
                    val tokens = oauthClient.exchangeCode(
                        code = parsed.code,
                        codeVerifier = session.codeVerifier,
                    )
                    Result.success(tokens)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }
        }
    }
}
