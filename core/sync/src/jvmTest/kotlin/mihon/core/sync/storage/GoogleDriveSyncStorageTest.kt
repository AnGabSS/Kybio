package mihon.core.sync.storage

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mihon.core.sync.auth.GoogleOAuthClient
import mihon.core.sync.auth.GoogleOAuthConfig
import mihon.core.sync.auth.OAuthTokens
import mihon.core.sync.auth.SyncTokenStore
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant

class GoogleDriveSyncStorageTest {

    // Intentionally omit ignoreUnknownKeys here to verify GoogleDriveSyncStorage derives its own tolerant Json.
    private val strictJson = Json
    private val tolerantJson = Json { ignoreUnknownKeys = true }

    @Test
    fun `fetchLatest returns null when appDataFolder has no kybio-sync-latest kbs`() = runTest {
        val drive = FakeGoogleDriveServer()
        drive.putFile(
            id = "history-1",
            name = "kybio-sync-history-1000.kbs",
            bytes = byteArrayOf(1, 2, 3),
            revisionId = "rev-h1",
            modifiedTime = "2026-12-17T10:00:00Z",
        )
        val storage = createStorage(drive = drive)

        val result = storage.fetchLatest()

        result.shouldBeNull()
        val listCall = drive.recordedRequests.single()
        listCall.method shouldBe "GET"
        listCall.url.encodedPath shouldBe "/drive/v3/files"
        listCall.url.queryParameter("spaces") shouldBe "appDataFolder"
        listCall.authorization shouldBe "Bearer initial-access"
    }

    @Test
    fun `fetchLatest downloads bytes and returns headRevisionId and parsed modifiedTime`() = runTest {
        val expectedBytes = byteArrayOf(0x4B, 0x59, 0x53, 0x59, 0x01, 0x00, -1, 42)
        val modifiedTime = "2026-12-17T12:34:56.789Z"
        val drive = FakeGoogleDriveServer()
        drive.putFile(
            id = "file-latest",
            name = "kybio-sync-latest.kbs",
            bytes = expectedBytes,
            revisionId = "rev-42",
            modifiedTime = modifiedTime,
        )
        val storage = createStorage(drive = drive)

        val snapshot = storage.fetchLatest()

        snapshot shouldBe RemoteSnapshot(
            bytes = expectedBytes,
            revisionId = "rev-42",
            modifiedAtEpochMs = Instant.parse(modifiedTime).toEpochMilliseconds(),
        )
        drive.recordedRequests.map { "${it.method} ${it.url.encodedPath}" } shouldContainExactly listOf(
            "GET /drive/v3/files",
            "GET /drive/v3/files/file-latest",
        )
        drive.recordedRequests[1].url.queryParameter("alt") shouldBe "media"
    }

    @Test
    fun `uploadLatest creates new file in appDataFolder when none exists and expectedRevisionId is null`() = runTest {
        val drive = FakeGoogleDriveServer(
            nextUploadModifiedTime = "2026-12-17T14:00:00.250Z",
        )
        val storage = createStorage(drive = drive)
        val payload = byteArrayOf(10, 20, 30, 40, -5)

        val revision = storage.uploadLatest(bytes = payload, expectedRevisionId = null)

        revision shouldBe RemoteRevision(
            revisionId = "rev-1",
            modifiedAtEpochMs = Instant.parse("2026-12-17T14:00:00.250Z").toEpochMilliseconds(),
        )

        val uploadCall = drive.recordedRequests.single { it.method == "POST" }
        uploadCall.url.encodedPath shouldBe "/upload/drive/v3/files"
        uploadCall.url.queryParameter("uploadType") shouldBe "multipart"
        uploadCall.url.queryParameter("fields") shouldBe "id,headRevisionId,modifiedTime"
        uploadCall.contentType.orEmpty() shouldStartWith "multipart/related"

        val parts = parseMultipartRelated(uploadCall.contentType.orEmpty(), uploadCall.bodyBytes)
        parts shouldHaveSize 2
        val metadata = strictJson.decodeFromString(DriveUploadMetadata.serializer(), parts[0].body.decodeToString())
        metadata.name shouldBe "kybio-sync-latest.kbs"
        metadata.parents shouldBe listOf("appDataFolder")
        parts[1].contentType.orEmpty() shouldStartWith "application/octet-stream"
        parts[1].body shouldBe payload

        val fetched = storage.fetchLatest()
        fetched?.bytes shouldBe payload
        fetched?.revisionId shouldBe "rev-1"
    }

    @Test
    fun `uploadLatest throws RemoteConflictException on revision mismatch or unexpected existing file`() =
        runTest {
            val drive = FakeGoogleDriveServer()
            drive.putFile(
                id = "file-latest",
                name = "kybio-sync-latest.kbs",
                bytes = byteArrayOf(1, 2, 3),
                revisionId = "rev-2",
                modifiedTime = "2026-12-17T10:00:00Z",
            )
            val storage = createStorage(drive = drive)

            shouldThrow<RemoteConflictException> {
                storage.uploadLatest(bytes = byteArrayOf(9, 9), expectedRevisionId = null)
            }
            shouldThrow<RemoteConflictException> {
                storage.uploadLatest(bytes = byteArrayOf(9, 9), expectedRevisionId = "rev-1")
            }

            drive.recordedRequests.none { it.method == "POST" || it.method == "PATCH" } shouldBe true

            val emptyDrive = FakeGoogleDriveServer()
            val emptyStorage = createStorage(drive = emptyDrive)
            shouldThrow<RemoteConflictException> {
                emptyStorage.uploadLatest(bytes = byteArrayOf(9, 9), expectedRevisionId = "rev-1")
            }
            emptyDrive.recordedRequests.none { it.method == "POST" || it.method == "PATCH" } shouldBe true
        }

    @Test
    fun `uploadLatest archives previous latest as history before overwriting and prunes beyond maxHistoryVersions`() =
        runTest {
            val drive = FakeGoogleDriveServer()
            var nowEpochMs = 1_700_000_000_000L
            val storage = createStorage(
                drive = drive,
                clockEpochMs = { nowEpochMs },
            )

            var currentRevision = storage.uploadLatest(bytes = byteArrayOf(0), expectedRevisionId = null).revisionId

            for (step in 1..6) {
                nowEpochMs += 10_000L
                drive.recordedRequests.clear()
                currentRevision = storage.uploadLatest(
                    bytes = byteArrayOf(step.toByte()),
                    expectedRevisionId = currentRevision,
                ).revisionId
            }

            val methodsAndPaths = drive.recordedRequests.map { "${it.method} ${it.url.encodedPath}" }
            val copyIndex = methodsAndPaths.indexOf("POST /drive/v3/files/file-1/copy")
            val patchIndex = methodsAndPaths.indexOf("PATCH /upload/drive/v3/files/file-1")
            (copyIndex in 0 until patchIndex) shouldBe true

            val copyBody = strictJson.decodeFromString(
                DriveUploadMetadata.serializer(),
                drive.recordedRequests[copyIndex].bodyBytes.decodeToString(),
            )
            copyBody.name shouldBe "kybio-sync-history-$nowEpochMs.kbs"
            copyBody.parents shouldBe listOf("appDataFolder")

            val patchRequest = drive.recordedRequests[patchIndex]
            patchRequest.url.queryParameter("uploadType") shouldBe "media"
            patchRequest.url.queryParameter("fields") shouldBe "id,headRevisionId,modifiedTime"
            patchRequest.bodyBytes shouldBe byteArrayOf(6)

            val history = storage.listHistory()
            history shouldHaveSize 5
            history.map { it.fileName } shouldContainExactly listOf(
                "kybio-sync-latest.kbs",
                "kybio-sync-history-1700000060000.kbs",
                "kybio-sync-history-1700000050000.kbs",
                "kybio-sync-history-1700000040000.kbs",
                "kybio-sync-history-1700000030000.kbs",
            )
            storage.fetchLatest()?.bytes shouldBe byteArrayOf(6)
        }

    @Test
    fun `listHistory returns latest plus history entries sorted newest-first`() = runTest {
        val drive = FakeGoogleDriveServer()
        drive.putFile(
            id = "h-old",
            name = "kybio-sync-history-1000.kbs",
            bytes = byteArrayOf(1),
            revisionId = "rev-h1",
            modifiedTime = "2026-12-17T08:00:00Z",
        )
        drive.putFile(
            id = "latest-id",
            name = "kybio-sync-latest.kbs",
            bytes = byteArrayOf(1, 2, 3, 4),
            revisionId = "rev-3",
            modifiedTime = "2026-12-17T12:00:00Z",
        )
        drive.putFile(
            id = "h-new",
            name = "kybio-sync-history-2000.kbs",
            bytes = byteArrayOf(1, 2),
            revisionId = "rev-h2",
            modifiedTime = "2026-12-17T10:00:00Z",
        )
        val storage = createStorage(drive = drive)

        val entries = storage.listHistory()

        entries shouldContainExactly listOf(
            RemoteVersionInfo(
                versionId = "latest-id",
                fileName = "kybio-sync-latest.kbs",
                modifiedAtEpochMs = Instant.parse("2026-12-17T12:00:00Z").toEpochMilliseconds(),
                sizeBytes = 4L,
            ),
            RemoteVersionInfo(
                versionId = "h-new",
                fileName = "kybio-sync-history-2000.kbs",
                modifiedAtEpochMs = Instant.parse("2026-12-17T10:00:00Z").toEpochMilliseconds(),
                sizeBytes = 2L,
            ),
            RemoteVersionInfo(
                versionId = "h-old",
                fileName = "kybio-sync-history-1000.kbs",
                modifiedAtEpochMs = Instant.parse("2026-12-17T08:00:00Z").toEpochMilliseconds(),
                sizeBytes = 1L,
            ),
        )
    }

    @Test
    fun `downloadVersion fetches exact file bytes by versionId`() = runTest {
        val expectedBytes = byteArrayOf(0x00, 0x7F, -128, -1, 0x2A)
        val drive = FakeGoogleDriveServer()
        drive.putFile(
            id = "history-file-99",
            name = "kybio-sync-history-99.kbs",
            bytes = expectedBytes,
            revisionId = "rev-99",
            modifiedTime = "2026-12-17T09:00:00Z",
        )
        val storage = createStorage(drive = drive)

        val actual = storage.downloadVersion("history-file-99")

        actual shouldBe expectedBytes
        val call = drive.recordedRequests.single()
        call.method shouldBe "GET"
        call.url.encodedPath shouldBe "/drive/v3/files/history-file-99"
        call.url.queryParameter("alt") shouldBe "media"
    }

    @Test
    fun `HTTP 401 triggers one token refresh retry and throws AuthExpiredException if still unauthorized`() = runTest {
        val drive = FakeGoogleDriveServer()
        drive.putFile(
            id = "latest-1",
            name = "kybio-sync-latest.kbs",
            bytes = byteArrayOf(7, 8),
            revisionId = "rev-7",
            modifiedTime = "2026-12-17T11:00:00Z",
        )
        drive.requiredBearerToken = "refreshed-access-1"
        val refreshCount = AtomicInteger(0)
        val storage = createStorage(
            drive = drive,
            onTokenRefresh = {
                val count = refreshCount.incrementAndGet()
                "refreshed-access-$count"
            },
        )

        val snapshot = storage.fetchLatest()

        snapshot?.bytes shouldBe byteArrayOf(7, 8)
        refreshCount.get() shouldBe 1
        drive.recordedRequests.take(2).map { it.authorization } shouldContainExactly listOf(
            "Bearer initial-access",
            "Bearer refreshed-access-1",
        )

        drive.requiredBearerToken = "unattainable-token"
        shouldThrow<AuthExpiredException> {
            storage.fetchLatest()
        }
        refreshCount.get() shouldBe 2
    }

    @Test
    fun `response bodies are read on IO dispatcher rather than caller thread for initial and 401 retry calls`() =
        runTest {
            val drive = FakeGoogleDriveServer()
            drive.putFile(
                id = "latest-1",
                name = "kybio-sync-latest.kbs",
                bytes = byteArrayOf(1, 2, 3),
                revisionId = "rev-1",
                modifiedTime = "2026-12-17T11:00:00Z",
            )
            val bodyReadThreads = CopyOnWriteArrayList<String>()
            val storage = createStorage(
                drive = drive,
                onBodyRead = { threadName -> bodyReadThreads += threadName },
            )

            val callerThreadName = "caller-main-thread"
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, callerThreadName)
            }.asCoroutineDispatcher().use { callerDispatcher ->
                withContext(callerDispatcher) {
                    val snapshot = storage.fetchLatest()
                    snapshot?.bytes shouldBe byteArrayOf(1, 2, 3)

                    drive.requiredBearerToken = "refreshed-access"
                    val updated = storage.uploadLatest(
                        bytes = byteArrayOf(4, 5, 6),
                        expectedRevisionId = snapshot?.revisionId,
                    )
                    updated.revisionId shouldBe "rev-2"
                }
            }

            (bodyReadThreads.size >= 4) shouldBe true
            bodyReadThreads.none { it == callerThreadName } shouldBe true
        }

    private fun createStorage(
        drive: FakeGoogleDriveServer,
        clockEpochMs: () -> Long = { 1_700_000_000_000L },
        onTokenRefresh: () -> String = { "refreshed-access" },
        onBodyRead: ((String) -> Unit)? = null,
    ): GoogleDriveSyncStorage {
        val tokenStore = InMemorySyncTokenStore(
            OAuthTokens(
                accessToken = "initial-access",
                refreshToken = "refresh-token",
                expiresAtEpochMs = 2_000_000_000_000L,
                accountEmail = "reader@example.com",
            ),
        )
        val httpClient = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    val request = chain.request()
                    when (request.url.host) {
                        "oauth2.googleapis.com" -> {
                            val newAccessToken = onTokenRefresh()
                            jsonResponse(
                                request = request,
                                code = 200,
                                body = """
                                    {
                                      "access_token": "$newAccessToken",
                                      "expires_in": 3600,
                                      "token_type": "Bearer"
                                    }
                                """.trimIndent(),
                            )
                        }
                        "www.googleapis.com" -> {
                            val response = drive.handle(request)
                            if (onBodyRead == null) {
                                response
                            } else {
                                response.newBuilder()
                                    .body(ThreadRecordingResponseBody(response.body, onBodyRead))
                                    .build()
                            }
                        }
                        else -> error("Unexpected host: ${request.url}")
                    }
                },
            )
            .build()

        val oauthClient = GoogleOAuthClient(
            httpClient = httpClient,
            tokenStore = tokenStore,
            config = GoogleOAuthConfig(
                clientId = "test-client-id",
                redirectUri = "http://127.0.0.1:45678/callback",
            ),
            json = tolerantJson,
            clockEpochMs = { 1_700_000_000_000L },
        )

        return GoogleDriveSyncStorage(
            httpClient = httpClient,
            oauthClient = oauthClient,
            json = strictJson,
            clockEpochMs = clockEpochMs,
        )
    }

    private fun parseMultipartRelated(contentType: String, body: ByteArray): List<MultipartPart> {
        val boundary = contentType.substringAfter("boundary=").substringBefore(';').trim('"')
        val rawText = body.toString(Charsets.ISO_8859_1)
        val delimiter = "--$boundary"
        return rawText.split(delimiter)
            .drop(1)
            .filter { !it.startsWith("--") && it.isNotBlank() }
            .map { section ->
                val trimmed = section.removePrefix("\r\n").removeSuffix("\r\n")
                val separatorIndex = trimmed.indexOf("\r\n\r\n")
                require(separatorIndex >= 0) { "Malformed multipart section: $trimmed" }
                val headersBlock = trimmed.substring(0, separatorIndex)
                val partContentType = headersBlock.lines()
                    .firstOrNull { it.startsWith("Content-Type:", ignoreCase = true) }
                    ?.substringAfter(':')
                    ?.trim()
                val payloadString = trimmed.substring(separatorIndex + 4)
                MultipartPart(
                    contentType = partContentType,
                    body = payloadString.toByteArray(Charsets.ISO_8859_1),
                )
            }
    }

    private data class MultipartPart(
        val contentType: String?,
        val body: ByteArray,
    )

    @Serializable
    private data class DriveUploadMetadata(
        val name: String,
        val parents: List<String> = emptyList(),
    )

    private class FakeGoogleDriveServer(
        var nextUploadModifiedTime: String? = null,
    ) {
        private val driveJson = Json { ignoreUnknownKeys = true }
        private val files = linkedMapOf<String, StoredDriveFile>()
        private val nextFileCounter = AtomicInteger(0)
        private val nextRevisionCounter = AtomicInteger(0)
        private var logicalClockMs = 1_797_500_000_000L
        var requiredBearerToken: String? = null
        val recordedRequests = mutableListOf<RecordedDriveRequest>()

        fun putFile(
            id: String,
            name: String,
            bytes: ByteArray,
            revisionId: String,
            modifiedTime: String,
        ) {
            files[id] = StoredDriveFile(
                id = id,
                name = name,
                bytes = bytes,
                headRevisionId = revisionId,
                modifiedTime = modifiedTime,
            )
        }

        fun handle(request: Request): Response {
            val bodyBytes = readBytes(request)
            recordedRequests += RecordedDriveRequest(
                method = request.method,
                url = request.url,
                authorization = request.header("Authorization"),
                contentType = request.body?.contentType()?.toString(),
                bodyBytes = bodyBytes,
            )

            val expectedToken = requiredBearerToken
            if (expectedToken != null && request.header("Authorization") != "Bearer $expectedToken") {
                return jsonResponse(
                    request = request,
                    code = 401,
                    body = """{"error":{"code":401,"message":"Invalid Credentials"}}""",
                )
            }

            val path = request.url.encodedPath
            return when {
                request.method == "GET" && path == "/drive/v3/files" -> handleList(request)
                request.method == "GET" && path.startsWith("/drive/v3/files/") &&
                    request.url.queryParameter("alt") == "media" -> handleDownload(request, path)
                request.method == "POST" && path == "/upload/drive/v3/files" -> handleMultipartCreate(
                    request,
                    bodyBytes,
                )
                request.method == "POST" && path.startsWith("/drive/v3/files/") && path.endsWith("/copy") ->
                    handleCopy(request, path, bodyBytes)
                request.method == "PATCH" && path.startsWith("/upload/drive/v3/files/") ->
                    handleMediaPatch(request, path, bodyBytes)
                request.method == "DELETE" && path.startsWith("/drive/v3/files/") -> handleDelete(request, path)
                else -> error("Unhandled fake Drive request: ${request.method} ${request.url}")
            }
        }

        private fun handleList(request: Request): Response {
            request.url.queryParameter("spaces") shouldBe "appDataFolder"
            val entriesJson = files.values.joinToString(",") { file ->
                """
                {
                  "kind": "drive#file",
                  "id": "${file.id}",
                  "name": "${file.name}",
                  "headRevisionId": "${file.headRevisionId}",
                  "modifiedTime": "${file.modifiedTime}",
                  "size": "${file.bytes.size}",
                  "extraUnknownField": true
                }
                """.trimIndent()
            }
            return jsonResponse(
                request = request,
                code = 200,
                body = """{"kind":"drive#fileList","incompleteSearch":false,"files":[$entriesJson]}""",
            )
        }

        private fun handleDownload(request: Request, path: String): Response {
            val fileId = path.removePrefix("/drive/v3/files/")
            val file = files[fileId] ?: return jsonResponse(request, 404, """{"error":{"code":404}}""")
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(file.bytes.toResponseBody("application/octet-stream".toMediaType()))
                .build()
        }

        private fun handleMultipartCreate(request: Request, bodyBytes: ByteArray): Response {
            val contentType = request.body?.contentType()?.toString().orEmpty()
            val boundary = contentType.substringAfter("boundary=").substringBefore(';').trim('"')
            val sections = bodyBytes.toString(Charsets.ISO_8859_1)
                .split("--$boundary")
                .drop(1)
                .filter { !it.startsWith("--") && it.isNotBlank() }
                .map { section ->
                    val trimmed = section.removePrefix("\r\n").removeSuffix("\r\n")
                    val sep = trimmed.indexOf("\r\n\r\n")
                    trimmed.substring(sep + 4)
                }
            val metadata = driveJson.decodeFromString(
                DriveUploadMetadata.serializer(),
                sections[0],
            )
            val payload = sections[1].toByteArray(Charsets.ISO_8859_1)

            val fileId = "file-${nextFileCounter.incrementAndGet()}"
            val revisionId = "rev-${nextRevisionCounter.incrementAndGet()}"
            val modifiedTime = nextUploadModifiedTime ?: nextIsoTimestamp()
            files[fileId] = StoredDriveFile(
                id = fileId,
                name = metadata.name,
                bytes = payload,
                headRevisionId = revisionId,
                modifiedTime = modifiedTime,
            )
            return jsonResponse(
                request = request,
                code = 200,
                body = """
                    {
                      "kind": "drive#file",
                      "id": "$fileId",
                      "headRevisionId": "$revisionId",
                      "modifiedTime": "$modifiedTime"
                    }
                """.trimIndent(),
            )
        }

        private fun handleCopy(request: Request, path: String, bodyBytes: ByteArray): Response {
            val sourceId = path.removePrefix("/drive/v3/files/").removeSuffix("/copy")
            val source = files[sourceId] ?: return jsonResponse(request, 404, """{"error":{"code":404}}""")
            val metadata = driveJson.decodeFromString(
                DriveUploadMetadata.serializer(),
                bodyBytes.decodeToString(),
            )
            val copyId = "file-${nextFileCounter.incrementAndGet()}"
            val revisionId = "rev-${nextRevisionCounter.incrementAndGet()}"
            val modifiedTime = nextIsoTimestamp()
            files[copyId] = StoredDriveFile(
                id = copyId,
                name = metadata.name,
                bytes = source.bytes.copyOf(),
                headRevisionId = revisionId,
                modifiedTime = modifiedTime,
            )
            return jsonResponse(
                request = request,
                code = 200,
                body = """
                    {
                      "kind": "drive#file",
                      "id": "$copyId",
                      "name": "${metadata.name}",
                      "modifiedTime": "$modifiedTime"
                    }
                """.trimIndent(),
            )
        }

        private fun handleMediaPatch(request: Request, path: String, bodyBytes: ByteArray): Response {
            val fileId = path.removePrefix("/upload/drive/v3/files/")
            val existing = files[fileId] ?: return jsonResponse(request, 404, """{"error":{"code":404}}""")
            val newRevision = "rev-${nextRevisionCounter.incrementAndGet()}"
            val modifiedTime = nextIsoTimestamp()
            files[fileId] = existing.copy(
                bytes = bodyBytes,
                headRevisionId = newRevision,
                modifiedTime = modifiedTime,
            )
            return jsonResponse(
                request = request,
                code = 200,
                body = """
                    {
                      "kind": "drive#file",
                      "id": "$fileId",
                      "headRevisionId": "$newRevision",
                      "modifiedTime": "$modifiedTime"
                    }
                """.trimIndent(),
            )
        }

        private fun handleDelete(request: Request, path: String): Response {
            val fileId = path.removePrefix("/drive/v3/files/")
            files.remove(fileId) ?: return jsonResponse(request, 404, """{"error":{"code":404}}""")
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(204)
                .message("No Content")
                .body(ByteArray(0).toResponseBody(null))
                .build()
        }

        private fun nextIsoTimestamp(): String {
            logicalClockMs += 1_000L
            return Instant.fromEpochMilliseconds(logicalClockMs).toString()
        }

        private fun readBytes(request: Request): ByteArray {
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            return buffer.readByteArray()
        }
    }

    private data class StoredDriveFile(
        val id: String,
        val name: String,
        val bytes: ByteArray,
        val headRevisionId: String,
        val modifiedTime: String,
    )

    private data class RecordedDriveRequest(
        val method: String,
        val url: okhttp3.HttpUrl,
        val authorization: String?,
        val contentType: String?,
        val bodyBytes: ByteArray,
    )

    private class InMemorySyncTokenStore(
        private var tokens: OAuthTokens? = null,
    ) : SyncTokenStore {
        override suspend fun load(): OAuthTokens? = tokens

        override suspend fun save(tokens: OAuthTokens) {
            this.tokens = tokens
        }

        override suspend fun clear() {
            this.tokens = null
        }
    }

    private class ThreadRecordingResponseBody(
        private val delegate: ResponseBody,
        private val onSourceRead: (String) -> Unit,
    ) : ResponseBody() {
        override fun contentType(): MediaType? = delegate.contentType()

        override fun contentLength(): Long = delegate.contentLength()

        override fun source(): BufferedSource {
            onSourceRead(Thread.currentThread().name)
            return delegate.source()
        }

        override fun close() {
            delegate.close()
        }
    }
}

private fun jsonResponse(request: Request, code: Int, body: String): Response {
    return Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code in 200..299) "OK" else "Error")
        .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        .build()
}
