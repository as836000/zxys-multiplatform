package com.linas.zxys.data

// 0.4.30：点播起播失败自动切换的候选顺序（纯逻辑，PlayerController 与单测共用）。
// 顺序：先同源其他线路（详情页顺序），再按详情页换源列表顺序逐个别的源；
// 已试过的（线路名 / 源+片id / 播放地址键）永不重选；源里没有匹配同一集或没有可播地址就跳过该源；
// 列表走完返回 null 由控制器停下如实报失败，不循环。
object AutoSwitchPlan {

    fun nextSameSourceLine(orderedLineNames: List<String>, currentLineName: String, tried: Set<String>): String? {
        for (name in orderedLineNames) {
            if (name.isNotBlank() && name != currentLineName && name !in tried) return name
        }
        return null
    }

    fun nextOtherSource(alts: List<AltSource>, triedPairs: Set<Pair<String, String>>): AltSource? {
        for (alt in alts) {
            if ((alt.sourceApi to alt.vodId) !in triedPairs) return alt
        }
        return null
    }

    fun firstPlayableAltEpisode(lineEps: List<AltSourceEp>, triedUrlKeys: Set<String>, keyOf: (String) -> String?): AltSourceEp? {
        for (le in lineEps) {
            val url = le.episode.url
            if (url.isBlank() || !MediaUrls.isPlayableMediaUrl(url)) continue
            val key = keyOf(url)
            if (key != null && key in triedUrlKeys) continue
            return le
        }
        return null
    }
}
