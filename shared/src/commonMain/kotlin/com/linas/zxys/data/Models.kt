package com.linas.zxys.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * 来源：android app/src/main/java/com/linas/tvplayer/data/Models.kt（fix16）。
 * 字段名、JSON 键名与旧版完全一致——盘上的 vod_sources.json / favorites.json 等可直接读，
 * 首启迁移（androidMain LegacyMigration）就是原样拷文件。
 */

/** 点播源：接口源（api.php）/ 网站源（website）/ py 爬虫（spider）/ jar 爬虫（jar）。 */
/** 0.4.34 资源库播放用的虚拟源 kind（不进 vod_sources.json）。 */
const val LIBRARY_KIND = "library"

data class VodSource(
    val id: String,
    val name: String,
    val api: String,
    val kind: String = "api", // api | website | spider | jar
    val enabled: Boolean = true,
    // 12.2：jar 爬虫源的 jar 下载地址（接口 JSON 的 spider 字段）与扩展配置。
    val jarUrl: String = "",
    val ext: String = "",
    // 12.24：接口 JSON 的 searchable（0 = 不参与搜索）；缺字段默认可搜（OK 的 Site.getSearchable）。
    val searchable: Boolean = true,
    // 12.24：内存标记，不进 toJson——导入时这条是否明确写了 searchable（重导同步用）。
    val searchableSet: Boolean = false,
    // 0.4.1：配置里的 type（0 = XML 采集，1 = JSON 采集，3 = 爬虫；-1 = 没写）。旧 WPF VodSource.Type 同款。
    val cmsType: Int = -1
) {
    /** XML 采集站（type 0，或地址是 xml.php / …/at/xml）。 */
    val isXmlCms: Boolean get() = cmsType == 0 || (cmsType != 1 && VodClient.isXML(api))

    /** jar/py 引擎源（只有安卓本地能跑；其他端灰显「仅安卓可用」）。 */
    val isEngineKind: Boolean get() = kind == "spider" || kind == "jar"

    /** 0.4.34：资源库（WebDAV/SMB/FTP/Emby/Jellyfin）里的文件：地址已是直链，不走解析 / 嗅探 / 换源。 */
    val isLibraryKind: Boolean get() = kind == LIBRARY_KIND

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id); put("name", name); put("api", api)
        put("kind", kind); put("enabled", enabled)
        put("jarUrl", jarUrl); put("ext", ext)
        put("searchable", searchable)
        if (cmsType >= 0) put("type", cmsType)
    }

    companion object {
        fun fromJson(o: JsonObject) = VodSource(
            id = o.optString("id"),
            name = o.optString("name"),
            api = o.optString("api"),
            kind = o.optString("kind", "api"),
            enabled = o.optBoolean("enabled", true),
            jarUrl = o.optString("jarUrl", ""),
            ext = o.optString("ext", ""),
            searchable = o.optBoolean("searchable", true),
            cmsType = o.optInt("type", -1)
        )

        fun classify(api: String): String {
            // v12：.py 结尾（去掉 ? 之后、转小写）→ 爬虫源；粘贴的脚本原文（pasted:）也是爬虫源。
            val a = api.substringBefore("?").lowercase()
            return when {
                api.startsWith("pasted:") -> "spider"
                a.endsWith(".py") -> "spider"
                api.contains("api.php") || api.contains("xml.php") || api.contains("/provide/") -> "api"
                // 0.4.1：MacCMS 的 …/at/json、…/at/xml 写法也是采集接口
                a.contains("/at/json") || a.contains("/at/xml") -> "api"
                else -> "website"
            }
        }
    }
}

/**
 * 列表里的一部片。
 * 2a 新增 [sourceId]：旧版靠 ItemSourceTags（IdentityHashMap）给每条结果记源，KMP 里直接放进字段
 *（聚合搜索时填；浏览列表也填）。为空时按 sourceName 兜底，行为同旧版 findSourceFor。
 */
data class VodItem(
    val id: String,
    val name: String,
    val pic: String = "",
    val remarks: String = "",
    val year: String = "",
    val sourceName: String = "",
    val typeName: String = "",
    val sourceId: String = "",
    /** 高清横版背景图链（| 分隔，slide/original 优先 + 尺寸升级）；空则用 pic。 */
    val backdrop: String = ""
)

data class Episode(val name: String, val url: String)

data class PlayLine(val name: String, val episodes: List<Episode>)

data class VodDetail(
    val id: String,
    val name: String,
    val pic: String = "",
    val year: String = "",
    val area: String = "",
    val actor: String = "",
    val director: String = "",
    val content: String = "",
    val lines: List<PlayLine> = emptyList()
)

/** 直播台 */
data class LiveChannel(
    val name: String,
    val url: String,
    val group: String = "",
    val source: String = "",
    // Task 22：台标 / 回看模板 / 回看天数
    val logo: String = "",
    val catchup: String = "",
    val catchupDays: Int = 0,
    // 12.5：台单 #EXTINF 行的 http-user-agent / http-referer
    val ua: String = "",
    val referer: String = ""
)

/** Task 19：同名台合并后的行（lines[0] 是首选线路）。 */
data class MergedChannel(
    val name: String,
    val group: String = "",
    val source: String = "",
    val lines: List<LiveChannel>
) {
    /** 台标：取第一条带 tvg-logo 的线路（合并时各线路台标可能不全）。 */
    val logo: String get() = lines.firstOrNull { it.logo.isNotBlank() }?.logo.orEmpty()
}

data class LiveSubscription(val id: String, val name: String, val url: String, val ua: String = "") {
    fun toJson() = buildJsonObject { put("id", id); put("name", name); put("url", url); put("ua", ua) }
    companion object {
        fun fromJson(o: JsonObject) = LiveSubscription(
            o.optString("id"), o.optString("name"), o.optString("url"), o.optString("ua", "")
        )
    }
}

data class RadioStation(val id: String, val name: String, val url: String) {
    fun toJson() = buildJsonObject { put("id", id); put("name", name); put("url", url) }
    companion object {
        fun fromJson(o: JsonObject) = RadioStation(o.optString("id"), o.optString("name"), o.optString("url"))
    }
}

/** 断点续播：>15 秒、剩 >30 秒才记 */
data class WatchProgress(
    val key: String,
    val title: String,
    val url: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val sourceApi: String = "",
    val vodId: String = "",
    val epName: String = ""
) {
    fun toJson() = buildJsonObject {
        put("key", key); put("title", title); put("url", url)
        put("positionMs", positionMs); put("durationMs", durationMs)
        put("updatedAt", updatedAt)
        put("sourceApi", sourceApi); put("vodId", vodId); put("epName", epName)
    }
    companion object {
        fun fromJson(o: JsonObject) = WatchProgress(
            o.optString("key"), o.optString("title"), o.optString("url"),
            o.optLong("positionMs"), o.optLong("durationMs"), o.optLong("updatedAt"),
            o.optString("sourceApi"), o.optString("vodId"), o.optString("epName")
        )
    }
}

data class SavedLink(val id: String, val title: String, val url: String) {
    fun toJson() = buildJsonObject { put("id", id); put("title", title); put("url", url) }
    companion object {
        fun fromJson(o: JsonObject) = SavedLink(o.optString("id"), o.optString("title"), o.optString("url"))
    }
}

/** 点播收藏：按源 api + vodId 定位 */
data class FavoriteVod(val sourceApi: String, val vodId: String, val title: String, val pic: String = "") {
    fun toJson() = buildJsonObject {
        put("sourceApi", sourceApi); put("vodId", vodId); put("title", title); put("pic", pic)
    }
    companion object {
        fun fromJson(o: JsonObject) = FavoriteVod(
            o.optString("sourceApi"), o.optString("vodId"), o.optString("title"), o.optString("pic")
        )
    }
}

/** 直播收藏：按 url 定位，带台单的 ua/referer（12.5） */
data class FavoriteLive(
    val name: String,
    val url: String,
    val group: String = "",
    val ua: String = "",
    val referer: String = ""
) {
    fun toJson() = buildJsonObject {
        put("name", name); put("url", url); put("group", group)
        put("ua", ua); put("referer", referer)
    }
    companion object {
        fun fromJson(o: JsonObject) = FavoriteLive(
            o.optString("name"), o.optString("url"), o.optString("group"),
            o.optString("ua"), o.optString("referer")
        )
    }
}

/** 点播聚合搜索结果：一部片 + 它在哪些源里。来源 VodScreens.kt AggResult。 */
data class AggResult(val name: String, val pic: String, val items: List<VodItem>)

/** Task 13 自动换源的备选源。来源 VodScreens.kt AltSource。 */
data class AltSource(val sourceApi: String, val vodId: String, val title: String)

/** 12.25 备选线路。来源 VodScreens.kt AltLine。 */
data class AltLine(val lineName: String, val episodes: List<Episode>)

/** 12.50 备选源里某条线路的同一集。来源 VodScreens.kt AltSourceEp。 */
data class AltSourceEp(val lineName: String, val episode: Episode)
