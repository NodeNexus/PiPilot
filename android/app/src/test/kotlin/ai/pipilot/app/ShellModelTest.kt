package ai.pipilot.app

import ai.pipilot.app.ui.NAV_SECTIONS
import ai.pipilot.app.ui.breadcrumbFor
import ai.pipilot.app.ui.buildNotices
import ai.pipilot.app.ui.buildStatusItems
import ai.pipilot.core.designsystem.Severity
import ai.pipilot.core.designsystem.searchNav
import ai.pipilot.core.designsystem.topSeverity
import ai.pipilot.domain.model.AlertItem
import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.repository.ConnectionState
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class ShellModelTest {
    private val now = 1_000_000L

    @Test fun routesAreUniqueAndEveryEntryHasASection() {
        val routes = NAV_SECTIONS.flatMap { it.items }.map { it.route }
        assertEquals(routes.size, routes.toSet().size)
        assertEquals(listOf(null, "System", "Services", "Management", "Security"), NAV_SECTIONS.map { it.title })
    }

    @Test fun searchMatchesLabelRouteAndKeywords() {
        assertEquals(listOf("storage"), searchNav(NAV_SECTIONS, "disk").map { it.route })
        assertEquals(listOf("docker"), searchNav(NAV_SECTIONS, "  DOCKER ").map { it.route })
        assertTrue("terminal" in searchNav(NAV_SECTIONS, "shell").map { it.route })
        assertTrue(searchNav(NAV_SECTIONS, "").isEmpty())
        assertTrue(searchNav(NAV_SECTIONS, "zzzz").isEmpty())
    }

    @Test fun breadcrumbs() {
        assertEquals(listOf("PiPilot", "Dashboard"), breadcrumbFor("dashboard"))
        assertEquals(listOf("PiPilot", "Services", "Docker"), breadcrumbFor("docker"))
        assertEquals(listOf("PiPilot"), breadcrumbFor("nope"))
        assertEquals(listOf("PiPilot"), breadcrumbFor(null))
    }

    @Test fun noticesListAlertsThenApprovals() {
        val alerts = listOf(AlertItem("1", null, "cpu", "warning", "CPU high", now - 5_000), AlertItem("2", null, "disk", "critical", "Disk full", now - 1_000))
        val ap = Approval("a", null, null, null, "Deploy x", "h", "pending", now - 60_000, now + 1)
        val n = buildNotices(alerts, listOf(ap), now)
        assertEquals(listOf("Disk full", "CPU high", "Approval needed: Deploy x"), n.map { it.title })
        assertEquals("deployments", n.last().route)
        assertEquals(Severity.Critical, topSeverity(n))
        assertEquals(Severity.Info, topSeverity(emptyList()))
    }

    @Test fun statusBarShowsOnlyRealValues() {
        val s = buildStatusItems("pi", ConnectionState.CONNECTED, true, "1.0.0", now - 3_000, 2, now).associate { it.label to it }
        assertEquals("pi", s["Server"]!!.value)
        assertEquals("Connected", s["Connection"]!!.value); assertEquals(Severity.Healthy, s["Connection"]!!.severity)
        assertEquals("Up", s["Tailscale"]!!.value); assertEquals("v1.0.0", s["Agent"]!!.value)
        assertEquals("3s ago", s["Telemetry"]!!.value); assertEquals("2 active", s["Tasks"]!!.value)
        val unknown = buildStatusItems(null, ConnectionState.DISCONNECTED, null, null, null, null, now).associate { it.label to it }
        assertEquals("—", unknown["Server"]!!.value); assertEquals("Unknown", unknown["Tailscale"]!!.value)
        assertEquals(Severity.Critical, unknown["Connection"]!!.severity); assertEquals("—", unknown["Telemetry"]!!.value)
    }
}
