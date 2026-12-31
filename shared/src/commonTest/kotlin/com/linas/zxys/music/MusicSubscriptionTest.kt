package com.linas.zxys.music

import com.linas.zxys.data.ImportStore
import com.linas.zxys.data.Stores
import com.linas.zxys.data.parseJsonOrNull
import com.linas.zxys.data.randomId
import kotlinx.serialization.json.JsonObject
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 采集订阅 music 段：解析 / 指纹 / 限频 / 导入文案（纯本地，不联网下载脚本）。 */
class MusicSubscriptionTest {

    private fun obj(json: String): JsonObject = parseJsonOrNull(json) as JsonObject
    private fun newStores() = Stores(("/t/" + randomId()).toPath(), FakeFileSystem())

    @Test
    fun parseEntriesFiltersAndDedups() {
        val entries = MusicSubscription.parseEntries(
            obj(
                """{"sites":[],"music":[
                  {"name":"洛雪A","kind":"lx","url":"https://a.example.com/lx.js","enabled":true},
                  {"name":"插件B","kind":"mf","url":"https://b.example.com/mf.js","enabled":false},
                  {"name":"重复","kind":"lx","url":"https://a.example.com/lx.js","enabled":true},
                  {"name":"坏kind","kind":"xx","url":"https://c.example.com/x.js","enabled":true},
                  {"name":"坏url","kind":"lx","url":"ftp://d.example.com/x.js","enabled":true},
                  {"kind":"mf","url":"https://e.example.com/mf.js"}
                ]}"""
            )
        )!!
        assertEquals(3, entries.size)
        assertEquals("洛雪A", entries[0].name)
        assertTrue(entries[0].enabled)
        assertFalse(entries[1].enabled)
        assertEquals("MusicFree 插件", entries[2].name)
        assertTrue(entries[2].enabled)
    }

    @Test
    fun noMusicSegmentIsNullEmptyIsEmpty() {
        assertNull(MusicSubscription.parseEntries(obj("""{"sites":[]}""")))
        assertEquals(0, MusicSubscription.parseEntries(obj("""{"music":[]}"""))!!.size)
        assertNull(MusicSubscription.parseEntriesFromText("不是JSON"))
    }

    @Test
    fun fingerprintIgnoresNameAndOrder() {
        val a = listOf(
            MusicSubEntry("甲", "lx", "https://a.example.com/lx.js", true),
            MusicSubEntry("乙", "mf", "https://b.example.com/mf.js", true),
        )
        val b = listOf(
            MusicSubEntry("改名乙", "mf", "https://b.example.com/mf.js", true),
            MusicSubEntry("改名甲", "lx", "https://a.example.com/lx.js", true),
        )
        assertEquals(MusicSubscription.fingerprint(a), MusicSubscription.fingerprint(b))
        val c = listOf(a[0].copy(enabled = false), a[1])
        assertTrue(MusicSubscription.fingerprint(a) != MusicSubscription.fingerprint(c))
    }

    @Test
    fun autoCheckThrottledSixHours() {
        val now = 1_000_000_000_000L
        assertTrue(MusicSubscription.shouldAutoCheck(0L, now))
        assertFalse(MusicSubscription.shouldAutoCheck(now - 3600_000L, now))
        assertTrue(MusicSubscription.shouldAutoCheck(now - 6L * 3600_000L, now))
        assertTrue(MusicSubscription.shouldAutoCheck(now + 1000L, now))
    }

    @Test
    fun importJsonCarriesMusicEntriesAndCount() {
        val stores = newStores()
        val cfg = """{"sites":[{"key":"a","name":"A","type":1,"api":"https://a.example.com/api.php/provide/vod/"}],
          "music":[{"name":"洛雪A","kind":"lx","url":"https://a.example.com/lx.js","enabled":true},
                   {"name":"插件B","kind":"mf","url":"https://b.example.com/mf.js","enabled":true}]}"""
        val r = ImportStore.importJson(stores, cfg, "https://cfg.example.com/config.json", baseUrl = "https://cfg.example.com/config.json")
        assertTrue(r.ok)
        assertTrue(r.hasMusicSegment)
        assertEquals(2, r.musicEntries.size)
        assertEquals("https://cfg.example.com/config.json", r.musicConfigUrl)
        assertTrue(r.message.contains("音乐音源：2 个"))
        // 订阅地址记下来，自动跟新拉它
        assertEquals(listOf("https://cfg.example.com/config.json"), MusicSubscription.loadState(stores).configUrls)
    }

    @Test
    fun importJsonMusicOnlyConfigOk() {
        val stores = newStores()
        val r = ImportStore.importJson(
            stores,
            """{"music":[{"name":"洛雪A","kind":"lx","url":"https://a.example.com/lx.js","enabled":true}]}""",
            "x",
        )
        assertTrue(r.ok)
        assertEquals(1, r.musicEntries.size)
        assertTrue(r.message.contains("音乐音源：1 个"))
    }
}
