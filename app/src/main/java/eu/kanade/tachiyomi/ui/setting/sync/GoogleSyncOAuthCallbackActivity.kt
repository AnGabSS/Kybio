package eu.kanade.tachiyomi.ui.setting.sync

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dev.zacsweers.metro.HasMemberInjections
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.sync.AndroidGoogleAuthProvider
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.app.di.appGraph
import mihon.core.metro.AppCoroutineScope
import mihon.core.sync.SyncCoordinator
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.screens.LoadingScreen
import java.util.concurrent.atomic.AtomicReference

@HasMemberInjections
class GoogleSyncOAuthCallbackActivity : BaseActivity() {

    @Inject
    lateinit var authProvider: AndroidGoogleAuthProvider

    @Inject
    lateinit var syncCoordinator: SyncCoordinator

    @Inject
    @AppCoroutineScope
    lateinit var appScope: CoroutineScope

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appGraph.inject(this)

        setComposeContent {
            LoadingScreen()
        }

        val activeJob = if (savedInstanceState == null) {
            val data = intent?.data
            if (data == null) {
                returnToSettings()
                return
            }
            launchCallbackExchange(data)
        } else {
            inFlightJob.get()
        }

        val _ = lifecycleScope.launch {
            activeJob?.join()
            returnToSettings()
        }
    }

    private fun launchCallbackExchange(data: Uri): Job {
        val appContext = applicationContext
        // Run code exchange and initial connect on the app scope so rotation or finishing the activity cannot cancel it.
        val job = appScope.launch {
            val result = authProvider.handleCallbackUri(data)
            result.fold(
                onSuccess = { tokens ->
                    syncCoordinator.onConnected(tokens.accountEmail)
                    val email = tokens.accountEmail?.takeIf { it.isNotBlank() }
                    val message = if (email != null) {
                        appContext.stringResource(MR.strings.sync_connected_account, email)
                    } else {
                        appContext.stringResource(MR.strings.sync_connected)
                    }
                    withContext(Dispatchers.Main) {
                        appContext.toast(message, Toast.LENGTH_LONG)
                    }
                },
                onFailure = { error ->
                    logcat(LogPriority.WARN, error) { "Google Drive OAuth callback failed" }
                    val detail = error.message?.takeIf { it.isNotBlank() }
                        ?: appContext.stringResource(MR.strings.sync_auth_failed_generic)
                    val message = appContext.stringResource(MR.strings.sync_sign_in_failed, detail)
                    withContext(Dispatchers.Main) {
                        appContext.toast(message, Toast.LENGTH_LONG)
                    }
                },
            )
        }
        inFlightJob.set(job)
        val _ = job.invokeOnCompletion {
            val _ = inFlightJob.compareAndSet(job, null)
        }
        return job
    }

    private fun returnToSettings() {
        val shouldRelaunchMain = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        finish()

        if (shouldRelaunchMain) {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }
    }

    companion object {
        private val inFlightJob = AtomicReference<Job?>(null)
    }
}
