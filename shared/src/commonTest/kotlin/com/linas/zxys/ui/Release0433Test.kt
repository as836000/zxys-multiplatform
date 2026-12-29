package com.linas.zxys.ui

import com.linas.zxys.platform.AppInfo
import com.linas.zxys.ui.kit.FocusFollowRow
import com.linas.zxys.ui.kit.FocusFollowSpec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 0.4.33：电视横向标签行（顶部导航、影视源/分类/年份、直播源）「遥控焦点停在哪个就切到哪个」，约 280ms 防抖。
 * 焦点框 / 页面切换本身看不到，这里锁住切换时机的逻辑。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Release0433Test {

    @Test
    fun debounceWindowIs250To300ms() {
        assertTrue(FocusFollowSpec.DEBOUNCE_MS in 250L..300L)
    }

    @Test
    fun followOnlyForKeyFocusInsideRowOnUnselectedWithAction() {
        assertTrue(FocusFollowSpec.shouldFollow(keyFocus = true, wasInRow = true, selected = false, hasAction = true))
        // 触屏 / 鼠标：不跟
        assertFalse(FocusFollowSpec.shouldFollow(keyFocus = false, wasInRow = true, selected = false, hasAction = true))
        // 从页面内容按「上」刚进这一行：不跟
        assertFalse(FocusFollowSpec.shouldFollow(keyFocus = true, wasInRow = false, selected = false, hasAction = true))
        // 已是选中的 / 不可用（无动作）：不跟
        assertFalse(FocusFollowSpec.shouldFollow(keyFocus = true, wasInRow = true, selected = true, hasAction = true))
        assertFalse(FocusFollowSpec.shouldFollow(keyFocus = true, wasInRow = true, selected = false, hasAction = false))
    }

    @Test
    fun movingFromHomeToVodSwitchesAfterDebounceWithoutOk() = runTest {
        val row = FocusFollowRow(this)
        var tab = "首页"
        row.onItemFocused(selected = true, keyFocus = true) { tab = "首页" } // 焦点在首页（已选中）
        row.onItemFocused(selected = false, keyFocus = true) { tab = "影视" } // 右移到影视
        advanceTimeBy(FocusFollowSpec.DEBOUNCE_MS - 1); runCurrent()
        assertEquals("首页", tab)
        advanceTimeBy(2); runCurrent()
        assertEquals("影视", tab)
        assertFalse(row.hasPending)
    }

    @Test
    fun fastSweepSwitchesOnlyToLastStopped() = runTest {
        val row = FocusFollowRow(this)
        val switched = mutableListOf<String>()
        row.onItemFocused(true, true) { switched += "首页" }
        for (t in listOf("影视", "直播", "收藏")) {
            row.onItemFocused(false, true) { switched += t }
            advanceTimeBy(120); runCurrent()
        }
        advanceTimeBy(FocusFollowSpec.DEBOUNCE_MS); runCurrent()
        assertEquals(listOf("收藏"), switched)
    }

    @Test
    fun sweepingBackToSelectedCancels() = runTest {
        val row = FocusFollowRow(this)
        var n = 0
        row.onItemFocused(true, true) { }
        row.onItemFocused(false, true) { n++ }
        advanceTimeBy(100); runCurrent()
        row.onItemFocused(true, true) { n++ } // 又回到当前选中的
        advanceTimeBy(1000); runCurrent()
        assertEquals(0, n)
    }

    @Test
    fun enteringRowFromContentDoesNotSwitch() = runTest {
        val row = FocusFollowRow(this)
        var n = 0
        row.onItemFocused(selected = false, keyFocus = true) { n++ } // 从内容按「上」落到非选中项
        advanceTimeBy(1000); runCurrent()
        assertEquals(0, n)
        assertTrue(row.inside)
        row.onRowFocusLost()
        assertFalse(row.inside)
    }

    @Test
    fun touchFocusNeverSwitchesOrArmsRow() = runTest {
        val row = FocusFollowRow(this)
        var n = 0
        row.onItemFocused(false, keyFocus = false) { n++ }
        row.onItemFocused(false, keyFocus = false) { n++ }
        advanceTimeBy(1000); runCurrent()
        assertEquals(0, n)
        assertFalse(row.inside)
    }

    @Test
    fun okCancelsPendingAndLeavingRowCancels() = runTest {
        val row = FocusFollowRow(this)
        var n = 0
        row.onItemFocused(true, true) { }
        row.onItemFocused(false, true) { n++ }
        row.cancel() // 按 OK：ZxChip / 导航先 cancel 再执行自己的点击
        advanceTimeBy(1000); runCurrent()
        assertEquals(0, n)
        row.onItemFocused(false, true) { n++ }
        row.onRowFocusLost() // 右移到搜索/设置图标
        advanceTimeBy(1000); runCurrent()
        assertEquals(0, n)
    }

    @Test
    fun pressingDownFlushesPendingImmediatelyOnce() = runTest {
        val row = FocusFollowRow(this)
        var n = 0
        row.onItemFocused(true, true) { }
        row.onItemFocused(false, true) { n++ }
        assertTrue(row.hasPending)
        assertTrue(row.flush()) // 按「下」：先切好（这一下被吃掉，焦点留标签）
        assertEquals(1, n)
        advanceTimeBy(1000); runCurrent()
        assertEquals(1, n)
        assertFalse(row.flush())
    }

    @Test
    fun versionIs0433() {
        assertEquals("0.4.33", AppInfo.VERSION_NAME)
        assertEquals(46, AppInfo.VERSION_CODE)
    }
}
