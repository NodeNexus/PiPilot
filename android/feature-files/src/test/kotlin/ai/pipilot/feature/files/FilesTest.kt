package ai.pipilot.feature.files

import ai.pipilot.testing.FakeRepositories
import ai.pipilot.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class FilesTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun paths() {
        assertEquals("a", joinPath("", "a")); assertEquals("x/y/a", joinPath("x/y/", "a"))
        assertEquals("x", parentPath("x/y")); assertEquals("", parentPath("x"))
    }

    @Test fun editSavesWithOptimisticConcurrencyHash() = runTest {
        val r = FakeRepositories()
        val vm = FilesViewModel(r)
        assertEquals("data", vm.root.value?.name)
        vm.openFile(ai.pipilot.domain.model.FileEntry("notes.txt", "notes.txt", "file"))
        assertTrue(vm.open.value!!.editable)
        assertFalse(vm.open.value!!.dirty)
        vm.edit("changed")
        assertTrue(vm.open.value!!.dirty)
        vm.save()
        assertTrue(r.calls.contains("write:notes.txt:abc"))
        assertEquals("Saved notes.txt", vm.message.value)
    }

    @Test fun mkdirRenameDeleteInCurrentFolder() = runTest {
        val r = FakeRepositories()
        val vm = FilesViewModel(r)
        vm.navigate("srv")
        vm.mkdir("new")
        vm.rename(ai.pipilot.domain.model.FileEntry("a.txt", "srv/a.txt", "file"), "b.txt")
        vm.delete(ai.pipilot.domain.model.FileEntry("b.txt", "srv/b.txt", "file"), "b.txt")
        assertEquals(listOf("mkdir:srv/new", "rename:srv/a.txt:srv/b.txt", "delete:srv/b.txt:b.txt"), r.calls)
    }
}
