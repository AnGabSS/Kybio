package mihon.core.sync.storage

data class RemoteSnapshot(
    val bytes: ByteArray,
    val revisionId: String,
    val modifiedAtEpochMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RemoteSnapshot) return false
        return bytes.contentEquals(other.bytes) &&
            revisionId == other.revisionId &&
            modifiedAtEpochMs == other.modifiedAtEpochMs
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + revisionId.hashCode()
        result = 31 * result + modifiedAtEpochMs.hashCode()
        return result
    }
}

data class RemoteRevision(
    val revisionId: String,
    val modifiedAtEpochMs: Long,
)

data class RemoteVersionInfo(
    val versionId: String,
    val fileName: String,
    val modifiedAtEpochMs: Long,
    val sizeBytes: Long,
)

class RemoteConflictException(message: String) : Exception(message)

class AuthExpiredException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

interface SyncStorage {
    suspend fun fetchLatest(): RemoteSnapshot?
    suspend fun uploadLatest(bytes: ByteArray, expectedRevisionId: String?): RemoteRevision
    suspend fun listHistory(): List<RemoteVersionInfo>
    suspend fun downloadVersion(versionId: String): ByteArray
}
