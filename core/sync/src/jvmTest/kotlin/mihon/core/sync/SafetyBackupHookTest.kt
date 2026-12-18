package mihon.core.sync

import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.EmptyBackupException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Path

class SafetyBackupHookTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `skips safety backup when shouldCreateBackup returns false`() = runTest {
        val backupDir = tempDir.resolve("skip-empty").toFile()
        var providerInvocations = 0
        val backupCreator = mockk<BackupCreator>()

        val hook = BackupCreatorSafetyHook(
            backupCreatorProvider = {
                providerInvocations++
                backupCreator
            },
            backupDir = backupDir,
            applicationId = "io.github.angabss.kybio",
            shouldCreateBackup = { false },
        )

        hook.createSafetyBackup()

        providerInvocations shouldBe 0
        backupDir.exists().shouldBeFalse()
        coVerify(exactly = 0) { backupCreator.backup(any<String>(), any()) }
    }

    @Test
    fun `skips safely without throwing and removes empty file on EmptyBackupException`() = runTest {
        val backupDir = tempDir.resolve("empty-exception").toFile()
        val backupCreator = mockk<BackupCreator>()
        coEvery { backupCreator.backup(any<String>(), any()) } throws EmptyBackupException("Nothing to back up")

        val hook = BackupCreatorSafetyHook(
            backupCreatorProvider = { backupCreator },
            backupDir = backupDir,
            applicationId = "io.github.angabss.kybio",
        )

        hook.createSafetyBackup()

        backupDir.listFiles().orEmpty().size shouldBe 0
    }

    @Test
    fun `creates tachibk file and prunes older backups beyond maxBackups`() = runTest {
        val backupDir = tempDir.resolve("pruning").toFile()
        backupDir.mkdirs()
        val appId = "io.github.angabss.kybio"
        val olderBackups = listOf(
            File(backupDir, "${appId}_sync_safety_2025-01-01_00-00-00-000.tachibk"),
            File(backupDir, "${appId}_sync_safety_2025-01-02_00-00-00-000.tachibk"),
            File(backupDir, "${appId}_sync_safety_2025-01-03_00-00-00-000.tachibk"),
            File(backupDir, "${appId}_sync_safety_2025-01-04_00-00-00-000.tachibk"),
        )
        olderBackups.forEach { it.writeText("old-backup") }
        val unrelatedFile = File(backupDir, "other_file.tachibk").apply { writeText("keep-me") }

        val backupCreator = mockk<BackupCreator>()
        var createdFile: File? = null
        coEvery { backupCreator.backup(any<String>(), any()) } answers {
            val uriString = firstArg<String>()
            val file = File(URI(uriString))
            file.writeText("new-backup-payload")
            createdFile = file
            uriString
        }

        val hook = BackupCreatorSafetyHook(
            backupCreatorProvider = { backupCreator },
            backupDir = backupDir,
            applicationId = appId,
            maxBackups = 3,
        )

        hook.createSafetyBackup()

        val newFile = requireNotNull(createdFile)
        newFile.exists().shouldBeTrue()
        newFile.name.startsWith("${appId}_sync_safety_").shouldBeTrue()
        newFile.name.endsWith(".tachibk").shouldBeTrue()
        newFile.readText() shouldBe "new-backup-payload"

        val remainingSafetyBackups = backupDir.listFiles { file ->
            file.isFile && file.name.startsWith("${appId}_sync_safety_") && file.name.endsWith(".tachibk")
        }.orEmpty().map { it.name }.sorted()
        remainingSafetyBackups shouldContainExactly listOf(
            olderBackups[2].name,
            olderBackups[3].name,
            newFile.name,
        ).sorted()
        unrelatedFile.exists().shouldBeTrue()
    }

    @Test
    fun `cleans up partial temp file and rethrows on backup error`() = runTest {
        val backupDir = tempDir.resolve("error-cleanup").toFile()
        val backupCreator = mockk<BackupCreator>()
        var allocatedFile: File? = null
        coEvery { backupCreator.backup(any<String>(), any()) } answers {
            val uriString = firstArg<String>()
            val file = File(URI(uriString))
            file.writeText("partial-data")
            allocatedFile = file
            throw IOException("Disk full")
        }

        val hook = BackupCreatorSafetyHook(
            backupCreatorProvider = { backupCreator },
            backupDir = backupDir,
            applicationId = "io.github.angabss.kybio",
        )

        shouldThrow<IOException> {
            hook.createSafetyBackup()
        }

        requireNotNull(allocatedFile).exists().shouldBeFalse()
        backupDir.listFiles().orEmpty().size shouldBe 0
    }
}
