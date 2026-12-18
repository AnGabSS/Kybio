package eu.kanade.tachiyomi.data.sync

import androidx.lifecycle.LifecycleOwner
import eu.kanade.presentation.more.settings.screen.data.AndroidSyncBadgeMode
import eu.kanade.presentation.more.settings.screen.data.disconnectCloudSync
import eu.kanade.presentation.more.settings.screen.data.syncBadgeModeFor
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import mihon.core.sync.SnapshotSummary
import mihon.core.sync.SyncCoordinator
import mihon.core.sync.SyncError
import mihon.core.sync.SyncTrigger
import mihon.core.sync.SyncUiState
import mihon.domain.sync.service.SyncPreferences
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import java.util.concurrent.atomic.AtomicBoolean

class AndroidSyncLifecycleObserverTest {

    private fun createSyncPreferences(): SyncPreferences {
        return SyncPreferences(MutableInMemoryPreferenceStore())
    }

    @Test
    fun `onStart triggers syncNow(APP_START) when enabled`() = runTest {
        val prefs = createSyncPreferences()
        prefs.enabled().set(true)
        val coordinator = mockk<SyncCoordinator>()
        coEvery { coordinator.syncNow(any()) } returns Result.success(Unit)
        val owner = mockk<LifecycleOwner>()

        val observer = AndroidSyncLifecycleObserver(
            syncCoordinator = coordinator,
            syncPreferences = prefs,
            scope = this,
        )

        observer.onStart(owner)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            val _ = coordinator.syncNow(SyncTrigger.APP_START)
        }
    }

    @Test
    fun `onStart does nothing when sync is disabled`() = runTest {
        val prefs = createSyncPreferences()
        prefs.enabled().set(false)
        val coordinator = mockk<SyncCoordinator>()
        coEvery { coordinator.syncNow(any()) } returns Result.success(Unit)
        val owner = mockk<LifecycleOwner>()

        val observer = AndroidSyncLifecycleObserver(
            syncCoordinator = coordinator,
            syncPreferences = prefs,
            scope = this,
        )

        observer.onStart(owner)
        advanceUntilIdle()

        coVerify(exactly = 0) {
            val _ = coordinator.syncNow(any())
        }
    }

    @Test
    fun `onStop triggers syncNow(APP_BACKGROUND) only when enabled and hasPendingLocalChanges is true`() = runTest {
        val prefs = createSyncPreferences()
        val coordinator = mockk<SyncCoordinator>()
        coEvery { coordinator.syncNow(any()) } returns Result.success(Unit)
        val owner = mockk<LifecycleOwner>()

        val observer = AndroidSyncLifecycleObserver(
            syncCoordinator = coordinator,
            syncPreferences = prefs,
            scope = this,
        )

        // Disabled + pending -> no sync
        prefs.enabled().set(false)
        prefs.hasPendingLocalChanges().set(true)
        observer.onStop(owner)
        advanceUntilIdle()
        coVerify(exactly = 0) {
            val _ = coordinator.syncNow(any())
        }

        // Enabled + no pending -> no sync
        prefs.enabled().set(true)
        prefs.hasPendingLocalChanges().set(false)
        observer.onStop(owner)
        advanceUntilIdle()
        coVerify(exactly = 0) {
            val _ = coordinator.syncNow(any())
        }

        // Enabled + pending -> sync APP_BACKGROUND
        prefs.hasPendingLocalChanges().set(true)
        observer.onStop(owner)
        advanceUntilIdle()
        coVerify(exactly = 1) {
            val _ = coordinator.syncNow(SyncTrigger.APP_BACKGROUND)
        }
    }

    @Test
    fun `onNetworkAvailable triggers syncNow(NETWORK_RECONNECT) only when enabled and hasPendingLocalChanges`() =
        runTest {
            val prefs = createSyncPreferences()
            val coordinator = mockk<SyncCoordinator>()
            coEvery { coordinator.syncNow(any()) } returns Result.success(Unit)

            val observer = AndroidSyncLifecycleObserver(
                syncCoordinator = coordinator,
                syncPreferences = prefs,
                scope = this,
            )

            // Disabled + pending -> no sync
            prefs.enabled().set(false)
            prefs.hasPendingLocalChanges().set(true)
            observer.onNetworkAvailable()
            advanceUntilIdle()
            coVerify(exactly = 0) {
                val _ = coordinator.syncNow(any())
            }

            // Enabled + no pending -> no sync
            prefs.enabled().set(true)
            prefs.hasPendingLocalChanges().set(false)
            observer.onNetworkAvailable()
            advanceUntilIdle()
            coVerify(exactly = 0) {
                val _ = coordinator.syncNow(any())
            }

            // Enabled + pending -> sync NETWORK_RECONNECT
            prefs.hasPendingLocalChanges().set(true)
            observer.onNetworkAvailable()
            advanceUntilIdle()
            coVerify(exactly = 1) {
                val _ = coordinator.syncNow(SyncTrigger.NETWORK_RECONNECT)
            }
        }

    @Test
    fun `initial online state stays quiet on initial validated capability callback`() = runTest {
        val prefs = createSyncPreferences()
        prefs.enabled().set(true)
        prefs.hasPendingLocalChanges().set(true)
        val coordinator = mockk<SyncCoordinator>()
        coEvery { coordinator.syncNow(any()) } returns Result.success(Unit)

        val observer = AndroidSyncLifecycleObserver(
            syncCoordinator = coordinator,
            syncPreferences = prefs,
            scope = this,
            initiallyValidated = true,
        )

        observer.onNetworkCapabilitiesChanged(isValidated = true)
        advanceUntilIdle()

        coVerify(exactly = 0) {
            val _ = coordinator.syncNow(any())
        }
    }

    @Test
    fun `offline to validated triggers once and repeated validated updates stay quiet`() = runTest {
        val prefs = createSyncPreferences()
        prefs.enabled().set(true)
        prefs.hasPendingLocalChanges().set(true)
        val coordinator = mockk<SyncCoordinator>()
        coEvery { coordinator.syncNow(any()) } returns Result.success(Unit)

        val observer = AndroidSyncLifecycleObserver(
            syncCoordinator = coordinator,
            syncPreferences = prefs,
            scope = this,
            initiallyValidated = false,
        )

        // Interface comes up without validation (e.g. captive portal) -> must not trigger.
        observer.onNetworkCapabilitiesChanged(isValidated = false)
        advanceUntilIdle()
        coVerify(exactly = 0) {
            val _ = coordinator.syncNow(any())
        }

        // Transition false -> true triggers NETWORK_RECONNECT once.
        observer.onNetworkCapabilitiesChanged(isValidated = true)
        advanceUntilIdle()
        coVerify(exactly = 1) {
            val _ = coordinator.syncNow(SyncTrigger.NETWORK_RECONNECT)
        }

        // Repeated validated capability updates must not re-trigger.
        observer.onNetworkCapabilitiesChanged(isValidated = true)
        observer.onNetworkCapabilitiesChanged(isValidated = true)
        advanceUntilIdle()
        coVerify(exactly = 1) {
            val _ = coordinator.syncNow(SyncTrigger.NETWORK_RECONNECT)
        }
    }

    @Test
    fun `validated to lost to validated triggers NETWORK_RECONNECT again`() = runTest {
        val prefs = createSyncPreferences()
        prefs.enabled().set(true)
        prefs.hasPendingLocalChanges().set(true)
        val coordinator = mockk<SyncCoordinator>()
        coEvery { coordinator.syncNow(any()) } returns Result.success(Unit)

        val observer = AndroidSyncLifecycleObserver(
            syncCoordinator = coordinator,
            syncPreferences = prefs,
            scope = this,
            initiallyValidated = true,
        )

        observer.onNetworkCapabilitiesChanged(isValidated = true)
        advanceUntilIdle()
        coVerify(exactly = 0) {
            val _ = coordinator.syncNow(any())
        }

        observer.onNetworkLost()
        observer.onNetworkCapabilitiesChanged(isValidated = false)
        advanceUntilIdle()
        coVerify(exactly = 0) {
            val _ = coordinator.syncNow(any())
        }

        observer.onNetworkCapabilitiesChanged(isValidated = true)
        advanceUntilIdle()
        coVerify(exactly = 1) {
            val _ = coordinator.syncNow(SyncTrigger.NETWORK_RECONNECT)
        }
    }

    @Test
    fun `badge visibility helper hides Disconnected and Idle and surfaces Syncing, Error, and NeedsFirstSyncChoice`() {
        syncBadgeModeFor(SyncUiState.Disconnected) shouldBe AndroidSyncBadgeMode.HIDDEN
        syncBadgeModeFor(
            SyncUiState.Idle(
                lastSyncAtEpochMs = 0L,
                hasPendingChanges = false,
            ),
        ) shouldBe AndroidSyncBadgeMode.HIDDEN
        syncBadgeModeFor(
            SyncUiState.Idle(
                lastSyncAtEpochMs = 1_700_000_000_000L,
                hasPendingChanges = true,
            ),
        ) shouldBe AndroidSyncBadgeMode.HIDDEN

        syncBadgeModeFor(SyncUiState.Syncing) shouldBe AndroidSyncBadgeMode.SYNCING

        SyncError.entries.forEach { error ->
            syncBadgeModeFor(
                SyncUiState.Error(
                    error = error,
                    message = "failure",
                    hasPendingChanges = false,
                ),
            ) shouldBe AndroidSyncBadgeMode.ERROR
        }

        val summary = SnapshotSummary(
            favoriteCount = 5,
            readChapterCount = 42,
            categoryCount = 2,
            updatedAtEpochMs = 1_700_000_000_000L,
        )
        syncBadgeModeFor(
            SyncUiState.NeedsFirstSyncChoice(
                local = summary,
                remote = summary,
            ),
        ) shouldBe AndroidSyncBadgeMode.ERROR
    }

    @Test
    fun `disconnectCloudSync still calls coordinator onDisconnected when oauth disconnect fails`() = runTest {
        val coordinatorDisconnected = AtomicBoolean(false)

        val result = runCatching {
            disconnectCloudSync(
                disconnectOAuth = { error("revoke failed") },
                onCoordinatorDisconnected = { coordinatorDisconnected.set(true) },
            )
        }

        result.isFailure.shouldBeTrue()
        coordinatorDisconnected.get().shouldBeTrue()
    }

    private class MutableInMemoryPreferenceStore : PreferenceStore {
        private val values = mutableMapOf<String, MutableStateFlow<Any?>>()

        @Suppress("UNCHECKED_CAST")
        private fun <T> preference(key: String, defaultValue: T): Preference<T> {
            val flow = values.getOrPut(key) { MutableStateFlow(null) }
            return object : Preference<T> {
                override fun key(): String = key
                override fun get(): T = (flow.value as? T) ?: defaultValue
                override fun set(value: T) {
                    flow.value = value
                }
                override fun isSet(): Boolean = flow.value != null
                override fun delete() {
                    flow.value = null
                }
                override fun defaultValue(): T = defaultValue
                override fun changes(): Flow<T> = flow.map { (it as? T) ?: defaultValue }
                override fun stateIn(scope: CoroutineScope): StateFlow<T> =
                    changes().stateIn(scope, SharingStarted.Eagerly, get())
            }
        }

        override fun getString(key: String, defaultValue: String): Preference<String> = preference(key, defaultValue)
        override fun getLong(key: String, defaultValue: Long): Preference<Long> = preference(key, defaultValue)
        override fun getInt(key: String, defaultValue: Int): Preference<Int> = preference(key, defaultValue)
        override fun getFloat(key: String, defaultValue: Float): Preference<Float> = preference(key, defaultValue)
        override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> = preference(key, defaultValue)
        override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> =
            preference(key, defaultValue)
        override fun <T> getObjectFromString(
            key: String,
            defaultValue: T,
            serializer: (T) -> String,
            deserializer: (String) -> T,
        ): Preference<T> = preference(key, defaultValue)
        override fun <T> getObjectFromInt(
            key: String,
            defaultValue: T,
            serializer: (T) -> Int,
            deserializer: (Int) -> T,
        ): Preference<T> = preference(key, defaultValue)
        override fun <T> getObjectSetFromStringSet(
            key: String,
            defaultValue: Set<T>,
            serializer: (T) -> String,
            deserializer: (String) -> T?,
        ): Preference<Set<T>> = preference(key, defaultValue)
        override fun getAll(): Map<String, *> = values.mapValues { it.value.value }
    }
}
