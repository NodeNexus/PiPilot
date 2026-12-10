package ai.pipilot.app.ui

import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusPill
import ai.pipilot.domain.model.Health
import ai.pipilot.domain.repository.Repositories
import ai.pipilot.domain.repository.userMessage
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private data class Page(val icon: ImageVector, val title: String, val body: String)

private val PAGES = listOf(
    Page(Icons.Outlined.Memory, "Your Pi, in your pocket", "Live CPU, memory, temperature, storage and network from your Raspberry Pi, plus services, Docker, logs and files."),
    Page(Icons.Outlined.Lock, "Private by design", "PiPilot talks to your Pi only over your Tailscale network. Nothing is exposed to the internet and no cloud account is needed."),
    Page(Icons.Outlined.SmartToy, "An assistant that asks first", "The AI reads telemetry through audited, read-only tools. Deployments, rollbacks and restores are only proposed."),
    Page(Icons.Outlined.Fingerprint, "You approve every change", "Each plan is signed with a key locked in this phone's secure hardware and unlocked by your fingerprint. The Pi rejects anything else."),
)

@Composable
fun OnboardingScreen(onDone: () -> Unit) {
    var page by remember { mutableIntStateOf(0) }
    val p = PAGES[page]
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(28.dp), verticalArrangement = Arrangement.SpaceBetween) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { TextButton(onClick = onDone) { Text("Skip") } }
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            Icon(p.icon, null, tint = PiTheme.colors.accent, modifier = Modifier.size(72.dp))
            Spacer(Modifier.height(24.dp))
            Text(p.title, style = MaterialTheme.typography.headlineSmall, color = PiTheme.colors.textPrimary)
            Spacer(Modifier.height(12.dp))
            Text(p.body, style = MaterialTheme.typography.bodyLarge, color = PiTheme.colors.textSecondary)
        }
        Column {
            Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.Center) {
                PAGES.indices.forEach { i -> StatusPill(if (i == page) "●" else "○", if (i == page) Severity.Info else Severity.Neutral, Modifier.padding(horizontal = 2.dp)) }
            }
            Button(
                onClick = { if (page < PAGES.lastIndex) page++ else onDone() }, modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = PiTheme.colors.accent, contentColor = PiTheme.colors.background),
            ) { Text(if (page < PAGES.lastIndex) "Next" else "Connect my Pi") }
        }
    }
}

/** Normalises the pairing code the user typed (case, spaces, dashes). Pure: unit-tested. */
fun normalizeCode(raw: String): String = raw.uppercase().filter { it.isLetterOrDigit() }

@Composable
fun PairingScreen(repos: Repositories, onPaired: () -> Unit) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("https://") }
    var code by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("${Build.MANUFACTURER} ${Build.MODEL}".trim()) }
    var health by remember { mutableStateOf<Health?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Connect to your Pi", style = MaterialTheme.typography.headlineSmall, color = PiTheme.colors.textPrimary)
        Text("1. On the Pi run:  sudo pipilot-pair   (or create a code in another paired phone's Security center).\n2. Enter the Pi's Tailscale HTTPS address and the 8-character code.",
            style = MaterialTheme.typography.bodyMedium, color = PiTheme.colors.textSecondary)
        error?.let { ErrorBanner(it, onDismiss = { error = null }) }
        OutlinedTextField(url, { url = it.trim(); health = null }, label = { Text("Pi address") }, placeholder = { Text("https://raspberrypi.tailnet.ts.net:7443") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = {
                busy = true; error = null
                scope.launch { runCatching { repos.session.checkReachable(url) }.onSuccess { health = it }.onFailure { error = it.userMessage(); health = null }; busy = false }
            }, enabled = !busy && url.length > 10) { Text("Test connection") }
            Spacer(Modifier.width(12.dp))
            health?.let { StatusPill("PiPilot ${it.version ?: ""} · ${it.status}", if (it.status == "ok") Severity.Healthy else Severity.Warning) }
        }
        health?.let { h ->
            PiCard(Modifier.fillMaxWidth()) {
                KeyValueRow("Agent", h.version ?: "?")
                KeyValueRow("Database", h.database ?: "?")
                h.uptimeSec?.let { KeyValueRow("Uptime", "${it / 3600} h") }
            }
        }
        OutlinedTextField(code, { code = normalizeCode(it).take(16) }, label = { Text("Pairing code") }, singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, keyboardType = KeyboardType.Ascii), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(name, { name = it.take(64) }, label = { Text("Name for this phone") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Button(
            onClick = {
                busy = true; error = null
                scope.launch {
                    runCatching { repos.session.pair(url, code, name.ifBlank { "Android" }) }
                        .onSuccess { onPaired() }
                        .onFailure { error = it.userMessage() }
                    busy = false
                }
            },
            enabled = !busy && code.length >= 8 && url.length > 10, modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = PiTheme.colors.accent, contentColor = PiTheme.colors.background),
        ) {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = PiTheme.colors.background) else Text("Pair")
        }
        Text("The address must be HTTPS (Tailscale Serve provides a certificate). Tokens are stored encrypted with a key in this phone's Keystore.",
            style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
    }
}

/** After pairing: offer to register the biometric approval key right away. */
@Composable
fun KeySetupScreen(repos: Repositories, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(28.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.Fingerprint, null, tint = PiTheme.colors.accent, modifier = Modifier.size(64.dp))
        Spacer(Modifier.height(16.dp))
        Text("Set up approvals", style = MaterialTheme.typography.headlineSmall, color = PiTheme.colors.textPrimary)
        Text("Create a signing key in this phone's secure hardware. Deployments, rollbacks and restores will need your fingerprint.",
            style = MaterialTheme.typography.bodyMedium, color = PiTheme.colors.textSecondary, modifier = Modifier.padding(vertical = 12.dp))
        error?.let { ErrorBanner(it) }
        Button(onClick = {
            busy = true; error = null
            scope.launch { runCatching { repos.approvals.registerDeviceKey() }.onSuccess { onDone() }.onFailure { error = it.userMessage() }; busy = false }
        }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(if (busy) "Creating key…" else "Create approval key") }
        TextButton(onClick = onDone) { Text("Later (Security center)") }
    }
}
