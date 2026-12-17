package mihon.desktop.sync

import mihon.core.sync.auth.GoogleOAuthConfig
import java.io.InputStream
import java.util.Properties

object DesktopSyncOAuthConfig {

    const val CLIENT_ID_KEY = "KYBIO_GOOGLE_DESKTOP_CLIENT_ID"
    const val CLIENT_SECRET_KEY = "KYBIO_GOOGLE_DESKTOP_CLIENT_SECRET"
    const val RESOURCE_PATH = "/kybio-sync-oauth.properties"
    const val DEFAULT_REDIRECT_URI = "http://127.0.0.1/callback"

    fun load(
        env: Map<String, String> = System.getenv(),
        resourceStream: () -> InputStream? = {
            DesktopSyncOAuthConfig::class.java.getResourceAsStream(RESOURCE_PATH)
        },
    ): GoogleOAuthConfig? {
        val resourceProps = resourceStream()?.use { stream ->
            Properties().apply {
                stream.reader(Charsets.UTF_8).use { reader -> load(reader) }
            }
        }

        val clientId = env[CLIENT_ID_KEY]?.trim()?.takeIf { it.isNotEmpty() }
            ?: resourceProps?.getProperty(CLIENT_ID_KEY)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null

        val clientSecret = env[CLIENT_SECRET_KEY]?.trim()?.takeIf { it.isNotEmpty() }
            ?: resourceProps?.getProperty(CLIENT_SECRET_KEY)?.trim()?.takeIf { it.isNotEmpty() }

        return GoogleOAuthConfig(
            clientId = clientId,
            clientSecret = clientSecret,
            redirectUri = DEFAULT_REDIRECT_URI,
        )
    }
}
