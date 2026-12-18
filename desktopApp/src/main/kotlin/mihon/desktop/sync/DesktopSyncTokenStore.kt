package mihon.desktop.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import mihon.core.sync.auth.OAuthTokens
import mihon.core.sync.auth.SyncTokenStore
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.EnumSet

class DesktopSyncTokenStore(
    private val tokenFile: File,
    private val json: Json,
) : SyncTokenStore {

    private val mutex = Mutex()

    override suspend fun load(): OAuthTokens? = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (!tokenFile.exists()) {
                return@withContext null
            }
            val raw = tokenFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) {
                return@withContext null
            }
            try {
                json.decodeFromString(OAuthTokens.serializer(), raw)
            } catch (_: SerializationException) {
                deleteFiles()
                null
            } catch (_: IllegalArgumentException) {
                deleteFiles()
                null
            }
        }
    }

    override suspend fun save(tokens: OAuthTokens) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val parent = tokenFile.absoluteFile.parentFile
                if (parent != null && !parent.exists()) {
                    val _ = parent.mkdirs()
                }
                val tempFile = tempFile()
                val tempPath = tempFile.toPath()
                val targetPath = tokenFile.toPath()
                try {
                    Files.deleteIfExists(tempPath)
                    Files.createFile(tempPath)
                    restrictPermissions(tempPath)
                    tempFile.writeText(json.encodeToString(OAuthTokens.serializer(), tokens), Charsets.UTF_8)
                    try {
                        val _ = Files.move(
                            tempPath,
                            targetPath,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    } catch (_: AtomicMoveNotSupportedException) {
                        val _ = Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
                    }
                    restrictPermissions(targetPath)
                } catch (e: Throwable) {
                    Files.deleteIfExists(tempPath)
                    throw e
                }
            }
        }
    }

    override suspend fun clear() {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                deleteFiles()
            }
        }
    }

    private fun deleteFiles() {
        val _ = Files.deleteIfExists(tokenFile.toPath())
        val _ = Files.deleteIfExists(tempFile().toPath())
    }

    private fun restrictPermissions(path: Path) {
        val posixView = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
        if (posixView != null) {
            posixView.setPermissions(PosixFilePermissions.fromString("rw-------"))
            return
        }

        val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
        if (aclView != null) {
            val owner = Files.getOwner(path)
            val entry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission::class.java))
                .build()
            aclView.acl = listOf(entry)
        }
    }

    private fun tempFile(): File = File(tokenFile.absoluteFile.parentFile, "${tokenFile.name}.tmp")
}
