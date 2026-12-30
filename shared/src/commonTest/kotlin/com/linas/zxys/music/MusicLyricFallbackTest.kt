package com.linas.zxys.music

import com.linas.zxys.data.parseJsonOrNull
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 歌词兜底匹配 + 封面提取 + MF 外链歌词形状（纯函数，不联网）。 */
class MusicLyricFallbackTest {

    private fun obj(json: String): JsonObject = parseJsonOrNull(json) as JsonObject

    @Test
    fun mfLyricTextKeysPriorityAndLinks() {
        // rawLrc 优先于 lyric，lrcText 次之（对齐老 iOS MFEngine.lyric）
        val a = MusicLyrics.fromJson(obj("""{"lyric":"[00:01.00]旧","rawLrc":"[00:02.00]新"}"""))
        assertEquals("[00:02.00]新", a.lyric)
        val b = MusicLyrics.fromJson(obj("""{"lrcText":"[00:03.00]词","lyric":"[00:01.00]旧"}"""))
        assertEquals("[00:03.00]词", b.lyric)
        // lrc / lrcUrl / lyricUrl 是链接时记外链，不当歌词文本
        val c = MusicLyrics.fromJson(obj("""{"lrc":"https://example.com/a.lrc","translation":"[00:01.00]译"}"""))
        assertEquals("", c.lyric)
        assertEquals("https://example.com/a.lrc", c.link)
        assertEquals("[00:01.00]译", c.tlyric)
        assertEquals("https://example.com/b.lrc", MusicLyrics.fromJson(obj("""{"lrcUrl":"https://example.com/b.lrc"}""")).link)
        assertEquals("https://example.com/c.lrc", MusicLyrics.fromJson(obj("""{"lyricUrl":"https://example.com/c.lrc"}""")).link)
        // lyric 本身是链接也记外链；lrc 本身是 LRC 文本直接当歌词
        assertEquals("https://example.com/d.lrc", MusicLyrics.fromJson(obj("""{"lyric":"https://example.com/d.lrc"}""")).link)
        assertEquals("[00:01.00]词", MusicLyrics.fromJson(obj("""{"lrc":"[00:01.00]词"}""")).lyric)
        // 文本键混着链接、别的键有真文本时用真文本
        val e = MusicLyrics.fromJson(obj("""{"rawLrc":"https://example.com/e.lrc","lyric":"[00:01.00]真词"}"""))
        assertEquals("[00:01.00]真词", e.lyric)
        assertEquals("", e.link)
        // 外链没下载前不进显示层
        assertTrue(MusicLyrics.parse(MusicLyricText(link = "https://example.com/a.lrc")).isEmpty())
        assertTrue(MusicLyrics.parse(MusicLyricText(lyric = "https://example.com/a.lrc")).isEmpty())
    }

    @Test
    fun coverKeysMfAndLx() {
        // MF 扩的键名逐个能认
        for (k in MusicCover.MF_KEYS) {
            val t = MfEngine.toTrack(obj("""{"title":"歌","artist":"人","$k":"https://img.example.com/x.jpg"}"""), "p", "插件", 0)
            assertEquals("https://img.example.com/x.jpg", t.cover, "MF key $k")
        }
        // 榜单项走同一套键（topListOf 是私有的，借 MusicCover.from 验证键表）
        assertEquals(
            "https://img.example.com/top.png",
            MusicCover.from(obj("""{"title":"榜","thumbnail":"https://img.example.com/top.png"}"""), MusicCover.MF_KEYS),
        )
        // LX 从只读 img 扩到 pic / cover / artwork / albumPic
        for (k in MusicCover.LX_KEYS) {
            val t = LxRuntime.trackFromScriptItem(
                obj("""{"songmid":"1","name":"歌","singer":"人","interval":200000,"$k":"https://img.example.com/y.jpg"}"""),
                "kw",
            )
            assertEquals("https://img.example.com/y.jpg", t?.cover, "LX key $k")
        }
        // 协议相对地址补 https，嵌套 artwork 对象取里面的 url
        assertEquals(
            "https://img.example.com/z.jpg",
            MusicCover.from(obj("""{"artwork":"//img.example.com/z.jpg"}"""), MusicCover.MF_KEYS),
        )
        assertEquals(
            "https://img.example.com/w.jpg",
            MusicCover.from(obj("""{"artwork":{"url":"https://img.example.com/w.jpg"}}"""), MusicCover.MF_KEYS),
        )
    }

    @Test
    fun coverScanFallbackSkipsAudio() {
        // 键名全对不上：扫 raw 里第一个像图片的地址，音频直链跳过
        val t = MfEngine.toTrack(
            obj(
                """{"title":"歌","artist":"人","url":"https://cdn.example.com/song.mp3",""" +
                    """"extra":{"posterUrl":"https://img.example.com/p.webp?size=500"}}"""
            ),
            "p", "插件", 0,
        )
        assertEquals("https://img.example.com/p.webp?size=500", t.cover)
        // 只有音频直链时不冒充封面
        val onlyAudio = MfEngine.toTrack(
            obj("""{"title":"歌","artist":"人","playUrl":"https://cdn.example.com/song.flac"}"""),
            "p", "插件", 0,
        )
        assertEquals("", onlyAudio.cover)
        // 没扩展名的图床地址靠特征字样认，普通网页地址不认
        assertTrue(MusicCover.looksLikeImageUrl("https://img4.kuwo.cn/star/albumcover/500/ab/cd"))
        assertTrue(!MusicCover.looksLikeImageUrl("https://example.com/page.html"))
        assertTrue(!MusicCover.looksLikeImageUrl("https://cdn.example.com/song.mp3"))
    }

    @Test
    fun pickBestByTitleArtistDuration() {
        val wrongFirst = MusicLyricFallback.Candidate("晴天", "别人翻唱", 300, id = "1")
        val right = MusicLyricFallback.Candidate("晴天", "周杰伦", 269, id = "2")
        // 不盲取第一条：歌手 + 时长都对得上的赢
        assertEquals(
            "2",
            MusicLyricFallback.pickBest(listOf(wrongFirst, right), "晴天", "周杰伦", 269)?.id,
        )
        // 同名同歌手靠时长分版本（现场版时长差很多）
        val live = MusicLyricFallback.Candidate("晴天 (Live)", "周杰伦", 420, id = "live")
        val studio = MusicLyricFallback.Candidate("晴天", "周杰伦", 270, id = "studio")
        assertEquals(
            "studio",
            MusicLyricFallback.pickBest(listOf(live, studio), "晴天", "周杰伦", 269)?.id,
        )
        // 伴奏版不给词；歌名完全对不上不给词
        assertNull(
            MusicLyricFallback.pickBest(
                listOf(MusicLyricFallback.Candidate("晴天 (伴奏)", "周杰伦", 269, id = "bgm")),
                "晴天", "周杰伦", 269,
            )
        )
        assertNull(
            MusicLyricFallback.pickBest(
                listOf(MusicLyricFallback.Candidate("阴天", "莫文蔚", 269, id = "x")),
                "晴天", "周杰伦", 269,
            )
        )
        // 没时长信息时歌名 + 歌手对上也收
        assertEquals(
            "2",
            MusicLyricFallback.pickBest(listOf(right), "晴天", "周杰伦", 0)?.id,
        )
    }

    @Test
    fun kuwoParseSearchAndLyric() {
        val list = MusicLyricFallback.parseKuwoSearch(
            """{"abslist":[{"MUSICRID":"MUSIC_12345","NAME":"晴天","ARTIST":"周杰伦","DURATION":"269",""" +
                """"web_albumpic_short":"120/ab/cd.jpg"}]}"""
        )
        assertEquals(1, list.size)
        assertEquals("12345", list[0].id)
        assertEquals(269, list[0].durationSec)
        assertEquals("https://img4.kuwo.cn/star/albumcover/500/ab/cd.jpg", list[0].cover)

        val lrc = MusicLyricFallback.kuwoLrcFromJson(
            parseJsonOrNull(
                """{"data":{"lrclist":[{"time":"5.5","lineLyric":"第二行"},""" +
                    """{"time":"1.25","lineLyric":"第一行 &amp; 你好"}]}}"""
            )
        )
        assertEquals("[00:01.25]第一行 & 你好\n[00:05.50]第二行", lrc)
        assertEquals("", MusicLyricFallback.kuwoLrcFromJson(parseJsonOrNull("""{"data":{}}""")))
    }

    @Test
    fun kugouParseSearch() {
        val list = MusicLyricFallback.parseKugouSearch(
            """{"data":{"info":[{"hash":"ABC123","filename":"周杰伦 - 晴天","duration":269}]}}"""
        )
        assertEquals(1, list.size)
        assertEquals("ABC123", list[0].id)
        assertEquals("晴天", list[0].title)
        assertEquals("周杰伦", list[0].artist)
        assertEquals(269, list[0].durationSec)
    }
}
