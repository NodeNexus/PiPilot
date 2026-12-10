package ai.pipilot.feature.dashboard

import ai.pipilot.core.ui.Loadable
import ai.pipilot.domain.model.AlertItem
import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.model.Snapshot
import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.Fixtures
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DashboardViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun loadsSnapshotAlertsAndPendingApprovalsFromAgentFixtures() = runTest {
        val repos = FakeRepositories().apply {
            snapshotValue = Fixtures.load<Snapshot>("system_snapshot")
            alertsValue = Fixtures.load<List<AlertItem>>("alerts")
            approvalsValue = Fixtures.load<List<Approval>>("approvals")
        }
        val vm = DashboardViewModel(repos)
        val snap = (vm.snapshot.value as Loadable.Ready).data
        assertEquals("Raspberry Pi 4 Model B Rev 1.4", snap.system?.board)
        assertEquals(1, vm.alerts.value.size)
        assertTrue(vm.approvals.value.all { it.isPending })
        assertTrue(vm.approvals.value.isNotEmpty())
    }

    @Test fun liveMetricsAppendToTheLiveChartAndExpireAfterTenMinutes() = runTest {
        val repos = FakeRepositories()
        val vm = DashboardViewModel(repos)
        val base = Fixtures.data("system_snapshot") as JsonObject
        for (i in 0 until 3) {
            val ev = JsonObject(base + ("ts" to kotlinx.serialization.json.JsonPrimitive(1_000_000L + i * 2000)))
            repos.realtime.emit("system.metrics", ev)
        }
        assertEquals(3, vm.live.value.size)
        assertEquals(1_004_000L, (vm.snapshot.value as Loadable.Ready).data.ts)
        vm.append(LivePoint(1_000_000L + 11 * 60_000, 1.0, 2.0, 3.0))
        assertEquals("old samples beyond 10 min are dropped", 1, vm.live.value.size)
    }

    @Test fun historyRangeQueriesTheRightWindow() = runTest {
        val repos = FakeRepositories()
        val vm = DashboardViewModel(repos, now = { 100_000_000L })
        vm.setRange(HistoryRange.HOUR)
        assertTrue(repos.calls.contains("history:${100_000_000L - 3_600_000}:100000000"))
        vm.setRange(HistoryRange.LIVE)
        assertEquals(1, repos.calls.count { it.startsWith("history:") })
    }

    @Test fun approvingFromTheDashboardRefreshesPendingList() = runTest {
        val repos = FakeRepositories().apply { approvalsValue = Fixtures.load<List<Approval>>("approvals").filter { it.isPending } }
        val vm = DashboardViewModel(repos)
        val a = vm.approvals.value.first()
        vm.approvalController.decide(a, approve = true)
        assertTrue(repos.calls.contains("decide:${a.id}:true"))
        assertTrue(vm.approvals.value.none { it.id == a.id })
        assertTrue(vm.approvalController.message.value!!.startsWith("Approved"))
    }

    @Test fun missingSignerIsReportedNotSwallowed() = runTest {
        val repos = FakeRepositories().apply { approvalsValue = Fixtures.load<List<Approval>>("approvals").filter { it.isPending }; signerAvailable = false }
        val vm = DashboardViewModel(repos)
        vm.approvalController.decide(vm.approvals.value.first(), approve = true)
        assertEquals("Biometric approval is not available right now", vm.approvalController.message.value)
        assertTrue(vm.approvals.value.isNotEmpty())
    }
}
