package ai.pipilot.core.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

data class NavItem(val route: String, val label: String, val icon: ImageVector, val keywords: String = "")
data class NavSection(val title: String?, val items: List<NavItem>)

/** Case-insensitive match of [query] against label, route and keywords. Pure: unit-tested. */
fun searchNav(sections: List<NavSection>, query: String): List<NavItem> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return emptyList()
    return sections.flatMap { it.items }.filter { q in it.label.lowercase() || q in it.route || q in it.keywords.lowercase() }
}

/** Persistent navigation: grouped sections, active indicator, collapsible to an icon rail with tooltips. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sidebar(
    sections: List<NavSection>,
    selected: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    collapsed: Boolean = false,
    onToggleCollapsed: (() -> Unit)? = null,
) {
    val c = PiTheme.colors
    Column(
        modifier.fillMaxHeight().width(if (collapsed) PiDims.sidebarCollapsed else PiDims.sidebarWidth)
            .background(c.sidebar).border(width = 1.dp, color = c.outlineSubtle, shape = RoundedCornerShape(0.dp)),
    ) {
        Row(Modifier.fillMaxWidth().height(PiDims.headerHeight).padding(horizontal = if (collapsed) 0.dp else 14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (collapsed) Arrangement.Center else Arrangement.Start) {
            Box(Modifier.size(24.dp).clip(RoundedCornerShape(PiDims.radiusSm)).background(c.accentBlue), contentAlignment = Alignment.Center) {
                Text("Pi", style = MaterialTheme.typography.labelLarge, color = androidx.compose.ui.graphics.Color.White)
            }
            if (!collapsed) {
                Spacer(Modifier.width(10.dp))
                Text("PiPilot AI", style = MaterialTheme.typography.titleMedium, color = c.textPrimary, modifier = Modifier.weight(1f))
            }
        }
        HorizontalDivider(color = c.outlineSubtle)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 6.dp)) {
            sections.forEach { sec ->
                if (sec.title != null) {
                    if (collapsed) HorizontalDivider(color = c.outlineSubtle, modifier = Modifier.padding(vertical = 6.dp, horizontal = 12.dp))
                    else Text(sec.title.uppercase(), style = MaterialTheme.typography.labelMedium, color = c.textMuted, modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 4.dp))
                }
                sec.items.forEach { item -> SidebarItem(item, item.route == selected, collapsed) { onSelect(item.route) } }
            }
        }
        if (onToggleCollapsed != null) {
            HorizontalDivider(color = c.outlineSubtle)
            Row(Modifier.fillMaxWidth().clickable(onClick = onToggleCollapsed).padding(vertical = 10.dp, horizontal = if (collapsed) 0.dp else 16.dp),
                horizontalArrangement = if (collapsed) Arrangement.Center else Arrangement.Start, verticalAlignment = Alignment.CenterVertically) {
                Icon(if (collapsed) Icons.AutoMirrored.Outlined.KeyboardArrowRight else Icons.AutoMirrored.Outlined.KeyboardArrowLeft, if (collapsed) "Expand sidebar" else "Collapse sidebar", tint = c.textSecondary, modifier = Modifier.size(20.dp))
                if (!collapsed) { Spacer(Modifier.width(10.dp)); Text("Collapse", style = MaterialTheme.typography.bodyMedium, color = c.textSecondary) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SidebarItem(item: NavItem, active: Boolean, collapsed: Boolean, onClick: () -> Unit) {
    val c = PiTheme.colors
    val row: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().height(38.dp).background(if (active) c.surface else androidx.compose.ui.graphics.Color.Transparent).clickable(onClick = onClick),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (collapsed) Arrangement.Center else Arrangement.Start,
        ) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(if (active) c.accent else androidx.compose.ui.graphics.Color.Transparent))
            if (!collapsed) Spacer(Modifier.width(13.dp))
            Icon(item.icon, if (collapsed) item.label else null, tint = if (active) c.accent else c.textSecondary, modifier = Modifier.size(18.dp))
            if (!collapsed) {
                Spacer(Modifier.width(12.dp))
                Text(item.label, style = MaterialTheme.typography.bodyMedium, color = if (active) c.textPrimary else c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    if (collapsed) {
        TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(), { PlainTooltip { Text(item.label) } }, rememberTooltipState()) { row() }
    } else row()
}

/** Most severe level among [notices]: Critical, then Warning, else Info. */
fun topSeverity(notices: List<NoticeEntry>): Severity = when {
    notices.any { it.severity == Severity.Critical } -> Severity.Critical
    notices.any { it.severity == Severity.Warning } -> Severity.Warning
    else -> Severity.Info
}

/** One entry in the notification panel (real alert or pending approval). */
data class NoticeEntry(val severity: Severity, val title: String, val detail: String? = null, val route: String? = null)

/**
 * Top header: menu (when the sidebar is a drawer), breadcrumb, global navigation search,
 * notification indicator and connection status.
 */
@Composable
fun ShellHeader(
    breadcrumb: List<String>,
    items: List<NavSection>,
    onNavigate: (String) -> Unit,
    notices: List<NoticeEntry>,
    connectionLabel: String,
    connectionSeverity: Severity,
    modifier: Modifier = Modifier,
    onMenu: (() -> Unit)? = null,
    compact: Boolean = false,
) {
    val c = PiTheme.colors
    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var showNotices by remember { mutableStateOf(false) }
    val results = searchNav(items, query)
    Column(modifier.fillMaxWidth().background(c.backgroundAlt)) {
        Row(Modifier.fillMaxWidth().height(PiDims.headerHeight).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onMenu != null) IconButton(onClick = onMenu) { Icon(Icons.Outlined.Menu, "Open navigation", tint = c.textSecondary) }
            else Spacer(Modifier.width(12.dp))
            if (compact && searching) {
                SearchField(query, { query = it }, Modifier.weight(1f))
                IconButton(onClick = { searching = false; query = "" }) { Icon(Icons.Outlined.Close, "Close search", tint = c.textSecondary) }
            } else {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    breadcrumb.forEachIndexed { i, part ->
                        if (i > 0) Text("  /  ", style = MaterialTheme.typography.bodyMedium, color = c.textMuted)
                        Text(part, style = if (i == breadcrumb.lastIndex) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                            color = if (i == breadcrumb.lastIndex) c.textPrimary else c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (compact) IconButton(onClick = { searching = true }) { Icon(Icons.Outlined.Search, "Search", tint = c.textSecondary) }
                else SearchField(query, { query = it }, Modifier.widthIn(max = 300.dp).weight(1.2f))
                Spacer(Modifier.width(4.dp))
                Box {
                    IconButton(onClick = { showNotices = true }) {
                        Box {
                            Icon(Icons.Outlined.NotificationsNone, "Alerts", tint = if (notices.isEmpty()) c.textSecondary else c.textPrimary)
                            if (notices.isNotEmpty()) Box(Modifier.align(Alignment.TopEnd).size(8.dp).clip(RoundedCornerShape(50)).background(topSeverity(notices).color()))
                        }
                    }
                    NotificationPanel(showNotices, { showNotices = false }, notices) { showNotices = false; it.route?.let(onNavigate) }
                }
                if (!compact) { Spacer(Modifier.width(4.dp)); StatusBadge(connectionLabel, connectionSeverity); Spacer(Modifier.width(8.dp)) }
                else { StatusDot(connectionSeverity); Spacer(Modifier.width(12.dp)) }
            }
        }
        HorizontalDivider(color = c.outlineSubtle)
        Box {
            DropdownMenu(expanded = query.isNotBlank() && (searching || !compact), onDismissRequest = { query = "" }, properties = androidx.compose.ui.window.PopupProperties(focusable = false), containerColor = c.surface) {
                if (results.isEmpty()) DropdownMenuItem(text = { Text("No matching page", color = c.textMuted) }, onClick = {})
                results.forEach { r ->
                    DropdownMenuItem(
                        leadingIcon = { Icon(r.icon, null, tint = c.accent, modifier = Modifier.size(18.dp)) },
                        text = { Text(r.label, color = c.textPrimary) },
                        onClick = { query = ""; searching = false; onNavigate(r.route) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchField(value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val c = PiTheme.colors
    Row(modifier.height(34.dp).clip(RoundedCornerShape(PiDims.radiusSm)).background(c.background).border(1.dp, c.outline, RoundedCornerShape(PiDims.radiusSm)).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Search, null, tint = c.textMuted, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text("Go to page…", style = MaterialTheme.typography.bodyMedium, color = c.textMuted)
            BasicTextField(value, onChange, singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = c.textPrimary), cursorBrush = SolidColor(c.accent), modifier = Modifier.fillMaxWidth())
        }
    }
}

/** Notification panel: open alerts and pending approvals, newest severity first. Empty state is explicit. */
@Composable
fun NotificationPanel(expanded: Boolean, onDismiss: () -> Unit, notices: List<NoticeEntry>, onPick: (NoticeEntry) -> Unit) {
    val c = PiTheme.colors
    DropdownMenu(expanded, onDismiss, containerColor = c.surface, modifier = Modifier.widthIn(min = 260.dp, max = 340.dp)) {
        Text("ALERTS & APPROVALS", style = MaterialTheme.typography.labelMedium, color = c.textSecondary, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
        HorizontalDivider(color = c.outlineSubtle)
        if (notices.isEmpty()) Text("Nothing needs attention.", style = MaterialTheme.typography.bodyMedium, color = c.textMuted, modifier = Modifier.padding(14.dp))
        notices.take(8).forEach { n ->
            DropdownMenuItem(
                leadingIcon = { StatusDot(n.severity) },
                text = { Column { Text(n.title, style = MaterialTheme.typography.bodyMedium, color = c.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis); n.detail?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = c.textMuted) } } },
                onClick = { onPick(n) },
            )
        }
    }
}

/** One status-bar cell. */
data class StatusItem(val label: String, val value: String, val severity: Severity = Severity.Neutral)

/** Bottom status bar: server, connection, tailscale, agent version, last telemetry, active tasks. Scrolls on narrow screens. */
@Composable
fun BottomStatusBar(items: List<StatusItem>, modifier: Modifier = Modifier) {
    val c = PiTheme.colors
    Column(modifier.fillMaxWidth().background(c.sidebar)) {
        HorizontalDivider(color = c.outlineSubtle)
        Row(Modifier.fillMaxWidth().height(PiDims.statusBarHeight).horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            items.forEach { i ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (i.severity != Severity.Neutral) { StatusDot(i.severity, size = 6.dp); Spacer(Modifier.width(5.dp)) }
                    Text("${i.label}: ", style = MaterialTheme.typography.labelSmall, color = c.textMuted, maxLines = 1)
                    Text(i.value, style = MaterialTheme.typography.labelSmall, color = c.textSecondary, maxLines = 1)
                }
            }
        }
    }
}
