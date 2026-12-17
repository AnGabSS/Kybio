package eu.kanade.tachiyomi.data.sync

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.core.sync.auth.OAuthTokens
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class AndroidSyncTokenStoreTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `saves and loads tokens encrypted at rest`() = runTest {
        val tokenFile = File(tempDir.toFile(), "kybio_sync_tokens.enc")
        val backend = FakeKeyStoreBackend()
        val store = AndroidSyncTokenStore(
            tokenFileProvider = { tokenFile },
            json = json,
            keyStoreBackend = backend,
        )
        val tokens = sampleTokens()

        store.save(tokens)

        tokenFile.exists().shouldBeTrue()
        tokenFile.readText(Charsets.ISO_8859_1) shouldNotContain tokens.refreshToken
        store.load() shouldBe tokens

        store.clear()
        tokenFile.exists().shouldBeFalse()
        store.load().shouldBeNull()
    }

    @Test
    fun `save recovers once from ProviderException by deleting and regenerating key`() = runTest {
        val tokenFile = File(tempDir.toFile(), "kybio_sync_tokens.enc")
        val backend = FakeKeyStoreBackend(
            failNextLoadWith = ProviderException("KeyMint key permanently invalidated"),
        )
        val store = AndroidSyncTokenStore(
            tokenFileProvider = { tokenFile },
            json = json,
            keyStoreBackend = backend,
        )
        val tokens = sampleTokens()

        store.save(tokens)

        backend.deleteCount shouldBe 1
        backend.createCount shouldBe 1
        store.load() shouldBe tokens
    }

    @Test
    fun `save recovers once from GeneralSecurityException even when deleteKey throws ProviderException`() = runTest {
        val tokenFile = File(tempDir.toFile(), "kybio_sync_tokens.enc")
        val backend = FakeKeyStoreBackend(
            failNextLoadWith = GeneralSecurityException("Corrupted keystore entry"),
            failNextDeleteWith = ProviderException("Keystore delete hiccup"),
        )
        val store = AndroidSyncTokenStore(
            tokenFileProvider = { tokenFile },
            json = json,
            keyStoreBackend = backend,
        )
        val tokens = sampleTokens()

        store.save(tokens)

        backend.deleteCount shouldBe 1
        backend.createCount shouldBe 1
        store.load() shouldBe tokens
    }

    @Test
    fun `load clears unreadable token file and returns null on ProviderException`() = runTest {
        val tokenFile = File(tempDir.toFile(), "kybio_sync_tokens.enc")
        val backend = FakeKeyStoreBackend()
        val store = AndroidSyncTokenStore(
            tokenFileProvider = { tokenFile },
            json = json,
            keyStoreBackend = backend,
        )
        store.save(sampleTokens())
        tokenFile.exists().shouldBeTrue()

        backend.failNextLoadWith = ProviderException("TEE key blob unusable")

        store.load().shouldBeNull()
        tokenFile.exists().shouldBeFalse()
    }

    @Test
    fun `load clears unreadable token file and returns null on GeneralSecurityException`() = runTest {
        val tokenFile = File(tempDir.toFile(), "kybio_sync_tokens.enc")
        val backend = FakeKeyStoreBackend()
        val store = AndroidSyncTokenStore(
            tokenFileProvider = { tokenFile },
            json = json,
            keyStoreBackend = backend,
        )
        store.save(sampleTokens())
        tokenFile.exists().shouldBeTrue()

        // Rotating the key makes AES-GCM authentication fail with AEADBadTagException.
        backend.rotateKey()

        store.load().shouldBeNull()
        tokenFile.exists().shouldBeFalse()
    }

    @Test
    fun `load propagates IOException instead of swallowing it`() = runTest {
        val directoryInsteadOfFile = File(tempDir.toFile(), "kybio_sync_tokens_dir").apply {
            val _ = mkdirs()
        }
        val store = AndroidSyncTokenStore(
            tokenFileProvider = { directoryInsteadOfFile },
            json = json,
            keyStoreBackend = FakeKeyStoreBackend(),
        )

        val _ = shouldThrow<IOException> {
            val _ = store.load()
        }
    }

    private fun sampleTokens(): OAuthTokens = OAuthTokens(
        accessToken = "ya29.access-token-secret",
        refreshToken = "1//refresh-token-secret",
        expiresAtEpochMs = 1_750_000_000_000L,
        accountEmail = "kybio@example.com",
    )

    private class FakeKeyStoreBackend(
        var failNextLoadWith: Throwable? = null,
        var failNextDeleteWith: Throwable? = null,
    ) : KeyStoreBackend {
        private var currentKey: SecretKey? = null
        var createCount: Int = 0
            private set
        var deleteCount: Int = 0
            private set

        override fun loadKey(): SecretKey? {
            failNextLoadWith?.let { failure ->
                failNextLoadWith = null
                throw failure
            }
            return currentKey
        }

        override fun createKey(): SecretKey {
            createCount++
            val key = generateAesKey()
            currentKey = key
            return key
        }

        override fun deleteKey() {
            deleteCount++
            currentKey = null
            failNextDeleteWith?.let { failure ->
                failNextDeleteWith = null
                throw failure
            }
        }

        fun rotateKey() {
            currentKey = generateAesKey()
        }

        private fun generateAesKey(): SecretKey {
            val generator = KeyGenerator.getInstance("AES")
            generator.init(256)
            return generator.generateKey()
        }
    }
}
