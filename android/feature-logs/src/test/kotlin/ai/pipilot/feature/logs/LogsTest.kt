package ai.pipilot.feature.logs

import ai.pipilot.domain.model.LogLine
import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.Fixtures
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LogsTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun levelFilterKeepsMoreSevere() {
        val lines = listOf("debug", "info", "warning", "error", "crit", "weird").map { LogLine(level = it, message = it) }
        assertEquals(listOf("warning", "error", "crit"), filterByLevel(lines, "warning").map { it.level })
        assertEquals(6, filterByLevel(lines, null).size)
        assertEquals(listOf("error", "crit"), filterByLevel(lines, "error").map { it.level })
    }

    @Test fun queryAndFollow() = runTest {
        val r = FakeRepositories().apply { logLines = Fixtures.load("logs") }
        val vm = LogsViewModel(r)
        vm.level = "error"; vm.query = "nginx"
        vm.select("journal", null)
        assertTrue(r.calls.contains("logs:journal:error:nginx"))
        assertEquals(r.logLines.size, vm.lines.value.size)
        vm.toggleFollow()
        assertTrue(vm.following.value)
        r.followFlow.emit(LogLine(1, "error", null, "new line"))
        assertEquals("new line", vm.lines.value.last().message)
        vm.toggleFollow()
        assertFalse(vm.following.value)
    }
}
