package ai.pipilot.feature.backups

import ai.pipilot.domain.model.Approval
import ai.pipilot.domain.model.Backup
import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.Fixtures
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class BackupsTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun createVerifyAndRequestRestore() = runTest {
        val r = FakeRepositories().apply { approvalsValue = Fixtures.load<List<Approval>>("approvals") }
        val vm = BackupsViewModel(r)
        val b = Fixtures.load<List<Backup>>("backups").first()
        vm.create("database"); vm.verify(b)
        vm.showRestorePlan(b)
        assertEquals(b.id, vm.plan.value?.second?.backupId)
        vm.requestRestore(b)
        assertNull(vm.plan.value)
        assertTrue(r.calls.containsAll(listOf("backup:database:null", "verify:${b.id}", "restore:${b.id}")))
    }
}
