package ai.pipilot.feature.security

import ai.pipilot.core.designsystem.ConfirmDialog
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.MonoStyle
import ai.pipilot.core.designsystem.MonoText
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.SectionHeader
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusPill
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.load
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.AuditEntry
import ai.pipilot.domain.model.DeviceKeyStatus
import ai.pipilot.domain.model.Me
import ai.pipilot.domain.model.PairedDevice
import ai.pipilot.domain.model.PairingCode
import ai.pipilot.domain.model.SessionInfo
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SecurityOverview(val me: Me, val sessions: List<SessionInfo>, val devices: List<PairedDevice>, val key: DeviceKeyStatus)

class SecurityViewModel(private val repos: Repositories) : ViewModel() {
    private val _overview = MutableStateFlow<Loadable<SecurityOverview>>(Loadable.Loading)
    val overview: StateFlow<Loadable<SecurityOverview>> = _overview.asStateFlow()
    private val _audit = MutableStateFlow<List<AuditEntry>>(emptyList())
    val audit: StateFlow<List<AuditEntry>> = _audit.asStateFlow()
    private val _auditEnd = MutableStateFlow(false)
    val auditEnd: StateFlow<Boolean> = _auditEnd.asStateFlow()
    private val _code = MutableStateFlow<PairingCode?>(null)
    val code: StateFlow<PairingCode?> = _code.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    init { refresh(); loadAudit(reset = true) }

    fun refresh() {
        viewModelScope.launch {
            _overview.load {
                val me = repos.session.me()
                val owner = me.can("devices:manage")
                SecurityOverview(
                    me,
                    if (owner) repos.security.sessions() else emptyList(),
                    if (owner) repos.security.devices() else emptyList(),
                    repos.approvals.deviceKeyStatus(),
                )
            }
        }
    }

    fun loadAudit(reset: Boolean = false) {
        viewModelScope.launch {
            val before = if (reset) null else _audit.value.lastOrNull()?.ts
            runCatching { repos.security.audit(100, before) }.onSuccess { page ->
                _audit.value = if (reset) page else _audit.value + page
                _auditEnd.value = page.size < 100
            }.onFailure { _message.value = it.userMessage() }
        }
    }

    private fun op(done: String, block: suspend () -> Unit) {
        viewModelScope.launch { runCatching { block() }.onSuccess { _message.value = done; refresh() }.onFailure { _message.value = it.userMessage() } }
    }

    fun revokeSession(s: SessionInfo) = op("Session revoked") { repos.security.revokeSession(s.id) }
    fun revokeDevice(d: PairedDevice) = op("${d.name} revoked: its tokens no longer work") { repos.security.revokeDevice(d.id) }
    fun registerKey() = op("Approval key registered. Approvals now require your fingerprint on this phone.") { repos.approvals.registerDeviceKey() }
    fun createCode(role: String) { viewModelScope.launch { runCatching { repos.security.createPairingCode(role) }.onSuccess { _code.value = it }.onFailure { _message.value = it.userMessage() } } }
    fun closeCode() { _code.value = null }
    fun dismiss() { _message.value = null }
}

@Composable
fun SecurityScreen(vm: SecurityViewModel, onBack: (() -> Unit)? = null) {
    val ov by vm.overview.collectAsStateWithLifecycle()
    val audit by vm.audit.collectAsStateWithLifecycle()
    val auditEnd by vm.auditEnd.collectAsStateWithLifecycle()
    val code by vm.code.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    var tab by remember { mutableIntStateOf(0) }
    var revokeDev by remember { mutableStateOf<PairedDevice?>(null) }
    var revokeSess by remember { mutableStateOf<SessionInfo?>(null) }

    Scaffold(containerColor = PiTheme.colors.background, topBar = { PiTopBar("Security center", onBack = onBack) }) { pad ->
        LoadableContent(ov, onRetry = vm::refresh, onRefresh = vm::refresh, modifier = Modifier.padding(pad)) { o ->
            Column {
                TabRow(selectedTabIndex = tab, containerColor = PiTheme.colors.background) {
                    listOf("Overview", "Devices", "Audit log").forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
                }
                msg?.let { ErrorBanner(it, Modifier.padding(12.dp), onDismiss = vm::dismiss) }
                LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item { }
                    when (tab) {
                        0 -> {
                            item {
                                PiCard(Modifier.fillMaxWidth()) {
                                    Text("This device", style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary)
                                    KeyValueRow("Name", o.me.deviceName ?: Fmt.NA, mono = false)
                                    KeyValueRow("Role", o.me.role)
                                    KeyValueRow("Device ID", o.me.deviceId.take(8) + "…")
                                }
                            }
                            item {
                                PiCard(Modifier.fillMaxWidth()) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("Approval signing key", style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary, modifier = Modifier.weight(1f))
                                        StatusPill(if (o.key.registered) "registered" else "not set", if (o.key.registered) Severity.Healthy else Severity.Warning)
                                    }
                                    Text(
                                        "Approving deployments, rollbacks and restores signs the exact plan with a key stored in this phone's secure hardware, unlocked by your fingerprint. " +
                                            if (o.key.signatureRequired) "The Pi rejects unsigned approvals." else "Signatures are currently optional on the Pi.",
                                        style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary, modifier = Modifier.padding(vertical = 6.dp),
                                    )
                                    if (!o.key.registered) Button(onClick = vm::registerKey) { Text("Register this phone's key") }
                                    else if (o.me.role == "owner") OutlinedButton(onClick = vm::registerKey) { Text("Replace key with this phone's") }
                                }
                            }
                            item {
                                PiCard(Modifier.fillMaxWidth()) {
                                    Text("Capabilities", style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary)
                                    Text(o.me.capabilities.sorted().joinToString("  "), style = MonoStyle, color = PiTheme.colors.textSecondary, modifier = Modifier.padding(top = 4.dp))
                                }
                            }
                            if (o.me.can("devices:manage")) item {
                                SectionHeader("Pair another device")
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { vm.createCode("viewer") }) { Text("Viewer code") }
                                    OutlinedButton(onClick = { vm.createCode("operator") }) { Text("Operator code") }
                                    OutlinedButton(onClick = { vm.createCode("owner") }) { Text("Owner code") }
                                }
                            }
                        }
                        1 -> {
                            if (!o.me.can("devices:manage")) item { Text("Only owners can manage devices.", color = PiTheme.colors.textSecondary) }
                            item { SectionHeader("Paired devices (${o.devices.count { it.revokedAt == null }})") }
                            items(o.devices, key = { it.id }) { d ->
                                PiCard(Modifier.fillMaxWidth()) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(d.name + if (d.id == o.me.deviceId) " (this phone)" else "", color = PiTheme.colors.textPrimary, style = MaterialTheme.typography.titleMedium)
                                            Text("${d.role} · ${d.platform ?: "?"} · paired ${Fmt.dateTime(d.createdAt)}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted)
                                            Text("last seen ${Fmt.ago(d.lastSeenAt)}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted)
                                        }
                                        if (d.revokedAt != null) StatusPill("revoked", Severity.Neutral)
                                        else if (d.id != o.me.deviceId) TextButton(onClick = { revokeDev = d }) { Text("Revoke", color = PiTheme.colors.critical) }
                                    }
                                }
                            }
                            item { SectionHeader("Active sessions (${o.sessions.size})") }
                            items(o.sessions, key = { it.id }) { s ->
                                PiCard(Modifier.fillMaxWidth()) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(o.devices.firstOrNull { it.id == s.deviceId }?.name ?: s.deviceId ?: "?", color = PiTheme.colors.textPrimary)
                                            Text("${s.ip ?: "?"} · since ${Fmt.dateTime(s.createdAt)} · expires ${Fmt.dateTime(s.expiresAt)}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted)
                                        }
                                        if (s.id == o.me.sessionId) StatusPill("current", Severity.Info)
                                        else TextButton(onClick = { revokeSess = s }) { Text("End", color = PiTheme.colors.critical) }
                                    }
                                }
                            }
                        }
                        else -> {
                            items(audit, key = { it.id }) { a -> AuditRow(a) }
                            if (!auditEnd && audit.isNotEmpty()) item { TextButton(onClick = { vm.loadAudit() }) { Text("Load older") } }
                        }
                    }
                }
            }
        }
    }

    code?.let { c -> PairingCodeDialog(c, vm::closeCode) }
    revokeDev?.let { d -> ConfirmDialog("Revoke ${d.name}?", "All its sessions end immediately and it must be paired again.", "Revoke", onConfirm = { vm.revokeDevice(d); revokeDev = null }, onDismiss = { revokeDev = null }) }
    revokeSess?.let { s -> ConfirmDialog("End session?", "The device will need to refresh or re-pair.", "End session", onConfirm = { vm.revokeSession(s); revokeSess = null }, onDismiss = { revokeSess = null }) }
}

@Composable
private fun AuditRow(a: AuditEntry) {
    val sev = when (a.outcome) { "success" -> Severity.Healthy; "denied" -> Severity.Warning; else -> Severity.Critical }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            MonoText(a.action, Modifier.weight(1f))
            StatusPill(a.outcome, sev)
        }
        Text("${Fmt.dateTime(a.ts)} · ${a.actorType}${a.actorId?.let { ":" + it.take(8) } ?: ""}${a.resource?.let { " → $it" } ?: ""}${a.ip?.let { " · $it" } ?: ""}",
            style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
        a.detail?.takeIf { it.isNotBlank() && it != "null" }?.let { Text(it.take(300), style = MonoStyle, color = PiTheme.colors.textSecondary) }
    }
}

@Composable
private fun PairingCodeDialog(c: PairingCode, onDismiss: () -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(c.code) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    val left = ((c.expiresAt - now) / 1000).coerceAtLeast(0)
    AlertDialog(onDismissRequest = onDismiss, containerColor = PiTheme.colors.surfaceRaised, title = { Text("Pairing code (${c.role})") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(c.code, style = MonoStyle.copy(fontSize = 34.sp), color = PiTheme.colors.accent)
                Text(if (left > 0) "Expires in ${Fmt.duration(left.toDouble())} · single use" else "Expired", color = PiTheme.colors.textSecondary)
                Text("Enter it in PiPilot on the new device. Only share it over a channel you trust.", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } })
}
