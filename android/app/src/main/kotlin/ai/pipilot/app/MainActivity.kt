package ai.pipilot.app

import ai.pipilot.app.ui.AnimatedSplash
import ai.pipilot.app.ui.KeySetupScreen
import ai.pipilot.app.ui.LogoPaths
import ai.pipilot.app.ui.SplashLogo
import androidx.compose.runtime.saveable.rememberSaveable
import ai.pipilot.app.ui.MainShell
import ai.pipilot.app.ui.OnboardingScreen
import ai.pipilot.app.ui.PairingScreen
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.PiPilotTheme
import ai.pipilot.core.designsystem.PiTheme
import android.Manifest
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import kotlinx.coroutines.launch
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** FragmentActivity (not ComponentActivity) because BiometricPrompt needs one. */
class MainActivity : FragmentActivity() {
    /** Set when opened from the "update available" notification. */
    private val openUpdates = mutableStateOf(false)

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(ai.pipilot.app.update.AppUpdater.EXTRA_OPEN_UPDATES, false)) openUpdates.value = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        openUpdates.value = intent?.getBooleanExtra(ai.pipilot.app.update.AppUpdater.EXTRA_OPEN_UPDATES, false) == true
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        preferHighestRefreshRate()
        val c = container
        splash.setKeepOnScreenCondition { !c.ready.value }
        c.signer.activity = this
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent { PiPilotTheme { Root(c, prefs = getSharedPreferences("pipilot.ui", Context.MODE_PRIVATE), openUpdates) } }
    }

    override fun onResume() { super.onResume(); container.signer.activity = this }

    override fun onDestroy() {
        if (container.signer.activity === this) container.signer.activity = null
        super.onDestroy()
    }
}

private enum class Stage { ONBOARDING, PAIRING, KEY_SETUP, MAIN }

/** A Pi chip with its pins draws in, then the pilot's arrow fills in the middle. */
private val PiPilotLogo = SplashLogo(
    strokes = listOf(
        LogoPaths.roundRect(20f, 20f, 80f, 80f, 12f),
        LogoPaths.line(36f, 8f, 36f, 20f),
        LogoPaths.line(50f, 8f, 50f, 20f),
        LogoPaths.line(64f, 8f, 64f, 20f),
        LogoPaths.line(36f, 80f, 36f, 92f),
        LogoPaths.line(50f, 80f, 50f, 92f),
        LogoPaths.line(64f, 80f, 64f, 92f),
        LogoPaths.line(37f, 63f, 50f, 34f, 63f, 63f, 50f, 55f, close = true),
    ),
    fill = LogoPaths.line(37f, 63f, 50f, 34f, 63f, 63f, 50f, 55f, close = true),
)

@Composable
private fun Root(c: AppContainer, prefs: android.content.SharedPreferences, openUpdates: androidx.compose.runtime.MutableState<Boolean>) {
    val ready by c.ready.collectAsStateWithLifecycle()
    val session by c.sessions.session.collectAsStateWithLifecycle()
    var onboarded by remember { mutableStateOf(prefs.getBoolean("onboarded", false)) }
    var keySetupPending by remember { mutableStateOf(false) }
    var endedReason by remember { mutableStateOf<String?>(null) }
    val reauth by c.sessions.reauthNeeded.collectAsStateWithLifecycle()
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    LaunchedEffect(Unit) { c.sessions.sessionEnded.collect { endedReason = it } }

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(session != null) {
        if (session != null && Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    var splashDone by rememberSaveable { mutableStateOf(false) }
    if (!ready) { Box(Modifier.fillMaxSize().background(PiTheme.colors.background)); return }
    if (!splashDone) {
        AnimatedSplash(
            appName = "PiPilot",
            logo = PiPilotLogo,
            accent = PiTheme.colors.accent,
            background = PiTheme.colors.background,
            textColor = PiTheme.colors.textPrimary,
            subtleColor = PiTheme.colors.textSecondary,
            onFinished = { splashDone = true },
        )
        return
    }
    val stage = when {
        session == null && !onboarded -> Stage.ONBOARDING
        session == null -> Stage.PAIRING
        keySetupPending -> Stage.KEY_SETUP
        else -> Stage.MAIN
    }
    Column(Modifier.fillMaxSize().background(PiTheme.colors.background)) {
        when (stage) {
            Stage.ONBOARDING -> OnboardingScreen { prefs.edit().putBoolean("onboarded", true).apply(); onboarded = true }
            Stage.PAIRING -> {
                endedReason?.let { ErrorBanner("Signed out: $it", Modifier.statusBarsPadding().padding(12.dp), onDismiss = { endedReason = null }) }
                PairingScreen(c.repos) { endedReason = null; keySetupPending = true }
            }
            Stage.KEY_SETUP -> KeySetupScreen(c.repos) { keySetupPending = false }
            Stage.MAIN -> MainShell(c.repos, onSignedOut = { }, updater = c.updater,
                reauthMessage = reauth, onRepair = { scope.launch { c.repos.session.forget() } },
                openUpdatesRequest = openUpdates.value, onUpdatesOpened = { openUpdates.value = false })
        }
    }
}
