package ai.pipilot.app.ui

import ai.pipilot.core.designsystem.NavItem
import ai.pipilot.core.designsystem.NavSection
import ai.pipilot.core.designsystem.NoticeEntry
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.StatusItem
import ai.pipilot.core.util.Fmt
import ai.pipilot.domain.model.AlertItem
import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.repository.ConnectionState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.ListAlt
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SettingsApplications
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.ViewInAr

/** Sidebar structure. Every entry is a real screen; routes are the single source of truth for navigation. */
val NAV_SECTIONS: List<NavSection> = listOf(
    NavSection(null, listOf(
        NavItem("dashboard", "Dashboard", Icons.Outlined.Dashboard, "overview cpu memory temperature"),
        NavItem("ai", "AI Console", Icons.Outlined.SmartToy, "assistant chat copilot"),
    )),
    NavSection("System", listOf(
        NavItem("processes", "Processes", Icons.Outlined.Memory, "tasks top"),
        NavItem("storage", "Storage", Icons.Outlined.Storage, "disk filesystem mount capacity"),
        NavItem("network", "Network", Icons.Outlined.Lan, "interfaces tailscale ports"),
    )),
    NavSection("Services", listOf(
        NavItem("docker", "Docker", Icons.Outlined.ViewInAr, "containers images volumes"),
        NavItem("services", "Services", Icons.Outlined.SettingsApplications, "systemd pm2 applications"),
    )),
    NavSection("Management", listOf(
        NavItem("quick", "Quick Deploy", Icons.Outlined.Public, "github repo tunnel cloudflare public link"),
        NavItem("deployments", "Deployments", Icons.Outlined.RocketLaunch, "deploy approvals rollback"),
        NavItem("backups", "Backups", Icons.Outlined.Archive, "restore"),
        NavItem("files", "File Manager", Icons.Outlined.Folder, "files browse edit"),
        NavItem("terminal", "Terminal", Icons.Outlined.Terminal, "shell ssh console"),
        NavItem("logs", "Logs", Icons.Outlined.ListAlt, "journal kernel"),
    )),
    NavSection("Security", listOf(
        NavItem("security", "Security", Icons.Outlined.Security, "audit logs permissions devices sessions"),
        NavItem("settings", "Settings", Icons.Outlined.Settings, "api key preferences"),
        NavItem("updates", "App Updates", Icons.Outlined.SystemUpdate, "version upgrade"),
    )),
)

/** Section + label for a route, used for the breadcrumb. */
fun breadcrumbFor(route: String?): List<String> {
    val root = "PiPilot"
    if (route == null) return listOf(root)
    for (sec in NAV_SECTIONS) {
        val item = sec.items.firstOrNull { it.route == route } ?: continue
        return listOfNotNull(root, sec.title, item.label)
    }
    return listOf(root)
}

fun connectionLabel(c: ConnectionState) = when (c) {
    ConnectionState.CONNECTED -> "Connected"
    ConnectionState.CONNECTING -> "Connecting"
    ConnectionState.RECONNECTING -> "Reconnecting"
    ConnectionState.DISCONNECTED -> "Offline"
}

fun connectionSeverity(c: ConnectionState) = when (c) {
    ConnectionState.CONNECTED -> Severity.Healthy
    ConnectionState.CONNECTING, ConnectionState.RECONNECTING -> Severity.Warning
    ConnectionState.DISCONNECTED -> Severity.Critical
}

fun alertSeverity(s: String) = when (s.lowercase()) {
    "critical", "error" -> Severity.Critical
    "warning", "warn" -> Severity.Warning
    else -> Severity.Info
}

/** Open alerts first (by age), then pending approvals; approvals route to Deployments. */
fun buildNotices(alerts: List<AlertItem>, approvals: List<Approval>, now: Long): List<NoticeEntry> =
    alerts.sortedByDescending { it.startedAt }.map { NoticeEntry(alertSeverity(it.severity), it.message, "since ${Fmt.ago(it.startedAt, now)}", "dashboard") } +
        approvals.map { NoticeEntry(Severity.Warning, "Approval needed: ${it.subject}", "requested ${Fmt.ago(it.requestedAt, now)}", if (it.subject == "project.deploy") "quick" else "deployments") }

@Suppress("LongParameterList")
fun buildStatusItems(
    server: String?, conn: ConnectionState, tailscaleUp: Boolean?, agentVersion: String?,
    lastTelemetryAt: Long?, activeTasks: Int?, now: Long,
): List<StatusItem> = listOf(
    StatusItem("Server", server ?: "—"),
    StatusItem("Connection", connectionLabel(conn), connectionSeverity(conn)),
    StatusItem("Tailscale", when (tailscaleUp) { true -> "Up"; false -> "Down"; null -> "Unknown" }, when (tailscaleUp) { true -> Severity.Healthy; false -> Severity.Critical; null -> Severity.Neutral }),
    StatusItem("Agent", agentVersion?.let { "v$it" } ?: "—"),
    StatusItem("Telemetry", lastTelemetryAt?.let { Fmt.ago(it, now) } ?: "—"),
    StatusItem("Tasks", activeTasks?.let { "$it active" } ?: "—"),
)
