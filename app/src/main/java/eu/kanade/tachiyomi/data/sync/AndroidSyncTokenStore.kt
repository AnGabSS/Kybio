package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.core.sync.auth.OAuthTokens
import mihon.core.sync.auth.SyncTokenStore
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface KeyStoreBackend {
    fun loadKey(): SecretKey?
    fun createKey(): SecretKey
    fun deleteKey()
}

private object AndroidKeyStoreBackend : KeyStoreBackend {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "kybio_google_sync_tokens_v1"
    private const val KEY_SIZE_BITS = 256

    override fun loadKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as? SecretKey
    }

    override fun createKey(): SecretKey {
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    override fun deleteKey() {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (keyStore.containsAlias(KEY_ALIAS)) {
            keyStore.deleteEntry(KEY_ALIAS)
        }
    }
}

class AndroidSyncTokenStore internal constructor(
    private val tokenFileProvider: () -> File,
    private val json: Json,
    private val keyStoreBackend: KeyStoreBackend,
) : SyncTokenStore {

    constructor(
        context: Context,
        json: Json,
    ) : this(
        tokenFileProvider = { File(context.noBackupFilesDir, TOKEN_FILE_NAME) },
        json = json,
        keyStoreBackend = AndroidKeyStoreBackend,
    )

    private val mutex = Mutex()

    override suspend fun load(): OAuthTokens? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val tokenFile = tokenFileProvider()
            if (!tokenFile.exists()) {
                return@withContext null
            }

            try {
                val payload = tokenFile.readBytes()
                if (payload.size < HEADER_SIZE) {
                    logcat(LogPriority.WARN) { "Sync token file is truncated; clearing" }
                    deleteTokenFiles(tokenFile)
                    return@withContext null
                }
                if (payload[0] != FORMAT_VERSION) {
                    logcat(LogPriority.WARN) { "Unsupported sync token format version ${payload[0]}; clearing" }
                    deleteTokenFiles(tokenFile)
                    return@withContext null
                }

                val ivLength = payload[1].toInt() and 0xFF
                if (ivLength <= 0 || payload.size <= HEADER_SIZE + ivLength) {
                    logcat(LogPriority.WARN) { "Invalid sync token IV length $ivLength; clearing" }
                    deleteTokenFiles(tokenFile)
                    return@withContext null
                }

                val secretKey = keyStoreBackend.loadKey()
                if (secretKey == null) {
                    logcat(LogPriority.WARN) { "Missing AndroidKeyStore sync key; clearing unreadable tokens" }
                    deleteTokenFiles(tokenFile)
                    return@withContext null
                }

                val iv = payload.copyOfRange(HEADER_SIZE, HEADER_SIZE + ivLength)
                val ciphertextOffset = HEADER_SIZE + ivLength
                val ciphertextLength = payload.size - ciphertextOffset

                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
                val plaintext = cipher.doFinal(payload, ciphertextOffset, ciphertextLength)
                val rawJson = plaintext.toString(Charsets.UTF_8)
                if (rawJson.isBlank()) {
                    return@withContext null
                }
                json.decodeFromString(OAuthTokens.serializer(), rawJson)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GeneralSecurityException) {
                // KeyStore keys can be invalidated across OS updates or device restores; treat as signed out.
                logcat(LogPriority.WARN, e) { "Failed to decrypt sync tokens; clearing" }
                deleteTokenFiles(tokenFile)
                null
            } catch (e: ProviderException) {
                // KeyMint/TEE devices surface invalidated or corrupted aliases as ProviderException.
                logcat(LogPriority.WARN, e) { "AndroidKeyStore provider error reading sync tokens; clearing" }
                deleteTokenFiles(tokenFile)
                null
            } catch (e: SerializationException) {
                logcat(LogPriority.WARN, e) { "Failed to parse decrypted sync tokens; clearing" }
                deleteTokenFiles(tokenFile)
                null
            }
        }
    }

    override suspend fun save(tokens: OAuthTokens) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val tokenFile = tokenFileProvider()
                val parent = tokenFile.parentFile
                if (parent != null && !parent.exists()) {
                    val _ = parent.mkdirs()
                }

                val plaintext = json.encodeToString(OAuthTokens.serializer(), tokens).toByteArray(Charsets.UTF_8)
                val encrypted = encrypt(plaintext)

                val tempFile = tempFile(tokenFile)
                val tempPath = tempFile.toPath()
                val targetPath = tokenFile.toPath()
                try {
                    tempFile.writeBytes(encrypted)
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
                } catch (e: Throwable) {
                    val _ = Files.deleteIfExists(tempPath)
                    throw e
                }
            }
        }
    }

    override suspend fun clear() {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                deleteTokenFiles(tokenFileProvider())
            }
        }
    }

    private fun encrypt(plaintext: ByteArray): ByteArray {
        return try {
            encryptWithKey(getOrCreateSecretKey(), plaintext)
        } catch (e: GeneralSecurityException) {
            logcat(LogPriority.WARN, e) { "Sync KeyStore key failed during encrypt; regenerating" }
            deleteSecretKey()
            encryptWithKey(getOrCreateSecretKey(), plaintext)
        } catch (e: ProviderException) {
            logcat(LogPriority.WARN, e) { "Sync KeyStore provider error during encrypt; regenerating" }
            deleteSecretKey()
            encryptWithKey(getOrCreateSecretKey(), plaintext)
        }
    }

    private fun encryptWithKey(secretKey: SecretKey, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        require(iv.size in 1..MAX_IV_LENGTH) { "Unexpected GCM IV length: ${iv.size}" }
        val ciphertext = cipher.doFinal(plaintext)

        val output = ByteArrayOutputStream(HEADER_SIZE + iv.size + ciphertext.size)
        output.write(FORMAT_VERSION.toInt())
        output.write(iv.size)
        output.write(iv)
        output.write(ciphertext)
        return output.toByteArray()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        return keyStoreBackend.loadKey() ?: keyStoreBackend.createKey()
    }

    private fun deleteSecretKey() {
        try {
            keyStoreBackend.deleteKey()
        } catch (e: GeneralSecurityException) {
            logcat(LogPriority.WARN, e) { "Failed to delete invalidated AndroidKeyStore sync key" }
        } catch (e: ProviderException) {
            logcat(LogPriority.WARN, e) { "Provider error deleting invalidated AndroidKeyStore sync key" }
        }
    }

    private fun deleteTokenFiles(tokenFile: File) {
        val _ = Files.deleteIfExists(tokenFile.toPath())
        val _ = Files.deleteIfExists(tempFile(tokenFile).toPath())
    }

    private fun tempFile(tokenFile: File): File = File(tokenFile.parentFile, "${tokenFile.name}.tmp")

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val FORMAT_VERSION: Byte = 1
        private const val HEADER_SIZE = 2
        private const val MAX_IV_LENGTH = 255
        private const val TOKEN_FILE_NAME = "kybio_sync_tokens.enc"
    }
}
