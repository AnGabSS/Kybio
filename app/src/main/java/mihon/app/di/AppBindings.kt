package mihon.app.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.Qualifier
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.sync.AndroidGoogleAuthCallbackParser
import eu.kanade.tachiyomi.data.sync.AndroidGoogleAuthProvider
import eu.kanade.tachiyomi.data.sync.AndroidSyncTokenStore
import eu.kanade.tachiyomi.data.sync.FilePendingPkceSessionStore
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import mihon.core.metro.IsDebugBuild
import mihon.core.sync.BackupCreatorSafetyHook
import mihon.core.sync.LocalBaseSnapshotStore
import mihon.core.sync.SafetyBackupHook
import mihon.core.sync.SyncCoordinator
import mihon.core.sync.auth.GoogleOAuthClient
import mihon.core.sync.auth.GoogleOAuthConfig
import mihon.core.sync.auth.SyncTokenStore
import mihon.core.sync.codec.SyncSnapshotCodec
import mihon.core.sync.merge.ThreeWaySyncMerger
import mihon.core.sync.storage.GoogleDriveSyncStorage
import mihon.core.sync.storage.SyncStorage
import mihon.domain.sync.model.isEmpty
import mihon.domain.sync.repository.SyncRepository
import mihon.domain.sync.service.SyncPreferences
import mihon.telemetry.TelemetryConfig
import nl.adaptivity.xmlutil.XmlDeclMode
import nl.adaptivity.xmlutil.core.XmlVersion
import nl.adaptivity.xmlutil.serialization.XML
import tachiyomi.core.common.util.system.logcat
import java.io.File

@Qualifier
@Target(
    AnnotationTarget.VALUE_PARAMETER,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.PROPERTY_GETTER,
)
@Retention(AnnotationRetention.RUNTIME)
annotation class IsCloudSyncConfigured

@BindingContainer
object AppBindings {

    @Provides
    @SingleIn(AppScope::class)
    @AppCoroutineScope
    fun providesAppCoroutineScope(@IsDebugBuild isDebugBuild: Boolean): CoroutineScope {
        // Work here outlives the screen that started it, so a failure would crash the app on whatever screen is open
        // by then. Debug builds still crash so the bug gets noticed.
        val handler = CoroutineExceptionHandler { _, throwable ->
            if (isDebugBuild) {
                val thread = Thread.currentThread()
                thread.uncaughtExceptionHandler?.uncaughtException(thread, throwable)
            } else {
                logcat(LogPriority.ERROR, throwable) { "Uncaught exception in the app scope" }
                TelemetryConfig.recordException(throwable)
            }
        }
        return CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesJson(): Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesXML(): XML = XML.v1 {
        policy {
            ignoreUnknownChildren()
            autoPolymorphic = true
        }
        xmlDeclMode = XmlDeclMode.Charset
        xmlVersion = XmlVersion.XML10
        setIndent(2)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesProtoBuf(): ProtoBuf = ProtoBuf

    @Provides
    @SingleIn(AppScope::class)
    @IsCloudSyncConfigured
    fun providesIsCloudSyncConfigured(): Boolean =
        AndroidGoogleAuthCallbackParser.redirectSchemeForClientId(BuildConfig.GOOGLE_SYNC_ANDROID_CLIENT_ID) !=
            AndroidGoogleAuthCallbackParser.FALLBACK_REDIRECT_SCHEME

    @Provides
    @SingleIn(AppScope::class)
    fun providesSyncTokenStore(
        context: Context,
        json: Json,
    ): SyncTokenStore = AndroidSyncTokenStore(
        context = context,
        json = json,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun providesGoogleOAuthClient(
        networkHelper: NetworkHelper,
        tokenStore: SyncTokenStore,
        json: Json,
    ): GoogleOAuthClient {
        val clientId = BuildConfig.GOOGLE_SYNC_ANDROID_CLIENT_ID.trim()
        return GoogleOAuthClient(
            httpClient = networkHelper.client,
            tokenStore = tokenStore,
            config = GoogleOAuthConfig(
                clientId = clientId,
                redirectUri = AndroidGoogleAuthCallbackParser.redirectUriForClientId(clientId),
            ),
            json = json,
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesAndroidGoogleAuthProvider(
        context: Context,
        oauthClient: GoogleOAuthClient,
        json: Json,
        @IsCloudSyncConfigured isConfigured: Boolean,
    ): AndroidGoogleAuthProvider = AndroidGoogleAuthProvider(
        oauthClient = oauthClient,
        isConfigured = isConfigured,
        pendingSessionStore = FilePendingPkceSessionStore(
            sessionFile = File(context.noBackupFilesDir, "kybio_sync_pkce.json"),
            json = json,
        ),
    )

    @Provides
    @SingleIn(AppScope::class)
    fun providesSyncStorage(
        networkHelper: NetworkHelper,
        oauthClient: GoogleOAuthClient,
        json: Json,
    ): SyncStorage = GoogleDriveSyncStorage(
        httpClient = networkHelper.client,
        oauthClient = oauthClient,
        json = json,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun providesSafetyBackupHook(
        context: Context,
        backupCreatorFactory: BackupCreator.Factory,
        syncRepository: SyncRepository,
    ): SafetyBackupHook = BackupCreatorSafetyHook(
        backupCreatorProvider = { backupCreatorFactory.create(isAutoBackup = false) },
        backupDir = File(context.noBackupFilesDir, "sync_safety_backups"),
        applicationId = BuildConfig.APPLICATION_ID,
        shouldCreateBackup = {
            !syncRepository.exportSnapshot(
                deviceId = "",
                createdAtEpochMs = 0L,
                appVersion = "",
            ).isEmpty()
        },
    )

    @Provides
    @SingleIn(AppScope::class)
    fun providesSyncCoordinator(
        @AppCoroutineScope appScope: CoroutineScope,
        context: Context,
        syncRepository: SyncRepository,
        protoBuf: ProtoBuf,
        storage: SyncStorage,
        syncPreferences: SyncPreferences,
        safetyBackupHook: SafetyBackupHook,
    ): SyncCoordinator = SyncCoordinator(
        scope = appScope,
        syncRepository = syncRepository,
        codec = SyncSnapshotCodec(protoBuf = protoBuf),
        merger = ThreeWaySyncMerger(),
        storage = storage,
        baseStore = LocalBaseSnapshotStore(File(context.noBackupFilesDir, "kybio_sync_base.kbs")),
        syncPreferences = syncPreferences,
        safetyBackupHook = safetyBackupHook,
        appVersion = BuildConfig.VERSION_NAME,
    )
}
