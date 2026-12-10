package ai.pipilot.feature.services

import ai.pipilot.core.designsystem.ConfirmDialog
import ai.pipilot.core.designsystem.EmptyState
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.MonoText
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.SectionHeader
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusPill
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.StateStyle
import ai.pipilot.core.ui.load
import ai.pipilot.core.ui.loadOptional
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.DiscoveredService
import ai.pipilot.domain.model.LogLine
import ai.pipilot.domain.model.ServiceEntry
import ai.pipilot.domain.repository.Repositories
import ai.pipilot.domain.repository.userMessage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import kotlinx.coroutines.launch

class ServicesViewModel(private val repos: Repositories) : ViewModel() {
    private val _list = MutableStateFlow<Loadable<List<ServiceEntry>>>(Loadable.Loading)
    val list: StateFlow<Loadable<List<ServiceEntry>>> = _list.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    val busy: StateFlow<Set<String>> = _busy.asStateFlow()
    private val _logs = MutableStateFlow<Loadable<List<LogLine>>?>(null)
    val logs: StateFlow<Loadable<List<LogLine>>?> = _logs.asStateFlow()
    private val _discovered = MutableStateFlow<Loadable<List<DiscoveredService>>?>(null)
    val discovered: StateFlow<Loadable<List<DiscoveredService>>?> = _discovered.asStateFlow()

    init {
        refresh()
        viewModelScope.launch { repos.realtime.events("services.status").collect { refresh() } }
    }

    fun refresh() { viewModelScope.launch { _list.load { repos.services.list() } } }
    fun dismiss() { _message.value = null }
    private val _adding = MutableStateFlow(false)
    val adding: StateFlow<Boolean> = _adding.asStateFlow()

    fun action(s: ServiceEntry, action: String) {
        if (s.id in _busy.value) return
        _busy.value += s.id
        viewModelScope.launch {
            runCatching { repos.services.action(s.id, action) }
                .onSuccess { _message.value = "${s.title}: $action done (${it.status?.normalized ?: "unknown"})"; refresh() }
                .onFailure { _message.value = it.userMessage() }
            _busy.value -= s.id
        }
    }

    fun loadLogs(s: ServiceEntry) { viewModelScope.launch { _logs.loadOptional { repos.services.logs(s.id, 200) } } }
    fun closeLogs() { _logs.value = null }

    fun discover(kind: String) { viewModelScope.launch { _discovered.loadOptional { repos.services.discover(kind) } } }
    fun closeDiscover() { _discovered.value = null }

    /** One tap: add every PM2 process and Docker container as view-only. Registration never touches the service itself. */
    fun addMyApps() {
        if (_adding.value) return
        _adding.value = true
        viewModelScope.launch {
            var added = 0
            val problems = mutableListOf<String>()
            for (kind in listOf("pm2", "docker")) {
                runCatching {
                    repos.services.discover(kind).filterNot { it.registered }.forEach {
                        repos.services.register(kind, it.ref, "external", emptyList(), protected = true)
                        added++
                    }
                }.onFailure { problems += "$kind: ${it.userMessage()}" }
            }
            val summary = if (added > 0) "Added $added as view-only." else "No new PM2 apps or containers found. Use + to add a systemd service."
            _message.value = (listOf(summary) + problems).joinToString("\n")
            _adding.value = false
            refresh()
        }
    }

    fun register(kind: String, ref: String, perms: List<String>) {
        viewModelScope.launch {
            runCatching { repos.services.register(kind, ref, "external", perms, protected = perms.isEmpty()) }
                .onSuccess { _message.value = "Registered ${it.title}"; _discovered.value = null; refresh() }
                .onFailure { _message.value = it.userMessage() }
        }
    }

    fun unregister(s: ServiceEntry) {
        viewModelScope.launch {
            runCatching { repos.services.unregister(s.id) }.onSuccess { _message.value = "Removed ${s.title} from the registry (the service itself is untouched)"; refresh() }
                .onFailure { _message.value = it.userMessage() }
        }
    }
}

@Composable
fun ServicesScreen(vm: ServicesViewModel, onBack: (() -> Unit)? = null) {
    val list by vm.list.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val logs by vm.logs.collectAsStateWithLifecycle()
    val discovered by vm.discovered.collectAsStateWithLifecycle()
    val adding by vm.adding.collectAsStateWithLifecycle()
    var filter by remember { mutableStateOf("all") }
    var confirm by remember { mutableStateOf<Pair<ServiceEntry, String>?>(null) }
    var logsFor by remember { mutableStateOf<ServiceEntry?>(null) }
    var discoverKind by remember { mutableStateOf<String?>(null) }

    Scaffold(containerColor = PiTheme.colors.background, topBar = {
        PiTopBar("Services", subtitle = "systemd · PM2 · Docker (registered)", onBack = onBack) {
            IconButton(onClick = { discoverKind = "systemd"; vm.discover("systemd") }) { Icon(Icons.Outlined.Add, "Register a service") }
            IconButton(onClick = vm::refresh) { Icon(Icons.Outlined.Refresh, "Refresh") }
        }
    }) { pad ->
        LoadableContent(list, onRetry = vm::refresh, onRefresh = vm::refresh, modifier = Modifier.padding(pad)) { all ->
            val shown = all.filter { filter == "all" || it.kind == filter || (filter == "failed" && it.status?.normalized == "failed") }
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item {
                    msg?.let { ErrorBanner(it, Modifier.padding(top = 8.dp), onDismiss = vm::dismiss) }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 8.dp)) {
                        listOf("all", "systemd", "pm2", "docker", "failed").forEach { f -> FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(f) }) }
                    }
                }
                if (all.isEmpty()) item {
                    EmptyState(
                        "No services added yet",
                        body = "PiPilot only shows services you add to it. Adding one never changes or restarts it.",
                        action = { Button(onClick = vm::addMyApps, enabled = !adding) { Text(if (adding) "Adding…" else "Add my apps (PM2 + Docker)") } },
                    )
                }
                else if (shown.isEmpty()) item { EmptyState("Nothing matches this filter") }
                items(shown, key = { it.id }) { s ->
                    ServiceCard(s, s.id in busy, onAction = { a -> confirm = s to a }, onLogs = { logsFor = s; vm.loadLogs(s) }, onUnregister = { vm.unregister(s) })
                }
            }
        }
    }

    confirm?.let { (s, a) ->
        ConfirmDialog(
            title = "${a.replaceFirstChar { it.uppercase() }} ${s.title}?",
            message = "This runs `$a` on ${s.kind} ${s.ref}." + if (a == "stop") " Dependent apps may become unavailable." else "",
            confirmLabel = a.replaceFirstChar { it.uppercase() }, destructive = a in setOf("stop", "disable", "restart"),
            onConfirm = { vm.action(s, a); confirm = null }, onDismiss = { confirm = null },
        )
    }
    logs?.let { l ->
        AlertDialog(onDismissRequest = { vm.closeLogs(); logsFor = null }, containerColor = PiTheme.colors.surfaceRaised,
            title = { Text("Logs · ${logsFor?.title ?: ""}") },
            text = {
                when (l) {
                    Loadable.Loading -> Text("Loading…")
                    is Loadable.Failed -> Text(l.message, color = PiTheme.colors.critical)
                    is Loadable.Ready -> LazyColumn { items(l.data.takeLast(200)) { line -> MonoText("${Fmt.time(line.ts)} ${line.message}", color = if (line.level in setOf("error", "crit", "emerg", "alert")) PiTheme.colors.critical else PiTheme.colors.textPrimary) } }
                }
            },
            confirmButton = { TextButton(onClick = { vm.closeLogs(); logsFor = null }) { Text("Close") } })
    }
    discovered?.let { d ->
        DiscoverDialog(discoverKind ?: "systemd", d, onKind = { discoverKind = it; vm.discover(it) }, onRegister = { ref, perms -> vm.register(discoverKind ?: "systemd", ref, perms) }, onDismiss = { vm.closeDiscover(); discoverKind = null })
    }
}

@Composable
private fun ServiceCard(s: ServiceEntry, busy: Boolean, onAction: (String) -> Unit, onLogs: () -> Unit, onUnregister: () -> Unit) {
    val c = PiTheme.colors
    val st = s.status
    PiCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(s.title, style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
                    if (s.protected) { Spacer(Modifier.width(6.dp)); Icon(Icons.Outlined.Lock, "Protected", tint = c.warning, modifier = Modifier.padding(top = 2.dp)) }
                }
                Text("${s.kind} · ${s.ref}", style = MaterialTheme.typography.bodySmall, color = c.textMuted)
            }
            StatusPill(st?.normalized ?: (if (s.statusError != null) "error" else "unknown"), st?.let { StateStyle.forService(it.normalized) } ?: Severity.Critical)
        }
        st?.description?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp)) }
        s.statusError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.critical) }
        if (st != null) {
            Spacer(Modifier.padding(top = 4.dp))
            (st.mainPid ?: st.pid)?.takeIf { it > 0 }?.let { KeyValueRow("PID", it.toString()) }
            st.memoryBytes?.let { KeyValueRow("Memory", Fmt.bytes(it)) }
            (st.restarts ?: st.restartCount)?.let { KeyValueRow("Restarts", it.toString()) }
            st.since?.let { KeyValueRow("Since", it, mono = false) }
            st.enabled?.let { KeyValueRow("Enabled", it) }
            if (st.unexpectedExit == true) Text("Exited unexpectedly", color = c.critical, style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val allowed = if (s.protected) emptyList() else s.permissions.filter { it in setOf("start", "stop", "restart") }
            allowed.forEach { a -> OutlinedButton(onClick = { onAction(a) }, enabled = !busy) { Text(a) } }
            OutlinedButton(onClick = onLogs) { Text("Logs") }
            if (s.owner == "external") TextButton(onClick = onUnregister) { Text("Unregister", color = c.textMuted) }
        }
        if (s.protected) Text("Protected: PiPilot only observes this service.", style = MaterialTheme.typography.labelSmall, color = c.textMuted)
    }
}

@Composable
private fun DiscoverDialog(kind: String, state: Loadable<List<DiscoveredService>>, onKind: (String) -> Unit, onRegister: (String, List<String>) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<DiscoveredService?>(null) }
    AlertDialog(onDismissRequest = onDismiss, containerColor = PiTheme.colors.surfaceRaised, title = { Text("Register existing service") },
        text = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("systemd", "pm2", "docker").forEach { k -> FilterChip(selected = k == kind, onClick = { onKind(k) }, label = { Text(k) }) } }
                OutlinedTextField(query, { query = it }, label = { Text("Filter") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                when (state) {
                    Loadable.Loading -> Text("Discovering…")
                    is Loadable.Failed -> Text(state.message, color = PiTheme.colors.critical)
                    is Loadable.Ready -> LazyColumn(Modifier.padding(top = 6.dp)) {
                        items(state.data.filter { query.isBlank() || it.ref.contains(query, true) }) { d ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    MonoText(d.ref)
                                    Text(listOfNotNull(d.active ?: d.status ?: d.state, d.description ?: d.image).joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted)
                                }
                                if (d.registered) Text("added", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.healthy)
                                else TextButton(onClick = { pending = d }) { Text("Add") }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } })
    pending?.let { d ->
        AlertDialog(onDismissRequest = { pending = null }, containerColor = PiTheme.colors.surfaceRaised, title = { Text("Register ${d.ref}") },
            text = { Text("Monitor only (protected) is recommended for production services. Allowing actions lets owners start/stop/restart it from PiPilot.") },
            confirmButton = { TextButton(onClick = { onRegister(d.ref, emptyList()); pending = null }) { Text("Monitor only") } },
            dismissButton = { TextButton(onClick = { onRegister(d.ref, listOf("start", "stop", "restart")); pending = null }) { Text("Allow actions") } })
    }
}
