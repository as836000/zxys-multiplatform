package com.linas.zxys.ui.player

import kotlin.test.Test
import kotlin.test.assertEquals

class KernelHint0101Test {
    @Test
    fun hintCarriesRealReason() {
        assertEquals("系统播放器播不了（2 秒没出画面），已换备用内核", kernelSwitchHint("备用", "系统播放器播不了（2 秒没出画面）"))
        assertEquals("备用播放器播不了（AVPlayer：403），已换系统原生内核", kernelSwitchHint("系统原生", "备用播放器播不了（AVPlayer：403）"))
    }

    @Test
    fun blankReasonStillSaysSwitched() {
        assertEquals("已换备用内核", kernelSwitchHint("备用", "  "))
    }
}
