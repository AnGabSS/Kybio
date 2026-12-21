package mihon.core.sync.codec

import io.kotest.matchers.shouldBe
import mihon.domain.sync.model.SyncCategory
import mihon.domain.sync.model.SyncChapter
import mihon.domain.sync.model.SyncExtensionStore
import mihon.domain.sync.model.SyncHistory
import mihon.domain.sync.model.SyncManga
import mihon.domain.sync.model.SyncSharedPreferences
import mihon.domain.sync.model.SyncSnapshot
import mihon.domain.sync.model.SyncTrack
import mihon.domain.sync.model.isEmpty
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SyncSnapshotCodecTest {

    private val codec = SyncSnapshotCodec()

    @Test
    fun `round-trip preserves chapters, history, tracks, extension stores, and shared preferences`() {
        val snapshot = SyncSnapshot(
            deviceId = "device-123",
            createdAtEpochMs = 1_700_000_000_000L,
            appVersion = "1.2.3",
            categories = listOf(
                SyncCategory(name = "Reading", order = 0L, flags = 1L),
                SyncCategory(name = "Completed", order = 1L, flags = 2L),
            ),
            mangas = listOf(
                SyncManga(
                    sourceId = 987654321L,
                    url = "/manga/vinland-saga",
                    title = "Vinland Saga",
                    favorite = true,
                    favoriteAtEpochMs = 1_699_000_000_000L,
                    artist = "Makoto Yukimura",
                    author = "Makoto Yukimura",
                    description = "Vikings and redemption.",
                    genre = listOf("Action", "Drama", "Historical"),
                    status = 2L,
                    thumbnailUrl = "https://example.org/cover.jpg",
                    viewerFlags = 3L,
                    chapterFlags = 5L,
                    notes = "Masterpiece",
                    categoryNames = listOf("Reading"),
                    excludedScanlators = listOf("SlowScans"),
                    chapters = listOf(
                        SyncChapter(
                            url = "/chapter/1",
                            name = "Chapter 1",
                            read = true,
                            bookmark = false,
                            lastPageRead = 24,
                            chapterNumber = 1.0,
                            scanlator = "GoodScans",
                            sourceOrder = 0L,
                            dateFetchEpochMs = 1_699_100_000_000L,
                            dateUploadEpochMs = 1_699_050_000_000L,
                        ),
                        SyncChapter(
                            url = "/chapter/2",
                            name = "Chapter 2",
                            read = false,
                            bookmark = true,
                            lastPageRead = 7,
                            chapterNumber = 2.0,
                            scanlator = null,
                            sourceOrder = 1L,
                            dateFetchEpochMs = 1_699_200_000_000L,
                            dateUploadEpochMs = null,
                        ),
                    ),
                    history = listOf(
                        SyncHistory(
                            chapterUrl = "/chapter/1",
                            readAtEpochMs = 1_699_500_000_000L,
                            readDurationMs = 42_000L,
                        ),
                    ),
                    tracks = listOf(
                        SyncTrack(
                            trackerId = 1L,
                            remoteId = 642L,
                            libraryId = 100L,
                            title = "Vinland Saga",
                            lastChapterRead = 1.5,
                            totalChapters = 210L,
                            status = 1L,
                            score = 9.5,
                            remoteUrl = "https://myanimelist.net/manga/642",
                            startDateEpochMs = 1_699_000_000_000L,
                            finishDateEpochMs = null,
                            isPrivate = true,
                        ),
                    ),
                ),
            ),
            sources = mapOf(987654321L to "Test Source"),
            extensionStores = listOf(
                SyncExtensionStore(
                    indexUrl = "https://repo.example.org/index.min.json",
                    name = "Example Repo",
                    badgeLabel = "EX",
                    signingKey = "sha256:abc",
                    contactWebsite = "https://repo.example.org",
                    contactDiscord = "https://discord.gg/example",
                    isLegacy = false,
                    extensionListUrl = "https://repo.example.org/list.json",
                    iconUrl = "https://repo.example.org/icon.png",
                ),
            ),
            sharedPreferences = SyncSharedPreferences(
                hideHentai = false,
                hideViolence = true,
                languagePriority = listOf("pt-BR", "en", "ja"),
                hiddenFromShelf = mapOf("10|/manga/a" to 1_500L, "20|/manga/b" to 2_500L),
            ),
        )

        val encoded = codec.encode(snapshot)
        val decoded = codec.decode(encoded)

        decoded shouldBe snapshot
        decoded.isEmpty() shouldBe false
    }

    @Test
    fun `encoded bytes start with magic KYSY, schemaVersion 1, and encryptionMode NONE (0)`() {
        val encoded = codec.encode(emptySnapshot())

        encoded.copyOfRange(0, 4).decodeToString() shouldBe "KYSY"
        encoded[4] shouldBe 1.toByte()
        encoded[5] shouldBe SyncEncryptionMode.NONE.code
        encoded[5] shouldBe 0.toByte()
    }

    @Test
    fun `decoding truncated or corrupted gzip payload throws CorruptedSnapshotException`() {
        val encoded = codec.encode(
            emptySnapshot().copy(
                categories = listOf(SyncCategory(name = "Action", order = 0L, flags = 0L)),
            ),
        )

        assertThrows<CorruptedSnapshotException> {
            val _ = codec.decode(encoded.copyOf(encoded.size - 4))
        }

        val corruptedBody = encoded.copyOf()
        corruptedBody[corruptedBody.lastIndex] = (corruptedBody.last().toInt() xor 0xFF).toByte()
        assertThrows<CorruptedSnapshotException> {
            val _ = codec.decode(corruptedBody)
        }

        assertThrows<CorruptedSnapshotException> {
            val _ = codec.decode(byteArrayOf('K'.code.toByte(), 'Y'.code.toByte(), 'S'.code.toByte()))
        }
    }

    @Test
    fun `decoding magic mismatch throws CorruptedSnapshotException`() {
        val encoded = codec.encode(emptySnapshot())
        encoded[0] = 'X'.code.toByte()

        assertThrows<CorruptedSnapshotException> {
            val _ = codec.decode(encoded)
        }
    }

    @Test
    fun `decoding schemaVersion 2 throws UnsupportedSchemaVersionException with foundVersion = 2`() {
        val encoded = codec.encode(emptySnapshot())
        encoded[4] = 2.toByte()

        val exception = assertThrows<UnsupportedSchemaVersionException> {
            val _ = codec.decode(encoded)
        }

        exception.foundVersion shouldBe 2
        exception.maxSupportedVersion shouldBe 1
    }

    @Test
    fun `decoding unsupported encryption mode throws UnsupportedSchemaVersionException`() {
        val encoded = codec.encode(emptySnapshot())
        encoded[5] = 1.toByte()

        assertThrows<UnsupportedSchemaVersionException> {
            val _ = codec.decode(encoded)
        }
    }

    @Test
    fun `isEmpty returns true only when library, progress, history, categories, and stores are empty`() {
        val empty = emptySnapshot()
        empty.isEmpty() shouldBe true

        empty.copy(
            categories = listOf(SyncCategory(name = "Favorites")),
        ).isEmpty() shouldBe false

        empty.copy(
            extensionStores = listOf(SyncExtensionStore(indexUrl = "https://example.org", name = "Example")),
        ).isEmpty() shouldBe false

        empty.copy(
            mangas = listOf(SyncManga(sourceId = 1L, url = "/m/1", favorite = true)),
        ).isEmpty() shouldBe false

        empty.copy(
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = false,
                    chapters = listOf(SyncChapter(url = "/c/1", read = true)),
                ),
            ),
        ).isEmpty() shouldBe false

        empty.copy(
            mangas = listOf(
                SyncManga(
                    sourceId = 1L,
                    url = "/m/1",
                    favorite = false,
                    history = listOf(SyncHistory(chapterUrl = "/c/1", readAtEpochMs = 1000L)),
                ),
            ),
        ).isEmpty() shouldBe false
    }

    private fun emptySnapshot() = SyncSnapshot(
        deviceId = "device-empty",
        createdAtEpochMs = 1_700_000_000_000L,
        appVersion = "1.0.0",
        categories = emptyList(),
        mangas = emptyList(),
        sources = emptyMap(),
        extensionStores = emptyList(),
        sharedPreferences = SyncSharedPreferences(),
    )
}
