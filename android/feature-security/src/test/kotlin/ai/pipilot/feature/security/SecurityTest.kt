package ai.pipilot.feature.security

import ai.pipilot.core.ui.Loadable
import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SecurityTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun ownerSeesKeyStatusAndCanCreateCodes() = runTest {
        val r = FakeRepositories()
        val vm = SecurityViewModel(r)
        val o = (vm.overview.value as Loadable.Ready).data
        assertTrue(o.key.registered); assertEquals("owner", o.me.role)
        vm.createCode("viewer")
        assertEquals("ABCD2345", vm.code.value?.code)
        vm.registerKey()
        assertTrue(r.calls.containsAll(listOf("code:viewer", "registerKey")))
    }
}
