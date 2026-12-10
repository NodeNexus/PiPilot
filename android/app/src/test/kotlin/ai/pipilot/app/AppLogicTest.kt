package ai.pipilot.app

import ai.pipilot.app.notifications.alertsToNotify
import ai.pipilot.app.ui.ALL_ROUTES
import ai.pipilot.app.ui.normalizeCode
import ai.pipilot.domain.model.AlertItem
import ai.pipilot.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLogicTest {
    @Test fun onlyNewOpenWarningsAndCriticalsNotify() {
        val open = Fixtures.load<List<AlertItem>>("alerts")
        val a = open.first()
        assertEquals(listOf(a), alertsToNotify(open, emptySet()))
        assertTrue(alertsToNotify(open, setOf(a.id)).isEmpty())
        assertTrue(alertsToNotify(listOf(a.copy(acknowledgedAt = 1)), emptySet()).isEmpty())
        assertTrue(alertsToNotify(listOf(a.copy(resolvedAt = 1)), emptySet()).isEmpty())
        assertTrue(alertsToNotify(listOf(a.copy(severity = "info")), emptySet()).isEmpty())
    }

    @Test fun pairingCodeNormalisation() {
        assertEquals("ABCD2345", normalizeCode(" abcd-2345 "))
    }

    @Test fun everyScreenIsRoutable() {
        assertEquals(16, ALL_ROUTES.size)
        assertTrue(listOf("dashboard", "ai", "docker", "services", "logs", "terminal", "files", "deployments", "backups", "network", "processes", "security", "settings", "updates", "storage", "quick").all { it in ALL_ROUTES })
    }
}
