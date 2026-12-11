package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 期望值按旧版 VodScreens.kt exactMatches / SearchScreen.kt 拼音逻辑的真实行为。 */
class SearchFilterTest {
    private fun item(name: String, src: String, pic: String = "", id: String = name) =
        VodItem(id = id, name = name, pic = pic, sourceName = src, sourceId = "id-$src")

    @Test
    fun exactMatchesRankAndStrictSuffix() {
        val res = SearchFilter.aggregate(
            listOf(
                item("哪吒之魔童闹海", "A"),          // 搜索词后跟“之魔童闹海”：不是合法尾巴 → 不进
                item("哪吒", "A"),
                item("哪吒 (2019)", "B", pic = "p"),  // 括号备注去掉 → 等于
                item("哪吒2", "C"),                    // 尾巴“2”：集/部号 → rank 1
                item("哪吒 第二季", "D", pic = "p"),   // 第二季 → rank 1
                item("哪吒国语版", "E"),               // 版本 → rank 1
                item("我是哪吒", "F")                  // 不以搜索词开头 → 不进
            )
        )
        val hits = SearchFilter.exactMatches(res, "哪吒")
        val names = hits.map { it.second.name }
        assertEquals(setOf("哪吒", "哪吒 (2019)", "哪吒2", "哪吒 第二季", "哪吒国语版"), names.toSet())
        // 完全相等在前；同档有图在前
        assertEquals("哪吒 (2019)", names[0])
        assertEquals("哪吒", names[1])
        assertEquals("哪吒 第二季", names[2])
    }

    @Test
    fun looseFilterMatchesTitleNotSourceName_asOldCode() {
        // 旧版真实行为：LOOSE_SOURCE 判 AggResult.name（片名），不是源名。
        val res = SearchFilter.aggregate(listOf(item("哪吒", "🎶明星┃MV"), item("哪吒MV", "正常源")))
        val hits = SearchFilter.exactMatches(res, "哪吒")
        // 源名含 MV 的条目照样进（片名是“哪吒”）
        assertEquals(listOf("🎶明星┃MV"), hits.map { it.second.sourceName })
        // 备选版本按源名过滤，则被排除
        assertTrue(SearchFilter.exactMatchesBySourceName(res, "哪吒").isEmpty())
    }

    @Test
    fun aggregateDedupesBySourceIdAndGroupsByNormalizedTitle() {
        val a = item("流浪地球", "S1", id = "1")
        val dup = a.copy()
        val b = item("流浪 地球!", "S2", id = "9")
        val r = SearchFilter.aggregate(listOf(a, dup, b))
        assertEquals(1, r.size)
        assertEquals(2, r[0].items.size)
    }

    @Test
    fun searchTargetsRespectSearchableAndAggSwitch() {
        val s1 = VodSource("1", "a", "x", searchable = true)
        val s2 = VodSource("2", "b", "y", searchable = false)
        assertEquals(listOf(s1), SearchFilter.searchTargets(listOf(s1, s2), aggOn = true, currentSourceId = "2"))
        // 聚合关：只搜当前源（不管 searchable）
        assertEquals(listOf(s2), SearchFilter.searchTargets(listOf(s1, s2), aggOn = false, currentSourceId = "2"))
        // 聚合关但当前源不在：退回聚合
        assertEquals(listOf(s1), SearchFilter.searchTargets(listOf(s1, s2), aggOn = false, currentSourceId = "zz"))
    }

    @Test
    fun pinyinInitialsAndTvSubmit() {
        // JVM（安卓/桌面）有 GBK；iOS 2a 降级取不到汉字首字母，这里只在能取到时断言
        if (gbkBytesOf('哪') == null) return
        assertEquals("NZ", SearchFilter.pinyinInitials("哪吒"))
        // 旧版真实行为：边界表只覆盖 GBK 一级字，“穹”是二级字落到 Z（所以 12.48 才加了爱奇艺联想兜底）
        assertEquals("DPCZ", SearchFilter.pinyinInitials("斗破苍穹"))
        assertEquals("ll2", SearchFilter.pinyinInitials("ll2"))
        assertTrue(SearchFilter.matchesHotTerm("熊出没", "x"))
        assertTrue(SearchFilter.matchesHotTerm("熊出没", "XCM"))
        val pool = SearchFilter.candidatePool(listOf("斗破苍穹"), listOf("哪吒"), listOf("哪吒"))
        assertEquals(listOf("斗破苍穹", "哪吒"), pool)
        assertEquals("斗破苍穹", SearchFilter.resolveSubmit("dpcz", tv = true, pool = pool))
        assertNull(SearchFilter.resolveSubmit("dpcq", tv = true, pool = pool))
        assertNull(SearchFilter.resolveSubmit("AG", tv = true, pool = pool)) // 没对上：停在输入页，不原样搜
        assertEquals("AG", SearchFilter.resolveSubmit("AG", tv = false, pool = pool)) // 手机原样搜
        assertEquals("哪吒2", SearchFilter.resolveSubmit("哪吒2", tv = true, pool = pool))
        assertEquals(listOf("哪吒"), SearchFilter.localMatches("nz", pool))
    }

    @Test
    fun findSameEpisodeOrder() {
        val eps = listOf(Episode("第01集", "u1"), Episode("第 02 集", "u2"), Episode("第３集", "u3"))
        assertEquals("u1", SearchFilter.findSameEpisode(eps, "第01集", -1)?.url)
        assertEquals("u2", SearchFilter.findSameEpisode(eps, "第02集", -1)?.url) // 去空白
        assertEquals("u3", SearchFilter.findSameEpisode(eps, "3", -1)?.url)     // 全角数字集号
        assertEquals("u2", SearchFilter.findSameEpisode(eps, "预告", 1)?.url)    // 下标兜底
        assertNull(SearchFilter.findSameEpisode(eps, "预告", -1))               // 绝不拿第 1 集冒充
    }

    @Test
    fun mediaUrls() {
        assertTrue(MediaUrls.isPlayableMediaUrl("https://a.com/x/index.m3u8?t=1"))
        assertTrue(MediaUrls.isPlayableMediaUrl("http://127.0.0.1:9978/proxy?do=xx"))
        assertFalse(MediaUrls.isPlayableMediaUrl("http://127.0.0.1:-1/proxy?do=xx"))
        assertFalse(MediaUrls.isPlayableMediaUrl("https://site/play/1-1.html"))
        assertFalse(MediaUrls.isPlayableMediaUrl("[\"线路\", \"https://a/x.m3u8\"]"))
        assertTrue(MediaUrls.looksLikeMediaUrl("https://a/b.mpd"))
        assertFalse(MediaUrls.looksLikeMediaUrl("https://a/play/1"))
    }

    @Test
    fun normalizeTitle() {
        assertEquals("流浪地球2", SearchFilter.normalizeTitle("流浪地球 2！"))
        assertEquals("哪吒", SearchFilter.normTitle("【高清】哪吒(2019)"))
    }

    /** 0.4.3：normalizeTitle 不再用 \\p{..} 正则（iOS K/N 抛 PatternSyntaxException），逐字判断，结果与原正则一致。 */
    @Test
    fun normalizeTitleNoUnicodeRegex() {
        assertEquals("斗罗大陆2绝世唐门", SearchFilter.normalizeTitle("斗罗大陆2：绝世唐门"))
        assertEquals("theboys第四季", SearchFilter.normalizeTitle("The Boys · 第四季"))
        assertEquals("流浪地球ⅱ", SearchFilter.normalizeTitle("流浪地球Ⅱ"))       // Nl 保留（\\p{N}），小写
        assertEquals("emc²", SearchFilter.normalizeTitle("E = mc²"))  // No 保留
        assertEquals("ナルト12", SearchFilter.normalizeTitle("ナルト【12】"))
        assertEquals("", SearchFilter.normalizeTitle("  ！？—…「」 "))
        assertEquals("", SearchFilter.normalizeTitle(""))
        // 同名不同标点聚到一组
        val a = VodItem(id = "1", name = "斗罗大陆2：绝世唐门", sourceName = "A")
        val b = VodItem(id = "9", name = "斗罗大陆 2 绝世唐门", sourceName = "B")
        assertEquals(1, SearchFilter.aggregate(listOf(a, b)).size)
    }
}
