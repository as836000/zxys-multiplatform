package com.linas.zxys.platform

import kotlin.test.Test
import kotlin.test.assertEquals

/** 0.4.5：桌面画面裁掉解码对齐填充（实测用户直播 HEVC 1280×720，vlcj 回调缓冲 1280×736）。 */
class CropToVisibleTest {
    @Test
    fun cropsAlignmentPadding() {
        assertEquals(1280 to 720, cropToVisible(1280, 736, 1280, 720))
        assertEquals(1920 to 1080, cropToVisible(1920, 1088, 1920, 1080))
        assertEquals(720 to 576, cropToVisible(720, 576, 720, 576))
        // 不知道片源尺寸：只按常见 16:9 规格猜填充
        assertEquals(1280 to 720, cropToVisible(1280, 736, 0, 0))
        assertEquals(1920 to 1080, cropToVisible(1920, 1088, 0, 0))
        assertEquals(960 to 540, cropToVisible(960, 544, 0, 0))
        assertEquals(720 to 576, cropToVisible(720, 576, 0, 0))
        assertEquals(1000 to 736, cropToVisible(1000, 736, 0, 0))
        assertEquals(1280 to 720, cropToVisible(1280, 720, 0, 0))
        // 4K 被缩到 1080p 内（3840×2176 → 1904×1080）：按比例换算后裁
        assertEquals(1904 to 1071, cropToVisible(1904, 1080, 3840, 2160))
        // 轨道信息是另一档清晰度（差太多）：不信它
        assertEquals(1280 to 720, cropToVisible(1280, 720, 640, 360))
        assertEquals(1920 to 1080, cropToVisible(1920, 1080, 1280, 720))
    }
}
