package mihon.domain.sync.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@Inject
@SingleIn(AppScope::class)
class SyncPreferences(
    private val preferenceStore: PreferenceStore,
) {

    fun enabled(): Preference<Boolean> = preferenceStore.getBoolean(
        Preference.appStateKey("sync_enabled"),
        false,
    )

    fun autoSyncEnabled(): Preference<Boolean> = preferenceStore.getBoolean(
        "sync_auto_enabled",
        true,
    )

    fun deviceId(): Preference<String> {
        val preference = preferenceStore.getString(
            Preference.appStateKey("sync_device_id"),
            "",
        )
        if (preference.get().isBlank()) {
            @OptIn(ExperimentalUuidApi::class)
            preference.set(Uuid.random().toHexDashString())
        }
        return preference
    }

    fun connectedEmail(): Preference<String> = preferenceStore.getString(
        Preference.appStateKey("sync_connected_email"),
        "",
    )

    fun lastSyncAt(): Preference<Long> = preferenceStore.getLong(
        Preference.appStateKey("sync_last_sync_at"),
        0L,
    )

    fun lastRemoteRevisionId(): Preference<String> = preferenceStore.getString(
        Preference.appStateKey("sync_last_remote_revision_id"),
        "",
    )

    fun hasPendingLocalChanges(): Preference<Boolean> = preferenceStore.getBoolean(
        Preference.appStateKey("sync_has_pending_local_changes"),
        false,
    )
}
