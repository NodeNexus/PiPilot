package ai.pipilot.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplayRefreshTest {
    private val m60 = RefreshMode(1, 1080, 2400, 60f)
    private val m120 = RefreshMode(2, 1080, 2400, 120f)
    private val otherResolution = RefreshMode(3, 1440, 3200, 144f)

    @Test fun picksTheFastestModeWithoutChangingResolution() {
        assertEquals(m120, fastestMode(m60, listOf(m60, m120, otherResolution)))
    }

    @Test fun doesNothingOnA60HzPanelOrWhenAlreadyFastest() {
        assertNull(fastestMode(m60, listOf(m60, otherResolution)))
        assertNull(fastestMode(m120, listOf(m60, m120)))
    }
}
