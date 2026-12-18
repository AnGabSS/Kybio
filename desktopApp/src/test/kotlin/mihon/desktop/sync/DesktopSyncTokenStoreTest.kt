package mihon.desktop.sync

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.core.sync.auth.OAuthTokens
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

class DesktopSyncTokenStoreTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Test
    fun `load returns null when token file does not exist`(@TempDir tempDir: File) = runTest {
        val tokenFile = File(tempDir, "sync/tokens.json")
        val store = DesktopSyncTokenStore(tokenFile = tokenFile, json = json)

        store.load().shouldBeNull()
    }

    @Test
    fun `load deletes corrupted tokens json and returns null`(@TempDir tempDir: File) = runTest {
        val tokenFile = File(tempDir, "sync/tokens.json")
        tokenFile.parentFile.mkdirs()
        val store = DesktopSyncTokenStore(tokenFile = tokenFile, json = json)

        tokenFile.writeText("{not valid json", Charsets.UTF_8)
        store.load().shouldBeNull()
        tokenFile.exists().shouldBeFalse()

        tokenFile.writeText("{}", Charsets.UTF_8)
        store.load().shouldBeNull()
        tokenFile.exists().shouldBeFalse()
    }

    @Test
    fun `save, load, and clear round-trip tokens and clean up temp files`(@TempDir tempDir: File) = runTest {
        val tokenFile = File(tempDir, "sync/tokens.json")
        val store = DesktopSyncTokenStore(tokenFile = tokenFile, json = json)
        val tokens = OAuthTokens(
            accessToken = "access-token-1",
            refreshToken = "refresh-token-1",
            expiresAtEpochMs = 1_700_000_000_000L,
            accountEmail = "leitor@kybio.app",
        )

        store.save(tokens)

        tokenFile.exists().shouldBeTrue()
        File(tokenFile.parentFile, "${tokenFile.name}.tmp").exists().shouldBeFalse()
        store.load() shouldBe tokens

        store.clear()

        tokenFile.exists().shouldBeFalse()
        store.load().shouldBeNull()
    }

    @Test
    fun `save atomically overwrites existing tokens and restricts file permissions`(@TempDir tempDir: File) = runTest {
        val tokenFile = File(tempDir, "sync/tokens.json")
        val store = DesktopSyncTokenStore(tokenFile = tokenFile, json = json)

        val initial = OAuthTokens(
            accessToken = "access-old",
            refreshToken = "refresh-old",
            expiresAtEpochMs = 1_700_000_000_000L,
            accountEmail = "old@kybio.app",
        )
        val updated = OAuthTokens(
            accessToken = "access-new",
            refreshToken = "refresh-new",
            expiresAtEpochMs = 1_700_003_600_000L,
            accountEmail = "new@kybio.app",
        )

        store.save(initial)
        store.save(updated)

        store.load() shouldBe updated
        File(tokenFile.parentFile, "${tokenFile.name}.tmp").exists().shouldBeFalse()

        val path = tokenFile.toPath()
        val posixView = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
        if (posixView != null) {
            PosixFilePermissions.toString(posixView.readAttributes().permissions()) shouldBe "rw-------"
        } else {
            val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
            if (aclView != null) {
                val owner = Files.getOwner(path)
                aclView.acl.map { it.principal() }.toSet() shouldBe setOf(owner)
            }
        }
    }
}
