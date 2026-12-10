package ai.pipilot.app.ui

import ai.pipilot.app.update.AppUpdater
import ai.pipilot.app.update.UpdateState
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.SectionHeader
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.AppUpdate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** More → App updates: current version, the release on the Pi, download progress and install. */
@Composable
fun UpdatesScreen(updater: AppUpdater, onBack: () -> Unit) {
    val state by updater.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val c = PiTheme.colors
    Scaffold(containerColor = c.background, topBar = {
        PiTopBar("App updates", onBack = onBack)
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PiCard(Modifier.fillMaxWidth()) {
                KeyValueRow("Installed", "${updater.installedVersionName} (${updater.installedVersion})")
                val status = when (val s = state) {
                    UpdateState.Idle -> "Not checked yet"
                    UpdateState.Checking -> "Checking the Pi…"
                    is UpdateState.UpToDate -> "Up to date · checked ${Fmt.ago(s.checkedAt)}"
                    is UpdateState.Available -> "Update available"
                    is UpdateState.Downloading -> "Downloading…"
                    is UpdateState.NeedsPermission -> "Waiting for permission"
                    is UpdateState.Installing -> "Installing…"
                    is UpdateState.Failed -> "Failed"
                }
                KeyValueRow("Status", status, mono = false)
            }
            when (val s = state) {
                is UpdateState.Available -> Release(s.update) { Button(onClick = { updater.install(s.update) }, Modifier.fillMaxWidth()) { Text("Download and install") } }
                is UpdateState.Downloading -> Release(s.update) {
                    val f = if (s.total > 0) (s.done.toFloat() / s.total).coerceIn(0f, 1f) else 0f
                    LinearProgressIndicator(progress = { f }, Modifier.fillMaxWidth())
                    Text("${Fmt.bytes(s.done)} of ${Fmt.bytes(s.total)}", style = MaterialTheme.typography.labelSmall, color = c.textSecondary)
                    OutlinedButton(onClick = updater::cancel) { Text("Cancel") }
                }
                is UpdateState.NeedsPermission -> Release(s.update) {
                    Text("Android needs permission for PiPilot to install updates. Allow \"Install unknown apps\" for PiPilot, then come back. The update continues automatically.",
                        style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
                    Button(onClick = { ctx.startActivity(updater.permissionIntent()) }, Modifier.fillMaxWidth()) { Text("Open permission settings") }
                }
                is UpdateState.Installing -> Release(s.update) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Confirm in Android's dialog if it asks. PiPilot closes when the update is installed.", style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
                }
                is UpdateState.Failed -> {
                    ErrorBanner(s.message)
                    s.update?.let { u -> Release(u) { Button(onClick = { updater.install(u) }, Modifier.fillMaxWidth()) { Text("Try again") } } }
                }
                else -> Unit
            }
            OutlinedButton(onClick = { updater.check() }, enabled = state !is UpdateState.Checking && state !is UpdateState.Downloading && state !is UpdateState.Installing,
                modifier = Modifier.fillMaxWidth()) { Text("Check for updates") }
            Text("Updates come from your Pi over the tailnet. PiPilot installs one only if its SHA-256 matches, it is a newer version of this app, and it is signed with the same key as the installed app.",
                style = MaterialTheme.typography.bodySmall, color = c.textMuted)
        }
    }
}

@Composable
private fun Release(u: AppUpdate, actions: @Composable () -> Unit) {
    val c = PiTheme.colors
    SectionHeader("Version ${u.versionName}")
    PiCard(Modifier.fillMaxWidth()) {
        KeyValueRow("Version", "${u.versionName} (${u.versionCode})")
        KeyValueRow("Size", Fmt.bytes(u.size))
        if (u.publishedAt > 0) KeyValueRow("Published", Fmt.ago(u.publishedAt), mono = false)
        if (u.notes.isNotBlank()) Text(u.notes, style = MaterialTheme.typography.bodyMedium, color = c.textPrimary, modifier = Modifier.padding(top = 8.dp))
        Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
    }
}

/** Shown once per version when the startup check finds an update. */
@Composable
fun UpdateAvailableDialog(update: AppUpdate, onUpdate: () -> Unit, onLater: () -> Unit) {
    AlertDialog(
        onDismissRequest = onLater,
        title = { Text("Update available") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("PiPilot ${update.versionName} (${Fmt.bytes(update.size)}) is ready on your Pi.")
                if (update.notes.isNotBlank()) Text(update.notes, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onUpdate) { Text("Update now") } },
        dismissButton = { TextButton(onClick = onLater) { Text("Later") } },
    )
}
