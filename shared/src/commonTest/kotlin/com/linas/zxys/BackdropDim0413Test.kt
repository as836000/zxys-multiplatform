package com.linas.zxys

import com.linas.zxys.ui.kit.averageLuma
import com.linas.zxys.ui.kit.backdropAutoDimExtra
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 0.4.13：背景自动压暗的加量函数（内置暗图加量必须为 0，保持用户补丁的样子）。 */
class BackdropDim0413Test {
    private fun near(a: Float, b: Float) = assertTrue(abs(a - b) < 1e-4f, "$a != $b")

    @Test fun darkBuiltInImagesUnchanged() {
        assertEquals(0f, backdropAutoDimExtra(0.0889f)) // film_landscape 实测
        assertEquals(0f, backdropAutoDimExtra(0.0728f)) // film_portrait 实测
        assertEquals(0f, backdropAutoDimExtra(0f))
        assertEquals(0f, backdropAutoDimExtra(0.25f))
        assertEquals(0f, backdropAutoDimExtra(null))
        assertEquals(0f, backdropAutoDimExtra(Float.NaN))
    }

    @Test fun brightImagesGetDarker() {
        near(backdropAutoDimExtra(0.5f), 0.2f)
        near(backdropAutoDimExtra(0.6f), 0.28f)
        near(backdropAutoDimExtra(0.6875f), 0.35f)
        assertEquals(0.35f, backdropAutoDimExtra(1f)) // 封顶
        assertTrue(backdropAutoDimExtra(0.4f) < backdropAutoDimExtra(0.45f))
    }

    @Test fun averageLumaOfPixels() {
        assertNull(averageLuma(IntArray(0)))
        near(averageLuma(intArrayOf(0xFF000000.toInt()))!!, 0f)
        near(averageLuma(intArrayOf(0xFFFFFFFF.toInt()))!!, 1f)
        near(averageLuma(intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt()))!!, 0.5f)
        near(averageLuma(intArrayOf(0xFF00FF00.toInt()))!!, 0.7152f) // 纯绿
        near(averageLuma(intArrayOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt()), count = 1)!!, 1f)
    }
}
