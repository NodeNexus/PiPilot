package ai.pipilot.feature.services

import ai.pipilot.core.ui.Loadable
import ai.pipilot.domain.model.ServiceEntry
import ai.pipilot.domain.repository.ApiException
import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.Fixtures
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ServicesTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun listsAgentServicesAndRunsAllowedAction() = runTest {
        val r = FakeRepositories().apply { servicesValue = Fixtures.load<List<ServiceEntry>>("services") }
        val vm = ServicesViewModel(r)
        val list = (vm.list.value as Loadable.Ready).data
        assertTrue(list.isNotEmpty())
        vm.action(list.first(), "restart")
        assertTrue(r.calls.contains("service:${list.first().id}:restart"))
        assertTrue(vm.message.value!!.contains("restart done"))
    }

    @Test fun protectedRefusalIsShown() = runTest {
        val r = FakeRepositories().apply { servicesValue = Fixtures.load("services") }
        val vm = ServicesViewModel(r)
        r.failWith = ApiException(403, "PROTECTED", "systemd:cloudflared.service is protected")
        vm.action(r.servicesValue.first(), "stop")
        assertEquals("systemd:cloudflared.service is protected", vm.message.value)
        assertTrue(vm.busy.value.isEmpty())
    }

    @Test fun registeringMonitorOnlyIsProtected() = runTest {
        val r = FakeRepositories()
        ServicesViewModel(r).register("pm2", "unistick", emptyList())
        assertEquals("register:pm2:unistick:true", r.calls.single())
    }
}
