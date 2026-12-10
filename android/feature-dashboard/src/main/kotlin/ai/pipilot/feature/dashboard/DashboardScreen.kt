package ai.pipilot.feature.dashboard

import ai.pipilot.core.designsystem.Cell
import ai.pipilot.core.designsystem.ChartSeries
import ai.pipilot.core.designsystem.Col
import ai.pipilot.core.designsystem.ErrorBanner
import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.LinearMeter
import ai.pipilot.core.designsystem.MetricStyle
import ai.pipilot.core.designsystem.MonoStyle
import ai.pipilot.core.designsystem.PageHeader
import ai.pipilot.core.designsystem.Panel
import ai.pipilot.core.designsystem.PiCard
import ai.pipilot.core.designsystem.PiDims
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.ResourceBar
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusBadge
import ai.pipilot.core.designsystem.StatusDot
import ai.pipilot.core.designsystem.TableHeader
import ai.pipilot.core.designsystem.TableRow
import ai.pipilot.core.designsystem.TimeSeriesChart
import ai.pipilot.core.designsystem.color
import ai.pipilot.core.designsystem.severityFor
import ai.pipilot.core.ui.ApprovalCard
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.StateStyle
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.AlertItem
import ai.pipilot.domain.model.AuditEntry
import ai.pipilot.domain.model.Snapshot
import ai.pipilot.domain.repository.ConnectionState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(vm: DashboardViewModel, onNavigate: (String) -> Unit) {
    val snap by vm.snapshot.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val range by vm.range.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val alerts by vm.alerts.collectAsStateWithLifecycle()
    val approvals by vm.approvals.collectAsStateWithLifecycle()
    val conn by vm.connection.collectAsStateWithLifecycle()
    val busy by vm.approvalController.busy.collectAsStateWithLifecycle()
    val msg by vm.approvalController.message.collectAsStateWithLifecycle()
    val services by vm.services.collectAsStateWithLifecycle()
    val containers by vm.containers.collectAsStateWithLifecycle()
    val events by vm.events.collectAsStateWithLifecycle()

    LoadableContent(snap, onRetry = vm::refresh, onRefresh = vm::refresh) { s ->
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 640.dp
            val gap = PiDims.gapLg
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(PiDims.pagePadding), verticalArrangement = Arrangement.spacedBy(gap)) {
                SystemHeader(s, vm::refresh)
                if (conn != ConnectionState.CONNECTED) ErrorBanner("Live updates ${connLabel(conn).lowercase()}; showing the last received data.")
                msg?.let { ErrorBanner(it, onDismiss = vm.approvalController::dismissMessage) }
                if (approvals.isNotEmpty()) Panel("Pending approvals (${approvals.size})", trailing = { if (approvals.size > 3) TextButton(onClick = { onNavigate("deployments") }) { Text("All") } }) {
                    approvals.take(3).forEach { a -> ApprovalCard(a, a.id in busy, onApprove = { vm.approvalController.decide(a, true) }, onReject = { vm.approvalController.decide(a, false) }) }
                }
                Panel("Trends", trailing = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        HistoryRange.entries.forEach { r -> RangeChip(r.label, r == range) { vm.setRange(r) } }
                    }
                }) { TrendCharts(range, live, history) }
                Responsive(wide, gap, { CpuPanel(s) }, { MemoryPanel(s) })
                Responsive(wide, gap, { TemperaturePanel(s) }, { NetworkPanel(s) })
                StoragePanel(s) { onNavigate("storage") }
                Responsive(wide, gap, { CountPanel("Services", services, "services", onNavigate) }, { CountPanel("Docker containers", containers, "docker", onNavigate) })
                AlertsPanel(alerts)
                EventsPanel(events) { onNavigate("security") }
            }
        }
    }
}

/** Two panels side by side on wide screens, stacked on narrow ones. */
@Composable
private fun Responsive(wide: Boolean, gap: Dp, a: @Composable () -> Unit, b: @Composable () -> Unit) {
    if (wide) Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
        Column(Modifier.weight(1f)) { a() }; Column(Modifier.weight(1f)) { b() }
    } else Column(verticalArrangement = Arrangement.spacedBy(gap)) { a(); b() }
}

@Composable
private fun RangeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = PiTheme.colors
    Text(label, style = MaterialTheme.typography.labelMedium, color = if (selected) c.textPrimary else c.textSecondary,
        modifier = Modifier.clip(RoundedCornerShape(PiDims.radiusSm)).background(if (selected) c.accentBlue else c.surfaceRaised).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 4.dp))
}

/** Top strip: identity of the machine and the agent. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SystemHeader(s: Snapshot, onRefresh: () -> Unit) {
    val sys = s.system
    PageHeader("System overview", subtitle = listOfNotNull(sys?.board, sys?.arch, "Uptime ${Fmt.duration(sys?.uptimeSec)}").joinToString(" · ")) {
        IconButton(onClick = onRefresh) { Icon(Icons.Outlined.Refresh, "Refresh", tint = PiTheme.colors.textSecondary) }
    }
    PiCard(Modifier.fillMaxWidth()) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Fact("Hostname", sys?.hostname); Fact("OS", sys?.os?.prettyName); Fact("Kernel", sys?.kernel)
            Fact("Architecture", sys?.arch); Fact("CPU", sys?.cpuModel?.let { "$it × ${sys.cpuCores ?: "?"}" }); Fact("Processes", sys?.processes?.toString())
        }
    }
}

@Composable
private fun Fact(label: String, value: String?) {
    Column(Modifier.widthIn(min = 110.dp)) {
        Text(label.uppercase(), style = MaterialTheme.typography.labelMedium, color = PiTheme.colors.textMuted)
        Text(value ?: Fmt.NA, style = MaterialTheme.typography.bodyMedium, color = PiTheme.colors.textPrimary)
    }
}

@Composable
private fun BigValue(value: String, sub: String? = null, severity: Severity = Severity.Neutral) {
    Row(verticalAlignment = Alignment.Bottom) {
        Text(value, style = MetricStyle, color = if (severity == Severity.Neutral || severity == Severity.Healthy) PiTheme.colors.textPrimary else severity.color())
        if (sub != null) Text("  $sub", style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textMuted, modifier = Modifier.padding(bottom = 4.dp))
    }
}

@Composable
private fun CpuPanel(s: Snapshot) {
    val cpu = s.cpu
    val load = cpu?.load
    val pct = s.summary.cpuPercent
    val sev = severityFor(pct, 75.0, 90.0)
    Panel("CPU", Modifier.fillMaxSize(), trailing = { StatusBadge(sevLabel(sev, pct != null), if (pct == null) Severity.Neutral else sev) }) {
        BigValue(Fmt.pct(pct, 1), cpu?.let { "${it.cores} cores" }, sev)
        LinearMeter((pct ?: 0.0).div(100).toFloat(), sev, Modifier.padding(vertical = 8.dp))
        load?.let { KeyValueRow("Load average", "%.2f  %.2f  %.2f".format(it.load1, it.load5, it.load15)) }
        cpu?.iowaitPercent?.let { KeyValueRow("I/O wait", Fmt.pct(it, 1)) }
        val mhz = cpu?.perCore?.mapNotNull { it.mhz }?.takeIf { it.isNotEmpty() }
        if (mhz != null) KeyValueRow("Frequency", "%.0f MHz".format(mhz.average()))
        cpu?.perCore?.takeIf { it.isNotEmpty() }?.let { cores ->
            Text("PER CORE", style = MaterialTheme.typography.labelMedium, color = PiTheme.colors.textMuted, modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
            cores.forEach { ResourceBar("cpu${it.core}", Fmt.pct(it.usagePercent), it.usagePercent?.let { u -> (u / 100).toFloat() }, severityFor(it.usagePercent, 75.0, 90.0)) }
        }
    }
}

@Composable
private fun MemoryPanel(s: Snapshot) {
    val m = s.memory
    val sev = severityFor(m?.usedPercent, 80.0, 92.0)
    Panel("Memory", Modifier.fillMaxSize(), trailing = { StatusBadge(sevLabel(sev, m != null), if (m == null) Severity.Neutral else sev) }) {
        BigValue(Fmt.bytes(m?.used), m?.let { "of ${Fmt.bytes(it.total)}" }, sev)
        LinearMeter(((m?.usedPercent ?: 0.0) / 100).toFloat(), sev, Modifier.padding(vertical = 8.dp))
        KeyValueRow("Used", Fmt.pct(m?.usedPercent, 1))
        KeyValueRow("Available", Fmt.bytes(m?.available))
        KeyValueRow("Cache", Fmt.bytes((m?.cached ?: 0L) + (m?.buffers ?: 0L)))
        val sw = m?.swap?.takeIf { it.total > 0 }
        if (sw != null) {
            val p = sw.used * 100.0 / sw.total
            ResourceBar("Swap", "${Fmt.bytes(sw.used)} / ${Fmt.bytes(sw.total)}", (p / 100).toFloat(), severityFor(p, 50.0, 80.0))
        } else KeyValueRow("Swap", "none")
    }
}

@Composable
private fun TemperaturePanel(s: Snapshot) {
    val t = s.summary.tempC
    val thr = s.thermal?.throttling
    val sev = severityFor(t, 70.0, 80.0)
    val now = listOfNotNull("under-voltage".takeIf { thr?.underVoltageNow == true }, "throttled".takeIf { thr?.throttledNow == true }, "freq capped".takeIf { thr?.freqCappedNow == true }, "soft temp limit".takeIf { thr?.softTempLimitNow == true })
    val past = listOfNotNull("under-voltage".takeIf { thr?.underVoltageOccurred == true }, "throttling".takeIf { thr?.throttledOccurred == true }, "freq cap".takeIf { thr?.freqCappedOccurred == true })
    Panel("Temperature", Modifier.fillMaxSize(), trailing = { StatusBadge(if (t == null) "N/A" else thermalLabel(sev), if (t == null) Severity.Neutral else sev) }) {
        BigValue(t?.let { "%.1f°C".format(it) } ?: Fmt.NA, severity = sev)
        LinearMeter(((t ?: 0.0) / 85).toFloat(), sev, Modifier.padding(vertical = 8.dp))
        if (thr != null) {
            KeyValueRow("Throttling", if (now.isEmpty()) "none" else now.joinToString(), mono = false)
            if (past.isNotEmpty()) KeyValueRow("Since boot", past.joinToString(), mono = false)
        }
        s.thermal?.zones?.filter { it.celsius != null }?.take(4)?.forEach { z -> KeyValueRow(z.type ?: z.zone, "%.1f°C".format(z.celsius)) }
    }
}

@Composable
private fun NetworkPanel(s: Snapshot) {
    val n = s.network
    Panel("Network", Modifier.fillMaxSize(), trailing = { Text("↓ ${Fmt.rate(s.summary.netRxBps)}   ↑ ${Fmt.rate(s.summary.netTxBps)}", style = MonoStyle, color = PiTheme.colors.accent) }) {
        val ifs = n?.interfaces?.filter { it.name != "lo" }.orEmpty()
        if (ifs.isEmpty()) Text("No interfaces reported.", color = PiTheme.colors.textMuted, style = MaterialTheme.typography.bodyMedium)
        else {
            TableHeader(listOf(Col("Interface", 1.1f), Col("Address", 1.6f), Col("Down", 1f), Col("Up", 1f)))
            ifs.forEach { i ->
                TableRow {
                    Cell(i.name, 1.1f, mono = true, color = if (i.operstate == "up" || i.operstate == "unknown") PiTheme.colors.textPrimary else PiTheme.colors.textMuted)
                    Cell(i.addresses.firstOrNull { it.family == "IPv4" || it.family == "inet" }?.address ?: i.addresses.firstOrNull()?.address ?: Fmt.NA, 1.6f, mono = true)
                    Cell(Fmt.rate(i.rxBps), 1f, mono = true); Cell(Fmt.rate(i.txBps), 1f, mono = true)
                }
            }
            Text("Totals since boot: ↓ ${Fmt.bytes(ifs.sumOf { it.rxBytes })}  ↑ ${Fmt.bytes(ifs.sumOf { it.txBytes })}", style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

@Composable
private fun StoragePanel(s: Snapshot, onOpen: () -> Unit) {
    val fs = s.storage?.filesystems?.filter(::isRealFilesystem).orEmpty()
    Panel("Storage", trailing = { TextButton(onClick = onOpen) { Text("Details") } }) {
        if (fs.isEmpty()) Text("No filesystems reported.", color = PiTheme.colors.textMuted, style = MaterialTheme.typography.bodyMedium)
        fs.forEach { f ->
            ResourceBar(f.mountpoint, "${Fmt.pct(f.usedPercent)} · ${Fmt.bytes(f.used)} / ${Fmt.bytes(f.total)}", f.usedPercent?.let { (it / 100).toFloat() }, severityFor(f.usedPercent, 80.0, 92.0))
        }
        s.storage?.io?.takeIf { it.isNotEmpty() }?.let { io ->
            Text("Disk activity  " + io.joinToString("   ") { "${it.device} R ${Fmt.rate(it.readBps)} W ${Fmt.rate(it.writeBps)}" }, style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textMuted, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

@Composable
private fun CountPanel(title: String, counts: Counts?, route: String, onNavigate: (String) -> Unit) {
    Panel(title, Modifier.fillMaxSize(), onClick = { onNavigate(route) }) {
        if (counts == null) Text("Unavailable.", color = PiTheme.colors.textMuted, style = MaterialTheme.typography.bodyMedium)
        else if (counts.total == 0) {
            Text(if (route == "services") "None added yet. Tap to add your apps." else "No containers on this Pi.", color = PiTheme.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        } else {
            BigValue("${counts.running}", "running of ${counts.total}")
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (counts.failed > 0) StatusBadge("${counts.failed} failed", Severity.Critical)
                if (counts.stopped > 0) StatusBadge("${counts.stopped} stopped", Severity.Neutral)
                if (counts.other > 0) StatusBadge("${counts.other} other", Severity.Warning)
                if (counts.total > 0 && counts.failed + counts.stopped + counts.other == 0) StatusBadge("all running", Severity.Healthy)
            }
        }
    }
}

@Composable
private fun AlertsPanel(alerts: List<AlertItem>) {
    val c = PiTheme.colors
    Panel("Open alerts (${alerts.size})") {
        if (alerts.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically) { StatusDot(Severity.Healthy); Spacer(Modifier.width(8.dp)); Text("No open alerts", color = c.textSecondary, style = MaterialTheme.typography.bodyMedium) }
        else alerts.forEach { a ->
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusBadge(a.severity.uppercase(), StateStyle.forAlert(a.severity)); Spacer(Modifier.width(8.dp))
                Text(a.message, style = MaterialTheme.typography.bodyMedium, color = c.textPrimary, modifier = Modifier.weight(1f))
                Text(Fmt.ago(a.startedAt), style = MaterialTheme.typography.labelSmall, color = c.textMuted)
            }
        }
    }
}

@Composable
private fun EventsPanel(events: List<AuditEntry>, onOpen: () -> Unit) {
    val c = PiTheme.colors
    Panel("Recent events", trailing = { TextButton(onClick = onOpen) { Text("Audit log") } }) {
        if (events.isEmpty()) Text("No recent events.", color = c.textMuted, style = MaterialTheme.typography.bodyMedium)
        events.forEach { e ->
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusDot(if (e.outcome == "success" || e.outcome == "ok") Severity.Healthy else Severity.Warning); Spacer(Modifier.width(8.dp))
                Text(e.action + (e.resource?.let { " · $it" } ?: ""), style = MonoStyle, color = c.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(Fmt.ago(e.ts), style = MaterialTheme.typography.labelSmall, color = c.textMuted)
            }
        }
    }
}

internal fun sevLabel(s: Severity, known: Boolean = true) = if (!known) "N/A" else when (s) { Severity.Critical -> "CRITICAL"; Severity.Warning -> "HIGH"; Severity.Healthy -> "NORMAL"; else -> "N/A" }
internal fun thermalLabel(s: Severity) = when (s) { Severity.Critical -> "HOT"; Severity.Warning -> "WARM"; else -> "NORMAL" }

internal fun connLabel(c: ConnectionState) = when (c) {
    ConnectionState.CONNECTED -> "Live"
    ConnectionState.CONNECTING -> "Connecting"
    ConnectionState.RECONNECTING -> "Reconnecting"
    ConnectionState.DISCONNECTED -> "Offline"
}

@Composable
private fun TrendCharts(range: HistoryRange, live: List<LivePoint>, history: Loadable<List<ai.pipilot.domain.model.MetricPoint>>) {
    val c = PiTheme.colors
    val cpu: List<Pair<Long, Double>>
    val mem: List<Pair<Long, Double>>
    val temp: List<Pair<Long, Double>>
    if (range == HistoryRange.LIVE) {
        cpu = live.mapNotNull { p -> p.cpu?.let { p.ts to it } }
        mem = live.mapNotNull { p -> p.mem?.let { p.ts to it } }
        temp = live.mapNotNull { p -> p.temp?.let { p.ts to it } }
    } else {
        when (history) {
            Loadable.Loading -> { Text("Loading history…", color = c.textSecondary); return }
            is Loadable.Failed -> { ErrorBanner(history.message); return }
            is Loadable.Ready -> {
                val h = history.data
                cpu = h.mapNotNull { p -> p.cpuPct?.let { p.ts to it } }
                mem = h.mapNotNull { p -> p.memPct?.let { p.ts to it } }
                temp = h.mapNotNull { p -> p.tempC?.let { p.ts to it } }
            }
        }
    }
    Legend(listOf("CPU %" to c.accent, "Memory %" to c.accentBlue))
    TimeSeriesChart(listOf(ChartSeries(cpu, c.accent), ChartSeries(mem, c.accentBlue)), yFormatter = { "%.0f%%".format(it) })
    Spacer(Modifier.height(10.dp))
    Legend(listOf("CPU temperature °C" to c.warning))
    TimeSeriesChart(listOf(ChartSeries(temp, c.warning)), height = 120.dp, yFormatter = { "%.0f°".format(it) })
}

@Composable
private fun Legend(items: List<Pair<String, androidx.compose.ui.graphics.Color>>) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(bottom = 6.dp)) {
        items.forEach { (label, color) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.foundation.Canvas(Modifier.width(10.dp).height(3.dp)) { drawRect(color) }
                Spacer(Modifier.width(5.dp))
                Text(label, style = MaterialTheme.typography.labelSmall, color = PiTheme.colors.textSecondary)
            }
        }
    }
}
