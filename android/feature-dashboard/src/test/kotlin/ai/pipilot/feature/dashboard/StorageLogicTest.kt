package ai.pipilot.feature.dashboard

import ai.pipilot.domain.model.Backup
import ai.pipilot.domain.model.Filesystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageLogicTest {
    private fun b(dir: String?, size: Long?) = Backup(id = dir ?: "x", kind = "database", status = "verified", createdAt = 1, sizeBytes = size, directory = dir)

    @Test fun backupsGroupByParentFolder() {
        val l = backupLocations(listOf(b("/data/backups/2026-a", 100), b("/data/backups/2026-b", 50), b("/mnt/usb/x", 500), b(null, 9)))
        assertEquals(listOf("/mnt/usb", "/data/backups"), l.map { it.directory })
        assertEquals(2, l[1].count); assertEquals(150L, l[1].bytes)
        assertEquals("/", backupParent("/only"))
    }

    @Test fun virtualFilesystemsAreHidden() {
        assertTrue(isRealFilesystem(Filesystem(mountpoint = "/", fstype = "ext4", total = 10)))
        assertFalse(isRealFilesystem(Filesystem(mountpoint = "/run", fstype = "tmpfs", total = 10)))
        assertFalse(isRealFilesystem(Filesystem(mountpoint = "/x", fstype = "ext4", total = 0)))
    }
}

class OverviewCountsTest {
    @Test fun containerCountsSeparateStoppedFailedAndOther() {
        fun c(s: String) = ai.pipilot.domain.model.ContainerSummary(id = s, name = s, image = "i", state = s)
        val n = containerCounts(listOf(c("running"), c("running"), c("exited"), c("dead"), c("restarting")))
        assertEquals(listOf(2, 1, 1, 1), listOf(n.running, n.stopped, n.failed, n.other))
        assertEquals(5, n.total)
    }
}
