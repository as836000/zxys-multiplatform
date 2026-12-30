package com.linas.zxys.music

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 脚本 / 插件回的歌词原文：[lyric] 主歌词（多为 LRC 时间轴文本），[tlyric] 翻译（可空）。 */
data class MusicLyricText(val lyric: String = "", val tlyric: String = "") {
    val isEmpty: Boolean get() = lyric.isBlank() && tlyric.isBlank()
}

/** 解析好的一行歌词。[timeMs] 为 -1 表示没时间轴（纯文本歌词，整段静态显示）。 */
data class LyricLine(val timeMs: Long, val text: String, val translation: String = "")

/**
 * 歌词容错解析（纯函数，单测锁住）：
 * - LX 脚本 lyric 动作常见回 { lyric, tlyric }，也有直接回字符串、或把歌词塞在 data / result 里；
 * - MF 插件 getLyric 常见回 { rawLrc, translation }，也有 { lyric } / { lrc }；
 * - LRC 时间轴认 [分:秒.厘]、[分:秒.毫秒]、[分:秒]、一行多个时间戳、offset 标签；
 * - 拿不到 / 格式怪就回空，播放页显示「暂无歌词」，不崩。
 */
object MusicLyrics {

    /** 从脚本回的 JSON 里抠歌词（字段名容错、嵌套 data / result 容错）。 */
    fun fromJson(el: JsonElement?): MusicLyricText {
        when (el) {
            null -> return MusicLyricText()
            is JsonPrimitive -> return if (el.isString) MusicLyricText(el.content) else MusicLyricText()
            is JsonObject -> {
                fun s(vararg keys: String): String {
                    for (k in keys) {
                        val v = el[k] as? JsonPrimitive ?: continue
                        if (v.isString && v.content.isNotBlank()) return v.content
                    }
                    return ""
                }
                val lyric = s("lyric", "rawLrc", "lrc", "text", "content")
                val tlyric = s("tlyric", "translation", "trans", "translate")
                if (lyric.isNotEmpty() || tlyric.isNotEmpty()) return MusicLyricText(lyric, tlyric)
                for (k in listOf("data", "result")) {
                    val inner = fromJson(el[k])
                    if (!inner.isEmpty) return inner
                }
                return MusicLyricText()
            }
            else -> return MusicLyricText()
        }
    }

    /** 主歌词 + 翻译合并成行列表；翻译按时间戳对齐（容忍 500ms 内最近的一行）。 */
    fun parse(text: MusicLyricText?): List<LyricLine> {
        if (text == null || text.isEmpty) return emptyList()
        val main = parseLrc(text.lyric.ifBlank { text.tlyric })
        if (main.isEmpty() || text.lyric.isBlank() || text.tlyric.isBlank()) return main
        val trans = parseLrc(text.tlyric).filter { it.timeMs >= 0 }
        if (trans.isEmpty()) return main
        return main.map { line ->
            if (line.timeMs < 0) line
            else {
                val hit = trans.minByOrNull { kotlin.math.abs(it.timeMs - line.timeMs) }
                if (hit != null && kotlin.math.abs(hit.timeMs - line.timeMs) <= 500) line.copy(translation = hit.text) else line
            }
        }
    }

    /** LRC 文本 → 行列表（按时间排序）。有时间轴时丢掉没时间戳的杂行；全没时间轴就按纯文本逐行给。 */
    fun parseLrc(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        var offsetMs = 0L
        val timed = ArrayList<LyricLine>()
        val plain = ArrayList<LyricLine>()
        for (rawLine in raw.split('\n')) {
            var rest = rawLine.trim().trimEnd('\r')
            if (rest.isEmpty()) continue
            val times = ArrayList<Long>()
            var sawTag = false
            while (rest.startsWith("[")) {
                val end = rest.indexOf(']')
                if (end <= 0) break
                val tag = rest.substring(1, end).trim()
                val t = parseTimestamp(tag)
                when {
                    t != null -> times += t
                    tag.startsWith("offset:", ignoreCase = true) ->
                        offsetMs = tag.substringAfter(':').trim().toLongOrNull() ?: offsetMs
                    else -> Unit // ti / ar / al 等元信息标签，跳过
                }
                sawTag = true
                rest = rest.substring(end + 1).trim()
            }
            val text = rest.trim()
            if (text.isEmpty()) continue
            if (times.isNotEmpty()) {
                for (t in times) timed += LyricLine(t, text)
            } else if (!sawTag) {
                plain += LyricLine(-1L, text)
            }
        }
        if (timed.isEmpty()) return plain
        return timed
            .map { it.copy(timeMs = (it.timeMs - offsetMs).coerceAtLeast(0L)) }
            .sortedBy { it.timeMs }
    }

    /** [分:秒] / [分:秒.厘] / [分:秒.毫秒] / [分:秒:厘] → 毫秒；不是时间戳回 null。 */
    private fun parseTimestamp(tag: String): Long? {
        val parts = tag.split(':')
        if (parts.size !in 2..3) return null
        val min = parts[0].trim().toLongOrNull() ?: return null
        if (min < 0) return null
        var secPart = parts[1].trim()
        var fracMs = 0L
        if (parts.size == 3) {
            // [分:秒:厘] 写法
            val centi = parts[2].trim().toLongOrNull() ?: return null
            if (centi !in 0..99) return null
            fracMs = centi * 10
        } else {
            val dot = secPart.indexOf('.')
            if (dot >= 0) {
                val frac = secPart.substring(dot + 1).trim()
                if (frac.isEmpty() || !frac.all { it.isDigit() }) return null
                fracMs = when (frac.length) {
                    1 -> frac.toLong() * 100
                    2 -> frac.toLong() * 10
                    else -> frac.take(3).toLong()
                }
                secPart = secPart.substring(0, dot)
            }
        }
        val sec = secPart.toLongOrNull() ?: return null
        if (sec !in 0..59) return null
        return (min * 60 + sec) * 1000 + fracMs
    }

    /** 当前唱到第几行（最后一个时间戳不晚于 [posMs] 的行）；还没到第一行 / 纯文本回 -1。 */
    fun currentIndex(lines: List<LyricLine>, posMs: Long): Int {
        var lo = 0
        var hi = lines.size - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val t = lines[mid].timeMs
            if (t < 0) return -1
            if (t <= posMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }
}
