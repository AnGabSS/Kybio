package mihon.domain.sync.service

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import okio.Path.Companion.toOkioPath
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.JvmPreferenceStore
import java.io.File

class SyncPreferencesTest {

    @Test
    fun `exposes expected defaults and lazily persists deviceId UUID`(@TempDir directory: File) {
        val prefsFile = File(directory, "sync_prefs.json").toOkioPath()
        val store = JvmPreferenceStore(prefsFile)
        val syncPrefs = SyncPreferences(store)

        syncPrefs.enabled().get() shouldBe false
        syncPrefs.autoSyncEnabled().get() shouldBe true
        syncPrefs.connectedEmail().get() shouldBe ""
        syncPrefs.lastSyncAt().get() shouldBe 0L
        syncPrefs.lastRemoteRevisionId().get() shouldBe ""
        syncPrefs.hasPendingLocalChanges().get() shouldBe false

        val firstDeviceId = syncPrefs.deviceId().get()
        firstDeviceId.shouldNotBeBlank()
        syncPrefs.deviceId().get() shouldBe firstDeviceId

        val reloaded = SyncPreferences(JvmPreferenceStore(prefsFile))
        reloaded.deviceId().get() shouldBe firstDeviceId
    }
}
