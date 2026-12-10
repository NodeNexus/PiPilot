package ai.pipilot.core.designsystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartDataTest {
    private fun assertIntegralAndBounded(d: ChartData) {
        d.series.forEach { (xs, ys) ->
            assertEquals(xs.size, ys.size)
            xs.forEach { x -> assertEquals("x=$x must be a whole number", Math.rint(x), x, 0.0) }
            assertTrue("x must be increasing", xs.zipWithNext().all { (a, b) -> b > a })
            assertTrue("≤ $MAX_STEPS steps", (xs.maxOrNull() ?: 0.0) <= MAX_STEPS)
        }
    }

    /** The exact pattern that crashed the dashboard: live samples ~2 s apart with millisecond jitter. */
    @Test fun liveSamplesWithJitterBecomeWholeNumbers() {
        val t0 = 1_765_000_000_123L
        val pts = (0 until 300).map { i -> (t0 + i * 2_000L + (i * 37 % 13)) to (i % 100).toDouble() }
        val d = assertNotNullData(toChartData(listOf(pts, pts.map { it.first to it.second / 2 })))
        assertEquals(1_000L, d.unitMs)
        assertIntegralAndBounded(d)
        assertEquals(300, d.series[0].first.size)
    }

    @Test fun weekOfMinuteSamplesUsesACoarserUnit() {
        val pts = (0 until 7 * 1440).map { i -> (1_765_000_000_000L + i * 60_000L + 417) to 50.0 }
        val d = assertNotNullData(toChartData(listOf(pts)))
        assertTrue(d.unitMs >= 1_800_000)
        assertIntegralAndBounded(d)
    }

    @Test fun pointsInTheSameBucketAreMergedLastWins() {
        val d = assertNotNullData(toChartData(listOf(listOf(0L to 1.0, 200L to 2.0, 5_000L to 3.0))))
        assertEquals(listOf(0.0, 5.0), d.series[0].first)
        assertEquals(listOf(2.0, 3.0), d.series[0].second)
    }

    @Test fun tooLittleOrInvalidDataGivesNull() {
        assertNull(toChartData(listOf(listOf(1L to 1.0))))
        assertNull(toChartData(listOf(emptyList(), listOf(5L to Double.NaN, 9L to 2.0))))
        assertNull(toChartData(emptyList()))
    }

    private fun assertNotNullData(d: ChartData?): ChartData { assertNotNull(d); return d!! }
}
