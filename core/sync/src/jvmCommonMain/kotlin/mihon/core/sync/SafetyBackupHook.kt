package mihon.core.sync

import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.create.EmptyBackupException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun interface SafetyBackupHook {
    suspend fun createSafetyBackup()
}

class BackupCreatorSafetyHook(
    private val backupCreatorProvider: () -> BackupCreator,
    private val backupDir: File,
    private val applicationId: String,
    private val maxBackups: Int = 3,
    private val shouldCreateBackup: suspend () -> Boolean = { true },
) : SafetyBackupHook {

    override suspend fun createSafetyBackup() = withContext(Dispatchers.IO) {
        if (!shouldCreateBackup()) {
            return@withContext
        }
        if (!backupDir.exists()) {
            val _ = backupDir.mkdirs()
        }
        val targetFile = allocateBackupFile()
        try {
            val _ = backupCreatorProvider().backup(targetFile.toURI().toString(), BackupOptions())
        } catch (_: EmptyBackupException) {
            if (targetFile.exists()) {
                val _ = targetFile.delete()
            }
            return@withContext
        } catch (e: Throwable) {
            if (targetFile.exists()) {
                val _ = targetFile.delete()
            }
            throw e
        }
        pruneOldBackups()
    }

    private fun allocateBackupFile(): File {
        val timestamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.ENGLISH).format(Date())
        var candidate = File(backupDir, "${applicationId}_sync_safety_$timestamp.tachibk")
        var suffix = 1
        while (!candidate.createNewFile()) {
            val formattedSuffix = String.format(Locale.ENGLISH, "%03d", suffix)
            candidate = File(backupDir, "${applicationId}_sync_safety_${timestamp}_$formattedSuffix.tachibk")
            suffix++
        }
        return candidate
    }

    private fun pruneOldBackups() {
        val keep = maxBackups.coerceAtLeast(1)
        val prefix = "${applicationId}_sync_safety_"
        val backups = backupDir.listFiles { file ->
            file.isFile && file.name.startsWith(prefix) && file.name.endsWith(".tachibk")
        }.orEmpty()
        backups
            .sortedByDescending { it.name }
            .drop(keep)
            .forEach { file -> val _ = file.delete() }
    }
}
