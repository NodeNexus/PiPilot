package ai.pipilot.feature.processes

import ai.pipilot.core.designsystem.Cell
import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.MonoText
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.MonoStyle
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.load
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.ProcessInfo
import ai.pipilot.domain.model.ProcessList
import ai.pipilot.domain.repository.Repositories
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ProcessesViewModel(private val repos: Repositories) : ViewModel() {
    private val _list = MutableStateFlow<Loadable<ProcessList>>(Loadable.Loading)
    val list: StateFlow<Loadable<ProcessList>> = _list.asStateFlow()
    private val _sort = MutableStateFlow("cpu")
    val sort: StateFlow<String> = _sort.asStateFlow()

    init {
        viewModelScope.launch { while (isActive) { _list.load { repos.system.processes(_sort.value, 150) }; delay(5000) } }
    }

    fun refresh() { viewModelScope.launch { _list.load { repos.system.processes(_sort.value, 150) } } }
    fun setSort(s: String) { _sort.value = s; refresh() }
}

@Composable
fun ProcessesScreen(vm: ProcessesViewModel, onBack: (() -> Unit)? = null) {
    val list by vm.list.collectAsStateWithLifecycle()
    val sort by vm.sort.collectAsStateWithLifecycle()
    var q by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<ProcessInfo?>(null) }
    Scaffold(containerColor = PiTheme.colors.background, topBar = {
        PiTopBar("Processes", subtitle = list.valueOrNull?.let { "${it.total} total · refreshes every 5 s" }, onBack = onBack) {
            IconButton(onClick = vm::refresh) { Icon(Icons.Outlined.Refresh, "Refresh") }
        }
    }) { pad ->
        LoadableContent(list, onRetry = vm::refresh, modifier = Modifier.padding(pad)) { pl ->
            Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                    listOf("cpu" to "CPU", "memory" to "Memory").forEach { (k, l) -> FilterChip(selected = sort == k, onClick = { vm.setSort(k) }, label = { Text(l) }) }
                }
                OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Filter by name, user or command") })
                ai.pipilot.core.designsystem.TableHeader(listOf(ai.pipilot.core.designsystem.Col("PID", 0.15f), ai.pipilot.core.designsystem.Col("Name", 0.35f), ai.pipilot.core.designsystem.Col("User", 0.2f), ai.pipilot.core.designsystem.Col("CPU", 0.13f), ai.pipilot.core.designsystem.Col("RSS", 0.17f)), Modifier.padding(top = 6.dp))
                val shown = pl.processes.filter { q.isBlank() || it.name.contains(q, true) || (it.user ?: "").contains(q, true) || (it.command ?: "").contains(q, true) }
                LazyColumn(Modifier.fillMaxSize()) {
                    items(shown, key = { it.pid }) { p ->
                        ai.pipilot.core.designsystem.TableRow(onClick = { selected = p }) {
                            Cell(p.pid.toString(), 0.15f, mono = true, color = PiTheme.colors.textMuted)
                            Cell(p.name, 0.35f, mono = true)
                            Cell(p.user ?: p.uid?.toString() ?: Fmt.NA, 0.2f, mono = true, color = PiTheme.colors.textSecondary)
                            Cell(Fmt.pct(p.cpuPercent, 1), 0.13f, mono = true, color = if ((p.cpuPercent ?: 0.0) > 50) PiTheme.colors.warning else PiTheme.colors.textPrimary)
                            Cell(Fmt.bytes(p.rssBytes), 0.17f, mono = true)
                        }
                    }
                }
            }
        }
    }
    selected?.let { p ->
        AlertDialog(onDismissRequest = { selected = null }, containerColor = PiTheme.colors.surface, title = { Text("${p.name} (${p.pid})") },
            text = {
                Column {
                    KeyValueRow("Parent PID", p.ppid?.toString() ?: Fmt.NA)
                    KeyValueRow("User", p.user ?: p.uid?.toString() ?: Fmt.NA)
                    KeyValueRow("State", p.state ?: Fmt.NA)
                    KeyValueRow("Threads", p.threads?.toString() ?: Fmt.NA)
                    KeyValueRow("CPU", Fmt.pct(p.cpuPercent, 1))
                    KeyValueRow("Memory (RSS)", Fmt.bytes(p.rssBytes))
                    KeyValueRow("Started", Fmt.dateTime(p.startTime))
                    PiCard(Modifier.fillMaxWidth().padding(top = 8.dp)) { MonoText(p.command ?: "(kernel thread)") }
                    Text("PiPilot is read-only for processes: manage services from the Services screen.", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted, modifier = Modifier.padding(top = 8.dp).width(280.dp))
                }
            },
            confirmButton = { TextButton(onClick = { selected = null }) { Text("Close") } })
    }
}
