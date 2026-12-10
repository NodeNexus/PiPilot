package ai.pipilot.feature.docker

import ai.pipilot.core.designsystem.ConfirmDialog
import ai.pipilot.core.designsystem.EmptyState
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.MetricTile
import ai.pipilot.core.designsystem.MonoText
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.SectionHeader
import ai.pipilot.core.designsystem.StatusPill
import ai.pipilot.core.designsystem.severityFor
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.StateStyle
import ai.pipilot.core.ui.load
import ai.pipilot.core.ui.loadOptional
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.ContainerDetail
import ai.pipilot.domain.model.ContainerStats
import ai.pipilot.domain.model.ContainerSummary
import ai.pipilot.domain.model.DockerImage
import ai.pipilot.domain.model.DockerInfo
import ai.pipilot.domain.model.DockerVolume
import ai.pipilot.domain.model.LogLine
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
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class DockerOverview(val info: DockerInfo, val containers: List<ContainerSummary>, val images: List<DockerImage>, val volumes: List<DockerVolume>)

class DockerViewModel(private val repos: Repositories) : ViewModel() {
    private val _overview = MutableStateFlow<Loadable<DockerOverview>>(Loadable.Loading)
    val overview: StateFlow<Loadable<DockerOverview>> = _overview.asStateFlow()
    private val _detail = MutableStateFlow<Loadable<ContainerDetail>?>(null)
    val detail: StateFlow<Loadable<ContainerDetail>?> = _detail.asStateFlow()
    private val _stats = MutableStateFlow<ContainerStats?>(null)
    val stats: StateFlow<ContainerStats?> = _stats.asStateFlow()
    private val _logs = MutableStateFlow<List<LogLine>>(emptyList())
    val logs: StateFlow<List<LogLine>> = _logs.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    private var statsJob: Job? = null

    init {
        refresh()
        viewModelScope.launch { repos.realtime.events("docker.events").collect { refresh() } }
    }

    fun refresh() {
        viewModelScope.launch {
            _overview.load {
                DockerOverview(repos.docker.info(), repos.docker.containers(), runCatching { repos.docker.images() }.getOrDefault(emptyList()), runCatching { repos.docker.volumes() }.getOrDefault(emptyList()))
            }
        }
    }

    fun open(c: ContainerSummary) {
        _detail.value = Loadable.Loading
        _stats.value = null
        _logs.value = emptyList()
        viewModelScope.launch { _detail.loadOptional { repos.docker.container(c.name) } }
        if (c.registered) viewModelScope.launch { runCatching { repos.docker.logs(c.name, 150) }.onSuccess { _logs.value = it } }
        statsJob?.cancel()
        if (c.state == "running") statsJob = viewModelScope.launch {
            while (isActive) { runCatching { repos.docker.stats(c.name) }.onSuccess { _stats.value = it }; delay(3000) }
        }
    }

    fun close() { statsJob?.cancel(); _detail.value = null }
    fun dismiss() { _message.value = null }

    fun action(name: String, action: String) {
        _busy.value = true
        viewModelScope.launch {
            runCatching { repos.docker.action(name, action) }.onSuccess { _message.value = "$name: $action done"; refresh() }.onFailure { _message.value = it.userMessage() }
            _busy.value = false
        }
    }

    override fun onCleared() { statsJob?.cancel() }
}

@Composable
fun DockerScreen(vm: DockerViewModel, onBack: (() -> Unit)? = null) {
    val ov by vm.overview.collectAsStateWithLifecycle()
    val detail by vm.detail.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    var tab by remember { mutableIntStateOf(0) }
    if (detail != null) { ContainerScreen(vm, onBack = vm::close); return }
    Scaffold(containerColor = PiTheme.colors.background, topBar = {
        PiTopBar("Docker", subtitle = ov.valueOrNull?.info?.let { "Engine ${it.version ?: "?"} · ${it.running}/${it.containers} running" }, onBack = onBack) {
            IconButton(onClick = vm::refresh) { Icon(Icons.Outlined.Refresh, "Refresh") }
        }
    }) { pad ->
        LoadableContent(ov, onRetry = vm::refresh, onRefresh = vm::refresh, modifier = Modifier.padding(pad)) { o ->
            Column {
                TabRow(selectedTabIndex = tab, containerColor = PiTheme.colors.background) {
                    listOf("Containers (${o.containers.size})", "Images (${o.images.size})", "Volumes (${o.volumes.size})").forEachIndexed { i, t ->
                        Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t, style = MaterialTheme.typography.labelLarge) })
                    }
                }
                msg?.let { ErrorBanner(it, Modifier.padding(16.dp), onDismiss = vm::dismiss) }
                LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    item { }
                    when (tab) {
                        0 -> if (o.containers.isEmpty()) item { EmptyState("No containers") } else items(o.containers, key = { it.id }) { c ->
                            PiCard(Modifier.fillMaxWidth(), onClick = { vm.open(c) }) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(c.name, style = MaterialTheme.typography.titleMedium, color = PiTheme.colors.textPrimary)
                                        MonoText(c.image, color = PiTheme.colors.textMuted)
                                    }
                                    StatusPill(c.state, StateStyle.forContainer(c.state))
                                }
                                Text(listOfNotNull(c.status, c.ports.filter { it.publicPort != null }.joinToString { "${it.publicPort}→${it.privatePort}" }.ifEmpty { null },
                                    if (c.managedByPipilot) "managed by PiPilot" else if (c.registered) (if (c.protected) "registered · protected" else "registered") else "unregistered").joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary)
                            }
                        }
                        1 -> items(o.images, key = { it.id }) { img ->
                            PiCard(Modifier.fillMaxWidth()) {
                                MonoText(img.tags.firstOrNull() ?: img.id.take(19))
                                Text("${Fmt.bytes(img.size)} · ${Fmt.dateTime(img.created * 1000)}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary)
                            }
                        }
                        else -> items(o.volumes, key = { it.name }) { v ->
                            PiCard(Modifier.fillMaxWidth()) {
                                MonoText(v.name)
                                Text(listOfNotNull(v.driver, v.createdAt).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContainerScreen(vm: DockerViewModel, onBack: () -> Unit) {
    val d by vm.detail.collectAsStateWithLifecycle()
    val stats by vm.stats.collectAsStateWithLifecycle()
    val logs by vm.logs.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val msg by vm.message.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf<String?>(null) }
    val state = d ?: return
    Scaffold(containerColor = PiTheme.colors.background, topBar = { PiTopBar(state.valueOrNull?.name ?: "Container", onBack = onBack) }) { pad ->
        LoadableContent(state, onRetry = onBack, modifier = Modifier.padding(pad)) { c ->
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    msg?.let { ErrorBanner(it, onDismiss = vm::dismiss) }
                    val status = (c.state?.get("Status") as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "unknown"
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                        StatusPill(status, StateStyle.forContainer(status))
                        Text("  ${c.image ?: ""}", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textSecondary)
                    }
                }
                stats?.let { s ->
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            MetricTile("CPU", Fmt.pct(s.cpuPercent, 1), Modifier.weight(1f), severity = severityFor(s.cpuPercent, 75.0, 90.0))
                            val memPct = if (s.memoryBytes != null && (s.memoryLimitBytes ?: 0) > 0) s.memoryBytes!! * 100.0 / s.memoryLimitBytes!! else null
                            MetricTile("Memory", Fmt.bytes(s.memoryBytes), Modifier.weight(1f), subtitle = "limit ${Fmt.bytes(s.memoryLimitBytes)}", fraction = memPct?.let { (it / 100).toFloat() }, severity = severityFor(memPct, 80.0, 95.0))
                        }
                    }
                }
                item {
                    val allowed = if (c.protected) emptyList() else c.permissions.filter { it in setOf("start", "stop", "restart") }
                    if (allowed.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { allowed.forEach { a -> OutlinedButton(onClick = { confirm = a }, enabled = !busy) { Text(a) } } }
                    else Text(if (c.registered) "Protected: actions are disabled for this container." else "Not registered: register it under Services to see logs or allow actions.", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted)
                }
                item {
                    SectionHeader("Details")
                    PiCard(Modifier.fillMaxWidth()) {
                        KeyValueRow("ID", c.id.take(12))
                        KeyValueRow("Created", c.created ?: Fmt.NA)
                        KeyValueRow("Restarts", c.restartCount?.toString() ?: Fmt.NA)
                        KeyValueRow("Restart policy", (c.restartPolicy?.get("Name") as? kotlinx.serialization.json.JsonPrimitive)?.content ?: Fmt.NA)
                        KeyValueRow("Networks", c.networks.joinToString().ifEmpty { Fmt.NA })
                        c.resources?.let { r ->
                            KeyValueRow("Memory limit", if (r.memory > 0) Fmt.bytes(r.memory) else "none")
                            KeyValueRow("CPU limit", if (r.nanoCpus > 0) "%.2f".format(r.nanoCpus / 1e9) else "none")
                        }
                        KeyValueRow("Env vars", "${c.envVarCount} (values hidden)")
                    }
                }
                if (c.mounts.isNotEmpty()) item {
                    SectionHeader("Mounts")
                    PiCard(Modifier.fillMaxWidth()) { c.mounts.forEach { m -> MonoText("${m.source ?: m.name ?: "?"} → ${m.destination} ${if (m.rw == false) "(ro)" else ""}") } }
                }
                if (logs.isNotEmpty()) {
                    item { SectionHeader("Recent logs") }
                    items(logs.takeLast(150)) { l -> MonoText(l.message, color = if (l.level == "error") PiTheme.colors.critical else PiTheme.colors.textSecondary) }
                }
            }
        }
    }
    confirm?.let { a ->
        ConfirmDialog("${a.replaceFirstChar { it.uppercase() }} container?", "Runs docker $a on ${state.valueOrNull?.name}.", a.replaceFirstChar { it.uppercase() },
            onConfirm = { state.valueOrNull?.let { vm.action(it.name, a) }; confirm = null }, onDismiss = { confirm = null }, destructive = a != "start")
    }
}
