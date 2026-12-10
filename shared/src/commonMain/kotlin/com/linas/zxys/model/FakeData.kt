package com.linas.zxys.model

import androidx.compose.ui.graphics.Color

data class Vod(
    val id: String,
    val title: String,
    val tags: String,
    val badge: String?,
    val score: String,
    val tint: Color, // 占位海报底色（第二期换成 Coil 加载真实海报）
)

object FakeData {
    private val titles = listOf("云海问剑", "霓虹雨夜", "环之彼岸", "落日海岸", "雾都追凶", "凤临天下", "灯火狐仙", "雪线之上")
    private val tags = listOf("武侠 · 古装", "科幻 · 悬疑", "科幻 · 冒险", "爱情 · 剧情", "犯罪 · 惊悚", "古装 · 宫廷", "动画 · 奇幻", "冒险 · 纪录")
    private val tints = listOf(
        Color(0xFF3A2A1A), Color(0xFF1B2440), Color(0xFF223A3A), Color(0xFF402418),
        Color(0xFF26262E), Color(0xFF3E1E2A), Color(0xFF2E2440), Color(0xFF1E3040),
    )
    private val badges = listOf("更新至 24", "4K", null, "更新至 12", "HDR", null, "新", "4K")

    val rows: List<Pair<String, List<Vod>>> = listOf("热门剧集", "最新电影", "动漫", "综艺纪录").mapIndexed { r, name ->
        name to (0 until 12).map { i ->
            val k = (i + r * 3) % titles.size
            Vod("$r-$i", titles[k], tags[k], badges[k], "8.${(9 - (i % 6))}", tints[k])
        }
    }
}
