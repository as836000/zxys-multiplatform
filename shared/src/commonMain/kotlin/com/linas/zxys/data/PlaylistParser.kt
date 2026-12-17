package com.linas.zxys.data

/**
 * 直播订阅解析：m3u 与 txt（#genre# 分组）。来源 android data/VodClient.kt 末尾 object PlaylistParser（逐行照搬）。
 * 另加 [dedupe] / [mergeForSource] / [groupMerged]（原在 LiveScreen.kt）。
 */
object PlaylistParser {
    /**
     * 0.4.1：照旧 WPF / 旧 iOS 的解析补全（三端同一份，安卓 fix16 认的写法全都还认）：
     * - m3u（有 #EXTM3U 头，或者干脆没头但有 #EXTINF）：#EXTINF 之后不要求地址紧挨着下一行——
     *   中间的 #EXTVLCOPT:http-user-agent= / http-referrer=、#EXTGRP:、空行都跳过（以前紧跟着才认，带 EXTVLCOPT 的台全丢）；
     *   台名取最后一个属性引号后的逗号之后（属性值里有逗号也不截错），没有就用 tvg-name；
     *   地址认 http(s)/rtmp/rtsp/rtp/udp/mms… 等带 :// 的。
     * - txt：“台名,地址”（全角逗号也认）、“分组,#genre#”与老写法“#genre#分组”；一行多个地址用 # 分隔拆成多条线路，
     *   地址后的“$线路名”去掉；// 与 # 开头的行是注释。
     */
    fun parse(text0: String, source: String): List<LiveChannel> {
        val text = text0.removePrefix("\uFEFF")
        val head = text.trimStart()
        return if (head.startsWith("#EXTM3U", true) || head.contains("#EXTINF", true)) parseM3u(text, source) else parseTxt(text, source)
    }

    private val ATTR_RE = Regex("([\\w-]+)=\"([^\"]*)\"")

    internal fun isStreamUrl(s: String): Boolean {
        val i = s.indexOf("://")
        return i in 2..9 && !s.contains(' ')
    }

    private fun parseM3u(text: String, source: String): List<LiveChannel> {
        val out = mutableListOf<LiveChannel>()
        var extGrp: String? = null
        var name: String? = null
        var group = ""
        var logo = ""; var catchup = ""; var catchupDays = 0; var ua = ""; var referer = ""
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTM3U", true) -> {}
                line.startsWith("#EXTINF", true) -> {
                    val attrs = HashMap<String, String>()
                    for (m in ATTR_RE.findAll(line)) attrs[m.groupValues[1].lowercase()] = m.groupValues[2].trim()
                    val lastQuote = line.lastIndexOf('"')
                    var comma = line.indexOf(',', maxOf(0, lastQuote))
                    if (comma < 0) comma = line.lastIndexOf(',')
                    var n = if (comma >= 0) line.substring(comma + 1).trim() else ""
                    if (n.isEmpty()) n = attrs["tvg-name"].orEmpty()
                    name = n
                    group = attrs["group-title"]?.takeIf { it.isNotEmpty() } ?: extGrp ?: ""
                    logo = attrs["tvg-logo"]?.takeIf { it.isNotEmpty() } ?: attrs["logo"].orEmpty()
                    catchup = attrs["catchup-source"].orEmpty()
                    catchupDays = attrs["catchup-days"]?.toIntOrNull() ?: 0
                    ua = attrs["http-user-agent"].orEmpty()
                    referer = attrs["http-referer"] ?: attrs["http-referrer"].orEmpty()
                }
                line.startsWith("#EXTGRP:", true) -> {
                    extGrp = line.substring(8).trim()
                    if (name != null && group.isEmpty() && !extGrp.isNullOrEmpty()) group = extGrp!!
                }
                line.startsWith("#EXTVLCOPT:", true) -> {
                    if (name == null) continue
                    val opt = line.substring(11).trim()
                    val eq = opt.indexOf('=')
                    if (eq <= 0) continue
                    val k = opt.substring(0, eq).trim().lowercase()
                    val v = opt.substring(eq + 1).trim()
                    if (k == "http-user-agent") ua = v
                    else if (k == "http-referrer" || k == "http-referer") referer = v
                }
                line.startsWith("#") -> {}
                isStreamUrl(line) -> {
                    val n = name
                    if (!n.isNullOrBlank()) out += LiveChannel(n, line, group, source, logo, catchup, catchupDays, ua, referer)
                    name = null
                }
            }
        }
        return out
    }

    private fun parseTxt(text: String, source: String): List<LiveChannel> {
        val out = mutableListOf<LiveChannel>()
        var group = ""
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#genre#", true)) {
                val g = line.substring(7).trim().trimStart(',').trim()
                if (g.isNotEmpty()) group = g
                continue
            }
            if (line.startsWith("//") || line.startsWith("#")) continue
            var comma = line.indexOf(',')
            if (comma <= 0) comma = line.indexOf('，')
            if (comma <= 0) continue
            val name = line.substring(0, comma).trim()
            val value = line.substring(comma + 1).trim()
            if (value.equals("#genre#", true)) {
                if (name.isNotEmpty()) group = name
                continue
            }
            if (name.isEmpty()) continue
            for (part in value.split('#')) {
                var u = part.trim()
                val d = u.indexOf('$')
                if (d > 0) u = u.substring(0, d).trim()
                if (isStreamUrl(u)) out += LiveChannel(name, u, group, source)
            }
        }
        return out
    }

    /** 多个订阅含同一条台（同名同地址）只留一条。来源 LiveScreen.kt reload()。 */
    fun dedupe(channels: List<LiveChannel>): List<LiveChannel> = channels.distinctBy { it.name to it.url }

    /**
     * Task 19 / 12.30：同名不同址的台合并成一行，只显示当前源的台——本源线路排最前，别的源的同名台
     * 线路接在后面；没有本源线路的台不显示。currentSourceName 空 = 不过滤。来源 LiveScreen.kt mergedChannels。
     */
    fun mergeForSource(channels: List<LiveChannel>, currentSourceName: String): List<MergedChannel> =
        channels.groupBy { it.name }.mapNotNull { (name, list) ->
            val mine = if (currentSourceName.isBlank()) list else list.filter { it.source == currentSourceName }
            if (mine.isEmpty()) null
            else {
                val ordered = mine + list.filter { it.source != currentSourceName }
                MergedChannel(name, ordered.first().group, currentSourceName.ifBlank { list.first().source }, ordered)
            }
        }

    /** 按分组（空 = “全部”）分组，展平即播放器的上下键换台顺序。来源 LiveScreen.kt groups。 */
    fun groupMerged(merged: List<MergedChannel>): Map<String, List<MergedChannel>> = merged.groupBy { it.group.ifBlank { "全部" } }
}
