package com.linas.zxys.engine

import com.linas.zxys.data.VideoEnhance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 0.4.26 桌面 VLC 硬解优先：默认 HW(any)；SOFT 才 none+多线程；缓存数字/画质增强两档一致（不动）；
 * 回退判定纯函数（无帧/纯绿/已回退/暂停/软解模式）；纯绿帧抽样判定（纯色绿 vs 有纹理的绿画面）。
 */
class VlcjHwMode0426Test {

    @Test
    fun hwOptionsPreferHardwareAndKeepCaches() {
        val vod = VlcjRuntime.options(VlcjProfile.VOD, VlcjHwMode.HW)
        assertTrue("--avcodec-hw=any" in vod, "硬解优先: $vod")
        assertFalse("--avcodec-hw=none" in vod)
        assertFalse(vod.any { it.startsWith("--avcodec-threads") }, "硬解档不掺软解线程选项: $vod")
        assertTrue("--network-caching=5000" in vod, "点播缓存不动: $vod")
        val live = VlcjRuntime.options(VlcjProfile.LIVE, VlcjHwMode.HW)
        assertTrue("--avcodec-hw=any" in live)
        assertTrue("--network-caching=1000" in live, "直播缓存（7747684 起播提速调到 1000）: $live")
        // 默认（不传模式）就是硬解优先
        assertTrue("--avcodec-hw=any" in VlcjRuntime.options(VlcjProfile.VOD))
    }

    @Test
    fun softOptionsUseNoneWithMultithreadAndKeepCaches() {
        val vod = VlcjRuntime.options(VlcjProfile.VOD, VlcjHwMode.SOFT)
        assertTrue("--avcodec-hw=none" in vod, "软解档: $vod")
        assertTrue("--avcodec-threads=0" in vod, "软解多线程（VLC 3.0 真选项，0=按核数自动）: $vod")
        assertTrue("--network-caching=5000" in vod)
        val live = VlcjRuntime.options(VlcjProfile.LIVE, VlcjHwMode.SOFT)
        assertTrue("--avcodec-hw=none" in live && "--avcodec-threads=0" in live)
        assertTrue("--network-caching=1000" in live)
    }

    @Test
    fun sharpenSwitchAppliesToBothModes() {
        val orig = VideoEnhance.enabled
        try {
            VideoEnhance.enabled = true
            for (mode in VlcjHwMode.entries) {
                val o = VlcjRuntime.options(VlcjProfile.VOD, mode)
                assertTrue("--video-filter=sharpen" in o, "sharpen 两档都在: $mode $o")
            }
            VideoEnhance.enabled = false
            for (mode in VlcjHwMode.entries) {
                val o = VlcjRuntime.options(VlcjProfile.VOD, mode)
                assertFalse(o.any { it.contains("sharpen") }, "关时两档都没 sharpen: $mode $o")
            }
        } finally {
            VideoEnhance.enabled = orig
        }
    }

    private fun reason(
        mode: VlcjHwMode = VlcjHwMode.HW, used: Boolean = false, paused: Boolean = false,
        frames: Int = 0, played: Boolean = false, elapsed: Long = 0L, timeout: Long = 12_000L,
        idle: Long = 0L, streak: Int = 0
    ): String? = vlcHwFallbackReason(mode, used, paused, frames, played, elapsed, timeout, idle, streak)

    @Test
    fun noFrameFallbackRules() {
        // 已 Playing、超时还没帧 → 退软解
        assertNotNull(reason(played = true, elapsed = 12_000L))
        // 没超时 → 不退
        assertNull(reason(played = true, elapsed = 11_999L))
        // 还在正常缓冲（有动静、没 Playing）→ 不打断慢起播
        assertNull(reason(played = false, idle = 1_000L, elapsed = 60_000L))
        // 连缓冲动静都没有、且已过超时 → 退软解（硬解必无帧靠这条接住）
        assertNotNull(reason(played = false, idle = 7_000L, elapsed = 12_000L))
        // 直播 4 秒档同理（引擎按档传 timeout）
        assertNotNull(reason(played = true, elapsed = 4_000L, timeout = 4_000L))
        assertNull(reason(played = true, elapsed = 3_999L, timeout = 4_000L))
        // 正常播放：有帧、没绿 → 不退
        assertNull(reason(frames = 500, played = true, elapsed = 60_000L))
    }

    @Test
    fun fallbackGuards() {
        // 软解模式本身不回退；已回退过不重复（防死循环）；用户暂停不起播回退
        assertNull(reason(mode = VlcjHwMode.SOFT, played = true, elapsed = 99_000L, streak = 9))
        assertNull(reason(used = true, played = true, elapsed = 99_000L, streak = 9))
        assertNull(reason(paused = true, played = true, elapsed = 99_000L, streak = 9))
    }

    @Test
    fun pureGreenFallbackWindow() {
        // 起播早期持续纯绿 → 退软解
        val r = reason(frames = 120, played = true, elapsed = 5_000L, streak = 3)
        assertNotNull(r); assertTrue(r.contains("纯绿"), r)
        // 连击不够（1~2 次抽样）不退
        assertNull(reason(frames = 60, played = true, elapsed = 5_000L, streak = 2))
        // 起播 20 秒后才出现的纯绿（真实内容）不误杀
        assertNull(reason(frames = 100_000, played = true, elapsed = 60_000L, streak = 5))
    }

    private fun frame(w: Int, h: Int, px: (Int) -> IntArray): ByteArray {
        val a = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            val c = px(i)
            a[i * 4] = c[0].toByte(); a[i * 4 + 1] = c[1].toByte(); a[i * 4 + 2] = c[2].toByte(); a[i * 4 + 3] = 255.toByte()
        }
        return a
    }

    @Test
    fun uniformPureGreenDetection() {
        val w = 320; val h = 180
        // 硬解绿屏现场：全帧纯绿 → 判得出
        val solid = frame(w, h) { intArrayOf(0, 255, 0) }
        assertTrue(VideoFrameSink.isUniformPureGreen(solid, solid.size))
        // 带 ±2 抖动的近纯绿（驱动输出不一定是教科书纯色）→ 仍判得出
        val noisy = frame(w, h) { i -> intArrayOf(5, 250 + (i % 3), 5) }
        assertTrue(VideoFrameSink.isUniformPureGreen(noisy, noisy.size))
        // 有纹理的绿画面（草地：G 大幅变化、混入其它色）→ 不误杀
        val grass = frame(w, h) { i -> intArrayOf((i * 13) % 140, 120 + (i * 7) % 90, (i * 11) % 120) }
        assertFalse(VideoFrameSink.isUniformPureGreen(grass, grass.size))
        // 蓝色画面 → 不是绿帧
        val blue = frame(w, h) { intArrayOf(200, 80, 10) }
        assertFalse(VideoFrameSink.isUniformPureGreen(blue, blue.size))
        // 绿色里混一个抽样点（首像素）出红 → 不判纯绿
        val mixed = frame(w, h) { i -> if (i == 0) intArrayOf(0, 255, 255) else intArrayOf(0, 255, 0) }
        assertFalse(VideoFrameSink.isUniformPureGreen(mixed, mixed.size))
        // 底部填充行非绿不影响（只判顶部 80%）
        val padded = frame(w, h) { i -> if (i < w * h * 4 / 5) intArrayOf(0, 255, 0) else intArrayOf(0, 0, 0) }
        assertTrue(VideoFrameSink.isUniformPureGreen(padded, padded.size))
        // 太小的帧不判
        val tiny = frame(10, 10) { intArrayOf(0, 255, 0) }
        assertFalse(VideoFrameSink.isUniformPureGreen(tiny, tiny.size))
        assertEquals(24, VideoFrameSink.GREEN_SAMPLE_EVERY_FRAMES)
    }
}
