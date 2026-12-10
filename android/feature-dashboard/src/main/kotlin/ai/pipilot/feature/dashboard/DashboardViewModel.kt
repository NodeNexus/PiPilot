package ai.pipilot.feature.dashboard

import ai.pipilot.core.ui.ApprovalController
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.load
import ai.pipilot.domain.model.AlertItem
import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.model.AuditEntry
import ai.pipilot.domain.model.ContainerSummary
import ai.pipilot.domain.model.ServiceEntry
import ai.pipilot.domain.model.MetricPoint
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

enum class HistoryRange(val label: String, val millis: Long) { LIVE("Live", 0), HOUR("1 h", 3_600_000), DAY("24 h", 86_400_000), WEEK("7 d", 7 * 86_400_000L) }

/** Running / stopped / failed tallies for the overview panels. */
data class Counts(val running: Int, val stopped: Int, val failed: Int, val other: Int) {
    val total: Int get() = running + stopped + failed + other
}

fun serviceCounts(list: List<ServiceEntry>): Counts {
    val n = list.mapNotNull { it.status?.normalized }
    // An entry whose status could not be read counts as "other", never as healthy.
    val unknown = list.size - n.size
    return Counts(n.count { it == "running" }, n.count { it == "stopped" }, n.count { it == "failed" }, n.count { it !in setOf("running", "stopped", "failed") } + unknown)
}

fun containerCounts(list: List<ContainerSummary>) = Counts(
    list.count { it.state == "running" }, list.count { it.state in setOf("exited", "created") }, list.count { it.state == "dead" },
    list.count { it.state !in setOf("running", "exited", "created", "dead") },
)

/** One live sample kept in memory for the "Live" chart (2 s resolution, last 10 minutes). */
data class LivePoint(val ts: Long, val cpu: Double?, val mem: Double?, val temp: Double?)

class DashboardViewModel(private val repos: Repositories, private val now: () -> Long = System::currentTimeMillis) : ViewModel() {
    private val _snapshot = MutableStateFlow<Loadable<Snapshot>>(Loadable.Loading)
    val snapshot: StateFlow<Loadable<Snapshot>> = _snapshot.asStateFlow()
    private val _live = MutableStateFlow<List<LivePoint>>(emptyList())
    val live: StateFlow<List<LivePoint>> = _live.asStateFlow()
    private val _range = MutableStateFlow(HistoryRange.LIVE)
    val range: StateFlow<HistoryRange> = _range.asStateFlow()
    private val _history = MutableStateFlow<Loadable<List<MetricPoint>>>(Loadable.Ready(emptyList()))
    val history: StateFlow<Loadable<List<MetricPoint>>> = _history.asStateFlow()
    private val _alerts = MutableStateFlow<List<AlertItem>>(emptyList())
    val alerts: StateFlow<List<AlertItem>> = _alerts.asStateFlow()
    private val _approvals = MutableStateFlow<List<Approval>>(emptyList())
    val approvals: StateFlow<List<Approval>> = _approvals.asStateFlow()
    private val _services = MutableStateFlow<Counts?>(null)
    val services: StateFlow<Counts?> = _services.asStateFlow()
    private val _containers = MutableStateFlow<Counts?>(null)
    val containers: StateFlow<Counts?> = _containers.asStateFlow()
    private val _events = MutableStateFlow<List<AuditEntry>>(emptyList())
    val events: StateFlow<List<AuditEntry>> = _events.asStateFlow()
    val connection: StateFlow<ConnectionState> = repos.realtime.state
    val approvalController = ApprovalController(repos.approvals, viewModelScope) { refreshSide() }

    init {
        refresh()
        viewModelScope.launch {
            repos.system.liveSnapshots().collect { s ->
                _snapshot.value = Loadable.Ready(s)
                append(LivePoint(s.ts, s.summary.cpuPercent, s.summary.memUsedPercent, s.summary.tempC))
            }
        }
        viewModelScope.launch { merge(repos.alerts.live(), repos.approvals.changes()).collect { refreshSide() } }
    }

    internal fun append(p: LivePoint) {
        val cutoff = p.ts - 10 * 60_000
        _live.value = (_live.value + p).filter { it.ts >= cutoff }.takeLast(400)
    }

    fun refresh() {
        viewModelScope.launch { _snapshot.load { repos.system.snapshot() } }
        refreshSide()
        if (_range.value != HistoryRange.LIVE) loadHistory()
    }

    private fun refreshSide() {
        viewModelScope.launch { runCatching { repos.alerts.alerts(openOnly = true) }.onSuccess { _alerts.value = it } }
        viewModelScope.launch { runCatching { repos.approvals.list("pending") }.onSuccess { _approvals.value = it } }
        // Optional panels: a failure (no Docker, no permission) hides the panel instead of showing made-up zeros.
        viewModelScope.launch { runCatching { repos.services.list() }.onSuccess { _services.value = serviceCounts(it) }.onFailure { _services.value = null } }
        viewModelScope.launch { runCatching { repos.docker.containers() }.onSuccess { _containers.value = containerCounts(it) }.onFailure { _containers.value = null } }
        viewModelScope.launch { runCatching { repos.security.audit(8) }.onSuccess { _events.value = it } }
    }

    fun setRange(r: HistoryRange) {
        _range.value = r
        if (r != HistoryRange.LIVE) loadHistory()
    }

    private fun loadHistory() {
        val r = _range.value
        val to = now()
        viewModelScope.launch { _history.load { repos.system.history(to - r.millis, to) } }
    }
}
