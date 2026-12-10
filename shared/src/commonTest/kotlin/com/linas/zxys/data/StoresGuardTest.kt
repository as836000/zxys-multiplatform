package com.linas.zxys.data

import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StoresGuardTest {

    @Test
    fun storesReadOldOrgJsonFilesAndKeepRules() {
        val fs = FakeFileSystem()
        val dir = ("/s/" + randomId()).toPath()
        fs.createDirectories(dir)
        // 旧版 org.json 写的文件（/ 被转义、缺字段、混进非对象元素、XML 源被存成 website）
        fs.write(dir / "vod_sources.json") {
            writeUtf8("""[{"id":"1","name":"X","api":"https:\/\/x.com\/xml.php","kind":"website","enabled":true},"junk",{"id":"2","name":"J","api":"csp_A","kind":"jar","ext":"{\"a\":\"b\\\/c\"}"}]""")
        }
        val stores = Stores(dir, fs)
        val src = stores.loadVodSources()
        assertEquals(2, src.size)
        assertEquals("api", src[0].kind) // xml.php 自动纠正
        assertTrue(src[1].searchable)    // 缺字段默认可搜
        // jar 按 api+ext 去重
        val (a, s, b) = stores.addVodSources(listOf(src[1].copy(id = ""), src[1].copy(id = "", ext = "other"), VodSource("", "", "")))
        assertEquals(Triple(1, 1, 1), Triple(a, s, b))
        // 断点：<15 秒不记；剩 <30 秒删除；最多 20 条新在前
        stores.saveProgress("k", "t", "u", 10_000, 100_000)
        assertTrue(stores.loadProgress().isEmpty())
        stores.saveProgress("k", "t", "u", 20_000, 100_000)
        assertEquals(20_000, stores.progressFor("k")?.positionMs)
        stores.saveProgress("k", "t", "u", 80_000, 100_000)
        assertTrue(stores.loadProgress().isEmpty())
        repeat(25) { stores.saveProgress("k$it", "t", "u", 20_000, 0) }
        assertEquals(20, stores.loadProgress().size)
        assertEquals("k24", stores.loadProgress().first().key)
        // 收藏/设置
        assertTrue(stores.toggleFavVod(FavoriteVod("api", "1", "片")))
        assertEquals(1, stores.loadFavVods().size)
        stores.savePlaySpeed(1.7f)
        assertEquals(1.0f, stores.loadPlaySpeed())
        assertEquals(true, stores.loadAggSearch())
        // 坏文件另存 .broken，读出空
        fs.write(dir / "live_subs.json") { writeUtf8("[{oops") }
        Stores(dir, fs).let { s2 ->
            // 缓存里没有 live_subs（上面没读过），直接读盘
            assertTrue(s2.loadLiveSubs().isEmpty())
        }
        assertTrue(fs.exists(dir / "live_subs.json.broken"))
    }

    @Test
    fun guardSoftReopenGiveUp() {
        val g = PlaybackGuardState()
        var t = 1_000_000L
        g.onNewEpisode(t)
        // 正常播：进度在走
        for (i in 0 until 10) {
            t += 500
            assertEquals(PlaybackGuardState.Action.NONE, g.tick(t, (i + 1) * 500L, 600_000, true, false, false, false, -1))
        }
        assertTrue(g.startedOk) // 首帧后走了 ≥3 秒
        val pos = 5_000L
        // 卡住：7 秒（不缓冲）→ SOFT
        var act = PlaybackGuardState.Action.NONE
        var waited = 0L
        while (act == PlaybackGuardState.Action.NONE && waited < 20_000) {
            t += 500; waited += 500
            act = g.tick(t, pos, 600_000, true, false, false, false, -1)
        }
        assertEquals(PlaybackGuardState.Action.SOFT, act)
        assertTrue(waited in 7_000..7_500)
        // 再 8 秒 → REOPEN
        waited = 0; act = PlaybackGuardState.Action.NONE
        while (act == PlaybackGuardState.Action.NONE && waited < 20_000) {
            t += 500; waited += 500
            act = g.tick(t, pos, 600_000, true, false, false, false, -1)
        }
        assertEquals(PlaybackGuardState.Action.REOPEN, act)
        assertEquals(8_000, waited)
    }

    @Test
    fun vodStartStalledThresholds() {
        val g = PlaybackGuardState()
        val base = 0L + 1
        // 还在去广告预取（engineStart < base）→ 不判
        assertEquals(false, g.vodStartStalled(base + 40_000, base, 0, 0))
        // 35 秒没 Playing 但 20 秒内有动静 → 不判
        assertEquals(false, g.vodStartStalled(base + 36_000, base, base, base + 20_000))
        // 35 秒 + 20 秒无动静 → 判死
        assertEquals(true, g.vodStartStalled(base + 36_000, base, base, base + 15_000))
        // 75 秒硬顶
        assertEquals(true, g.vodStartStalled(base + 75_000, base, base + 70_000, base + 74_000))
        assertEquals(35_000L, PlayerConfig.vodStartTimeoutMs)
        assertEquals(20_000L, PlayerConfig.vodStartIdleMs)
        assertEquals(75_000L, PlayerConfig.vodStartHardMs)
        assertEquals(7_000L, PlayerConfig.stallSoftMs)
    }

    @Test
    fun orgJsonCompat() {
        val e = parseJsonOrNull("""{"a":"x/y","b":1.0,"c":1.597,"d":[true,null,"\"q\""]}""")!!
        assertEquals("""{"a":"x\/y","b":1,"c":1.597,"d":[true,null,"\"q\""]}""", e.toOrgJsonString())
    }
}
