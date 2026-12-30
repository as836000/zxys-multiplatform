package com.linas.zxys.music

import com.linas.zxys.data.parseJsonOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 歌词解析：LX lyric / MF getLyric 的常见回包形状 + LRC 时间轴容错。 */
class MusicLyricsTest {

    @Test
    fun lrcTimestampsAndMetadata() {
        val lines = MusicLyrics.parseLrc(
            """
            [ti:晴天]
            [ar:周杰伦]
            [00:01.50]故事的小黄花
            [00:05.123]从出生那年就飘着
            [01:02]童年的荡秋千
            [01:05:25]随记忆一直晃到现在
            """.trimIndent()
        )
        assertEquals(4, lines.size)
        assertEquals(1500L, lines[0].timeMs)
        assertEquals(5123L, lines[1].timeMs)
        assertEquals(62_000L, lines[2].timeMs)
        assertEquals(65_250L, lines[3].timeMs)
        assertEquals("故事的小黄花", lines[0].text)
    }

    @Test
    fun lrcMultiTimestampOffsetAndSort() {
        val lines = MusicLyrics.parseLrc("[offset:+500]\n[00:10.00][00:20.00]副歌\n[00:05.00]主歌")
        assertEquals(listOf(4500L, 9500L, 19_500L), lines.map { it.timeMs })
        assertEquals("副歌", lines[2].text)
    }

    @Test
    fun plainTextAndEmpty() {
        val lines = MusicLyrics.parseLrc("第一行\n第二行")
        assertEquals(2, lines.size)
        assertTrue(lines.all { it.timeMs == -1L })
        assertTrue(MusicLyrics.parseLrc("").isEmpty())
        assertTrue(MusicLyrics.parse(null).isEmpty())
        assertTrue(MusicLyrics.parse(MusicLyricText()).isEmpty())
    }

    @Test
    fun translationMergedByTime() {
        val lines = MusicLyrics.parse(
            MusicLyricText(
                lyric = "[00:01.00]hello\n[00:03.00]world",
                tlyric = "[00:01.10]你好\n[00:09.00]对不上",
            )
        )
        assertEquals("你好", lines[0].translation)
        assertEquals("", lines[1].translation)
    }

    @Test
    fun fromJsonTolerantShapes() {
        // LX 常见：{ lyric, tlyric }
        val lx = MusicLyrics.fromJson(parseJsonOrNull("""{"lyric":"[00:01.00]a","tlyric":"[00:01.00]甲"}"""))
        assertEquals("[00:01.00]a", lx.lyric)
        assertEquals("[00:01.00]甲", lx.tlyric)
        // MF 常见：{ rawLrc, translation }
        val mf = MusicLyrics.fromJson(parseJsonOrNull("""{"rawLrc":"[00:02.00]b","translation":"[00:02.00]乙"}"""))
        assertEquals("[00:02.00]b", mf.lyric)
        assertEquals("[00:02.00]乙", mf.tlyric)
        // 直接回字符串 / 嵌套 data
        assertEquals("纯歌词", MusicLyrics.fromJson(parseJsonOrNull("\"纯歌词\"")).lyric)
        assertEquals("x", MusicLyrics.fromJson(parseJsonOrNull("""{"data":{"lrc":"x"}}""")).lyric)
        assertTrue(MusicLyrics.fromJson(parseJsonOrNull("""{"foo":1}""")).isEmpty)
        assertTrue(MusicLyrics.fromJson(null).isEmpty)
    }

    @Test
    fun currentIndexFollowsPosition() {
        val lines = MusicLyrics.parseLrc("[00:01.00]a\n[00:03.00]b\n[00:05.00]c")
        assertEquals(-1, MusicLyrics.currentIndex(lines, 500))
        assertEquals(0, MusicLyrics.currentIndex(lines, 1000))
        assertEquals(1, MusicLyrics.currentIndex(lines, 4999))
        assertEquals(2, MusicLyrics.currentIndex(lines, 60_000))
        assertEquals(-1, MusicLyrics.currentIndex(emptyList(), 1000))
    }
}
