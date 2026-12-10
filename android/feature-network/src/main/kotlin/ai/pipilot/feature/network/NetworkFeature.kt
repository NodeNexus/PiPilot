package ai.pipilot.feature.network

import ai.pipilot.core.designsystem.KeyValueRow
import ai.pipilot.core.designsystem.MetricTile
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
import ai.pipilot.domain.model.NetworkOverview
import ai.pipilot.domain.repository.Repositories
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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

/** A listening socket is "public" when bound to all interfaces rather than loopback. Pure: unit-tested. */
fun exposure(address: String): String = when {
    address.startsWith("127.") || address == "::1" -> "loopback"
    address == "0.0.0.0" || address == "::" || address == "*" -> "all interfaces"
    address.startsWith("100.") -> "tailscale"
    else -> "specific"
}

class NetworkViewModel(private val repos: Repositories) : ViewModel() {
    private val _state = MutableStateFlow<Loadable<NetworkOverview>>(Loadable.Loading)
    val state: StateFlow<Loadable<NetworkOverview>> = _state.asStateFlow()
    init { refresh() }
    fun refresh() { viewModelScope.launch { _state.load { repos.system.network() } } }
}

@Composable
fun NetworkScreen(vm: NetworkViewModel, onBack: (() -> Unit)? = null) {
    val st by vm.state.collectAsStateWithLifecycle()
    val c = PiTheme.colors
    Scaffold(containerColor = c.background, topBar = {
        PiTopBar("Network", onBack = onBack) { IconButton(onClick = vm::refresh) { Icon(Icons.Outlined.Refresh, "Refresh") } }
    }) { pad ->
        LoadableContent(st, onRetry = vm::refresh, onRefresh = vm::refresh, modifier = Modifier.padding(pad)) { n ->
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
                        MetricTile("Download", Fmt.rate(n.totals?.rxBps), Modifier.weight(1f))
                        MetricTile("Upload", Fmt.rate(n.totals?.txBps), Modifier.weight(1f))
                    }
                }
                item {
                    SectionHeader("Connectivity")
                    PiCard(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Internet route", Modifier.weight(1f), color = c.textSecondary)
                            StatusPill(if (n.hasDefaultRoute == true) "default route" else "no route", if (n.hasDefaultRoute == true) Severity.Healthy else Severity.Critical)
                        }
                        val ts = n.tailscale
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                            Text("Tailscale", Modifier.weight(1f), color = c.textSecondary)
                            StatusPill(ts.backendState ?: if (ts.available) "unknown" else "unavailable", if (ts.backendState == "Running") Severity.Healthy else Severity.Warning)
                        }
                        if (ts.available) {
                            ts.self?.let { s ->
                                KeyValueRow("Host", s.dnsName ?: s.hostName ?: Fmt.NA)
                                KeyValueRow("Tailnet IPs", s.ips.joinToString().ifEmpty { Fmt.NA })
                            }
                            ts.tailnet?.let { KeyValueRow("Tailnet", it) }
                            ts.peers?.let { KeyValueRow("Peers", "${it.online} online / ${it.total}") }
                            ts.version?.let { KeyValueRow("Version", it) }
                        }
                        ts.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.textMuted) }
                    }
                }
                item { SectionHeader("Interfaces") }
                items(n.interfaces, key = { it.name }) { i ->
                    PiCard(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            MonoText(i.name, Modifier.weight(1f))
                            StatusPill(i.operstate ?: "unknown", if (i.operstate == "up") Severity.Healthy else Severity.Neutral)
                        }
                        i.addresses.forEach { a -> Text(a.cidr ?: a.address, style = MonoStyle, color = c.textSecondary) }
                        Text("↓ ${Fmt.rate(i.rxBps)}  ↑ ${Fmt.rate(i.txBps)}  ·  total ↓ ${Fmt.bytes(i.rxBytes)} ↑ ${Fmt.bytes(i.txBytes)}", style = MaterialTheme.typography.bodySmall, color = c.textMuted)
                        if (i.rxErrors + i.txErrors > 0) Text("errors rx ${i.rxErrors} / tx ${i.txErrors}", style = MaterialTheme.typography.bodySmall, color = c.warning)
                    }
                }
                item { SectionHeader("Listening ports (${n.listening.size})") }
                items(n.listening, key = { "${it.proto}:${it.address}:${it.port}" }) { p ->
                    val exp = exposure(p.address)
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${p.proto}", style = MonoStyle, color = c.textMuted, modifier = Modifier.weight(0.15f))
                        Text("${p.address}:${p.port}", style = MonoStyle, color = c.textPrimary, modifier = Modifier.weight(0.45f))
                        Text(p.user ?: p.uid?.toString() ?: "", style = MonoStyle, color = c.textSecondary, modifier = Modifier.weight(0.2f))
                        Text(exp, style = MaterialTheme.typography.labelSmall, color = if (exp == "all interfaces") c.warning else c.textMuted, modifier = Modifier.weight(0.2f))
                    }
                }
                item { Text("Read-only: PiPilot never changes firewall, Tailscale or Cloudflare configuration.", style = MaterialTheme.typography.labelSmall, color = c.textMuted, modifier = Modifier.padding(vertical = 12.dp)) }
            }
        }
    }
}
