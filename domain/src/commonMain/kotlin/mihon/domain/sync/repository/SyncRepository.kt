package mihon.domain.sync.repository

import mihon.domain.sync.model.SyncSnapshot

interface SyncRepository {
    suspend fun exportSnapshot(
        deviceId: String,
        createdAtEpochMs: Long,
        appVersion: String,
    ): SyncSnapshot

    suspend fun applySnapshot(snapshot: SyncSnapshot)
}
