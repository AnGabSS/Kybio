package mihon.core.sync.codec

import kotlinx.serialization.protobuf.ProtoBuf
import mihon.domain.sync.model.SyncSnapshot
import okio.Buffer
import okio.Sink
import okio.Source
import okio.buffer
import okio.gzip

enum class SyncEncryptionMode(val code: Byte) {
    NONE(0),
}

class CorruptedSnapshotException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

class UnsupportedSchemaVersionException(
    val foundVersion: Int,
    val maxSupportedVersion: Int,
    message: String = "Unsupported sync schema version $foundVersion (max supported: $maxSupportedVersion)",
) : Exception(message)

/**
 * Encodes and decodes `kybio-sync-v1` `.kbs` snapshots:
 * 4-byte magic (`KYSY`), 1-byte schema version, 1-byte encryption mode, then Gzip-compressed ProtoBuf.
 */
class SyncSnapshotCodec(
    private val protoBuf: ProtoBuf = ProtoBuf,
) {

    fun encode(snapshot: SyncSnapshot): ByteArray {
        val payload = protoBuf.encodeToByteArray(SyncSnapshot.serializer(), snapshot)
        val output = Buffer()
        output.write(MAGIC_BYTES)
        output.writeByte(CURRENT_SCHEMA_VERSION)
        output.writeByte(SyncEncryptionMode.NONE.code.toInt())
        (output as Sink).gzip().buffer().use { gzipSink ->
            gzipSink.write(payload)
        }
        return output.readByteArray()
    }

    fun decode(bytes: ByteArray): SyncSnapshot {
        if (bytes.size < HEADER_SIZE) {
            throw CorruptedSnapshotException("Sync snapshot too short (${bytes.size} bytes)")
        }

        for (i in MAGIC_BYTES.indices) {
            if (bytes[i] != MAGIC_BYTES[i]) {
                throw CorruptedSnapshotException("Invalid sync snapshot magic header")
            }
        }

        val version = bytes[4].toInt() and 0xFF
        if (version <= 0) {
            throw CorruptedSnapshotException("Invalid sync schema version: $version")
        }
        if (version > CURRENT_SCHEMA_VERSION) {
            throw UnsupportedSchemaVersionException(
                foundVersion = version,
                maxSupportedVersion = CURRENT_SCHEMA_VERSION,
            )
        }

        val encryptionMode = bytes[5]
        if (encryptionMode != SyncEncryptionMode.NONE.code) {
            throw UnsupportedSchemaVersionException(
                foundVersion = version,
                maxSupportedVersion = CURRENT_SCHEMA_VERSION,
                message = "Unsupported sync encryption mode: ${encryptionMode.toInt() and 0xFF}",
            )
        }

        return try {
            val compressedBuffer = Buffer().write(bytes, HEADER_SIZE, bytes.size - HEADER_SIZE)
            val decompressed = (compressedBuffer as Source).gzip().buffer().use { it.readByteArray() }
            protoBuf.decodeFromByteArray(SyncSnapshot.serializer(), decompressed)
        } catch (e: Exception) {
            throw CorruptedSnapshotException("Failed to decode sync snapshot payload", e)
        }
    }

    companion object {
        private val MAGIC_BYTES =
            byteArrayOf('K'.code.toByte(), 'Y'.code.toByte(), 'S'.code.toByte(), 'Y'.code.toByte())
        private const val CURRENT_SCHEMA_VERSION = 1
        private const val HEADER_SIZE = 6
    }
}
