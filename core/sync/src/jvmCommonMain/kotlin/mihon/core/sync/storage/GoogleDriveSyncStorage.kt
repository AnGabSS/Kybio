package mihon.core.sync.storage

import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import mihon.core.sync.auth.GoogleOAuthClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.time.Instant

class GoogleDriveSyncStorage(
    private val httpClient: OkHttpClient,
    private val oauthClient: GoogleOAuthClient,
    private val json: Json,
    private val maxHistoryVersions: Int = 4,
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
) : SyncStorage {

    init {
        require(maxHistoryVersions >= 0) { "maxHistoryVersions must be non-negative" }
    }

    private val driveJson = Json(json) {
        ignoreUnknownKeys = true
    }

    override suspend fun fetchLatest(): RemoteSnapshot? {
        val latestFile = findLatestFile() ?: return null
        val revisionId = latestFile.headRevisionId?.takeIf { it.isNotBlank() }
            ?: throw IOException("Google Drive file ${latestFile.id} missing headRevisionId")
        val modifiedAtEpochMs = parseModifiedTimeEpochMs(latestFile.modifiedTime, latestFile.id)
        val bytes = downloadVersion(latestFile.id)
        return RemoteSnapshot(
            bytes = bytes,
            revisionId = revisionId,
            modifiedAtEpochMs = modifiedAtEpochMs,
        )
    }

    override suspend fun uploadLatest(bytes: ByteArray, expectedRevisionId: String?): RemoteRevision {
        val existingLatest = findLatestFile()

        if (expectedRevisionId == null) {
            if (existingLatest != null) {
                throw RemoteConflictException(
                    "Remote snapshot already exists at revision ${existingLatest.headRevisionId}",
                )
            }
            return createLatestFile(bytes)
        }

        if (existingLatest == null) {
            throw RemoteConflictException(
                "Remote snapshot no longer exists; expected revision $expectedRevisionId",
            )
        }

        if (existingLatest.headRevisionId != expectedRevisionId) {
            throw RemoteConflictException(
                "Remote revision mismatch: expected $expectedRevisionId, found ${existingLatest.headRevisionId}",
            )
        }

        if (maxHistoryVersions > 0) {
            copyToHistory(fileId = existingLatest.id)
        }

        val updatedRevision = updateLatestMedia(fileId = existingLatest.id, bytes = bytes)
        pruneExcessHistory()
        return updatedRevision
    }

    override suspend fun listHistory(): List<RemoteVersionInfo> {
        val files = listAppDataFiles(query = "trashed = false")
        return files
            .filter { it.name == LATEST_FILE_NAME || isHistoryFileName(it.name) }
            .map { file ->
                RemoteVersionInfo(
                    versionId = file.id,
                    fileName = file.name,
                    modifiedAtEpochMs = parseModifiedTimeEpochMs(file.modifiedTime, file.id),
                    sizeBytes = file.size?.content?.toLongOrNull() ?: 0L,
                )
            }
            .sortedWith(
                compareByDescending<RemoteVersionInfo> { it.modifiedAtEpochMs }
                    .thenByDescending { it.fileName == LATEST_FILE_NAME }
                    .thenByDescending { parseHistoryTimestamp(it.fileName) ?: Long.MIN_VALUE },
            )
    }

    override suspend fun downloadVersion(versionId: String): ByteArray {
        val url = FILES_ENDPOINT.toHttpUrl()
            .newBuilder()
            .addPathSegment(versionId)
            .addQueryParameter("alt", "media")
            .build()

        return executeAuthenticated(
            buildRequest = { token ->
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
            },
            onResponse = { response ->
                if (!response.isSuccessful) {
                    throw IOException(
                        "Failed to download Drive file $versionId (${response.code}): ${errorDetail(response)}",
                    )
                }
                response.body.bytes()
            },
        )
    }

    private suspend fun findLatestFile(): DriveFileMetadata? {
        val files = listAppDataFiles(query = "name = '$LATEST_FILE_NAME' and trashed = false")
        return files
            .filter { it.name == LATEST_FILE_NAME }
            .maxByOrNull { it.modifiedTime?.let(::tryParseEpochMs) ?: Long.MIN_VALUE }
    }

    private suspend fun listAppDataFiles(query: String? = null): List<DriveFileMetadata> {
        val collected = mutableListOf<DriveFileMetadata>()
        var pageToken: String? = null

        do {
            val url = FILES_ENDPOINT.toHttpUrl()
                .newBuilder()
                .addQueryParameter("spaces", APP_DATA_FOLDER)
                .addQueryParameter("fields", LIST_FIELDS)
                .addQueryParameter("pageSize", PAGE_SIZE)
                .apply {
                    if (query != null) {
                        addQueryParameter("q", query)
                    }
                    if (pageToken != null) {
                        addQueryParameter("pageToken", pageToken)
                    }
                }
                .build()

            val page = executeAuthenticated(
                buildRequest = { token ->
                    Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer $token")
                        .get()
                        .build()
                },
                onResponse = { response ->
                    if (!response.isSuccessful) {
                        throw IOException("Failed to list Drive files (${response.code}): ${errorDetail(response)}")
                    }
                    decodeJson(DriveFileListResponse.serializer(), response.body.string(), "list files")
                },
            )

            collected += page.files
            pageToken = page.nextPageToken?.takeIf { it.isNotBlank() }
        } while (pageToken != null)

        return collected
    }

    private suspend fun createLatestFile(bytes: ByteArray): RemoteRevision {
        val url = UPLOAD_FILES_ENDPOINT.toHttpUrl()
            .newBuilder()
            .addQueryParameter("uploadType", "multipart")
            .addQueryParameter("fields", REVISION_FIELDS)
            .build()

        val metadataJson = driveJson.encodeToString(
            DriveFileCreateMetadata.serializer(),
            DriveFileCreateMetadata(
                name = LATEST_FILE_NAME,
                parents = listOf(APP_DATA_FOLDER),
            ),
        )

        return executeAuthenticated(
            buildRequest = { token ->
                val multipartBody = MultipartBody.Builder()
                    .setType(MULTIPART_RELATED_MEDIA_TYPE)
                    .addPart(metadataJson.toRequestBody(JSON_MEDIA_TYPE))
                    .addPart(bytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
                    .build()

                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .post(multipartBody)
                    .build()
            },
            onResponse = { response ->
                if (!response.isSuccessful) {
                    throw IOException("Failed to create Drive snapshot (${response.code}): ${errorDetail(response)}")
                }
                val metadata = decodeJson(DriveFileRevisionResponse.serializer(), response.body.string(), "create file")
                toRemoteRevision(metadata)
            },
        )
    }

    private suspend fun copyToHistory(fileId: String) {
        val historyName = "$HISTORY_FILE_PREFIX${clockEpochMs()}$FILE_EXTENSION"
        val url = FILES_ENDPOINT.toHttpUrl()
            .newBuilder()
            .addPathSegment(fileId)
            .addPathSegment("copy")
            .addQueryParameter("fields", COPY_FIELDS)
            .build()

        val requestJson = driveJson.encodeToString(
            DriveFileCreateMetadata.serializer(),
            DriveFileCreateMetadata(
                name = historyName,
                parents = listOf(APP_DATA_FOLDER),
            ),
        )

        executeAuthenticated(
            buildRequest = { token ->
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .post(requestJson.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            },
            onResponse = { response ->
                if (response.code == 404) {
                    throw RemoteConflictException("Remote snapshot $fileId disappeared before archiving")
                }
                if (!response.isSuccessful) {
                    throw IOException("Failed to archive Drive snapshot (${response.code}): ${errorDetail(response)}")
                }
            },
        )
    }

    private suspend fun updateLatestMedia(fileId: String, bytes: ByteArray): RemoteRevision {
        val url = UPLOAD_FILES_ENDPOINT.toHttpUrl()
            .newBuilder()
            .addPathSegment(fileId)
            .addQueryParameter("uploadType", "media")
            .addQueryParameter("fields", REVISION_FIELDS)
            .build()

        return executeAuthenticated(
            buildRequest = { token ->
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .patch(bytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
                    .build()
            },
            onResponse = { response ->
                if (response.code == 404) {
                    throw RemoteConflictException("Remote snapshot $fileId disappeared during upload")
                }
                if (!response.isSuccessful) {
                    throw IOException("Failed to update Drive snapshot (${response.code}): ${errorDetail(response)}")
                }
                val metadata = decodeJson(DriveFileRevisionResponse.serializer(), response.body.string(), "update file")
                toRemoteRevision(metadata)
            },
        )
    }

    private suspend fun pruneExcessHistory() {
        val allFiles = listAppDataFiles(query = "trashed = false")
        val historyFiles = allFiles.filter { isHistoryFileName(it.name) }
        val excessCount = historyFiles.size - maxHistoryVersions
        if (excessCount <= 0) return

        val filesToDelete = historyFiles
            .sortedWith(
                compareBy<DriveFileMetadata> { it.modifiedTime?.let(::tryParseEpochMs) ?: Long.MAX_VALUE }
                    .thenBy { parseHistoryTimestamp(it.name) ?: Long.MAX_VALUE },
            )
            .take(excessCount)

        for (file in filesToDelete) {
            deleteFile(file.id)
        }
    }

    private suspend fun deleteFile(fileId: String) {
        val url = FILES_ENDPOINT.toHttpUrl()
            .newBuilder()
            .addPathSegment(fileId)
            .build()

        executeAuthenticated(
            buildRequest = { token ->
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .delete()
                    .build()
            },
            onResponse = { response ->
                if (!response.isSuccessful && response.code != 404) {
                    throw IOException(
                        "Failed to delete Drive history $fileId (${response.code}): ${errorDetail(response)}",
                    )
                }
            },
        )
    }

    private suspend fun <T> executeAuthenticated(
        buildRequest: (accessToken: String) -> Request,
        onResponse: (Response) -> T,
    ): T {
        val initialToken = oauthClient.getValidAccessToken(forceRefresh = false)
        val initialResult = withContext(Dispatchers.IO) {
            httpClient.newCall(buildRequest(initialToken)).await().use { response ->
                if (response.code == 401) {
                    AuthenticatedCallResult.RetryAuth
                } else {
                    AuthenticatedCallResult.Completed(onResponse(response))
                }
            }
        }

        return when (initialResult) {
            is AuthenticatedCallResult.Completed -> initialResult.value
            AuthenticatedCallResult.RetryAuth -> {
                val refreshedToken = oauthClient.getValidAccessToken(forceRefresh = true)
                withContext(Dispatchers.IO) {
                    httpClient.newCall(buildRequest(refreshedToken)).await().use { response ->
                        if (response.code == 401) {
                            throw AuthExpiredException("Google Drive authorization expired (HTTP 401)")
                        }
                        onResponse(response)
                    }
                }
            }
        }
    }

    private fun toRemoteRevision(metadata: DriveFileRevisionResponse): RemoteRevision {
        val revisionId = metadata.headRevisionId?.takeIf { it.isNotBlank() }
            ?: throw IOException("Google Drive response missing headRevisionId for file ${metadata.id}")
        val modifiedAtEpochMs = parseModifiedTimeEpochMs(metadata.modifiedTime, metadata.id)
        return RemoteRevision(
            revisionId = revisionId,
            modifiedAtEpochMs = modifiedAtEpochMs,
        )
    }

    private fun parseModifiedTimeEpochMs(modifiedTime: String?, fileId: String): Long {
        val raw = modifiedTime?.takeIf { it.isNotBlank() }
            ?: throw IOException("Google Drive file $fileId missing modifiedTime")
        return try {
            Instant.parse(raw).toEpochMilliseconds()
        } catch (e: IllegalArgumentException) {
            throw IOException("Invalid Google Drive modifiedTime '$raw' for file $fileId", e)
        }
    }

    private fun tryParseEpochMs(modifiedTime: String): Long? {
        return try {
            Instant.parse(modifiedTime).toEpochMilliseconds()
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun <T> decodeJson(
        deserializer: kotlinx.serialization.DeserializationStrategy<T>,
        bodyText: String,
        operation: String,
    ): T {
        return try {
            driveJson.decodeFromString(deserializer, bodyText)
        } catch (e: SerializationException) {
            throw IOException("Failed to parse Google Drive $operation response", e)
        }
    }

    private fun errorDetail(response: Response): String {
        return try {
            response.body.string().take(512)
        } catch (_: Exception) {
            response.message
        }
    }

    private fun isHistoryFileName(name: String): Boolean {
        return name.startsWith(HISTORY_FILE_PREFIX) && name.endsWith(FILE_EXTENSION)
    }

    private fun parseHistoryTimestamp(name: String): Long? {
        if (!isHistoryFileName(name)) return null
        return name.removePrefix(HISTORY_FILE_PREFIX).removeSuffix(FILE_EXTENSION).toLongOrNull()
    }

    private sealed interface AuthenticatedCallResult<out T> {
        data object RetryAuth : AuthenticatedCallResult<Nothing>
        data class Completed<T>(val value: T) : AuthenticatedCallResult<T>
    }

    @Serializable
    private data class DriveFileListResponse(
        val nextPageToken: String? = null,
        val files: List<DriveFileMetadata> = emptyList(),
    )

    @Serializable
    private data class DriveFileMetadata(
        val id: String,
        val name: String,
        val headRevisionId: String? = null,
        val modifiedTime: String? = null,
        val size: JsonPrimitive? = null,
    )

    @Serializable
    private data class DriveFileCreateMetadata(
        val name: String,
        val parents: List<String>,
    )

    @Serializable
    private data class DriveFileRevisionResponse(
        val id: String,
        @SerialName("headRevisionId")
        val headRevisionId: String? = null,
        @SerialName("modifiedTime")
        val modifiedTime: String? = null,
    )

    companion object {
        private const val FILES_ENDPOINT = "https://www.googleapis.com/drive/v3/files"
        private const val UPLOAD_FILES_ENDPOINT = "https://www.googleapis.com/upload/drive/v3/files"
        private const val APP_DATA_FOLDER = "appDataFolder"
        private const val LATEST_FILE_NAME = "kybio-sync-latest.kbs"
        private const val HISTORY_FILE_PREFIX = "kybio-sync-history-"
        private const val FILE_EXTENSION = ".kbs"
        private const val LIST_FIELDS = "nextPageToken,files(id,name,headRevisionId,modifiedTime,size)"
        private const val REVISION_FIELDS = "id,headRevisionId,modifiedTime"
        private const val COPY_FIELDS = "id,name,modifiedTime"
        private const val PAGE_SIZE = "100"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
        private val MULTIPART_RELATED_MEDIA_TYPE = "multipart/related".toMediaType()
    }
}
