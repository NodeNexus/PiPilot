package ai.pipilot.app.ui

import ai.pipilot.domain.model.AlertItem
import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.model.Snapshot
import ai.pipilot.domain.repository.ConnectionState
import ai.pipilot.domain.repository.Repositories
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** Everything the persistent shell (header, notification panel, status bar) shows. All values come from the agent. */
class ShellViewModel(private val repos: Repositories) : ViewModel() {
    val connection: StateFlow<ConnectionState> = repos.realtime.state
    private val _snapshot = MutableStateFlow<Snapshot?>(null)
    val snapshot: StateFlow<Snapshot?> = _snapshot.asStateFlow()
    private val _lastTelemetryAt = MutableStateFlow<Long?>(null)
    val lastTelemetryAt: StateFlow<Long?> = _lastTelemetryAt.asStateFlow()
    private val _alerts = MutableStateFlow<List<AlertItem>>(emptyList())
    val alerts: StateFlow<List<AlertItem>> = _alerts.asStateFlow()
    private val _approvals = MutableStateFlow<List<Approval>>(emptyList())
    val approvals: StateFlow<List<Approval>> = _approvals.asStateFlow()
    private val _activeTasks = MutableStateFlow<Int?>(null)
    val activeTasks: StateFlow<Int?> = _activeTasks.asStateFlow()
    private val _agentVersion = MutableStateFlow<String?>(null)
    val agentVersion: StateFlow<String?> = _agentVersion.asStateFlow()

    init {
        viewModelScope.launch {
            runCatching { repos.system.snapshot() }.onSuccess { _snapshot.value = it; _lastTelemetryAt.value = it.ts }
            repos.system.liveSnapshots().collect { _snapshot.value = it; _lastTelemetryAt.value = it.ts }
        }
        viewModelScope.launch {
            val url = repos.session.server.value?.baseUrl ?: return@launch
            runCatching { repos.session.checkReachable(url) }.onSuccess { _agentVersion.value = it.version }
        }
        refresh()
        viewModelScope.launch { merge(repos.alerts.live(), repos.approvals.changes(), repos.jobs.updates()).collect { refresh() } }
    }

    fun refresh() {
        viewModelScope.launch { runCatching { repos.alerts.alerts(openOnly = true) }.onSuccess { _alerts.value = it } }
        viewModelScope.launch { runCatching { repos.approvals.list("pending") }.onSuccess { _approvals.value = it } }
        viewModelScope.launch { runCatching { repos.jobs.list() }.onSuccess { jobs -> _activeTasks.value = jobs.count { !it.done } } }
    }
}
