package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// 0.4.30：播不了自动切换——同源优先、下一源按序、去重、按集匹配跳过、到末尾停、25 秒起播门。
class AutoSwitch0430Test {

    @Test
    fun sameSourceOrderDedupeAndEnd() {
        val names = listOf("L1", "L2", "L2", "L3")
        val tried = mutableSetOf<String>()
        assertEquals("L2", AutoSwitchPlan.nextSameSourceLine(names, "L1", tried))
        tried.add("L2")
        assertEquals("L3", AutoSwitchPlan.nextSameSourceLine(names, "L1", tried))
        tried.add("L3")
        assertNull(AutoSwitchPlan.nextSameSourceLine(names, "L1", tried))
    }

    @Test
    fun otherSourceOrderDedupeAndEnd() {
        val a = AltSource("api-a", "id1", "A")
        val b = AltSource("api-b", "id2", "B")
        val c = AltSource("api-c", "id3", "C")
        val alts = listOf(a, a, b, c)
        val tried = mutableSetOf<Pair<String, String>>()
        assertEquals(a, AutoSwitchPlan.nextOtherSource(alts, tried))
        tried.add("api-a" to "id1")
        assertEquals(b, AutoSwitchPlan.nextOtherSource(alts, tried))
        tried.add("api-b" to "id2")
        assertEquals(c, AutoSwitchPlan.nextOtherSource(alts, tried))
        tried.add("api-c" to "id3")
        assertNull(AutoSwitchPlan.nextOtherSource(alts, tried))
    }

    @Test
    fun playableEpisodeSkipsBlankUnplayableAndTried() {
        val good = "https://cdn.example.com/movie/index.m3u8"
        val other = "https://cdn.example.com/movie/other.m3u8"
        val lineEps = listOf(
            AltSourceEp("线路1", Episode("第1集", "https://cdn.example.com/page.html")),
            AltSourceEp("线路1", Episode("第1集", good)),
            AltSourceEp("线路2", Episode("第1集", other)),
        )
        val picked = AutoSwitchPlan.firstPlayableAltEpisode(lineEps, setOf(good)) { it }
        assertEquals(other, picked?.episode?.url)
        assertNull(AutoSwitchPlan.firstPlayableAltEpisode(lineEps, setOf(good, other)) { it })
        assertNull(AutoSwitchPlan.firstPlayableAltEpisode(emptyList(), emptySet()) { it })
    }

    @Test
    fun startTimeoutIsTwentyFiveSeconds() {
        assertEquals(25_000L, PlayerConfig.vodSwitchStartTimeoutMs)
        assertTrue(PlayerConfig.autoSwitchOtherSource)
        val guard = PlaybackGuardState()
        assertFalse(guard.startAttemptTimedOut(25_999L, 1_000L, false))
        assertTrue(guard.startAttemptTimedOut(26_000L, 1_000L, false))
        assertFalse(guard.startAttemptTimedOut(26_000L, 1_000L, true))
        assertFalse(guard.startAttemptTimedOut(26_000L, 0L, false))
    }
}
