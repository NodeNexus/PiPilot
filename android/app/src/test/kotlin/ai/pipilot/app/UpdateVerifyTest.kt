package ai.pipilot.app

import ai.pipilot.app.update.ArchiveFacts
import ai.pipilot.app.update.isNewer
import ai.pipilot.app.update.verifyUpdate
import ai.pipilot.domain.model.AppUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateVerifyTest {
    private val pkg = "ai.pipilot.app"
    private val signer = setOf("ab".repeat(32))
    private val upd = AppUpdate(pkg, versionCode = 3, versionName = "1.0.2", sha256 = "c0ffee".padEnd(64, '0'), size = 10)
    private fun check(sha: String = upd.sha256, installed: Long = 2, archive: ArchiveFacts? = ArchiveFacts(pkg, 3, signer), readable: Boolean = true, update: AppUpdate = upd) =
        verifyUpdate(update, sha, pkg, installed, signer, archive, readable)

    @Test fun acceptsAMatchingNewerSameSignerApk() {
        assertNull(check())
        assertNull(check(sha = upd.sha256.uppercase()))
    }

    @Test fun refusesCorruptForeignOldOrResignedApks() {
        assertTrue(check(sha = "0".repeat(64))!!.contains("SHA-256"))
        assertTrue(check(archive = null)!!.contains("not a valid APK"))
        assertTrue(check(archive = ArchiveFacts("com.evil", 3, signer))!!.contains("different app"))
        assertTrue(check(update = upd.copy(appId = "com.evil"))!!.contains("different app"))
        assertTrue(check(archive = ArchiveFacts(pkg, 4, signer))!!.contains("was published"))
        assertTrue(check(installed = 3)!!.contains("not newer"))
        assertTrue(check(archive = ArchiveFacts(pkg, 3, setOf("cd".repeat(32))))!!.contains("different key"))
        assertTrue(check(archive = ArchiveFacts(pkg, 3, emptySet()))!!.contains("different key"))
    }

    @Test fun olderAndroidWithoutReadableArchiveSignersDefersToTheSystemCheck() {
        assertNull(check(archive = ArchiveFacts(pkg, 3, emptySet()), readable = false))
    }

    @Test fun newerness() {
        assertTrue(isNewer(upd, pkg, 2))
        assertFalse(isNewer(upd, pkg, 3))
        assertFalse(isNewer(null, pkg, 1))
        assertFalse(isNewer(upd.copy(appId = "x"), pkg, 1))
        assertEquals(false, isNewer(upd, pkg, 99))
    }

    @Test fun notFoundFromAnOlderAgentIsExplained() {
        val msg = ai.pipilot.app.update.checkFailureMessage(ai.pipilot.domain.repository.ApiException(404, "NOT_FOUND", "Route not found"))
        assertTrue(msg.contains("older than the app"))
        assertEquals("boom", ai.pipilot.app.update.checkFailureMessage(RuntimeException("boom")))
    }
}
