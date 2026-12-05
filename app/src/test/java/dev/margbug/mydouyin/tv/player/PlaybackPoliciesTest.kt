package dev.margbug.mydouyin.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPoliciesTest {
    @Test
    fun prefetchPolicyTriggersEarlyForShortClipsAndNearEndForLongVideos() {
        assertFalse(PrefetchPolicy.shouldPrefetch(1_000, 90_000, 1f))
        assertTrue(PrefetchPolicy.shouldPrefetch(2_000, 90_000, 1f))
        val long = 2_700_000L
        assertFalse(PrefetchPolicy.shouldPrefetch(600_000, long, 1f))
        assertTrue(PrefetchPolicy.shouldPrefetch(long - 30_000, long, 1f))
        assertTrue(PrefetchPolicy.shouldPrefetch(long - 60_000, long, 2f))
        assertFalse(PrefetchPolicy.shouldPrefetch(-1, 90_000, 1f))
        assertFalse(PrefetchPolicy.shouldPrefetch(90_000, 90_000, 1f))
        assertFalse(PrefetchPolicy.shouldPrefetch(5_000, 0, 1f))
        assertFalse(PrefetchPolicy.shouldPrefetch(5_000, 90_000, 0f))
    }

    @Test
    fun recoveryBudgetStepsThroughThreeBackoffsAndResets() {
        val budget = RecoveryBudget()
        assertTrue(budget.remaining)
        assertEquals(1_000L, budget.delayMillis)
        assertTrue(budget.consume())
        assertEquals(2_500L, budget.delayMillis)
        assertTrue(budget.consume())
        assertEquals(5_000L, budget.delayMillis)
        assertTrue(budget.consume())
        assertFalse(budget.remaining)
        assertNull(budget.delayMillis)
        assertFalse(budget.consume())
        budget.reset()
        assertTrue(budget.remaining)
        assertEquals(0, budget.attempts)
        assertEquals(1_000L, budget.delayMillis)
    }

    @Test
    fun sleepTimerSupportsEpisodesAndMinutes() {
        var now = 1_000L
        val timer = SleepTimer { now }
        assertEquals("关闭", timer.label())
        assertFalse(timer.active)
        timer.afterEpisodes(2)
        assertEquals("剩 2 集", timer.label())
        assertFalse(timer.onEpisodeEnded())
        assertEquals("本集播完", timer.label())
        assertTrue(timer.onEpisodeEnded())
        assertEquals("关闭", timer.label())
        timer.afterMinutes(30)
        assertTrue(timer.active)
        assertEquals("30分钟", timer.label())
        now += 1_740_000
        assertFalse(timer.poll())
        assertEquals("1分钟", timer.label())
        now += 60_000
        assertTrue(timer.poll())
        assertFalse(timer.active)
    }

    @Test
    fun formatCountFormatsChineseUnitsCleanly() {
        assertEquals("0", formatCount(0))
        assertEquals("452", formatCount(452))
        assertEquals("1万", formatCount(10_000))
        assertEquals("12.3万", formatCount(123_456))
        assertEquals("1亿", formatCount(100_000_000))
        assertEquals("1.2亿", formatCount(120_000_000))
    }
}
