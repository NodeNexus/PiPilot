package ai.pipilot.feature.docker

import ai.pipilot.core.ui.Loadable
import ai.pipilot.domain.model.ContainerSummary
import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DockerTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun overviewDetailAndAction() = runTest {
        val r = FakeRepositories()
        val vm = DockerViewModel(r)
        assertTrue(vm.overview.value is Loadable.Ready)
        vm.open(ContainerSummary("id1", name = "kuma", image = "louislam/uptime-kuma", state = "exited"))
        assertEquals("kuma", (vm.detail.value as Loadable.Ready).data.name)
        vm.action("kuma", "start")
        assertEquals("kuma: start done", vm.message.value)
        vm.close()
        assertEquals(null, vm.detail.value)
    }
}
