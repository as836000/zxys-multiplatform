package com.linas.zxys.data

/**
 * 直播订阅解析：m3u 与 txt（#genre# 分组）。来源 android data/VodClient.kt 末尾 object PlaylistParser（逐行照搬）。
 * 另加 [dedupe] / [mergeForSource] / [groupMerged]（原在 LiveScreen.kt）。
 */
object PlaylistParser {
    fun parse(text: String, source: String): List<LiveChannel> {
        val out = mutableListOf<LiveChannel>()
        val lines = text.lines()
        var group = ""
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            when {
                // 审查第 11 条：TVBox txt 标准写法“分组名,#genre#”；旧的“#genre#分组名”也认。
                line.endsWith(",#genre#") -> group = line.substringBeforeLast(",#genre#").trim()
                line.startsWith("#genre#") -> group = line.removePrefix("#genre#").trim()
                line.startsWith("#EXTINF") -> {
                    // 没逗号时不拿整行当台名：先取空名，再走 tvg-name 回退。
                    val name = (if (line.contains(",")) line.substringAfterLast(",") else "").trim()
                        .ifBlank { line.substringAfter("tvg-name=\"").substringBefore("\"") }
                    val g = Regex("group-title=\"([^\"]*)\"").find(line)?.groupValues?.getOrNull(1) ?: group
                    val logo = Regex("tvg-logo=\"([^\"]*)\"").find(line)?.groupValues?.getOrNull(1).orEmpty()
                    val catchup = Regex("catchup-source=\"([^\"]*)\"").find(line)?.groupValues?.getOrNull(1).orEmpty()
                    val catchupDays = Regex("catchup-days=\"(\\d+)\"").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    // 12.5：台单要求的请求头（Kimentanm 全站 http-user-agent="AptvPlayer-UA"）。
                    val ua = Regex("http-user-agent=\"([^\"]*)\"").find(line)?.groupValues?.getOrNull(1).orEmpty()
                    val referer = Regex("http-referer=\"([^\"]*)\"").find(line)?.groupValues?.getOrNull(1).orEmpty()
                    val url = lines.getOrNull(i + 1)?.trim().orEmpty()
                    if (name.isNotBlank() && (url.startsWith("http") || url.startsWith("rtmp"))) {
                        out += LiveChannel(name, url, g, source, logo, catchup, catchupDays, ua, referer)
                    }
                    i++
                }
                line.contains(",http") || line.contains(",rtmp") -> {
                    val idx = line.indexOf(",http").takeIf { it >= 0 } ?: line.indexOf(",rtmp")
                    val name = line.substring(0, idx).trim()
                    val url = line.substring(idx + 1).trim()
                    if (name.isNotBlank() && url.isNotBlank()) out += LiveChannel(name, url, group, source)
                }
            }
            i++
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
