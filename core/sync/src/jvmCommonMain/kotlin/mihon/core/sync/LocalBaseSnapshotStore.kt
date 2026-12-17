package mihon.core.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class LocalBaseSnapshotStore(
    private val baseFile: File,
) {
    suspend fun load(): ByteArray? = withContext(Dispatchers.IO) {
        if (!baseFile.exists()) {
            return@withContext null
        }
        baseFile.readBytes()
    }

    suspend fun saveAtomically(bytes: ByteArray) = withContext(Dispatchers.IO) {
        val parent = baseFile.parentFile
        if (parent != null && !parent.exists()) {
            val _ = parent.mkdirs()
        }
        val tempFile = tempFile()
        try {
            tempFile.writeBytes(bytes)
            val sourcePath = tempFile.toPath()
            val targetPath = baseFile.toPath()
            try {
                val _ = Files.move(
                    sourcePath,
                    targetPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                val _ = Files.move(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Throwable) {
            if (tempFile.exists()) {
                val _ = tempFile.delete()
            }
            throw e
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        if (baseFile.exists()) {
            val _ = baseFile.delete()
        }
        val tempFile = tempFile()
        if (tempFile.exists()) {
            val _ = tempFile.delete()
        }
    }

    private fun tempFile(): File = File(baseFile.parentFile, "${baseFile.name}.tmp")
}
