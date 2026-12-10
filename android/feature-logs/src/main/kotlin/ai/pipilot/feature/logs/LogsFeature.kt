package ai.pipilot.feature.logs

import ai.pipilot.core.designsystem.EmptyState
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.designsystem.MonoStyle
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.load
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.LogLine
import ai.pipilot.domain.model.LogSource
import ai.pipilot.domain.repository.Repositories
import ai.pipilot.domain.repository.userMessage
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Severity ordering used for the level filter (journald priorities). */
val LEVELS = listOf("emerg", "alert", "crit", "error", "warning", "notice", "info", "debug")

/** Keeps lines whose level is at least as severe as [min]. Pure: unit-tested. */
fun filterByLevel(lines: List<LogLine>, min: String?): List<LogLine> {
    if (min == null) return lines
    val limit = LEVELS.indexOf(min).takeIf { it >= 0 } ?: return lines
    return lines.filter { l -> (LEVELS.indexOf(l.level).takeIf { it >= 0 } ?: LEVELS.indexOf("info")) <= limit }
}

class LogsViewModel(private val repos: Repositories) : ViewModel() {
    private val _sources = MutableStateFlow<Loadable<List<LogSource>>>(Loadable.Loading)
    val sources: StateFlow<Loadable<List<LogSource>>> = _sources.asStateFlow()
    private val _source = MutableStateFlow<Pair<String, String?>?>(null)
    val source: StateFlow<Pair<String, String?>?> = _source.asStateFlow()
    private val _lines = MutableStateFlow<List<LogLine>>(emptyList())
    val lines: StateFlow<List<LogLine>> = _lines.asStateFlow()
    private val _following = MutableStateFlow(false)
    val following: StateFlow<Boolean> = _following.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()
    private var followJob: Job? = null
    var level: String? = null
    var query: String = ""

    init { viewModelScope.launch { _sources.load { repos.logs.sources() } } }

    fun reloadSources() { viewModelScope.launch { _sources.load { repos.logs.sources() } } }

    fun select(source: String, ref: String?) {
        stopFollow()
        _source.value = source to ref
        fetch()
    }

    fun fetch() {
        val (src, ref) = _source.value ?: return
        _loading.value = true
        viewModelScope.launch {
            runCatching { repos.logs.query(src, ref, 300, level, query.ifBlank { null }) }
                .onSuccess { _lines.value = it; _error.value = null }
                .onFailure { _error.value = it.userMessage() }
            _loading.value = false
        }
    }

    fun toggleFollow() { if (_following.value) stopFollow() else startFollow() }

    private fun startFollow() {
        val (src, ref) = _source.value ?: return
        _following.value = true
        followJob = viewModelScope.launch {
            try {
                repos.logs.follow(src, ref).collect { l -> _lines.value = (_lines.value + l).takeLast(2000) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) {
                _error.value = e.userMessage()
            } finally { _following.value = false }
        }
    }

    fun stopFollow() { followJob?.cancel(); followJob = null; _following.value = false }
    fun dismiss() { _error.value = null }
}

@Composable
fun levelColor(level: String): Color = when (level) {
    "emerg", "alert", "crit", "error", "err" -> PiTheme.colors.critical
    "warning", "warn" -> PiTheme.colors.warning
    "debug" -> PiTheme.colors.textMuted
    else -> PiTheme.colors.textPrimary
}

@Composable
fun LogsScreen(vm: LogsViewModel, onBack: (() -> Unit)? = null) {
    val sources by vm.sources.collectAsStateWithLifecycle()
    val sel by vm.source.collectAsStateWithLifecycle()
    val lines by vm.lines.collectAsStateWithLifecycle()
    val following by vm.following.collectAsStateWithLifecycle()
    val err by vm.error.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    var menu by remember { mutableStateOf(false) }
    var q by remember { mutableStateOf(vm.query) }
    var level by remember { mutableStateOf(vm.level) }
    val listState = rememberLazyListState()
    LaunchedEffect(lines.size, following) { if (following && lines.isNotEmpty()) listState.scrollToItem(lines.lastIndex) }

    Scaffold(containerColor = PiTheme.colors.background, topBar = {
        PiTopBar("Logs", subtitle = sel?.let { (s, r) -> if (r != null) "$s · $r" else s } ?: "Choose a source", onBack = onBack) {
            if (sel != null) IconButton(onClick = vm::toggleFollow) {
                Icon(if (following) Icons.Outlined.PauseCircle else Icons.Outlined.PlayCircle, if (following) "Stop following" else "Follow live", tint = if (following) PiTheme.colors.healthy else PiTheme.colors.textPrimary)
            }
        }
    }) { pad ->
        LoadableContent(sources, onRetry = vm::reloadSources, modifier = Modifier.padding(pad)) { srcs ->
            Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                    OutlinedButton(onClick = { menu = true }) { Text(sel?.let { (s, r) -> r ?: s } ?: "Source…") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        srcs.forEach { s ->
                            if (s.refs.isEmpty()) DropdownMenuItem(text = { Text("${s.source} — ${s.description}") }, onClick = { menu = false; vm.select(s.source, null) })
                            else s.refs.forEach { r -> DropdownMenuItem(text = { Text("${s.source}: $r") }, onClick = { menu = false; vm.select(s.source, r) }) }
                        }
                    }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(null, "error", "warning", "info", "debug").forEach { l ->
                        FilterChip(selected = level == l, onClick = { level = l; vm.level = l; vm.fetch() }, label = { Text(l ?: "all") })
                    }
                }
                OutlinedTextField(q, { q = it; vm.query = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Search text") },
                    leadingIcon = { Icon(Icons.Outlined.Search, null) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { vm.fetch() }))
                err?.let { ErrorBanner(it, Modifier.padding(vertical = 6.dp), onDismiss = vm::dismiss) }
                val shown = if (following) filterByLevel(lines, level).filter { q.isBlank() || it.message.contains(q, true) } else lines
                when {
                    sel == null -> EmptyState("Pick a log source", body = "systemd journal, registered services, PM2 apps, Docker containers and PiPilot itself.")
                    loading && shown.isEmpty() -> Text("Loading…", color = PiTheme.colors.textSecondary, modifier = Modifier.padding(12.dp))
                    shown.isEmpty() -> EmptyState("No matching lines")
                    else -> LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(top = 6.dp)) {
                        items(shown) { l ->
                            Text("${Fmt.time(l.ts)}  ${l.message}", style = MonoStyle, color = levelColor(l.level), modifier = Modifier.padding(vertical = 1.dp))
                        }
                    }
                }
            }
        }
    }
}
