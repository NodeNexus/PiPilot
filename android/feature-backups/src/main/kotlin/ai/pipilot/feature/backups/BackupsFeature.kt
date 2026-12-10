package ai.pipilot.feature.backups

import ai.pipilot.core.designsystem.EmptyState
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.SectionHeader
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusPill
import ai.pipilot.core.ui.ApprovalCard
import ai.pipilot.core.ui.ApprovalController
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.StateStyle
import ai.pipilot.core.ui.load
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.model.Backup
import ai.pipilot.domain.model.Job
import ai.pipilot.domain.model.RestorePlan
import ai.pipilot.domain.repository.Repositories
import ai.pipilot.domain.repository.userMessage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

val BACKUP_KINDS = listOf("database" to "PiPilot database", "config" to "Agent configuration", "manifests" to "Deployment manifests", "deployment-data" to "Deployment data")

class BackupsViewModel(private val repos: Repositories) : ViewModel() {
    private val _list = MutableStateFlow<Loadable<List<Backup>>>(Loadable.Loading)
    val list: StateFlow<Loadable<List<Backup>>> = _list.asStateFlow()
    private val _jobs = MutableStateFlow<List<Job>>(emptyList())
    val jobs: StateFlow<List<Job>> = _jobs.asStateFlow()
    private val _approvals = MutableStateFlow<List<Approval>>(emptyList())
    val approvals: StateFlow<List<Approval>> = _approvals.asStateFlow()
    private val _plan = MutableStateFlow<Pair<Backup, RestorePlan>?>(null)
    val plan: StateFlow<Pair<Backup, RestorePlan>?> = _plan.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    val approvalController = ApprovalController(repos.approvals, viewModelScope) { refresh() }

    init {
        refresh()
        viewModelScope.launch {
            merge(repos.jobs.updates(), repos.approvals.changes()).collect { ev ->
                val kind = (ev.data as? kotlinx.serialization.json.JsonObject)?.get("kind")?.let { (it as? JsonPrimitive)?.content }
                if (ev.topic == "approvals" || kind?.startsWith("backup.") == true) refresh()
            }
        }
    }

    fun refresh() {
        viewModelScope.launch { _list.load { repos.backups.list() } }
        viewModelScope.launch { runCatching { repos.jobs.list() }.onSuccess { all -> _jobs.value = all.filter { it.kind.startsWith("backup.") && !it.done } } }
        viewModelScope.launch { runCatching { repos.approvals.list("pending") }.onSuccess { all -> _approvals.value = all.filter { it.subject == "backup.restore" } } }
    }

    private fun launchOp(block: suspend () -> String) {
        viewModelScope.launch { runCatching { block() }.onSuccess { _message.value = it; refresh() }.onFailure { _message.value = it.userMessage() } }
    }

    fun create(kind: String) = launchOp { repos.backups.create(kind, null, "manual"); "Backup of $kind queued" }
    fun verify(b: Backup) = launchOp { repos.backups.verify(b.id); "Verification queued" }
    fun showRestorePlan(b: Backup) { viewModelScope.launch { runCatching { repos.backups.restorePlan(b.id) }.onSuccess { _plan.value = b to it }.onFailure { _message.value = it.userMessage() } } }
    fun closePlan() { _plan.value = null }
    fun requestRestore(b: Backup) = launchOp { _plan.value = null; repos.backups.requestRestore(b.id); "Restore requested: approve it below with your fingerprint" }
    fun dismiss() { _message.value = null }
}

@Composable
fun BackupsScreen(vm: BackupsViewModel, onBack: (() -> Unit)? = null) {
    val list by vm.list.collectAsStateWithLifecycle()
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val approvals by vm.approvals.collectAsStateWithLifecycle()
    val plan by vm.plan.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val busy by vm.approvalController.busy.collectAsStateWithLifecycle()
    val amsg by vm.approvalController.message.collectAsStateWithLifecycle()
    var creating by remember { mutableStateOf(false) }
    var kindFilter by remember { mutableStateOf<String?>(null) }

    Scaffold(containerColor = PiTheme.colors.background, topBar = {
        PiTopBar("Backups", subtitle = "Checksummed, verified, restore needs approval", onBack = onBack) {
            IconButton(onClick = { creating = true }) { Icon(Icons.Outlined.Add, "Create backup") }
        }
    }) { pad ->
        LoadableContent(list, onRetry = vm::refresh, onRefresh = vm::refresh, modifier = Modifier.padding(pad)) { all ->
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    msg?.let { ErrorBanner(it, Modifier.padding(top = 8.dp), onDismiss = vm::dismiss) }
                    amsg?.let { ErrorBanner(it, Modifier.padding(top = 8.dp), onDismiss = vm.approvalController::dismissMessage) }
                }
                if (jobs.isNotEmpty()) {
                    item { SectionHeader("Running") }
                    items(jobs, key = { it.id }) { j ->
                        PiCard(Modifier.fillMaxWidth()) {
                            Text("${j.kind} · ${j.status}", color = PiTheme.colors.textPrimary)
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp), color = PiTheme.colors.accent)
                        }
                    }
                }
                if (approvals.isNotEmpty()) {
                    item { SectionHeader("Awaiting your approval") }
                    items(approvals, key = { it.id }) { a -> ApprovalCard(a, a.id in busy, { vm.approvalController.decide(a, true) }, { vm.approvalController.decide(a, false) }) }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = kindFilter == null, onClick = { kindFilter = null }, label = { Text("all") })
                        BACKUP_KINDS.forEach { (k, _) -> FilterChip(selected = kindFilter == k, onClick = { kindFilter = k }, label = { Text(k) }) }
                    }
                }
                val shown = all.filter { kindFilter == null || it.kind == kindFilter }
                if (shown.isEmpty()) item { EmptyState("No backups yet", body = "Create one with + . Scheduled backups run per Settings → Backups.") }
                items(shown, key = { it.id }) { b -> BackupCard(b, onVerify = { vm.verify(b) }, onRestore = { vm.showRestorePlan(b) }) }
            }
        }
    }

    if (creating) AlertDialog(onDismissRequest = { creating = false }, containerColor = PiTheme.colors.surfaceRaised, title = { Text("Create backup") },
        text = { Column { BACKUP_KINDS.filter { it.first != "deployment-data" }.forEach { (k, label) -> TextButton(onClick = { vm.create(k); creating = false }) { Text(label) } }
            Text("Per-deployment data backups are created from the Deployments screen.", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted) } },
        confirmButton = { TextButton(onClick = { creating = false }) { Text("Cancel") } })

    plan?.let { (b, p) ->
        AlertDialog(onDismissRequest = vm::closePlan, containerColor = PiTheme.colors.surfaceRaised, title = { Text("Restore plan") },
            text = {
                Column {
                    KeyValueRow("Backup", "${b.kind} · ${Fmt.dateTime(b.createdAt)}")
                    KeyValueRow("Target", p.target)
                    KeyValueRow("Files", p.fileCount.toString())
                    KeyValueRow("Size", Fmt.bytes(p.sizeBytes))
                    if (p.overwrites) Text("Overwrites the current data. A safety backup is taken first.", color = PiTheme.colors.warning, style = MaterialTheme.typography.bodySmall)
                    p.steps.forEachIndexed { i, s -> Text("${i + 1}. $s", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary) }
                }
            },
            confirmButton = { TextButton(onClick = { vm.requestRestore(b) }) { Text("Request restore") } },
            dismissButton = { TextButton(onClick = vm::closePlan) { Text("Cancel") } })
    }
}

@Composable
private fun BackupCard(b: Backup, onVerify: () -> Unit, onRestore: () -> Unit) {
    PiCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(BACKUP_KINDS.firstOrNull { it.first == b.kind }?.second ?: b.kind, style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary)
                Text("${Fmt.dateTime(b.createdAt)} · ${b.label ?: ""}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted)
            }
            StatusPill(b.status, StateStyle.forBackup(b.status))
        }
        KeyValueRow("Size", Fmt.bytes(b.sizeBytes))
        b.fileCount?.let { KeyValueRow("Files", it.toString()) }
        b.sha256?.let { KeyValueRow("SHA-256", it.take(16) + "…") }
        b.verifiedAt?.let { KeyValueRow("Verified", Fmt.dateTime(it)) }
        b.retentionUntil?.let { KeyValueRow("Kept until", Fmt.dateTime(it)) }
        b.error?.let { Text(it, color = PiTheme.colors.critical, style = MaterialTheme.typography.bodySmall) }
        if (b.status in setOf("completed", "verified")) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            OutlinedButton(onClick = onVerify) { Text("Verify") }
            OutlinedButton(onClick = onRestore) { Text("Restore…") }
        }
        if (b.status == "corrupt") StatusPill("checksum mismatch: do not restore", Severity.Critical)
    }
}
