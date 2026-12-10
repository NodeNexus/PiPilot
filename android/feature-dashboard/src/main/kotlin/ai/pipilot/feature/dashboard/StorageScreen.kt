package ai.pipilot.feature.dashboard

import ai.pipilot.core.designsystem.Cell
import ai.pipilot.core.designsystem.Col
import ai.pipilot.core.designsystem.EmptyState
import ai.pipilot.core.designsystem.Panel
import ai.pipilot.core.designsystem.PageHeader
import ai.pipilot.core.designsystem.ResourceBar
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusBadge
import ai.pipilot.core.designsystem.TableHeader
import ai.pipilot.core.designsystem.TableRow
import ai.pipilot.core.designsystem.PiDims
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.severityFor
import ai.pipilot.core.ui.Loadable
import ai.pipilot.core.ui.LoadableContent
import ai.pipilot.core.ui.load
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.AlertItem
import ai.pipilot.domain.model.Backup
import ai.pipilot.domain.model.Filesystem
import ai.pipilot.domain.model.StorageStats
import ai.pipilot.domain.repository.Repositories
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class StorageModel(val storage: StorageStats, val backups: List<Backup>, val alerts: List<AlertItem>)

/** One backup location: a directory holding backups, with count and total size. */
data class BackupLocation(val directory: String, val count: Int, val bytes: Long)

/** Folder that holds a backup: each backup lives in its own directory, so the location is its parent. */
fun backupParent(directory: String): String = directory.trimEnd('/').substringBeforeLast('/', directory).ifEmpty { "/" }

/** Groups backups by the folder that contains them. Pure: unit-tested. */
fun backupLocations(backups: List<Backup>): List<BackupLocation> =
    backups.filter { !it.directory.isNullOrBlank() }.groupBy { backupParent(it.directory!!) }
        .map { (dir, list) -> BackupLocation(dir, list.size, list.sumOf { it.sizeBytes ?: 0L }) }
        .sortedByDescending { it.bytes }

/** Pseudo/virtual filesystems that only add noise to a capacity view. */
fun isRealFilesystem(fs: Filesystem): Boolean = (fs.total ?: 0L) > 0L && fs.fstype !in setOf("tmpfs", "devtmpfs", "squashfs", "overlay", "proc", "sysfs")

class StorageViewModel(private val repos: Repositories) : ViewModel() {
    private val _state = MutableStateFlow<Loadable<StorageModel>>(Loadable.Loading)
    val state: StateFlow<Loadable<StorageModel>> = _state.asStateFlow()
    init { refresh() }
    fun refresh() {
        viewModelScope.launch {
            _state.load {
                val snap = repos.system.snapshot()
                val backups = runCatching { repos.backups.list() }.getOrDefault(emptyList())
                val alerts = runCatching { repos.alerts.alerts(openOnly = true) }.getOrDefault(emptyList())
                StorageModel(snap.storage ?: StorageStats(), backups, alerts.filter { "disk" in it.kind.lowercase() || "storage" in it.kind.lowercase() || "disk" in it.message.lowercase() })
            }
        }
    }
}

@Composable
fun StorageScreen(vm: StorageViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val c = PiTheme.colors
    LoadableContent(state, onRetry = vm::refresh, onRefresh = vm::refresh) { m ->
        val fs = m.storage.filesystems.filter(::isRealFilesystem)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(PiDims.pagePadding), verticalArrangement = Arrangement.spacedBy(PiDims.gapLg)) {
            PageHeader("Storage", subtitle = "${fs.size} filesystem${if (fs.size == 1) "" else "s"}" + (m.storage.health?.let { " · health: $it" } ?: "")) {
                IconButton(onClick = vm::refresh) { Icon(Icons.Outlined.Refresh, "Refresh", tint = c.textSecondary) }
            }
            if (m.alerts.isNotEmpty()) Panel("Storage alerts") {
                m.alerts.forEach { a -> Text("${a.severity.uppercase()}  ${a.message}", style = MaterialTheme.typography.bodyMedium, color = if (a.severity.equals("critical", true)) c.critical else c.warning) }
            }
            Panel("Capacity") {
                if (fs.isEmpty()) EmptyState("No filesystems reported")
                fs.forEach { f ->
                    ResourceBar(f.mountpoint, "${Fmt.pct(f.usedPercent)} · ${Fmt.bytes(f.used)} / ${Fmt.bytes(f.total)}",
                        f.usedPercent?.let { (it / 100).toFloat() }, severityFor(f.usedPercent, 80.0, 92.0), detail = "${f.device ?: "?"} · ${f.fstype ?: "?"} · ${Fmt.bytes(f.available)} free")
                }
            }
            Panel("Filesystems") {
                Column(Modifier.horizontalScroll(rememberScrollState())) {
                    val cols = listOf(Col("Mount", 1.6f), Col("Device", 1.6f), Col("Type", 0.8f), Col("Used", 1f), Col("Free", 1f), Col("Mode", 0.7f))
                    Column(Modifier.width(620.dp)) {
                        TableHeader(cols)
                        fs.forEach { f ->
                            TableRow {
                                Cell(f.mountpoint, 1.6f, mono = true); Cell(f.device ?: "—", 1.6f, mono = true); Cell(f.fstype ?: "—", 0.8f)
                                Cell(Fmt.bytes(f.used), 1f, mono = true); Cell(Fmt.bytes(f.available), 1f, mono = true)
                                androidx.compose.foundation.layout.Box(Modifier.weight(0.7f)) { StatusBadge(if (f.readOnly) "RO" else "RW", if (f.readOnly) Severity.Warning else Severity.Neutral) }
                            }
                        }
                    }
                }
            }
            Panel("Disk activity") {
                if (m.storage.io.isEmpty()) Text("No disk I/O reported.", color = c.textMuted, style = MaterialTheme.typography.bodyMedium)
                else Column {
                    TableHeader(listOf(Col("Device", 1.2f), Col("Read", 1f), Col("Write", 1f)))
                    m.storage.io.forEach { d -> TableRow { Cell(d.device, 1.2f, mono = true); Cell(Fmt.rate(d.readBps), 1f, mono = true); Cell(Fmt.rate(d.writeBps), 1f, mono = true) } }
                }
            }
            Panel("Backup locations") {
                val locs = backupLocations(m.backups)
                if (locs.isEmpty()) Text("No backups recorded yet.", color = c.textMuted, style = MaterialTheme.typography.bodyMedium)
                else Column {
                    TableHeader(listOf(Col("Directory", 2.4f), Col("Backups", 0.8f), Col("Size", 1f)))
                    locs.forEach { l -> TableRow { Cell(l.directory, 2.4f, mono = true); Cell(l.count.toString(), 0.8f, mono = true); Cell(Fmt.bytes(l.bytes), 1f, mono = true) } }
                }
            }
        }
    }
}
