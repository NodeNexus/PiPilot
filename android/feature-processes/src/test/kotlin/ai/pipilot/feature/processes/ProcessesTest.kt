package ai.pipilot.feature.processes

import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.MainDispatcherRule
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ProcessesTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)

    @Test fun pollsEveryFiveSecondsWithSelectedSort() = runTest(dispatcher) {
        val r = FakeRepositories()
        val store = ViewModelStore()
        val vm = ProcessesViewModel(r)
        @Suppress("RestrictedApi") store.put("p", vm)
        runCurrent()
        assertEquals(listOf("processes:cpu"), r.calls)
        vm.setSort("memory")
        runCurrent()
        advanceTimeBy(5_001)
        assertEquals(listOf("processes:cpu", "processes:memory", "processes:memory"), r.calls)
        store.clear() // cancels viewModelScope, stopping the polling loop
    }
}
