package com.linas.zxys.data

import com.linas.zxys.music.MusicSubInstalled
import com.linas.zxys.music.MusicSubState
import com.linas.zxys.music.MusicSubscription
import com.linas.zxys.ui.kit.FocusKeys
import com.linas.zxys.ui.kit.HERO_DECODE_MAX_H
import com.linas.zxys.ui.kit.HERO_DECODE_MAX_W
import com.linas.zxys.ui.kit.posterPlaceholderVisible
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 12-31 导入闪退 + 音乐插件消失紧急修复的回归测试。 */
class ImportCrashFix1231Test {

    @Test
    fun focusKeysDedupNeverCollidesWithLiteralSuffix() {
        // 原生就叫 a#2 的条目排在重复 a 前面时，旧实现会给第二个 a 也发 a#2，列表 key 撞车闪退
        val keys = FocusKeys.dedup(listOf("a", "a#2", "a"))
        assertEquals(3, keys.size)
        assertEquals(3, keys.toSet().size)
        assertEquals("a", keys[0])
        val more = FocusKeys.dedup(listOf("a", "a", "a#2", "a", "a#3", "a"))
        assertEquals(more.size, more.toSet().size)
        // 无重复时原样返回，key 不随位置变
        assertEquals(listOf("x", "y"), FocusKeys.dedup(listOf("x", "y")))
    }

    @Test
    fun duplicateCategoryTypeIdsGetUniqueChipKeys() {
        // 源站分类表同 id 重复（电影两条、年份两条）：胶囊 key 过 dedup 后必须全唯一，点分类不闪退
        val catIds = listOf("1", "2", "1", "3", "2")
        val catKeys = FocusKeys.dedup(catIds.map { "cat:$it" })
        assertEquals(catIds.size, catKeys.toSet().size)
        val yearIds = listOf("12026", "12025", "12026")
        val yearKeys = FocusKeys.dedup(yearIds.map { "year:$it" })
        assertEquals(yearIds.size, yearKeys.toSet().size)
        // 分类入口 distinctBy 兜底后只剩首条
        val types = listOf("1" to "电影", "2" to "电视剧", "1" to "电影")
        assertEquals(listOf("1" to "电影", "2" to "电视剧"), types.distinctBy { it.first })
    }

    @Test
    fun emptyMusicEntriesProduceNoRemovals() = runTest {
        // 订阅 music 段为空（采集站没填/拉到空表）时，不能把订阅装的插件全算成待移除
        val stores = Stores(("/m/" + randomId()).toPath(), FakeFileSystem())
        MusicSubscription.saveState(
            stores,
            MusicSubState(
                installed = listOf(
                    MusicSubInstalled("洛雪A", "lx", "https://a.example.com/lx.js", true, "h1", "id1", owned = true),
                    MusicSubInstalled("插件B", "mf", "https://b.example.com/mf.js", true, "h2", "id2", owned = true),
                )
            ),
        )
        val plan = MusicSubscription.prepare(stores, emptyList(), "https://cfg.example.com/config.json")
        assertTrue(plan.removals.isEmpty())
        assertFalse(plan.needsConfirm)
    }

    @Test
    fun duplicateSourcesAndLiveSubsDedupedAtLoad() {
        val fs = FakeFileSystem()
        val dir = ("/d/" + randomId()).toPath()
        fs.createDirectories(dir)
        fs.write(dir / "vod_sources.json") {
            writeUtf8(
                """[{"id":"1","name":"首条","api":"https://a.example.com/api.php","kind":"api"},
                    {"id":"1","name":"重复","api":"https://b.example.com/api.php","kind":"api"},
                    {"id":"2","name":"另一条","api":"https://c.example.com/api.php","kind":"api"}]"""
            )
        }
        fs.write(dir / "live_subs.json") {
            writeUtf8(
                """[{"id":"x","name":"首条","url":"https://a.example.com/live.m3u"},
                    {"id":"y","name":"重复","url":"https://a.example.com/live.m3u"},
                    {"id":"z","name":"另一条","url":"https://b.example.com/live.m3u"}]"""
            )
        }
        val stores = Stores(dir, fs)
        val vod = stores.loadVodSources()
        assertEquals(listOf("1", "2"), vod.map { it.id })
        assertEquals("首条", vod[0].name)
        val live = stores.loadLiveSubs()
        assertEquals(listOf("https://a.example.com/live.m3u", "https://b.example.com/live.m3u"), live.map { it.url })
        assertEquals("首条", live[0].name)
    }

    @Test
    fun brokenFileRefusesEmptyOverwriteButRecovers() {
        val fs = FakeFileSystem()
        val dir = ("/b/" + randomId()).toPath()
        fs.createDirectories(dir)
        fs.write(dir / "vod_sources.json") { writeUtf8("[{oops") }
        val stores = Stores(dir, fs)
        assertTrue(stores.loadVodSources().isEmpty())
        // 解析失败后把空表写回 = 清零原文件，必须拒绝且盘上原文不动
        assertFalse(stores.saveVodSources(emptyList()))
        assertEquals("[{oops", fs.read(dir / "vod_sources.json") { readUtf8() })
        // 非空写入是恢复路径：照常写，之后正常删空也不再拦
        assertTrue(stores.saveVodSources(listOf(VodSource("1", "A", "https://a.example.com/api.php"))))
        assertEquals(1, stores.loadVodSources().size)
        assertTrue(stores.saveVodSources(emptyList()))
        assertTrue(stores.loadVodSources().isEmpty())
    }

    @Test
    fun brokenObjectRefusesEmptyOverwriteAndNormalEmptySaveAllowed() {
        val fs = FakeFileSystem()
        val dir = ("/o/" + randomId()).toPath()
        fs.createDirectories(dir)
        fs.write(dir / "state.json") { writeUtf8("{oops") }
        val stores = Stores(dir, fs)
        assertTrue(stores.readObject("state.json").isEmpty())
        assertFalse(stores.writeObject("state.json", JsonObject(emptyMap())))
        assertEquals("{oops", fs.read(dir / "state.json") { readUtf8() })
        // 文件不存在 / 本来就好时，写空表是正常删空，不拦
        assertTrue(stores.saveLiveSubs(emptyList()))
        assertTrue(stores.saveLiveSubs(listOf(LiveSubscription("1", "A", "https://a.example.com/live.m3u"))))
        assertTrue(stores.saveLiveSubs(emptyList()))
        assertTrue(stores.loadLiveSubs().isEmpty())
    }

    @Test
    fun heroDecodeCappedAndPlaceholderWithdrawsAfterLoad() {
        // 背景大图封顶解码，Crossfade 双图峰值可控
        assertEquals(720, HERO_DECODE_MAX_W)
        assertEquals(1280, HERO_DECODE_MAX_H)
        // 占位：加载中垫、成功撤、失败留、已有 painter 不垫
        assertTrue(posterPlaceholderVisible(failed = false, hasPainter = false, loaded = false))
        assertFalse(posterPlaceholderVisible(failed = false, hasPainter = false, loaded = true))
        assertTrue(posterPlaceholderVisible(failed = true, hasPainter = false, loaded = true))
        assertFalse(posterPlaceholderVisible(failed = false, hasPainter = true, loaded = false))
    }

    @Test
    fun gridSnapshotReadsStayConsistentWhileSourceListShrinks() {
        // BrowseTab 快照化语义：快照取完后源列表 clear+addAll 缩短，
        // 数量/key/内容三读数仍同源，不下标越界
        val live = mutableListOf("a", "b", "c", "d")
        val snapshot = live.toList()
        val keys = FocusKeys.dedup(snapshot.map { "src:$it" })
        live.clear(); live.add("x")
        assertEquals(4, snapshot.size)
        assertEquals(snapshot.size, keys.size)
        assertEquals(listOf("a", "b", "c", "d"), snapshot.indices.map { snapshot[it] })
    }

    @Test
    fun lazySnapshotKeysSurviveClearAddAllGrow() {
        // Hark 定案回归：Lazy DSL 重跑时在块里快照+算 key。
        // 模拟切分类：20 条 clear+addAll 成 40 条，provider 按新 size 取 key 不越界
        val live = (1..20).map { "id$it" }.toMutableList()
        val (list1, keys1) = FocusKeys.snapshot(live) { "src:$it" }
        assertEquals(20, list1.size); assertEquals(20, keys1.size)
        live.clear(); live.addAll((1..40).map { "id$it" })
        val (list2, keys2) = FocusKeys.snapshot(live) { "src:$it" }
        assertEquals(40, list2.size)
        // key lambda 按下标取遍新 size 不崩、全唯一、内容同源
        assertEquals((0 until 40).map { keys2[it] }.toSet().size, 40)
        assertEquals(list2, (0 until 40).map { list2[it] })
        // 旧快照不受影响
        assertEquals(20, list1.size)
    }
}
