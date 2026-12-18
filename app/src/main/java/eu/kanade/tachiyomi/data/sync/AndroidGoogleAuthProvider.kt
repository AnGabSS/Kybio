package eu.kanade.tachiyomi.data.sync

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.core.sync.auth.GoogleOAuthClient
import mihon.core.sync.auth.OAuthTokens
import mihon.core.sync.auth.PkceSession
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
        val expected = expectedState?.trim()?.takeIf { it.isNotEmpty() }
            ?: return CallbackResult.Error("No active Google sign-in session")

        val receivedState = state?.trim()?.takeIf { it.isNotEmpty() }
        if (receivedState == null || !constantTimeEquals(receivedState, expected)) {
            return CallbackResult.Error("Invalid OAuth state")
        }

        val oauthError = error?.trim()?.takeIf { it.isNotEmpty() }
        if (oauthError != null) {
            return CallbackResult.Error("Google OAuth error: $oauthError")
        }

        val authCode = code?.trim()?.takeIf { it.isNotEmpty() }
            ?: return CallbackResult.Error("Missing authorization code")

        return CallbackResult.Code(authCode)
    }

    internal fun matchesState(receivedState: String?, expectedState: String?): Boolean {
        val expected = expectedState?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val received = receivedState?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return constantTimeEquals(received, expected)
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

@Serializable
data class StoredPkceSession(
    val state: String,
    val codeVerifier: String,
    val createdAtEpochMs: Long,
)

interface PendingPkceSessionStore {
    fun load(): StoredPkceSession?
    fun save(session: StoredPkceSession)
    fun clear()
}

class FilePendingPkceSessionStore(
    private val sessionFile: File,
    private val json: Json,
) : PendingPkceSessionStore {

    private val lock = Any()

    override fun load(): StoredPkceSession? = synchronized(lock) {
        if (!sessionFile.exists()) {
            return null
        }
        return try {
            val raw = sessionFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) {
                return null
            }
            json.decodeFromString(StoredPkceSession.serializer(), raw)
        } catch (e: SerializationException) {
            logcat(LogPriority.WARN, e) { "Failed to parse persisted PKCE session; clearing" }
            clearLocked()
            null
        } catch (e: IOException) {
            logcat(LogPriority.WARN, e) { "Failed to read persisted PKCE session" }
            null
        }
    }

    override fun save(session: StoredPkceSession) = synchronized(lock) {
        val parent = sessionFile.parentFile
        if (parent != null && !parent.exists()) {
            val _ = parent.mkdirs()
        }

        val tempFile = tempFile()
        val tempPath = tempFile.toPath()
        val targetPath = sessionFile.toPath()
        try {
            val encoded = json.encodeToString(StoredPkceSession.serializer(), session)
            tempFile.writeText(encoded, Charsets.UTF_8)
            try {
                val _ = Files.move(
                    tempPath,
                    targetPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                val _ = Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Throwable) {
            val _ = Files.deleteIfExists(tempPath)
            throw e
        }
    }

    override fun clear() = synchronized(lock) {
        clearLocked()
    }

    private fun clearLocked() {
        val _ = Files.deleteIfExists(sessionFile.toPath())
        val _ = Files.deleteIfExists(tempFile().toPath())
    }

    private fun tempFile(): File = File(sessionFile.parentFile, "${sessionFile.name}.tmp")
}

class AndroidGoogleAuthProvider(
    private val oauthClient: GoogleOAuthClient,
    val isConfigured: Boolean,
    private val pendingSessionStore: PendingPkceSessionStore? = null,
    private val sessionTtlMs: Long = DEFAULT_SESSION_TTL_MS,
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
) {

    private val pendingSession = AtomicReference<StoredPkceSession?>(null)
    private val callbackMutex = Mutex()

    fun buildSignInIntent(context: Context): Intent {
        val session = startSignInSession()
        return Intent(Intent.ACTION_VIEW, session.authorizeUrl.toUri()).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    internal fun startSignInSession(): PkceSession {
        check(isConfigured) { "Google Drive sync is not configured in this build" }
        val session = oauthClient.createAuthSession()
        val stored = StoredPkceSession(
            state = session.state,
            codeVerifier = session.codeVerifier,
            createdAtEpochMs = clockEpochMs(),
        )
        pendingSession.set(stored)
        try {
            pendingSessionStore?.save(stored)
        } catch (e: IOException) {
            logcat(LogPriority.WARN, e) { "Failed to persist pending PKCE session" }
        }
        return session
    }

    suspend fun handleCallbackUri(uri: Uri): Result<OAuthTokens> {
        val code = uri.getQueryParameter("code")
        val state = uri.getQueryParameter("state")
        val error = uri.getQueryParameter("error")

        val exchangeParams = callbackMutex.withLock {
            val session = loadPendingSession()
            if (session != null && isExpired(session)) {
                clearPendingSession(session)
                val oauthError = error?.trim()?.takeIf { it.isNotEmpty() }
                val stateMatches = AndroidGoogleAuthCallbackParser.matchesState(state, session.state)
                val message = if (stateMatches && oauthError != null) {
                    "Google OAuth error: $oauthError"
                } else {
                    "Google sign-in session expired"
                }
                return Result.failure(IllegalStateException(message))
            }

            val parsed = AndroidGoogleAuthCallbackParser.parse(
                code = code,
                state = state,
                error = error,
                expectedState = session?.state,
            )

            when (parsed) {
                is AndroidGoogleAuthCallbackParser.CallbackResult.Error -> {
                    if (session != null && AndroidGoogleAuthCallbackParser.matchesState(state, session.state)) {
                        clearPendingSession(session)
                    }
                    return Result.failure(IllegalStateException(parsed.reason))
                }
                is AndroidGoogleAuthCallbackParser.CallbackResult.Code -> {
                    if (session == null) {
                        return Result.failure(IllegalStateException("Google sign-in session is no longer active"))
                    }
                    clearPendingSession(session)
                    parsed.code to session.codeVerifier
                }
            }
        }

        return try {
            val tokens = oauthClient.exchangeCode(
                code = exchangeParams.first,
                codeVerifier = exchangeParams.second,
            )
            Result.success(tokens)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    private suspend fun loadPendingSession(): StoredPkceSession? {
        pendingSession.get()?.let { return it }
        val store = pendingSessionStore ?: return null
        return withContext(Dispatchers.IO) {
            store.load()
        }
    }

    private suspend fun clearPendingSession(expected: StoredPkceSession?) {
        if (expected != null) {
            val _ = pendingSession.compareAndSet(expected, null)
        } else {
            pendingSession.set(null)
        }
        val store = pendingSessionStore ?: return
        withContext(Dispatchers.IO) {
            store.clear()
        }
    }

    private fun isExpired(session: StoredPkceSession): Boolean {
        return clockEpochMs() - session.createdAtEpochMs > sessionTtlMs
    }

    companion object {
        const val DEFAULT_SESSION_TTL_MS = 10 * 60 * 1000L
    }
}
