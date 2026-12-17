package mihon.core.sync.auth

import kotlinx.serialization.Serializable

@Serializable
data class OAuthTokens(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtEpochMs: Long,
    val accountEmail: String? = null,
)

interface SyncTokenStore {
    suspend fun load(): OAuthTokens?
    suspend fun save(tokens: OAuthTokens)
    suspend fun clear()
}
