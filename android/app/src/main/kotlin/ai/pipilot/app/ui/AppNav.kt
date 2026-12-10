package ai.pipilot.app.ui

import ai.pipilot.core.designsystem.BottomStatusBar
import ai.pipilot.core.designsystem.PiDims
import ai.pipilot.core.designsystem.PiTheme
import ai.pipilot.core.designsystem.ShellHeader
import ai.pipilot.core.designsystem.Sidebar
import ai.pipilot.core.designsystem.PiTopBar
import ai.pipilot.core.ui.vmFactory
import ai.pipilot.domain.repository.Repositories
import ai.pipilot.feature.ai.AiScreen
import ai.pipilot.feature.ai.AiViewModel
import ai.pipilot.feature.backups.BackupsScreen
import ai.pipilot.feature.backups.BackupsViewModel
import ai.pipilot.feature.dashboard.DashboardScreen
import ai.pipilot.feature.dashboard.DashboardViewModel
import ai.pipilot.feature.dashboard.StorageScreen
import ai.pipilot.feature.dashboard.StorageViewModel
import ai.pipilot.feature.deployments.DeploymentsScreen
import ai.pipilot.feature.deployments.DeploymentsViewModel
import ai.pipilot.feature.deployments.ProjectsScreen
import ai.pipilot.feature.deployments.ProjectsViewModel
import ai.pipilot.feature.docker.DockerScreen
import ai.pipilot.feature.docker.DockerViewModel
import ai.pipilot.feature.files.FilesScreen
import ai.pipilot.feature.files.FilesViewModel
import ai.pipilot.feature.logs.LogsScreen
import ai.pipilot.feature.logs.LogsViewModel
import ai.pipilot.feature.network.NetworkScreen
import ai.pipilot.feature.network.NetworkViewModel
import ai.pipilot.feature.processes.ProcessesScreen
import ai.pipilot.feature.processes.ProcessesViewModel
import ai.pipilot.feature.security.SecurityScreen
import ai.pipilot.feature.security.SecurityViewModel
import ai.pipilot.feature.services.ServicesScreen
import ai.pipilot.feature.services.ServicesViewModel
import ai.pipilot.feature.settings.SettingsScreen
import ai.pipilot.feature.settings.SettingsViewModel
import ai.pipilot.feature.terminal.TerminalScreen
import ai.pipilot.feature.terminal.TerminalViewModel
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material.icons.outlined.Archive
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
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.ViewInAr
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController

data class Dest(val route: String, val label: String, val icon: ImageVector)

/** Flat list of every navigable destination (sidebar order). */
val DESTINATIONS: List<Dest> = NAV_SECTIONS.flatMap { it.items }.map { Dest(it.route, it.label, it.icon) }

/** All routes reachable from the dashboard's quick links / deep links. Pure: unit-tested. */
val ALL_ROUTES: Set<String> = DESTINATIONS.map { it.route }.toSet()

@Composable
fun MainShell(
    repos: Repositories,
    onSignedOut: () -> Unit,
    nav: NavHostController = rememberNavController(),
    updater: ai.pipilot.app.update.AppUpdater? = null,
    openUpdatesRequest: Boolean = false,
    onUpdatesOpened: () -> Unit = {},
    reauthMessage: String? = null,
    onRepair: () -> Unit = {},
) {
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val go: (String) -> Unit = { r -> if (r in ALL_ROUTES) nav.navigate(r) { launchSingleTop = true } }
    val back: () -> Unit = { nav.popBackStack() }
    if (updater != null) {
        // Check once per app start; offer each new version once per session.
        androidx.compose.runtime.LaunchedEffect(Unit) { updater.check() }
        androidx.compose.runtime.LaunchedEffect(openUpdatesRequest) { if (openUpdatesRequest) { go("updates"); onUpdatesOpened() } }
        val ustate by updater.state.collectAsStateWithLifecycle()
        var dismissed by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableLongStateOf(0L) }
        val avail = (ustate as? ai.pipilot.app.update.UpdateState.Available)?.update
        if (avail != null && avail.versionCode != dismissed && route != "updates") {
            UpdateAvailableDialog(avail,
                onUpdate = { dismissed = avail.versionCode; go("updates"); updater.install(avail) },
                onLater = { dismissed = avail.versionCode })
        }
    }
    val shell: ShellViewModel = viewModel(factory = vmFactory { ShellViewModel(repos) })
    val conn by shell.connection.collectAsStateWithLifecycle()
    val snap by shell.snapshot.collectAsStateWithLifecycle()
    val alerts by shell.alerts.collectAsStateWithLifecycle()
    val approvals by shell.approvals.collectAsStateWithLifecycle()
    val tasks by shell.activeTasks.collectAsStateWithLifecycle()
    val agentVersion by shell.agentVersion.collectAsStateWithLifecycle()
    val lastTelemetry by shell.lastTelemetryAt.collectAsStateWithLifecycle()
    // Re-evaluate relative times ("12s ago") once a second without recomposing the whole tree.
    var now by androidx.compose.runtime.remember { androidx.compose.runtime.mutableLongStateOf(System.currentTimeMillis()) }
    androidx.compose.runtime.LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(1000); now = System.currentTimeMillis() } }
    var collapsed by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    val drawer = androidx.compose.material3.rememberDrawerState(androidx.compose.material3.DrawerValue.Closed)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val navigate: (String) -> Unit = { r ->
        if (r in ALL_ROUTES) nav.navigate(r) {
            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true; restoreState = true
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(PiTheme.colors.background)) {
        val permanent = maxWidth >= PiDims.sidebarBreakpoint
        val sidebar: @Composable (Boolean, (String) -> Unit) -> Unit = { isCollapsed, pick ->
            Sidebar(NAV_SECTIONS, route, pick, collapsed = isCollapsed, onToggleCollapsed = if (permanent) ({ collapsed = !collapsed }) else null)
        }
        val content: @Composable () -> Unit = {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
                ShellHeader(
                    breadcrumb = breadcrumbFor(route), items = NAV_SECTIONS, onNavigate = navigate,
                    notices = buildNotices(alerts, approvals, now),
                    connectionLabel = connectionLabel(conn), connectionSeverity = connectionSeverity(conn),
                    onMenu = if (permanent) null else ({ scope.launch { drawer.open() } }), compact = !permanent,
                )
                if (reauthMessage != null) androidx.compose.foundation.layout.Row(
                    Modifier.fillMaxWidth().background(PiTheme.colors.critical.copy(alpha = 0.16f)).padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(reauthMessage, style = MaterialTheme.typography.bodySmall, color = PiTheme.colors.textPrimary, modifier = Modifier.weight(1f))
                    androidx.compose.material3.TextButton(onClick = onRepair) { Text("Pair again") }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) { Body(nav, repos, go, back, updater, onSignedOut) }
                BottomStatusBar(buildStatusItems(snap?.system?.hostname, conn, snap?.network?.tailscaleUp, agentVersion, lastTelemetry, tasks, now))
            }
        }
        if (permanent) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.Start))) { sidebar(collapsed) { navigate(it) } }
                Box(Modifier.weight(1f)) { content() }
            }
        } else {
            androidx.compose.material3.ModalNavigationDrawer(
                drawerState = drawer,
                drawerContent = {
                    androidx.compose.material3.ModalDrawerSheet(drawerContainerColor = PiTheme.colors.sidebar, drawerShape = androidx.compose.ui.graphics.RectangleShape, modifier = Modifier.width(PiDims.sidebarWidth)) {
                        sidebar(false) { r -> scope.launch { drawer.close() }; navigate(r) }
                    }
                },
                content = content,
            )
        }
    }
}

@Composable
private fun Body(
    nav: NavHostController, repos: Repositories, go: (String) -> Unit, back: () -> Unit,
    updater: ai.pipilot.app.update.AppUpdater?, onSignedOut: () -> Unit,
) {
    run {
        NavHost(nav, startDestination="dashboard", modifier = Modifier.fillMaxSize()) {
            composable("dashboard") { DashboardScreen(viewModel(factory = vmFactory { DashboardViewModel(repos) }), onNavigate = go) }
            composable("ai") { AiScreen(viewModel(factory = vmFactory { AiViewModel(repos) })) }
            composable("quick") { ProjectsScreen(viewModel(factory = vmFactory { ProjectsViewModel(repos) })) }
            composable("deployments") { DeploymentsScreen(viewModel(factory = vmFactory { DeploymentsViewModel(repos) })) }
            composable("services") { ServicesScreen(viewModel(factory = vmFactory { ServicesViewModel(repos) })) }
            composable("storage") { StorageScreen(viewModel(factory = vmFactory { StorageViewModel(repos) })) }
            composable("docker") { DockerScreen(viewModel(factory = vmFactory { DockerViewModel(repos) }), onBack = back) }
            composable("logs") { LogsScreen(viewModel(factory = vmFactory { LogsViewModel(repos) }), onBack = back) }
            composable("terminal") { TerminalScreen(viewModel(factory = vmFactory { TerminalViewModel(repos) }), onBack = back) }
            composable("files") { FilesScreen(viewModel(factory = vmFactory { FilesViewModel(repos) }), onBack = back) }
            composable("backups") { BackupsScreen(viewModel(factory = vmFactory { BackupsViewModel(repos) }), onBack = back) }
            composable("network") { NetworkScreen(viewModel(factory = vmFactory { NetworkViewModel(repos) }), onBack = back) }
            composable("processes") { ProcessesScreen(viewModel(factory = vmFactory { ProcessesViewModel(repos) }), onBack = back) }
            composable("security") { SecurityScreen(viewModel(factory = vmFactory { SecurityViewModel(repos) }), onBack = back) }
            composable("updates") {
                if (updater != null) UpdatesScreen(updater, onBack = back)
            }
            composable("settings") {
                SettingsScreen(viewModel(factory = vmFactory { SettingsViewModel(repos) }), onSignedOut = onSignedOut, onOpenSecurity = { go("security") }, onBack = back)
            }
        }
    }
}
