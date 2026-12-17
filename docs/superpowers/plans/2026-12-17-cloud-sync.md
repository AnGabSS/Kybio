# Cloud Sync (Android + Windows Desktop) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Deliver automatic, cross-device cloud synchronization of reading progress, library, categories, history, tracking links, extension stores, and shared content/language preferences between Kybio Android (`app`) and Kybio Desktop (`desktopApp`) using Google Drive `appDataFolder` and 3-way merge.

**Architecture:** Introduce a shared KMP module `:core:sync` holding the versioned `SyncSnapshot` (`kybio-sync-v1`) codec, pure `ThreeWaySyncMerger`, pluggable `SyncStorage` interface + `GoogleDriveSyncStorage` (OkHttp REST API v3, zero GMS dependency), `GoogleOAuthClient` (OAuth 2.0 + PKCE), and `SyncCoordinator` (mutex, 30s debounce, offline queue, first-sync resolution, safety `.tachibk` backups, and optimistic-locking retries). Wire transactional snapshot export/apply in `:domain`/`:data` (`SyncRepositoryImpl`) without changing the SQLDelight schema, then integrate thin platform auth, token storage, lifecycle triggers, Settings UI, and subtle status badges in `:desktopApp` and `:app`.

**Tech Stack:** Kotlin Multiplatform (`jvmCommon`, `android`, `jvm`), Jetpack Compose + Compose Multiplatform (Material 3), SQLDelight, OkHttp 5, Okio, `kotlinx.serialization` (ProtoBuf + JSON), Metro DI, JUnit 5 + Kotest + `kotlinx-coroutines-test`.

**Spec:** `docs/superpowers/specs/2026-12-17-cloud-sync-design.md`

## Global Constraints

- **No `gradle/` edits:** Use only plugins and library aliases already defined in `gradle/libs.versions.toml` and `gradle/mihon.versions.toml` (`okio`, `okhttp-core`, `kotlinx.serialization`, `metro`, `kotlinx.coroutines`, `kotlinx.datetime`, `bundles.test`, JDK/Android SDK standard crypto).
- **Zero Google Play Services:** Authentication and Drive sync must run over OkHttp + browser OAuth 2.0 PKCE so `foss` Android builds and Windows Desktop share the same client.
- **No SQLDelight schema migrations:** All 3-way merge tracking lives in the local `base.kbs` snapshot file + `SyncPreferences`.
- **Envelope compatibility:** `kybio-sync-v1` header pins magic bytes `KYSY`, `schemaVersion = 1`, `encryptionMode = 0 (NONE)` (reserved for future E2EE), followed by Gzip-compressed ProtoBuf payload.
- **Scope boundary:** Sync library entries (favorites, notes, viewer/chapter flags, excluded scanlators), categories, chapters (`read`, `bookmark`, `lastPageRead`), history (`readAt`, `readDuration`), tracking links, source names (for `StubSource`), extension stores, and shared preferences (`hideHentai`, `hideViolence`, `languagePriority`). Exclude downloads, local CBZs, theme/layout prefs, cookies, and tracker OAuth tokens.
- **Safety:** Always generate a local `.tachibk` safety backup (rotating up to 3 files) before destructive apply (`USE_REMOTE`, cloud rollback, or 3-way merge containing removals). Write `base.kbs` atomically (`base.kbs.tmp` → rename) only after remote upload succeeds.
- **Verification & changelog:** Run `.\gradlew.bat check` before committing; verify on Desktop and Android emulator/device across first sync, ongoing 3-way merge (additions + removals), offline recovery, and version rollback; add a plain-language `CHANGELOG.md` entry.

## Review Focus

- **Concurrent upload conflict:** Two devices edit and sync at the same time — `GoogleDriveSyncStorage.uploadLatest` throws `RemoteConflictException`, and `SyncCoordinator` re-downloads, re-runs 3-way merge, and uploads without losing either device's progress (pinned in Task 6).
- **Removal + concurrent read on the same manga:** Unfavoriting a manga or unmarking chapter 1 on Desktop while Android reads chapter 2 — `ThreeWaySyncMerger` and `SyncRepositoryImpl` persist `favoriteAt = null` / `read = false` on the affected item while preserving chapter 2's progress (pinned in Tasks 2 and 3).
- **Revoked/expired OAuth session (`invalid_grant`) or offline network:** Transitions cleanly to `SyncUiState.Error(SyncError.AuthExpired)` or `SyncError.NetworkUnavailable`, preserves `hasPendingLocalChanges = true`, never blocks UI startup/shutdown, and resumes cleanly upon reconnect/re-auth (pinned in Tasks 4 and 6).
- **Corrupted, truncated, or future-version (`schemaVersion > 1`) remote file:** `SyncSnapshotCodec.decode` throws `CorruptedSnapshotException` or `UnsupportedSchemaVersionException`, and `SyncCoordinator` aborts without mutating the local DB, local `base.kbs`, or remote file (pinned in Tasks 1 and 6).
- **Crash or window close mid-sync:** Local `base.kbs` is written via temp-file atomic rename only after confirmed upload, and Desktop window-close flush enforces a bounded timeout (4s) so the app never hangs on exit (pinned in Tasks 6 and 8).

---

## Phased Overview

- **Etapa 1 — Modelo de Snapshot e Motor de 3-Way Merge (`:core:sync` + `:domain`)**: Tasks 1–2
- **Etapa 2 — Extração e Aplicação Transacional no SQLDelight (`:domain` + `:data`)**: Task 3
- **Etapa 3 — OAuth 2.0 PKCE e Google Drive `appDataFolder` (`:core:sync`)**: Tasks 4–5
- **Etapa 4 — Orquestrador `SyncCoordinator` (Primeiro Sync, Segurança, Debounce, Rollback)**: Task 6
- **Etapa 5 — Integração Kybio Desktop (Windows/JVM em `:desktopApp`)**: Tasks 7–8
- **Etapa 6 — Integração Kybio Android (`:app`) + Verificação End-to-End**: Tasks 9–10

---

## Etapa 1 — Modelo de Snapshot e Motor de 3-Way Merge

### Task 1: Scaffold `:core:sync`, `SyncSnapshot` (`kybio-sync-v1`) codec, and `SyncPreferences`

**Files:**
- Modify: `settings.gradle.kts` (add `include(":core:sync")`)
- Create: `core/sync/build.gradle.kts`
- Create: `domain/src/commonMain/kotlin/mihon/domain/sync/model/SyncSnapshot.kt`
- Create: `domain/src/commonMain/kotlin/mihon/domain/sync/service/SyncPreferences.kt`
- Create: `core/sync/src/commonMain/kotlin/mihon/core/sync/codec/SyncSnapshotCodec.kt`
- Test: `core/sync/src/jvmTest/kotlin/mihon/core/sync/codec/SyncSnapshotCodecTest.kt`

**Interfaces:**
- Consumes: `tachiyomi.core.common.preference.PreferenceStore`, `kotlinx.serialization.protobuf.ProtoBuf`, `okio`
- Produces:
  - `@Serializable data class SyncSnapshot(val deviceId: String, val createdAtEpochMs: Long, val appVersion: String, val categories: List<SyncCategory>, val mangas: List<SyncManga>, val sources: Map<Long, String>, val extensionStores: List<SyncExtensionStore>, val sharedPreferences: SyncSharedPreferences)` (plus nested serializable value types `SyncCategory`, `SyncManga`, `SyncChapter`, `SyncHistory`, `SyncTrack`, `SyncExtensionStore`, `SyncSharedPreferences`)
  - `enum class SyncEncryptionMode(val code: Byte) { NONE(0) }`
  - `class CorruptedSnapshotException(message: String, cause: Throwable? = null) : Exception(message, cause)`
  - `class UnsupportedSchemaVersionException(val foundVersion: Int, val maxSupportedVersion: Int) : Exception(...)`
  - `class SyncSnapshotCodec(private val protoBuf: ProtoBuf = ProtoBuf)`:
    - `fun encode(snapshot: SyncSnapshot): ByteArray`
    - `fun decode(bytes: ByteArray): SyncSnapshot`
  - `class SyncPreferences(private val preferenceStore: PreferenceStore)`:
    - `fun enabled(): Preference<Boolean>` (default `false`)
    - `fun autoSyncEnabled(): Preference<Boolean>` (default `true`)
    - `fun deviceId(): Preference<String>` (lazily generated UUID)
    - `fun connectedEmail(): Preference<String>` (default `""`)
    - `fun lastSyncAt(): Preference<Long>` (default `0L`)
    - `fun lastRemoteRevisionId(): Preference<String>` (default `""`)
    - `fun hasPendingLocalChanges(): Preference<Boolean>` (default `false`)

- [ ] **Step 1: Register `:core:sync` module and write failing codec tests**

Add `include(":core:sync")` in `settings.gradle.kts` and create `core/sync/build.gradle.kts` mirroring `core/backup/build.gradle.kts` (`mihonx.plugins.kotlin.multiplatform`, `mihonx.plugins.spotless`, `kotlin.serialization`, `metro`, `namespace = "mihon.core.sync"`, `commonMain` deps on `projects.core.common`, `projects.core.metro`, `projects.core.backup`, `projects.domain`, `libs.bundles.serialization`, `libs.okio`, `libs.kotlinx.coroutines.core`, `libs.kotlinx.datetime`, `libs.metro.runtime`; `jvmCommonMain` dep on `libs.okhttp.core`; `jvmTest` deps on `projects.data`, `libs.bundles.test`, `libs.kotlinx.coroutines.test`).

Create `core/sync/src/jvmTest/kotlin/mihon/core/sync/codec/SyncSnapshotCodecTest.kt` asserting:
- `round-trip preserves all fields including chapters, history, tracks, extension stores, and shared preferences`
- `encoded bytes start with magic KYSY, schemaVersion 1, and encryptionMode NONE (0)`
- `decoding truncated or corrupted gzip payload throws CorruptedSnapshotException`
- `decoding magic mismatch throws CorruptedSnapshotException`
- `decoding schemaVersion 2 throws UnsupportedSchemaVersionException with foundVersion = 2`

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :core:sync:jvmTest --tests "mihon.core.sync.codec.SyncSnapshotCodecTest"`
Expected: FAIL with unresolved references `SyncSnapshot` and `SyncSnapshotCodec`.

- [ ] **Step 3: Implement `SyncSnapshot`, `SyncSnapshotCodec`, and `SyncPreferences`**

- Implement `domain/src/commonMain/kotlin/mihon/domain/sync/model/SyncSnapshot.kt` (annotated with `@file:OptIn(ExperimentalSerializationApi::class)`) with explicit `@ProtoNumber` annotations on every property so wire compatibility stays stable across future versions. Include helper `fun SyncSnapshot.isEmpty(): Boolean` (true when no favorite mangas, no read chapters/history, no custom categories, and no extension stores).
- Implement `SyncSnapshotCodec.kt` writing a 6-byte header (`'K','Y','S','Y'`, `schemaVersion = 1.toByte()`, `encryptionMode = 0.toByte()`) followed by `okio.Buffer` + `gzip` + `protoBuf.encodeToByteArray(snapshot)`. Validate magic, version (`> 1` → `UnsupportedSchemaVersionException`), encryption mode (`!= 0` → `UnsupportedSchemaVersionException`), and wrap gzip/protobuf failures in `CorruptedSnapshotException`.
- Implement `SyncPreferences.kt` in `domain/src/commonMain/kotlin/mihon/domain/sync/service/SyncPreferences.kt`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\gradlew.bat :core:sync:jvmTest --tests "mihon.core.sync.codec.SyncSnapshotCodecTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add settings.gradle.kts core/sync domain/src/commonMain/kotlin/mihon/domain/sync
git commit -m "Add core:sync module with kybio-sync-v1 snapshot codec and SyncPreferences"
```

---

### Task 2: Implement `ThreeWaySyncMerger` (pure 3-way merge engine)

**Files:**
- Create: `core/sync/src/commonMain/kotlin/mihon/core/sync/merge/ThreeWaySyncMerger.kt`
- Test: `core/sync/src/jvmTest/kotlin/mihon/core/sync/merge/ThreeWaySyncMergerTest.kt`

**Interfaces:**
- Consumes: `SyncSnapshot` and nested models from Task 1
- Produces:
  - `data class MergeOutcome(val merged: SyncSnapshot, val hasLocalDestructiveChanges: Boolean, val needsLocalApply: Boolean, val needsRemoteUpload: Boolean)`
  - `class ThreeWaySyncMerger`:
    - `fun merge(base: SyncSnapshot?, local: SyncSnapshot, remote: SyncSnapshot, mergedDeviceId: String, nowEpochMs: Long, appVersion: String): MergeOutcome`

- [ ] **Step 1: Write failing unit tests covering all merge semantics and Review Focus cases**

Create `core/sync/src/jvmTest/kotlin/mihon/core/sync/merge/ThreeWaySyncMergerTest.kt` with tests asserting:
- `first sync without base performs additive union across library, chapters, history, categories, extension stores`
- `local unfavorite since base removes favorite when remote unchanged and sets needsRemoteUpload = true`
- `remote unfavorite since base removes favorite locally and sets hasLocalDestructiveChanges = true`
- `local chapter unread and page rollback propagate when remote unchanged`
- `remote chapter unread on ch1 while local reads ch2 preserves both changes` (Review Focus #2)
- `concurrent chapter edit picks side with newer history readAt, falling back to OR and max page on tie`
- `local category deletion removes category and its manga assignment when remote unchanged`
- `concurrent manga metadata/category conflict resolves by newer snapshot createdAtEpochMs`
- `extension stores and shared preferences (hideHentai, hideViolence, languagePriority) follow 3-way rules`
- `identical local and remote produces needsLocalApply = false and needsRemoteUpload = false`

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :core:sync:jvmTest --tests "mihon.core.sync.merge.ThreeWaySyncMergerTest"`
Expected: FAIL with unresolved reference `ThreeWaySyncMerger`.

- [ ] **Step 3: Implement `ThreeWaySyncMerger`**

Implement deterministic canonical sorting (by `(sourceId, url)`, `chapterUrl`, `category.name`, `indexUrl`) so semantic equality checks (`needsLocalApply`, `needsRemoteUpload`) ignore collection ordering and snapshot header timestamps (`deviceId`, `createdAtEpochMs`, `appVersion`). Mark `hasLocalDestructiveChanges = true` whenever the merged result unfavorites a locally favorited manga, unmarks a locally read/bookmarked chapter, reduces `lastPageRead`, deletes a local category, or removes a local extension store.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\gradlew.bat :core:sync:jvmTest --tests "mihon.core.sync.merge.ThreeWaySyncMergerTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add core/sync/src/commonMain/kotlin/mihon/core/sync/merge core/sync/src/jvmTest/kotlin/mihon/core/sync/merge
git commit -m "Add ThreeWaySyncMerger for bidirectional library and progress sync"
```

---

## Etapa 2 — Extração e Aplicação Transacional no SQLDelight

### Task 3: Implement `SyncRepository` and transactional `SyncRepositoryImpl`

**Files:**
- Modify: `data/src/commonMain/sqldelight/tachiyomi/data/manga.sq` (only if an update-favorite/flags query is missing; reuse existing queries where possible)
- Modify: `data/src/commonMain/sqldelight/tachiyomi/data/chapter.sq` (ensure direct update of `read`, `bookmark`, `lastPageRead` exists)
- Create: `domain/src/commonMain/kotlin/mihon/domain/sync/repository/SyncRepository.kt`
- Create: `data/src/jvmCommonMain/kotlin/mihon/data/sync/SyncRepositoryImpl.kt`
- Test: `data/src/jvmTest/kotlin/mihon/data/sync/SyncRepositoryImplTest.kt`

**Interfaces:**
- Consumes: `tachiyomi.data.Database`, `MangaRepository`, `ChapterRepository`, `CategoryRepository`, `HistoryRepository`, `TrackRepository`, `ExtensionStoreRepository`, `StubSourceRepository`, `SourceManager`, `PreferenceStore`, `hideHentaiPreference`, `hideViolencePreference`, `languagePriorityPreference`, `mihon.domain.sync.model.SyncSnapshot`
- Produces:
  - `interface SyncRepository`:
    - `suspend fun exportSnapshot(deviceId: String, createdAtEpochMs: Long, appVersion: String): SyncSnapshot`
    - `suspend fun applySnapshot(snapshot: SyncSnapshot)`
  - `@SingleIn(AppScope::class) @ContributesBinding(AppScope::class) class SyncRepositoryImpl(...) : SyncRepository`

- [ ] **Step 1: Write failing database integration tests against an in-memory JVM SQLite driver**

Create `data/src/jvmTest/kotlin/mihon/data/sync/SyncRepositoryImplTest.kt` (reusing the JVM SQLDelight setup from `DatabaseJvmTest.kt`) asserting:
- `exportSnapshot captures favorites, read non-favorites, categories, chapter read/bookmark/lastPageRead, history, tracks, excluded scanlators, extension stores, source names, and shared content/language prefs`
- `applySnapshot inserts new mangas, categories, chapters, history, tracks, and extension stores`
- `applySnapshot persists removals: unfavorites manga (favoriteAt = null), unmarks chapter read/bookmark, rolls back lastPageRead, deletes removed category, updates manga categories and excluded scanlators, removes deleted extension store` (Review Focus #2)
- `applySnapshot updates hideHentai, hideViolence, and languagePriority preferences without touching unrelated app preferences`
- `export -> apply -> export round-trip produces semantically identical snapshots`

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :data:jvmTest --tests "mihon.data.sync.SyncRepositoryImplTest"`
Expected: FAIL with unresolved reference `SyncRepositoryImpl`.

- [ ] **Step 3: Implement `SyncRepository` and `SyncRepositoryImpl`**

Run all DB mutations inside a single `database.transaction { ... }` so partial failures roll back cleanly:
1. Reconcile `category` by `name` (insert missing, update order/flags, delete categories no longer present in `snapshot.categories`).
2. Reconcile `source` stub names (`stubSourceRepository.upsertStubSource` for any `sourceId` not locally installed).
3. Reconcile `extension_store` by `indexUrl` (upsert present, delete absent).
4. Reconcile `manga` by `(sourceId, url)`:
   - For each manga in `snapshot.mangas`: insert if absent or update user fields (`favoriteAt`, `viewerFlags`, `chapterFlags`, `notes`), replace `manga_category` and `excluded_scanlator` sets, upsert/update `chapter` user fields (`userRead`, `userBookmark`, `userLastPageRead`), reconcile `history` (`readAt`, `readDuration`), and reconcile `manga_track`.
   - For any locally favorited manga **absent** from `snapshot.mangas` (or present with `favorite = false`), set `user_favorite_at = NULL` (unfavoriting without deleting cached remote metadata).
5. Apply `sharedPreferences` (`hideHentai`, `hideViolence`, `languagePriority`) via `PreferenceStore`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\gradlew.bat :data:jvmTest --tests "mihon.data.sync.SyncRepositoryImplTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add domain/src/commonMain/kotlin/mihon/domain/sync/repository data/src/jvmCommonMain/kotlin/mihon/data/sync data/src/commonMain/sqldelight data/src/jvmTest/kotlin/mihon/data/sync
git commit -m "Add SyncRepositoryImpl for transactional snapshot export and 3-way apply"
```

---

## Etapa 3 — OAuth 2.0 PKCE e Google Drive (`appDataFolder`)

### Task 4: Define `SyncStorage`, `SyncTokenStore`, and implement `GoogleOAuthClient`

**Files:**
- Create: `core/sync/src/commonMain/kotlin/mihon/core/sync/storage/SyncStorage.kt`
- Create: `core/sync/src/commonMain/kotlin/mihon/core/sync/auth/SyncTokenStore.kt`
- Create: `core/sync/src/jvmCommonMain/kotlin/mihon/core/sync/auth/GoogleOAuthClient.kt`
- Test: `core/sync/src/jvmTest/kotlin/mihon/core/sync/auth/GoogleOAuthClientTest.kt`

**Interfaces:**
- Consumes: `okhttp3.OkHttpClient`, `kotlinx.serialization.json.Json`
- Produces:
  - `data class RemoteSnapshot(val bytes: ByteArray, val revisionId: String, val modifiedAtEpochMs: Long)`
  - `data class RemoteRevision(val revisionId: String, val modifiedAtEpochMs: Long)`
  - `data class RemoteVersionInfo(val versionId: String, val fileName: String, val modifiedAtEpochMs: Long, val sizeBytes: Long)`
  - `class RemoteConflictException(message: String) : Exception(message)`
  - `class AuthExpiredException(message: String) : Exception(message)`
  - `interface SyncStorage`:
    - `suspend fun fetchLatest(): RemoteSnapshot?`
    - `suspend fun uploadLatest(bytes: ByteArray, expectedRevisionId: String?): RemoteRevision`
    - `suspend fun listHistory(): List<RemoteVersionInfo>`
    - `suspend fun downloadVersion(versionId: String): ByteArray`
  - `data class OAuthTokens(val accessToken: String, val refreshToken: String, val expiresAtEpochMs: Long, val accountEmail: String?)`
  - `interface SyncTokenStore`:
    - `suspend fun load(): OAuthTokens?`
    - `suspend fun save(tokens: OAuthTokens)`
    - `suspend fun clear()`
  - `data class GoogleOAuthConfig(val clientId: String, val clientSecret: String? = null, val redirectUri: String)`
  - `data class PkceSession(val state: String, val codeVerifier: String, val authorizeUrl: String)`
  - `class GoogleOAuthClient(private val httpClient: OkHttpClient, private val tokenStore: SyncTokenStore, private val config: GoogleOAuthConfig, private val json: Json, private val clockEpochMs: () -> Long = System::currentTimeMillis)`:
    - `fun createAuthSession(redirectUri: String = config.redirectUri): PkceSession`
    - `suspend fun exchangeCode(code: String, codeVerifier: String, redirectUri: String = config.redirectUri): OAuthTokens`
    - `suspend fun getValidAccessToken(): String`
    - `suspend fun disconnect()`

- [ ] **Step 1: Write failing unit tests for PKCE, token exchange, auto-refresh, and `invalid_grant`**

Create `core/sync/src/jvmTest/kotlin/mihon/core/sync/auth/GoogleOAuthClientTest.kt` using an OkHttp `Interceptor` fake transport asserting:
- `createAuthSession generates RFC 7636 S256 code_challenge, state, and drive.appdata + userinfo.email scopes`
- `exchangeCode stores access token, refresh token, expiry, and fetches email from userinfo endpoint`
- `getValidAccessToken returns cached token when not expiring within 60s`
- `getValidAccessToken refreshes automatically when expired and persists updated token`
- `getValidAccessToken throws AuthExpiredException and clears access token on HTTP 400 invalid_grant` (Review Focus #3)
- `disconnect revokes token best-effort and always clears SyncTokenStore`

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :core:sync:jvmTest --tests "mihon.core.sync.auth.GoogleOAuthClientTest"`
Expected: FAIL with unresolved reference `GoogleOAuthClient`.

- [ ] **Step 3: Implement `SyncStorage`, `SyncTokenStore`, and `GoogleOAuthClient`**

Use `java.security.SecureRandom` + `MessageDigest.getInstance("SHA-256")` + URL-safe Base64 (no padding) for PKCE. Guard token refresh with a `Mutex` so concurrent requests don't double-refresh.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\gradlew.bat :core:sync:jvmTest --tests "mihon.core.sync.auth.GoogleOAuthClientTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add core/sync/src/commonMain/kotlin/mihon/core/sync/storage core/sync/src/commonMain/kotlin/mihon/core/sync/auth core/sync/src/jvmCommonMain/kotlin/mihon/core/sync/auth core/sync/src/jvmTest/kotlin/mihon/core/sync/auth
git commit -m "Add SyncStorage interface, SyncTokenStore, and GoogleOAuthClient with PKCE"
```

---

### Task 5: Implement `GoogleDriveSyncStorage` (`appDataFolder` + optimistic locking + 4-version history)

**Files:**
- Create: `core/sync/src/jvmCommonMain/kotlin/mihon/core/sync/storage/GoogleDriveSyncStorage.kt`
- Test: `core/sync/src/jvmTest/kotlin/mihon/core/sync/storage/GoogleDriveSyncStorageTest.kt`

**Interfaces:**
- Consumes: `SyncStorage`, `GoogleOAuthClient`, `okhttp3.OkHttpClient`, `kotlinx.serialization.json.Json`
- Produces:
  - `class GoogleDriveSyncStorage(private val httpClient: OkHttpClient, private val oauthClient: GoogleOAuthClient, private val json: Json, private val maxHistoryVersions: Int = 4, private val clockEpochMs: () -> Long = System::currentTimeMillis) : SyncStorage`

- [ ] **Step 1: Write failing unit tests with fake Google Drive HTTP responses**

Create `core/sync/src/jvmTest/kotlin/mihon/core/sync/storage/GoogleDriveSyncStorageTest.kt` asserting:
- `fetchLatest returns null when appDataFolder has no kybio-sync-latest.kbs`
- `fetchLatest downloads bytes and returns headRevisionId as revisionId`
- `uploadLatest creates new file in appDataFolder when none exists and expectedRevisionId is null`
- `uploadLatest throws RemoteConflictException when remote headRevisionId differs from expectedRevisionId`
- `uploadLatest archives previous kybio-sync-latest.kbs as kybio-sync-history-<ts>.kbs before overwriting and prunes history beyond maxHistoryVersions = 4`
- `listHistory returns latest plus history entries sorted newest-first`
- `HTTP 401 triggers one token refresh retry and throws AuthExpiredException if still unauthorized`

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :core:sync:jvmTest --tests "mihon.core.sync.storage.GoogleDriveSyncStorageTest"`
Expected: FAIL with unresolved reference `GoogleDriveSyncStorage`.

- [ ] **Step 3: Implement `GoogleDriveSyncStorage`**

Implement Drive REST API v3 calls over OkHttp:
- Query files in `spaces=appDataFolder` with `fields=files(id,name,headRevisionId,modifiedTime,size)`.
- Download media via `GET /drive/v3/files/{fileId}?alt=media`.
- Create file via multipart upload `POST /upload/drive/v3/files?uploadType=multipart` with `parents: ["appDataFolder"]`.
- Update file: verify current `headRevisionId == expectedRevisionId` (throwing `RemoteConflictException` on mismatch), archive current remote snapshot via `POST /drive/v3/files/{fileId}/copy` named `kybio-sync-history-${clockEpochMs()}.kbs`, update media via `PATCH /upload/drive/v3/files/{fileId}?uploadType=media&fields=id,headRevisionId,modifiedTime`, then delete history files beyond `maxHistoryVersions`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\gradlew.bat :core:sync:jvmTest --tests "mihon.core.sync.storage.GoogleDriveSyncStorageTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add core/sync/src/jvmCommonMain/kotlin/mihon/core/sync/storage core/sync/src/jvmTest/kotlin/mihon/core/sync/storage
git commit -m "Implement GoogleDriveSyncStorage with appDataFolder, revision checks, and version history"
```

---

## Etapa 4 — Orquestrador `SyncCoordinator`

### Task 6: Implement `SyncCoordinator` (first sync, safety backup, conflict retry loop, atomic base, debounce, rollback)

**Files:**
- Create: `core/sync/src/jvmCommonMain/kotlin/mihon/core/sync/SyncCoordinator.kt`
- Create: `core/sync/src/jvmCommonMain/kotlin/mihon/core/sync/LocalBaseSnapshotStore.kt`
- Create: `core/sync/src/jvmCommonMain/kotlin/mihon/core/sync/SafetyBackupHook.kt`
- Test: `core/sync/src/jvmTest/kotlin/mihon/core/sync/SyncCoordinatorTest.kt`

**Interfaces:**
- Consumes: `SyncRepository`, `SyncSnapshotCodec`, `ThreeWaySyncMerger`, `SyncStorage`, `SyncPreferences`, `BackupCreator` (via `SafetyBackupHook`)
- Produces:
  - `enum class FirstSyncResolution { MERGE, USE_REMOTE, USE_LOCAL }`
  - `enum class SyncError { AUTH_EXPIRED, NETWORK_UNAVAILABLE, CORRUPTED_REMOTE, UNSUPPORTED_SCHEMA, UNKNOWN }`
  - `data class SnapshotSummary(val favoriteCount: Int, val readChapterCount: Int, val categoryCount: Int, val updatedAtEpochMs: Long)`
  - `sealed interface SyncUiState`:
    - `data object Disconnected : SyncUiState`
    - `data class Idle(val lastSyncAtEpochMs: Long, val hasPendingChanges: Boolean) : SyncUiState`
    - `data object Syncing : SyncUiState`
    - `data class NeedsFirstSyncChoice(val local: SnapshotSummary, val remote: SnapshotSummary) : SyncUiState`
    - `data class Error(val error: SyncError, val message: String, val hasPendingChanges: Boolean) : SyncUiState`
  - `fun interface SafetyBackupHook { suspend fun createSafetyBackup() }`
  - `class LocalBaseSnapshotStore(private val baseFile: File)` (atomic write via `.tmp` + `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` fallback to `REPLACE_EXISTING`)
  - `class SyncCoordinator(...)`:
    - `val state: StateFlow<SyncUiState>`
    - `suspend fun syncNow(trigger: SyncTrigger = SyncTrigger.MANUAL): Result<Unit>`
    - `suspend fun resolveFirstSync(resolution: FirstSyncResolution): Result<Unit>`
    - `fun markLocalDirty()` (sets `hasPendingLocalChanges = true` and schedules 30s debounced `syncNow(DEBOUNCED_EDIT)`)
    - `suspend fun flushOnExit(timeoutMs: Long = 4_000L)`
    - `suspend fun listCloudVersions(): Result<List<RemoteVersionInfo>>`
    - `suspend fun restoreCloudVersion(versionId: String): Result<Unit>`
    - `suspend fun forcePush(): Result<Unit>`
    - `suspend fun forcePull(): Result<Unit>`

- [ ] **Step 1: Write failing coordinator tests covering every flow and all remaining Review Focus items**

Create `core/sync/src/jvmTest/kotlin/mihon/core/sync/SyncCoordinatorTest.kt` using in-memory fakes for `SyncRepository`, `SyncStorage`, `SafetyBackupHook`, and temp dir for `LocalBaseSnapshotStore`, asserting:
- `first sync with empty local and non-empty remote applies remote directly and writes base.kbs`
- `first sync with non-empty local and empty remote uploads local directly and writes base.kbs`
- `first sync with both non-empty emits NeedsFirstSyncChoice without mutating local or remote`
- `resolveFirstSync(USE_REMOTE) triggers SafetyBackupHook before applying remote and saves base.kbs`
- `resolveFirstSync(MERGE) merges both, uploads, applies, and saves base.kbs`
- `upload RemoteConflictException retries up to 3 times by re-downloading and re-merging without losing either side's progress` (Review Focus #1)
- `AuthExpiredException transitions to Error(AUTH_EXPIRED) and keeps hasPendingLocalChanges = true` (Review Focus #3)
- `CorruptedSnapshotException and UnsupportedSchemaVersionException transition to Error without mutating DB, base.kbs, or remote` (Review Focus #4)
- `failed upload never updates local base.kbs` (Review Focus #5)
- `destructive 3-way merge invokes SafetyBackupHook before applySnapshot`
- `markLocalDirty debounces multiple rapid edits into a single sync after 30s`
- `restoreCloudVersion creates safety backup, applies downloaded snapshot, uploads as new latest, and updates base.kbs`

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :core:sync:jvmTest --tests "mihon.core.sync.SyncCoordinatorTest"`
Expected: FAIL with unresolved reference `SyncCoordinator`.

- [ ] **Step 3: Implement `LocalBaseSnapshotStore`, `SafetyBackupHook`, and `SyncCoordinator`**

Keep concurrency strictly inside a `Mutex`; cancel pending debounce job whenever an explicit or lifecycle sync runs; persist `lastSyncAt`, `lastRemoteRevisionId`, and `hasPendingLocalChanges = false` only after a successful cycle. Provide a reusable helper `BackupCreatorSafetyHook(backupCreator, backupDir, maxBackups = 3)` generating `.tachibk` files before destructive applies.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\gradlew.bat :core:sync:jvmTest --tests "mihon.core.sync.SyncCoordinatorTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add core/sync/src/jvmCommonMain/kotlin/mihon/core/sync core/sync/src/jvmTest/kotlin/mihon/core/sync
git commit -m "Add SyncCoordinator with 3-way retry loop, first-sync choice, safety backups, and debounce"
```

---

## Etapa 5 — Integração Kybio Desktop (Windows / JVM)

### Task 7: Wire Desktop OAuth loopback, secure token store, and `DesktopAppContainer`

**Files:**
- Modify: `desktopApp/build.gradle.kts` (add `implementation(projects.core.sync)` + generate/inject OAuth config resource from `local.properties`/env without touching `gradle/`)
- Modify: `desktopApp/src/main/kotlin/mihon/desktop/DesktopPaths.kt` (add `syncDir`, `syncBaseFile`, `syncTokensFile`, `syncSafetyBackupsDir`)
- Create: `desktopApp/src/main/kotlin/mihon/desktop/sync/DesktopSyncTokenStore.kt`
- Create: `desktopApp/src/main/kotlin/mihon/desktop/sync/DesktopGoogleAuthProvider.kt`
- Modify: `desktopApp/src/main/kotlin/mihon/desktop/DesktopAppContainer.kt` (wire `syncPreferences`, `syncRepository`, `googleOAuthClient`, `googleDriveSyncStorage`, `syncCoordinator`, `desktopGoogleAuthProvider`)
- Test: `desktopApp/src/test/kotlin/mihon/desktop/sync/DesktopGoogleAuthProviderTest.kt`
- Test: `desktopApp/src/test/kotlin/mihon/desktop/sync/DesktopSyncTokenStoreTest.kt`

**Interfaces:**
- Consumes: `GoogleOAuthClient`, `GoogleDriveSyncStorage`, `SyncCoordinator`, `SyncRepositoryImpl`, `SyncPreferences`, `DesktopPaths`
- Produces:
  - `class DesktopSyncTokenStore(private val tokenFile: File, private val json: Json) : SyncTokenStore` (writes atomically and restricts NTFS ACL via `AclFileAttributeView` on Windows or `0600` on POSIX)
  - `class DesktopGoogleAuthProvider(private val oauthClient: GoogleOAuthClient, private val openBrowser: (URI) -> Unit)`:
    - `suspend fun signIn(timeoutMs: Long = 180_000L): Result<OAuthTokens>` (starts `com.sun.net.httpserver.HttpServer` on `127.0.0.1:0`, validates `state`, serves a clean Portuguese HTML confirmation page, shuts down server cleanly in `finally`)
  - `DesktopAppContainer.syncCoordinator: SyncCoordinator`
  - `DesktopAppContainer.desktopGoogleAuthProvider: DesktopGoogleAuthProvider`
  - `DesktopAppContainer.isCloudSyncConfigured: Boolean`

- [ ] **Step 1: Write failing unit tests for token store and loopback OAuth flow**

Create `DesktopSyncTokenStoreTest.kt` (save/load/clear round-trip, atomic overwrite, missing file returns null) and `DesktopGoogleAuthProviderTest.kt` (starts loopback server on port 0, simulates browser hitting `/callback?code=abc&state=<state>`, verifies `state` mismatch is rejected, verifies server closes after completion/cancellation).

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :desktopApp:test --tests "mihon.desktop.sync.*"`
Expected: FAIL with unresolved references `DesktopSyncTokenStore` and `DesktopGoogleAuthProvider`.

- [ ] **Step 3: Implement Desktop auth, token store, paths, build injection, and container wiring**

In `desktopApp/build.gradle.kts`, read optional `KYBIO_GOOGLE_DESKTOP_CLIENT_ID` / `KYBIO_GOOGLE_DESKTOP_CLIENT_SECRET` from `local.properties` or environment variables into a generated `kybio-sync-oauth.properties` resource (defaulting to empty strings so public local builds compile cleanly without credentials and show a clear setup note in Settings when unconfigured). Wire `SyncRepositoryImpl`, `SyncPreferences`, `GoogleOAuthClient`, `GoogleDriveSyncStorage`, `BackupCreatorSafetyHook`, and `SyncCoordinator` inside `DesktopAppContainer`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\gradlew.bat :desktopApp:test --tests "mihon.desktop.sync.*" :desktopApp:test --tests "mihon.desktop.DesktopAppContainerTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add desktopApp/build.gradle.kts desktopApp/src/main/kotlin/mihon/desktop/DesktopPaths.kt desktopApp/src/main/kotlin/mihon/desktop/DesktopAppContainer.kt desktopApp/src/main/kotlin/mihon/desktop/sync desktopApp/src/test/kotlin/mihon/desktop/sync
git commit -m "Wire Google Drive OAuth loopback and SyncCoordinator into Kybio Desktop"
```

---

### Task 8: Desktop lifecycle triggers, Settings card, first-sync/history dialogs, and `TopNavBar` badge

**Files:**
- Modify: `desktopApp/src/main/kotlin/mihon/desktop/Main.kt` (call `runBlocking { container.syncCoordinator.flushOnExit(timeoutMs = 4_000L) }` before `container.close()`)
- Modify: `desktopApp/src/main/kotlin/mihon/desktop/ui/KybioDesktopApp.kt` (trigger `syncNow(APP_START)` on launch, pass `SyncUiState` to `TopNavBar` with click navigating to `MainTab.Settings`, observe `NeedsFirstSyncChoice` dialog)
- Modify: `desktopApp/src/main/kotlin/mihon/desktop/ui/reader/ReaderScreen.kt` (call `container.syncCoordinator.markLocalDirty()` on progress save and `syncNow(READER_EXIT)` in `DisposableEffect` on exit)
- Modify: `desktopApp/src/main/kotlin/mihon/desktop/ui/manga/MangaDetailScreen.kt` (call `markLocalDirty()` on favorite/category/chapter mark changes)
- Create: `desktopApp/src/main/kotlin/mihon/desktop/ui/settings/CloudSyncSettingsCard.kt`
- Modify: `desktopApp/src/main/kotlin/mihon/desktop/ui/settings/SettingsScreen.kt` (render `CloudSyncSettingsCard` above manual `.tachibk` backup card)
- Modify: `desktopApp/src/main/kotlin/mihon/desktop/ui/TopNavBar.kt` (render subtle status indicator only during `Syncing` or `Error`)
- Test: `desktopApp/src/test/kotlin/mihon/desktop/ui/settings/CloudSyncBadgeVisibilityTest.kt`

**Interfaces:**
- Consumes: `DesktopAppContainer.syncCoordinator`, `DesktopAppContainer.desktopGoogleAuthProvider`, `SyncUiState`
- Produces:
  - `enum class SyncBadgeMode { HIDDEN, SYNCING, ERROR }`
  - `fun syncBadgeModeFor(state: SyncUiState): SyncBadgeMode`
  - `@Composable fun CloudSyncSettingsCard(container: DesktopAppContainer, onShowMessage: (String) -> Unit)`
  - `@Composable fun FirstSyncChoiceDialog(local: SnapshotSummary, remote: SnapshotSummary, onChoose: (FirstSyncResolution) -> Unit, onDismiss: () -> Unit)`

- [ ] **Step 1: Write failing unit tests for badge visibility rules and exit flush timeout**

Create `CloudSyncBadgeVisibilityTest.kt` asserting:
- `Disconnected` and `Idle` return `SyncBadgeMode.HIDDEN`
- `Syncing` returns `SyncBadgeMode.SYNCING`
- `Error` and `NeedsFirstSyncChoice` return `SyncBadgeMode.ERROR`
- `flushOnExit` returns within bounded timeout even when storage hangs (Review Focus #5)

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :desktopApp:test --tests "mihon.desktop.ui.settings.CloudSyncBadgeVisibilityTest"`
Expected: FAIL with unresolved reference `syncBadgeModeFor`.

- [ ] **Step 3: Implement Desktop UI and lifecycle triggers**

- Implement `CloudSyncSettingsCard.kt`:
  - Disconnected state: "Conectar com Google Drive" button (or clear message if OAuth credentials are not bundled in local dev build).
  - Connected state: account email, last sync timestamp, auto-sync switch, "Sincronizar agora" button, "Desconectar" button, "Restaurar versão anterior" dialog (listing up to 5 cloud versions with date/size), and expandable "Avançado" row with "Forçar envio para nuvem" and "Forçar download da nuvem" (both guarded by confirmation dialog).
- Wire `FirstSyncChoiceDialog` showing manga/chapter/category counts for Local vs Nuvem, with "Mesclar os dois (Recomendado)" primary button, plus "Usar o da nuvem" and "Enviar deste aparelho".
- Wire `TopNavBar.kt` compact pill/icon visible only when `syncBadgeModeFor(state) != HIDDEN`; clicking navigates to Settings.
- Wire startup pull, reader exit push, library edit `markLocalDirty()`, and bounded `flushOnExit(4_000L)` in `Main.kt`.

- [ ] **Step 4: Run tests and compile Desktop**

Run: `.\gradlew.bat :desktopApp:test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add desktopApp/src
git commit -m "Add Google Drive cloud sync UI, status badge, and lifecycle triggers on Desktop"
```

---

## Etapa 6 — Integração Kybio Android (`:app`) e Verificação Final

### Task 9: Wire Android OAuth Custom Tabs / deep link, `AndroidKeyStore` token store, and Metro DI

**Files:**
- Modify: `app/build.gradle.kts` (add `implementation(projects.core.sync)` and inject `BuildConfig.GOOGLE_SYNC_ANDROID_CLIENT_ID` from `local.properties`/env + `manifestPlaceholders["googleSyncRedirectScheme"]`)
- Modify: `app/src/main/AndroidManifest.xml` (register `GoogleSyncOAuthCallbackActivity` with `intent-filter` for `googleSyncRedirectScheme`)
- Create: `app/src/main/java/eu/kanade/tachiyomi/data/sync/AndroidSyncTokenStore.kt`
- Create: `app/src/main/java/eu/kanade/tachiyomi/data/sync/AndroidGoogleAuthProvider.kt`
- Create: `app/src/main/java/eu/kanade/tachiyomi/ui/setting/sync/GoogleSyncOAuthCallbackActivity.kt`
- Modify: `app/src/main/java/mihon/app/di/AppBindings.kt` and `app/src/main/java/mihon/app/di/AppGraph.kt` (bind `SyncPreferences`, `SyncTokenStore`, `GoogleOAuthClient`, `SyncStorage`, `SafetyBackupHook`, `SyncCoordinator`, `AndroidGoogleAuthProvider`)
- Test: `app/src/test/java/eu/kanade/tachiyomi/data/sync/AndroidGoogleAuthCallbackParserTest.kt`

**Interfaces:**
- Consumes: `GoogleOAuthClient`, `GoogleDriveSyncStorage`, `SyncCoordinator`, `SyncRepositoryImpl`, `BackupCreator.Factory`
- Produces:
  - `class AndroidSyncTokenStore(context: Context, json: Json) : SyncTokenStore` (AES/GCM/NoPadding key in `AndroidKeyStore`, encrypted payload stored in `File(context.noBackupFilesDir, "kybio_sync_tokens.enc")`)
  - `class AndroidGoogleAuthProvider(private val oauthClient: GoogleOAuthClient)`:
    - `fun buildSignInIntent(context: Context): Intent` (persists pending `PkceSession` in memory/state, launches browser/Custom Tab)
    - `suspend fun handleCallbackUri(uri: Uri): Result<OAuthTokens>`
  - `AppGraph.syncCoordinator: SyncCoordinator`
  - `AppGraph.androidGoogleAuthProvider: AndroidGoogleAuthProvider`

- [ ] **Step 1: Write failing unit tests for Android OAuth callback URI parsing and state verification**

Create `app/src/test/java/eu/kanade/tachiyomi/data/sync/AndroidGoogleAuthCallbackParserTest.kt` asserting:
- valid callback URI (`<scheme>:/oauth2redirect?code=xyz&state=abc`) extracts code and matches active PKCE state
- mismatched `state` or `error=access_denied` returns failure without calling token exchange

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "eu.kanade.tachiyomi.data.sync.AndroidGoogleAuthCallbackParserTest"`
Expected: FAIL with unresolved reference `AndroidGoogleAuthProvider`.

- [ ] **Step 3: Implement Android auth provider, Keystore token store, callback activity, manifest, and Metro DI bindings**

Mirror `BaseOAuthLoginActivity` pattern for `GoogleSyncOAuthCallbackActivity` so after exchanging the code it returns cleanly to the app and triggers initial `syncCoordinator.syncNow(SyncTrigger.SIGN_IN)`. Use `BackupCreator.Factory.create(isAutoBackup = false)` for `SafetyBackupHook`, writing to `File(context.noBackupFilesDir, "sync_safety_backups")`.

- [ ] **Step 4: Run unit tests and compile Android debug**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "eu.kanade.tachiyomi.data.sync.AndroidGoogleAuthCallbackParserTest" :app:compileDebugKotlin`
Expected: PASS and BUILD SUCCESSFUL.

- [ ] **Step 5: Commit**

```bash
git add app/build.gradle.kts app/src/main/AndroidManifest.xml app/src/main/java/eu/kanade/tachiyomi/data/sync app/src/main/java/eu/kanade/tachiyomi/ui/setting/sync app/src/main/java/mihon/app/di app/src/test/java/eu/kanade/tachiyomi/data/sync
git commit -m "Wire Google Drive OAuth PKCE, Keystore token store, and SyncCoordinator on Android"
```

---

### Task 10: Android lifecycle/network triggers, Settings UI, subtle badge, i18n, `CHANGELOG.md`, and full verification

**Files:**
- Create: `app/src/main/java/eu/kanade/tachiyomi/data/sync/AndroidSyncLifecycleObserver.kt`
- Modify: `app/src/main/java/eu/kanade/tachiyomi/App.kt` (register `AndroidSyncLifecycleObserver` on `ProcessLifecycleOwner` + `ConnectivityManager.NetworkCallback` to drain `hasPendingLocalChanges` on reconnect)
- Modify: `app/src/main/java/eu/kanade/tachiyomi/ui/reader/ReaderActivity.kt` (trigger `markLocalDirty()` on progress save and `syncNow(READER_EXIT)` when closing reader)
- Modify: `app/src/main/java/eu/kanade/tachiyomi/ui/manga/MangaScreenModel.kt` (trigger `markLocalDirty()` on favorite/category/chapter mark actions)
- Create: `app/src/main/java/eu/kanade/presentation/more/settings/screen/data/CloudSyncDialogs.kt`
- Modify: `app/src/main/java/eu/kanade/presentation/more/settings/screen/SettingsDataScreen.kt` (add **Cloud Sync (Google Drive)** `PreferenceGroup` with connect/disconnect, account email, last sync, auto-sync switch, Sync now, Restore cloud version, Force push/pull, and FirstSync dialog)
- Modify: `app/src/main/java/eu/kanade/tachiyomi/ui/main/MainActivity.kt` (or main chrome scaffold: show subtle status chip/indicator only on `Syncing` / `Error` / `NeedsFirstSyncChoice`, tapping navigates to `SettingsDataScreen`)
- Modify: `i18n/src/commonMain/moko-resources/base/strings.xml` and `i18n/src/commonMain/moko-resources/pt-rBR/strings.xml` (add sync labels/messages)
- Modify: `CHANGELOG.md` (add plain-language user-facing entry)
- Test: `app/src/test/java/eu/kanade/tachiyomi/data/sync/AndroidSyncLifecycleObserverTest.kt`

**Interfaces:**
- Consumes: `AppGraph.syncCoordinator`, `AppGraph.androidGoogleAuthProvider`, `SyncUiState`
- Produces:
  - `class AndroidSyncLifecycleObserver(private val syncCoordinator: SyncCoordinator, private val scope: CoroutineScope) : DefaultLifecycleObserver` (runs `syncNow(APP_START)` on `onStart`, `syncNow(APP_BACKGROUND)` on `onStop` when dirty, and `onNetworkAvailable()` when connectivity returns with `hasPendingLocalChanges`)

- [ ] **Step 1: Write failing unit tests for Android lifecycle and reconnect triggers**

Create `AndroidSyncLifecycleObserverTest.kt` asserting:
- `onStart triggers syncNow(APP_START)`
- `onStop triggers syncNow(APP_BACKGROUND) only when pending changes exist`
- `onNetworkAvailable triggers syncNow(NETWORK_RECONNECT) only when hasPendingLocalChanges is true`

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "eu.kanade.tachiyomi.data.sync.AndroidSyncLifecycleObserverTest"`
Expected: FAIL with unresolved reference `AndroidSyncLifecycleObserver`.

- [ ] **Step 3: Implement lifecycle observer, Settings UI, subtle badge, i18n strings, and `CHANGELOG.md`**

- Add i18n strings in `base` (English) and `pt-rBR` (Portuguese) for cloud sync titles, dialogs, errors, and actions.
- Wire `SettingsDataScreen.kt` preference group + `CloudSyncDialogs.kt` (first-sync choice dialog, cloud version history picker, force push/pull confirmation dialogs).
- Wire subtle status badge in main Android navigation chrome visible only during `Syncing`, `Error`, or `NeedsFirstSyncChoice`.
- Add a plain-language `CHANGELOG.md` entry explaining that users can now connect Google Drive to automatically keep their library and reading progress synchronized between Kybio on Android and Windows.

- [ ] **Step 4: Run full project verification**

Run: `.\gradlew.bat check`
Expected: BUILD SUCCESSFUL across all modules (`:core:sync`, `:domain`, `:data`, `:desktopApp`, `:app`, spotless/ktlint, and all unit tests).

- [ ] **Step 5: Manual end-to-end device & Desktop verification**

With a Google Cloud OAuth test project configured in `local.properties`:
1. Launch Kybio Desktop (`.\gradlew.bat :desktopApp:run`) and Kybio Android on an emulator/device.
2. Connect the same Google test account on both; verify first-sync dialog when both have data and direct sync when one is empty.
3. Read chapters on Android → verify Desktop picks up exact chapter + `lastPageRead` + history on open.
4. Unfavorite a manga and unmark a chapter on Desktop while reading another chapter on Android → verify 3-way merge propagates the removal without losing the Android read progress.
5. Disconnect network, read a chapter, reconnect → verify automatic flush on reconnect.
6. Revoke token / test expired session → verify subtle error badge appears without blocking UI.
7. Restore a previous cloud version from Settings → verify local `.tachibk` safety backup is created and state rolls back cleanly.

- [ ] **Step 6: Commit**

```bash
git add app i18n CHANGELOG.md
git commit -m "Add Google Drive cloud sync UI, lifecycle triggers, and status badge on Android"
```
