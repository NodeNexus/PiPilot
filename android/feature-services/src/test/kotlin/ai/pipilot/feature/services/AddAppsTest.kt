package ai.pipilot.feature.services

import ai.pipilot.domain.model.DiscoveredService
import ai.pipilot.domain.repository.ApiException
import ai.pipilot.domain.repository.OUTDATED_AGENT_MESSAGE
import ai.pipilot.domain.repository.userMessage
import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AddAppsTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun addsOnlyUnregisteredAppsAsViewOnly() = runTest {
        val r = FakeRepositories().apply {
            discoveredValue = mapOf(
                "pm2" to listOf(DiscoveredService("web"), DiscoveredService("old", registered = true)),
                "docker" to listOf(DiscoveredService("db")),
            )
        }
        ServicesViewModel(r).addMyApps()
        assertEquals(listOf("register:pm2:web:true", "register:docker:db:true"), r.calls.filter { it.startsWith("register:") })
    }

    @Test fun unknownRouteExplainsThatThePiNeedsAnUpdate() {
        assertEquals(OUTDATED_AGENT_MESSAGE, ApiException(404, "NOT_FOUND", "Route not found").userMessage())
        assertEquals("Project not found", ApiException(404, "NOT_FOUND", "Project not found").userMessage())
    }
}
