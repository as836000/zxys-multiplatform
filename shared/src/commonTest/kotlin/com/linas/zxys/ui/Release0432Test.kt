package com.linas.zxys.ui

import com.linas.zxys.data.AggResult
import com.linas.zxys.data.SearchFilter
import com.linas.zxys.data.VodItem
import com.linas.zxys.platform.AppInfo
import com.linas.zxys.ui.home.gridFocusTarget
import com.linas.zxys.ui.home.homeFocusTarget
import com.linas.zxys.ui.kit.FocusKeys
import com.linas.zxys.ui.kit.FocusRingSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 0.4.32：电视焦点看得清（统一琥珀焦点框）+ 首页选片一次进（海报直进详情、后台聚合补换源、打不开退聚合搜索）
 * + 返回 / 弹窗关闭 / 列表刷新后焦点落回原处。界面效果本身没法在单测里看，这里锁住能算的部分。
 */
class Release0432Test {

    // ---------------- 焦点框 ----------------

    @Test
    fun ringAlwaysOnForRemoteFocusEvenWhenOutlinePrefOff() {
        // 遥控 / 键盘焦点：不管「焦点描边」开关都画（以前开关关掉就只剩放大，看不出光标在哪）
        assertTrue(FocusRingSpec.showRing(focused = true, hovered = false, hoverOutlinePref = false))
        assertTrue(FocusRingSpec.showRing(focused = true, hovered = false, hoverOutlinePref = true))
        // 鼠标悬停才看开关
        assertTrue(FocusRingSpec.showRing(focused = false, hovered = true, hoverOutlinePref = true))
        assertFalse(FocusRingSpec.showRing(focused = false, hovered = true, hoverOutlinePref = false))
        assertFalse(FocusRingSpec.showRing(focused = false, hovered = false, hoverOutlinePref = true))
    }

    @Test
    fun ringIsThickAndOutsideWithDarkUnderlay() {
        // 琥珀框至少 4dp、在深色衬边外面（亮海报上靠衬边分出来，暗背景上靠琥珀），整圈在控件外不盖住海报内容
        assertTrue(FocusRingSpec.AMBER_WIDTH >= 4f)
        assertTrue(FocusRingSpec.DARK_WIDTH >= 2f)
        assertTrue(FocusRingSpec.AMBER_GAP >= FocusRingSpec.DARK_GAP + FocusRingSpec.DARK_WIDTH)
        assertEquals(FocusRingSpec.AMBER_GAP + FocusRingSpec.AMBER_WIDTH, FocusRingSpec.OUTER)
        assertTrue(FocusRingSpec.BRIGHTEN in 0.05f..0.2f)
    }

    @Test
    fun homeRowPaddingFitsScaledCardPlusRing() {
        // 首页行上下留 26dp：208×312 海报放大 1.12 溢出 ≈ 18.7dp + 框外沿 6.5dp
        val overflow = 312f * (com.linas.zxys.ui.kit.CARD_FOCUS_SCALE - 1f) / 2f + FocusRingSpec.OUTER
        assertTrue(overflow <= 26f, "overflow=$overflow")
    }

    // ---------------- 稳定 key（流式刷新焦点不丢） ----------------

    @Test
    fun stableKeysIgnorePositionAndDedupRepeats() {
        val a = FocusKeys.dedup(listOf("s1:1", "s2:7", "s1:1"))
        assertEquals(listOf("s1:1", "s2:7", "s1:1#2"), a)
        assertEquals(a.size, a.toSet().size)
        // 前面插进一条，原来那些 key 不变（遥控停着的卡不会被当成删掉）
        val b = FocusKeys.dedup(listOf("s3:9", "s1:1", "s2:7"))
        assertEquals("s1:1", b[1]); assertEquals("s2:7", b[2])
    }

    // ---------------- 返回后焦点落点 ----------------

    @Test
    fun homeFocusTargetRestoresOrFallsBack() {
        assertEquals("hot" to 5, homeFocusTarget("hot:5", 10, 3))
        assertEquals("fav" to 2, homeFocusTarget("fav:2", 10, 3))
        // 越界 / 空 / 乱写 → 热门第一张；没热门 → 收藏第一张；都没有 → null
        assertEquals("hot" to 0, homeFocusTarget("hot:30", 10, 3))
        assertEquals("hot" to 0, homeFocusTarget("", 10, 3))
        assertEquals("hot" to 0, homeFocusTarget("xx", 10, 3))
        assertEquals("fav" to 0, homeFocusTarget("hot:1", 0, 3))
        assertNull(homeFocusTarget("hot:1", 0, 0))
    }

    @Test
    fun gridFocusTargetNeedsSameListTag() {
        assertEquals(12, gridFocusTarget("src1|1|2024|12", "src1|1|2024", 40))
        // 换了源 / 分类 / 年份：回第一张
        assertEquals(0, gridFocusTarget("src1|1|2024|12", "src2|1|2024", 40))
        assertEquals(0, gridFocusTarget("src1|1|2024|50", "src1|1|2024", 40))
        assertEquals(0, gridFocusTarget("", "fav", 3))
        assertEquals(2, gridFocusTarget("fav|2", "fav", 3))
        assertEquals(0, gridFocusTarget("fav|2", "fav", 0))
    }

    @Test
    fun routeKeysFollowIdentityNotEquality() {
        val t = RouteKeyTracker()
        val main = Route.Main
        val s1 = Route.Search("流浪地球")
        val k1 = t.keysFor(listOf(main, s1))
        // 同样的栈再算一次 key 不变（首页存的滚动位置能取回）
        assertEquals(k1, t.keysFor(listOf(main, s1)))
        // 弹掉一层：首页 key 不变
        val k2 = t.keysFor(listOf(main))
        assertEquals(k1[0], k2[0])
        // 再推一个「内容一样」的新页面：新 key（不把旧页面的状态串过来）
        val k3 = t.keysFor(listOf(main, Route.Search("流浪地球")))
        assertEquals(k1[0], k3[0])
        assertNotEquals(k1[1], k3[1])
        // replaceTop：栈顶换对象就换 key
        val k4 = t.keysFor(listOf(main, Route.Settings))
        assertNotEquals(k3[1], k4[1])
        assertEquals(2, k4.size)
    }

    // ---------------- 海报一次进详情：后台聚合补换源 ----------------

    private fun vi(id: String, name: String, srcId: String, srcName: String) = VodItem(id, name, sourceId = srcId, sourceName = srcName)

    @Test
    fun altsForPutsOriginFirstAndKeepsOtherSources() {
        val origin = vi("11", "繁花", "a", "源A")
        val results = SearchFilter.aggregate(
            listOf(vi("99", "繁花", "b", "源B"), vi("11", "繁花", "a", "源A"), vi("5", "繁花", "c", "源C"), vi("1", "繁花2", "b", "源B"))
        )
        val alts = SearchFilter.altsFor(results, origin)
        assertEquals("a", alts.first().sourceId)
        assertEquals(setOf("a", "b", "c"), alts.map { it.sourceId }.toSet())
        assertEquals(3, alts.size)
    }

    @Test
    fun altsForWhenOriginSourceNotInResults() {
        // 原条目所在源没参与搜索 / 没搜到它：按片名认组，原条目补在第一个
        val origin = vi("11", "繁 花", "a", "源A")
        val results = SearchFilter.aggregate(listOf(vi("99", "繁花", "b", "源B")))
        val alts = SearchFilter.altsFor(results, origin)
        assertEquals(listOf("a", "b"), alts.map { it.sourceId })
    }

    @Test
    fun altsForNoMatchReturnsOnlyOrigin() {
        val origin = vi("11", "繁花", "a", "源A")
        assertEquals(listOf(origin), SearchFilter.altsFor(emptyList<AggResult>(), origin))
        assertEquals(listOf(origin), SearchFilter.altsFor(SearchFilter.aggregate(listOf(vi("1", "狂飙", "b", "源B"))), origin))
    }

    @Test
    fun detailFromPosterFlagDefaultsOff() {
        // 搜索结果 / 收藏 / 换源进详情：不是海报直进，不触发后台聚合和「打不开退搜索」
        val src = com.linas.zxys.data.VodSource(id = "a", name = "源A", api = "https://a.example/api.php/provide/vod/")
        assertFalse(Route.Detail(src, vi("1", "繁花", "a", "源A")).fromPoster)
        assertTrue(Route.Detail(src, vi("1", "繁花", "a", "源A"), fromPoster = true).fromPoster)
    }

    // ---------------- 版本 ----------------

    @Test
    fun versionIs0432() {
        assertEquals("0.4.32", AppInfo.VERSION_NAME)
        assertEquals(45, AppInfo.VERSION_CODE)
    }
}
