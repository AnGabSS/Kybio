package eu.kanade.tachiyomi.data.sync

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import mihon.core.sync.SyncCoordinator
import mihon.core.sync.SyncTrigger
import mihon.domain.sync.service.SyncPreferences

class AndroidSyncLifecycleObserver(
    private val syncCoordinator: SyncCoordinator,
    private val syncPreferences: SyncPreferences,
    private val scope: CoroutineScope,
    initiallyValidated: Boolean = false,
) : DefaultLifecycleObserver {

    private val networkLock = Any()
    private var lastValidatedNetwork: Boolean = initiallyValidated

    override fun onStart(owner: LifecycleOwner) {
        if (!syncPreferences.enabled().get()) return
        scope.launch {
            val _ = syncCoordinator.syncNow(SyncTrigger.APP_START)
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        if (!syncPreferences.enabled().get() || !syncPreferences.hasPendingLocalChanges().get()) return
        scope.launch {
            val _ = syncCoordinator.syncNow(SyncTrigger.APP_BACKGROUND)
        }
    }

    fun onNetworkCapabilitiesChanged(isValidated: Boolean) {
        val becameValidated = synchronized(networkLock) {
            val wasValidated = lastValidatedNetwork
            lastValidatedNetwork = isValidated
            !wasValidated && isValidated
        }
        if (becameValidated) {
            onNetworkAvailable()
        }
    }

    fun onNetworkLost() {
        synchronized(networkLock) {
            lastValidatedNetwork = false
        }
    }

    fun onNetworkAvailable() {
        if (!syncPreferences.enabled().get() || !syncPreferences.hasPendingLocalChanges().get()) return
        scope.launch {
            val _ = syncCoordinator.syncNow(SyncTrigger.NETWORK_RECONNECT)
        }
    }
}
