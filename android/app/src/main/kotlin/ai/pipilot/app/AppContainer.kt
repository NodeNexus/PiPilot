package ai.pipilot.app

import ai.pipilot.app.notifications.AlertNotifier
import ai.pipilot.app.notifications.AlertSyncWorker
import ai.pipilot.app.security.BiometricApprovalSigner
import ai.pipilot.data.local.CacheDatabase
import ai.pipilot.data.local.EncryptedTokenStore
import ai.pipilot.data.realtime.WsRealtimeClient
import ai.pipilot.data.remote.ApiProvider
import ai.pipilot.data.remote.LanEndpoint
import ai.pipilot.data.remote.LanRouter
import ai.pipilot.data.remote.SessionManager
import ai.pipilot.data.repo.RemoteRepositories
import android.app.Application
import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Manual dependency graph (no DI framework): one instance per process. */
class AppContainer(context: Context) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Chooses Tailscale or direct local-network access per request; the lambda reads the session once it exists.
    private val lanRouter: LanRouter = LanRouter({ sessions.session.value?.let { LanEndpoint(it.baseUrl, it.lanUrls, it.lanPin) } })
    private val bareClient = lanRouter.install(ApiProvider.defaultClient().newBuilder()).build()
    val sessions: SessionManager = SessionManager(EncryptedTokenStore(context), bareClient)
    val apiProvider = ApiProvider(sessions, bareClient)
    val realtime = WsRealtimeClient(sessions, apiProvider.client)
    val cache = CacheDatabase.create(context)
    val signer = BiometricApprovalSigner()
    val repos = RemoteRepositories(sessions, apiProvider, realtime, cache.dao(), bareClient, signer, lanRouter)
    val notifier = AlertNotifier(context, repos, cache.dao())
    val updater = ai.pipilot.app.update.AppUpdater(context, repos, appScope)

    private val _ready = MutableStateFlow(false)
    /** True once the stored session (if any) has been loaded from encrypted storage. */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    init {
        appScope.launch { sessions.load(); _ready.value = true }
    }
}

class PiPilotApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.notifier.createChannels()
        container.updater.createChannel()
        // Realtime runs only while the app is visible; background alerts come from WorkManager.
        var foreground = false
        var liveAlerts: Job? = null
        fun startLive() {
            container.realtime.stop()
            liveAlerts?.cancel()
            if (container.sessions.session.value == null) return
            container.realtime.start()
            // Learn (or forget) the Pi's local-network address. Older agents don't have this yet: ignore.
            container.appScope.launch { runCatching { container.repos.session.refreshLan() } }
            liveAlerts = container.appScope.launch { container.repos.alerts.live().collect { runCatching { container.notifier.sync() } } }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                foreground = true; startLive()
                if (container.sessions.session.value != null) container.updater.onResume()
            }
            override fun onStop(owner: LifecycleOwner) { foreground = false; liveAlerts?.cancel(); container.realtime.stop() }
        })
        container.appScope.launch {
            container.sessions.session.map { it?.let { s -> s.baseUrl + "|" + s.deviceId } }.distinctUntilChanged().collect { key ->
                if (key != null) AlertSyncWorker.schedule(this@PiPilotApp) else AlertSyncWorker.cancel(this@PiPilotApp)
                kotlinx.coroutines.withContext(Dispatchers.Main) { if (foreground) startLive() else container.realtime.stop() }
            }
        }
    }
}

val Context.container: AppContainer get() = (applicationContext as PiPilotApp).container
