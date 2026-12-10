package ai.pipilot.feature.deployments

import ai.pipilot.core.designsystem.ConfirmDialog
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.MonoText
import ai.pipilot.core.designsystem.PageHeader
import ai.pipilot.core.designsystem.Panel
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusBadge
import ai.pipilot.core.ui.ApprovalCard
import ai.pipilot.core.ui.Loadable
import ai.pipilot.domain.model.GithubRepo
import ai.pipilot.domain.model.Project
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray

private fun stateSeverity(state: String) = when (state) {
    "RUNNING" -> Severity.Healthy
    "DEPLOYING", "PLANNED" -> Severity.Warning
    "FAILED" -> Severity.Critical
    else -> Severity.Info
}

private fun stateLabel(state: String) = when (state) {
    "PLANNED" -> "Awaiting approval"
    "DEPLOYING" -> "Deploying"
    "RUNNING" -> "Running"
    "STOPPED" -> "Stopped"
    "FAILED" -> "Failed"
    "CANCELLED" -> "Cancelled"
    else -> state
}

/** Quick Deploy: connect GitHub, deploy a repository on the Pi after approval, and get a public quick-tunnel link. */
@Composable
fun ProjectsScreen(vm: ProjectsViewModel) {
    val github by vm.github.collectAsStateWithLifecycle()
    val repos by vm.githubRepos.collectAsStateWithLifecycle()
    val projects by vm.projects.collectAsStateWithLifecycle()
    val pending by vm.pending.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val amsg by vm.approvalController.message.collectAsStateWithLifecycle()
    val approving by vm.approvalController.busy.collectAsStateWithLifecycle()
    val logs by vm.logs.collectAsStateWithLifecycle()
    var repoInput by remember { mutableStateOf("") }
    var ref by remember { mutableStateOf("") }
    var tunnel by remember { mutableStateOf(true) }
    var token by remember { mutableStateOf("") }
    var confirmRemove by remember { mutableStateOf<Project?>(null) }

    confirmRemove?.let { p ->
        ConfirmDialog("Remove ${p.repo}?", "Stops the app, closes its public link and deletes the downloaded files from the Pi.", "Remove", onConfirm = { vm.remove(p); confirmRemove = null }, onDismiss = { confirmRemove = null })
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { PageHeader("Quick Deploy", subtitle = "GitHub repository → your Pi → a public link", modifier = Modifier.padding(top = 8.dp)) }
        msg?.let { m -> item { ErrorBanner(m, onDismiss = vm::dismiss) } }
        amsg?.let { m -> item { ErrorBanner(m, onDismiss = vm.approvalController::dismissMessage) } }

        item {
            Panel("GitHub", trailing = { github?.takeIf { it.connected }?.let { StatusBadge("@${it.login}", Severity.Healthy) } }) {
                if (github?.connected == true) {
                    Text("Connected. Private and public repositories this token can read are available.", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary)
                    TextButton(onClick = vm::disconnect, enabled = "github" !in busy) { Text("Disconnect GitHub") }
                } else {
                    Text(
                        "Create a fine-grained personal access token on github.com with read-only \"Contents\" and \"Metadata\" access, then paste it here. It is stored only on your Pi, is never shown again, and is never sent to the AI.",
                        style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary,
                    )
                    OutlinedTextField(
                        token, { token = it }, label = { Text("Personal access token") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(onClick = { vm.connect(token); token = "" }, enabled = token.isNotBlank() && "github" !in busy) { Text("Connect GitHub") }
                        if ("github" in busy) CircularProgressIndicator(Modifier.padding(start = 12.dp).size(20.dp))
                    }
                    Text("Public repositories also work without connecting: just type owner/name below.", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted, modifier = Modifier.padding(top = 8.dp))
                }
            }
        }

        item {
            Panel("Deploy a repository") {
                OutlinedTextField(repoInput, { repoInput = it }, label = { Text("owner/name or GitHub URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(ref, { ref = it }, label = { Text("Branch or tag (default branch if empty)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Public link", color = PiTheme.colors.textPrimary)
                        Text("Cloudflare quick tunnel: anyone with the link can open it, no login.", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
                    }
                    Switch(tunnel, { tunnel = it })
                }
                Text(
                    "Supports Node apps (package.json with a start script) and static sites (index.html). The Pi fetches the exact commit and you approve with biometrics before anything runs. Install scripts are never run.",
                    style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted, modifier = Modifier.padding(top = 8.dp),
                )
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { vm.plan(repoInput, ref, tunnel) { } }, enabled = repoInput.isNotBlank() && "plan" !in busy) { Text(if ("plan" in busy) "Fetching…" else "Review & deploy") }
                    if ("plan" in busy) CircularProgressIndicator(Modifier.padding(start = 12.dp).size(20.dp))
                }
            }
        }

        if (github?.connected == true) {
            item { RepoPicker(repos, onPick = { repoInput = it.fullName; ref = it.defaultBranch.takeIf { b -> b != "main" && b != "master" }.orEmpty() }, onReload = vm::loadRepos) }
        }

        item { Text("DEPLOYED", style = MaterialTheme.typography.labelMedium, color = PiTheme.colors.textSecondary, modifier = Modifier.padding(top = 4.dp)) }
        when (val p = projects) {
            is Loadable.Ready -> if (p.data.isEmpty()) item { Text("Nothing deployed from GitHub yet.", color = PiTheme.colors.textMuted) } else items(p.data, key = { it.id }) { proj ->
                ProjectCard(
                    proj, pendingApproval = pending.forProject(proj), working = proj.id in busy || proj.isBusy, approving = pending.forProject(proj)?.id in approving, vm = vm,
                    onRemove = { confirmRemove = proj },
                )
            }
            is Loadable.Failed -> item { ErrorBanner(p.message) }
            else -> item { CircularProgressIndicator() }
        }
        logs?.let { (id, lines) ->
            item {
                Panel("Log: ${(projects as? Loadable.Ready)?.data?.firstOrNull { it.id == id }?.repo ?: id}", trailing = { TextButton(onClick = vm::hideLogs) { Text("Close") } }) {
                    if (lines.isEmpty()) Text("No output yet.", color = PiTheme.colors.textMuted)
                    lines.takeLast(60).forEach { MonoText(it, color = PiTheme.colors.textSecondary) }
                }
            }
        }
        item { Column(Modifier.padding(bottom = 24.dp)) {} }
    }
}

@Composable
private fun RepoPicker(state: Loadable<List<GithubRepo>>, onPick: (GithubRepo) -> Unit, onReload: () -> Unit) {
    var filter by remember { mutableStateOf("") }
    Panel("Your repositories", trailing = { TextButton(onClick = onReload) { Text("Reload") } }) {
        when (state) {
            is Loadable.Ready -> {
                OutlinedTextField(filter, { filter = it }, label = { Text("Filter") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                val shown = state.data.filter { filter.isBlank() || it.fullName.contains(filter, ignoreCase = true) }.take(30)
                if (shown.isEmpty()) Text("No repositories match.", color = PiTheme.colors.textMuted, modifier = Modifier.padding(top = 8.dp))
                shown.forEach { r ->
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.fullName, color = PiTheme.colors.textPrimary, style = MaterialTheme.typography.bodyMedium)
                            Text(listOfNotNull(if (r.private) "private" else "public", r.language, r.description).joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted, maxLines = 1)
                        }
                        OutlinedButton(onClick = { onPick(r) }) { Text("Select") }
                    }
                }
            }
            is Loadable.Failed -> Text(state.message, color = PiTheme.colors.critical)
            else -> CircularProgressIndicator(Modifier.size(20.dp))
        }
    }
}

@Composable
private fun ProjectCard(p: Project, pendingApproval: ai.pipilot.domain.model.Approval?, working: Boolean, approving: Boolean, vm: ProjectsViewModel, onRemove: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val uri = LocalUriHandler.current
    PiCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.repo, style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary)
                Text("${p.ref} @ ${p.shortSha} · ${if (p.kind == "node") "Node app" else "Static site"}", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
            }
            StatusBadge(stateLabel(p.state), stateSeverity(p.state))
        }
        p.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (p.isRunning) PiTheme.colors.warning else PiTheme.colors.critical, modifier = Modifier.padding(top = 6.dp)) }

        if (p.needsApproval) {
            val plan = p.plan
            plan?.get("run")?.let { Text("Will run: ${(it as? JsonPrimitive)?.content}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary, modifier = Modifier.padding(top = 6.dp)) }
            plan?.get("install")?.let { Text("Install: ${(it as? JsonPrimitive)?.content}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary) }
            val ignored = runCatching { plan?.get("ignoredLifecycleScripts")?.jsonArray?.map { (it as JsonPrimitive).content } }.getOrNull().orEmpty()
            if (ignored.isNotEmpty()) Text("Not run (install scripts): ${ignored.joinToString()}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary)
            plan?.get("exposure")?.let { Text("Exposure: ${(it as? JsonPrimitive)?.content}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.warning) }
            Spacer8()
            if (pendingApproval != null) ApprovalCard(pendingApproval, approving, { vm.approvalController.decide(pendingApproval, true) }, { vm.approvalController.decide(pendingApproval, false) })
            else Text("The approval expired or was decided. Cancel this plan and deploy again.", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted)
            TextButton(onClick = { vm.cancelPlan(p) }, enabled = !working) { Text("Cancel plan") }
            return@PiCard
        }

        p.tunnel?.let { t ->
            Spacer8()
            if (t.isLive) {
                MonoText(t.url.orEmpty(), color = PiTheme.colors.accent)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                    OutlinedButton(onClick = { clipboard.setText(AnnotatedString(t.url.orEmpty())) }) { Text("Copy link") }
                    OutlinedButton(onClick = { runCatching { uri.openUri(t.url.orEmpty()) } }) { Text("Open") }
                    TextButton(onClick = { vm.stopTunnel(p) }, enabled = !working) { Text("Close link") }
                }
                Text("Public: anyone with this link can open it. It changes every time the tunnel restarts.", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
            } else Text("Opening the public link…", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary)
        }

        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            when {
                p.isRunning -> {
                    if (p.tunnel == null) Button(onClick = { vm.openTunnel(p) }, enabled = !working) { Text("Get public link") }
                    OutlinedButton(onClick = { vm.stop(p) }, enabled = !working) { Text("Stop") }
                }
                p.state == "STOPPED" || p.state == "FAILED" -> OutlinedButton(onClick = { vm.start(p) }, enabled = !working) { Text("Start") }
            }
            TextButton(onClick = { vm.showLogs(p) }) { Text("Log") }
            TextButton(onClick = onRemove, enabled = !p.isBusy) { Text("Remove") }
            if (working) CircularProgressIndicator(Modifier.size(18.dp))
        }
    }
}

@Composable
private fun Spacer8() = androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 8.dp))
