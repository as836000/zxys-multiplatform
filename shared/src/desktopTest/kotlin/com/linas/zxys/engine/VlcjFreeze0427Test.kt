package com.linas.zxys.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 0.4.27 暂停恢复后画面冻结守护（纯函数 [vlcFrozenFrameAction]）：
 * 进度在走、画面帧停住才触发；暂停/缓冲/纯音频/直播/未起播/片尾/已停手都不触发。
 * 台阶：0 小跳冲一下 → 1 原地重开 → 2 升级（硬解退软解 / 软解停手）。
 */
class VlcjFreeze0427Test {

    private fun act(
        profile: VlcjProfile = VlcjProfile.VOD,
        audioOnly: Boolean = false,
        everPlayed: Boolean = true,
        paused: Boolean = false,
        buffering: Boolean = false,
        playing: Boolean = true,
        nearEnd: Boolean = false,
        frames: Int = 500,
        stagnant: Long = 3_000L,
        advanced: Long = 2_000L,
        level: Int = 0,
        exhausted: Boolean = false
    ): VlcjFreezeAction? = vlcFrozenFrameAction(
        profile, audioOnly, everPlayed, paused, buffering, playing, nearEnd, frames,
        stagnant, advanced, level, exhausted
    )

    @Test
    fun frozenWhileProgressAdvancesTriggersLadder() {
        // 恢复后画面冻住、进度在走：先小跳
        assertEquals(VlcjFreezeAction.SEEK_FLUSH, act())
        // 小跳后还冻：原地重开
        assertEquals(VlcjFreezeAction.REOPEN, act(level = 1))
        // 重开后还冻：升级（引擎里硬解退软解、软解停手）
        assertEquals(VlcjFreezeAction.ESCALATE, act(level = 2))
        assertEquals(VlcjFreezeAction.ESCALATE, act(level = 9))
    }

    @Test
    fun thresholdsAreNotTriggeredEarly() {
        // 帧停住不够久（解码器自己喘气中）→ 不动手
        assertNull(act(stagnant = VlcjPlayerEngine.FREEZE_STAGNANT_MS - 1))
        assertEquals(VlcjFreezeAction.SEEK_FLUSH, act(stagnant = VlcjPlayerEngine.FREEZE_STAGNANT_MS))
        // 进度没真前进（真缓冲/真卡死）→ 不算冻帧症状，交给原有 VodWatchdog
        assertNull(act(advanced = VlcjPlayerEngine.FREEZE_MIN_POS_ADVANCE_MS - 1))
        assertEquals(VlcjFreezeAction.SEEK_FLUSH, act(advanced = VlcjPlayerEngine.FREEZE_MIN_POS_ADVANCE_MS))
    }

    @Test
    fun normalConditionsNeverTrigger() {
        assertNull(act(paused = true), "用户暂停帧停是正常的")
        assertNull(act(buffering = true), "缓冲中不判")
        assertNull(act(playing = false), "没在播不判")
        assertNull(act(everPlayed = false), "还没出过首帧不判（无帧归 0.4.26 看门狗）")
        assertNull(act(frames = 0), "一帧没有不判")
        assertNull(act(audioOnly = true), "纯音频永远没视频帧")
        assertNull(act(profile = VlcjProfile.LIVE), "直播不跑冻帧守护")
        assertNull(act(nearEnd = true), "片尾交给 Ended")
        assertNull(act(exhausted = true), "梯子走完停手，防死循环")
        assertNull(act(exhausted = true, level = 2))
    }
}
