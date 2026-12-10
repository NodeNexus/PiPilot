package ai.pipilot.feature.deployments

import ai.pipilot.core.designsystem.ConfirmDialog
import ai.pipilot.core.designsystem.EmptyState
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.MonoStyle
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.SectionHeader
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusDot
import ai.pipilot.core.designsystem.StatusPill
import ai.pipilot.core.ui.ApprovalCard
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.StateStyle
import ai.pipilot.core.ui.deploymentStateLabel
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.Deployment
import ai.pipilot.domain.model.DeploymentPlan
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Composable
fun DeploymentsScreen(vm: DeploymentsViewModel, onBack: (() -> Unit)? = null) {
    val form by vm.form.collectAsStateWithLifecycle()
    val selected by vm.selected.collectAsStateWithLifecycle()
    when {
        form != null -> { FormScreen(vm); return }
        selected != null -> { DetailScreen(vm); return }
    }
    val list by vm.list.collectAsStateWithLifecycle()
    val templates by vm.templates.collectAsStateWithLifecycle()
    val pending by vm.pending.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val busy by vm.approvalController.busy.collectAsStateWithLifecycle()
    val amsg by vm.approvalController.message.collectAsStateWithLifecycle()
    var tab by remember { mutableIntStateOf(0) }

    Scaffold(containerColor = PiTheme.colors.background, topBar = {
        PiTopBar("Deployments", onBack = onBack) { IconButton(onClick = vm::refresh) { Icon(Icons.Outlined.Refresh, "Refresh") } }
    }) { pad ->
        Column(Modifier.padding(pad)) {
            TabRow(selectedTabIndex = tab, containerColor = PiTheme.colors.background) {
                listOf("Apps", "Catalog", "Approvals${if (pending.isNotEmpty()) " (${pending.size})" else ""}").forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
            }
            msg?.let { ErrorBanner(it, Modifier.padding(12.dp), onDismiss = vm::dismiss) }
            amsg?.let { ErrorBanner(it, Modifier.padding(12.dp), onDismiss = vm.approvalController::dismissMessage) }
            when (tab) {
                0 -> LoadableContent(list, onRetry = vm::refresh, onRefresh = vm::refresh) { ds ->
                    if (ds.isEmpty()) EmptyState("Nothing deployed yet", body = "Pick an app in the Catalog. Every deployment is planned, checked and approved by you before anything changes.")
                    else LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        item { Spacer(Modifier.height(4.dp)) }
                        items(ds, key = { it.id }) { d -> DeploymentRow(d) { vm.open(d.id) } }
                    }
                }
                1 -> LoadableContent(templates, onRetry = vm::reloadTemplates) { ts ->
                    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        item { Spacer(Modifier.height(4.dp)) }
                        items(ts, key = { it.key }) { t ->
                            PiCard(Modifier.fillMaxWidth(), onClick = { vm.startForm(t) }) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(t.name, style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary, modifier = Modifier.weight(1f))
                                    StatusPill(t.category, Severity.Info)
                                }
                                Text(t.description, style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary, modifier = Modifier.padding(top = 4.dp))
                                Text("Engines: ${t.engines.joinToString()}", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted, modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                    }
                }
                else -> if (pending.isEmpty()) EmptyState("No pending approvals") else LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item { Spacer(Modifier.height(4.dp)) }
                    items(pending, key = { it.id }) { a ->
                        ApprovalCard(a, a.id in busy, { vm.approvalController.decide(a, true) }, { vm.approvalController.decide(a, false) }, onOpen = a.deploymentId?.let { id -> { vm.open(id) } })
                    }
                }
            }
        }
    }
}

@Composable
private fun DeploymentRow(d: Deployment, onClick: () -> Unit) {
    PiCard(Modifier.fillMaxWidth(), onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(d.name, style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary)
                Text("${d.appKey} ${d.version ?: ""} · ${d.engine} · ${Fmt.ago(d.updatedAt)}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted)
            }
            StatusPill(deploymentStateLabel(d.state), StateStyle.forDeployment(d.state))
        }
        if (d.isActive) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp), color = PiTheme.colors.accent)
        d.error?.let { Text(it, color = PiTheme.colors.critical, style = MaterialTheme.typography.bodySmall, maxLines = 2) }
    }
}

@Composable
private fun FormScreen(vm: DeploymentsViewModel) {
    val form by vm.form.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val f = form ?: return
    BackHandler { vm.closeForm() }
    Scaffold(containerColor = PiTheme.colors.background, topBar = { PiTopBar(f.template.name, subtitle = "New deployment", onBack = vm::closeForm) }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            msg?.let { ErrorBanner(it, onDismiss = vm::dismiss) }
            if (f.template.engines.size > 1) {
                SectionHeader("Engine")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    f.template.engines.forEach { e -> FilterChip(selected = f.engine == e, onClick = { vm.setEngine(e) }, label = { Text(if (e == "docker") "Docker container" else "Native (systemd)") }) }
                }
            }
            SectionHeader("Parameters")
            f.fields.forEach { spec -> FieldInput(spec, f.values[spec.key].orEmpty(), f.errors[spec.key]) { vm.setValue(spec.key, it) } }
            if (f.fields.any { it.key == "version" }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = vm::checkVersion, enabled = !f.checking) { Text("Check version exists") }
                    if (f.checking) { Spacer(Modifier.width(8.dp)); CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) }
                }
                f.versionCheck?.let { vc ->
                    PiCard(Modifier.fillMaxWidth()) {
                        StatusPill(if (vc.exists) "found" else "not found", if (vc.exists) Severity.Healthy else Severity.Critical)
                        vc.version?.let { KeyValueRow("Version", it) }
                        vc.image?.let { KeyValueRow("Image", it) }
                        vc.digest?.let { KeyValueRow("Digest", it.take(24) + "…") }
                        vc.javaMajor?.let { KeyValueRow("Needs Java", it.toString()) }
                        vc.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary) }
                        if (vc.available.isNotEmpty()) Text("Available: ${vc.available.take(12).joinToString()}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted)
                    }
                }
            }
            Text("Next, the Pi inspects resources, ports and conflicts and builds a plan. Nothing is installed until you approve the plan with your fingerprint.",
                style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted)
            Button(onClick = vm::submit, enabled = !f.submitting, modifier = Modifier.fillMaxWidth()) { Text(if (f.submitting) "Planning…" else "Create plan") }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun FieldInput(spec: FieldSpec, value: String, error: String?, onChange: (String) -> Unit) {
    when (spec.type) {
        "boolean" -> Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = value == "true", onCheckedChange = { onChange(it.toString()) })
            Column {
                Text(spec.label, color = PiTheme.colors.textPrimary)
                if (spec.key == "acceptEula") Text("https://aka.ms/MinecraftEULA", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
                error?.let { Text(it, color = PiTheme.colors.critical, style = MaterialTheme.typography.labelSmall) }
            }
        }
        "enum" -> Column {
            Text(spec.label, color = PiTheme.colors.textSecondary, style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { spec.options.forEach { o -> FilterChip(selected = value == o, onClick = { onChange(o) }, label = { Text(o) }) } }
            if (spec.key == "exposure") Text(if (value == "localhost") "Only reachable on the Pi itself." else "Reachable from your LAN/Tailscale. Never exposed to the internet by PiPilot.", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
        }
        else -> OutlinedTextField(
            value, onChange, label = { Text(spec.label + if (spec.required) " *" else "") }, singleLine = true, isError = error != null,
            supportingText = { Text(error ?: spec.description ?: rangeHint(spec) ?: "") },
            keyboardOptions = KeyboardOptions(keyboardType = if (spec.type == "integer" || spec.type == "number") KeyboardType.Number else KeyboardType.Text),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun rangeHint(s: FieldSpec): String? = if (s.minimum != null && s.maximum != null) "${s.minimum.toLong()}–${s.maximum.toLong()}" else null

@Composable
private fun DetailScreen(vm: DeploymentsViewModel) {
    val detail by vm.detail.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val busy by vm.approvalController.busy.collectAsStateWithLifecycle()
    val amsg by vm.approvalController.message.collectAsStateWithLifecycle()
    var confirmCancel by remember { mutableStateOf(false) }
    var confirmRollback by remember { mutableStateOf(false) }
    BackHandler { vm.closeDetail() }
    Scaffold(containerColor = PiTheme.colors.background, topBar = { PiTopBar(detail.valueOrNull?.deployment?.name ?: "Deployment", onBack = vm::closeDetail) }) { pad ->
        LoadableContent(detail, onRetry = vm::closeDetail, modifier = Modifier.padding(pad)) { dd ->
            val d = dd.deployment
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    msg?.let { ErrorBanner(it, Modifier.padding(top = 8.dp), onDismiss = vm::dismiss) }
                    amsg?.let { ErrorBanner(it, Modifier.padding(top = 8.dp), onDismiss = vm.approvalController::dismissMessage) }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                        StatusPill(deploymentStateLabel(d.state), StateStyle.forDeployment(d.state))
                        Text("  ${d.appKey} ${d.version ?: ""} · ${d.engine}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary)
                    }
                    d.error?.let { Text(it, color = PiTheme.colors.critical, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp)) }
                    d.note?.let { Text(it, color = PiTheme.colors.textSecondary, style = MaterialTheme.typography.bodySmall) }
                }
                item { Stepper(d) }
                dd.approvals.filter { it.isPending }.forEach { a ->
                    item(key = a.id) { ApprovalCard(a, a.id in busy, { vm.approvalController.decide(a, true) }, { vm.approvalController.decide(a, false) }) }
                }
                d.plan?.let { p -> item { PlanView(p) } }
                d.result?.let { r -> item { ResultView(r) } }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!d.isTerminal && d.state != "EXECUTING" && d.state != "VERIFYING" && d.state != "ROLLING_BACK") OutlinedButton(onClick = { confirmCancel = true }) { Text("Cancel") }
                        if (d.state == "COMPLETED" || d.state == "FAILED" || d.state == "AWAITING_MANUAL_RECOVERY") OutlinedButton(onClick = { confirmRollback = true }) { Text("Roll back…") }
                        if (d.state == "COMPLETED") OutlinedButton(onClick = { vm.backupData(d) }) { Text("Back up data") }
                    }
                }
                item { SectionHeader("Timeline") }
                items(dd.events.reversed(), key = { it.id }) { e ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(Fmt.time(e.createdAt), style = MonoStyle, color = PiTheme.colors.textMuted, modifier = Modifier.width(70.dp))
                        Column(Modifier.weight(1f)) {
                            if (e.fromState != e.toState && e.toState != null) Text("→ ${deploymentStateLabel(e.toState!!)}", style = MaterialTheme.typography.labelLarge, color = PiTheme.colors.accent)
                            e.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textPrimary) }
                        }
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
            if (confirmCancel) ConfirmDialog("Cancel deployment?", "The plan is discarded. Nothing has been installed yet.", "Cancel deployment", onConfirm = { confirmCancel = false; vm.cancel(d) }, onDismiss = { confirmCancel = false })
            if (confirmRollback) ConfirmDialog("Request rollback?", "Restores the previous version (or removes this deployment if it is the first). You must approve the rollback plan.", "Request rollback",
                onConfirm = { confirmRollback = false; vm.requestRollback(d) }, onDismiss = { confirmRollback = false })
        }
    }
}

@Composable
private fun Stepper(d: Deployment) {
    val idx = Deployment.PIPELINE.indexOf(d.state)
    PiCard(Modifier.fillMaxWidth()) {
        Deployment.PIPELINE.forEachIndexed { i, s ->
            val sev = when {
                d.state == "FAILED" && i == idx -> Severity.Critical
                idx < 0 -> if (d.state == "COMPLETED") Severity.Healthy else Severity.Neutral
                i < idx || d.state == "COMPLETED" -> Severity.Healthy
                i == idx -> Severity.Info
                else -> Severity.Neutral
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                StatusDot(sev, size = 10.dp)
                Spacer(Modifier.width(10.dp))
                Text(deploymentStateLabel(s), color = if (i == idx) PiTheme.colors.textPrimary else PiTheme.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
                if (i == idx && d.isActive) { Spacer(Modifier.width(8.dp)); CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 2.dp) }
            }
        }
        if (idx < 0) Text("Current: ${deploymentStateLabel(d.state)}", style = MaterialTheme.typography.labelLarge, color = StateStyle.forDeployment(d.state).let { if (it == Severity.Critical) PiTheme.colors.critical else PiTheme.colors.textPrimary })
    }
}

@Composable
private fun PlanView(p: DeploymentPlan) {
    SectionHeader("Plan")
    PiCard(Modifier.fillMaxWidth()) {
        p.deploymentMethod?.let { KeyValueRow("Method", it, mono = false) }
        p.source?.let { KeyValueRow("Source", it) }
        p.estimate?.let { e -> KeyValueRow("Resources", "${e.memoryMb} MiB RAM · ${e.cpus} CPU · ${e.diskMb} MiB disk", mono = false) }
        p.networkExposure?.let { KeyValueRow("Network", it, mono = false) }
        p.backupPlan?.let { KeyValueRow("Backups", it, mono = false) }
        p.rollbackPlan?.let { KeyValueRow("Rollback", it, mono = false) }
        p.planHash?.let { KeyValueRow("Plan hash", it.take(16) + "…") }
    }
    if (p.checks.isNotEmpty()) {
        SectionHeader("Pre-flight checks")
        PiCard(Modifier.fillMaxWidth()) {
            p.checks.forEach { c ->
                Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
                    StatusPill(c.status, StateStyle.forCheck(c.status))
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text(c.name, color = PiTheme.colors.textPrimary, style = MaterialTheme.typography.bodyMedium)
                        Text(c.detail, color = PiTheme.colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    listOf("Filesystem changes" to p.filesystemChanges, "Conflicts" to p.conflicts, "Warnings" to p.warnings, "Notes" to p.notes).forEach { (title, items) ->
        if (items.isNotEmpty()) {
            SectionHeader(title)
            PiCard(Modifier.fillMaxWidth()) {
                items.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = if (title == "Conflicts") PiTheme.colors.critical else if (title == "Warnings") PiTheme.colors.warning else PiTheme.colors.textPrimary) }
            }
        }
    }
}

@Composable
private fun ResultView(r: JsonObject) {
    SectionHeader("Result")
    PiCard(Modifier.fillMaxWidth()) {
        r.forEach { (k, v) -> if (v is JsonPrimitive) KeyValueRow(k, v.content) }
    }
}
