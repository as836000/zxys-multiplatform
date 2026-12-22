package com.linas.zxys.data

import kotlin.concurrent.Volatile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 去广告名单制（对齐 OK）：规则来自导入配置，不硬编码猜。
 * - 配置 `ads`：广告域名表（点播/直播配置合并），嗅探时命中直接拦，HLS 切片命中按证据明确删。
 * - 配置 `rules`：按域名分的嗅探规则 {name, hosts[], regex[], exclude[]}，host 命中时
 *   regex 命中且 exclude 不命中才算媒体地址，exclude 命中直接不算。
 * 导入时存 ad_rules.json 并装进内存；启动时 AppModel 从盘上装回。
 */
data class SniffRule(
    val name: String = "",
    val hosts: List<String> = emptyList(),
    val regex: List<String> = emptyList(),
    val exclude: List<String> = emptyList()
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("hosts", JsonArray(hosts.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        put("regex", JsonArray(regex.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        put("exclude", JsonArray(exclude.map { kotlinx.serialization.json.JsonPrimitive(it) }))
    }

    companion object {
        fun fromJson(o: JsonObject) = SniffRule(
            name = o.optString("name"),
            hosts = o.optJSONArray("hosts")?.stringList() ?: emptyList(),
            regex = o.optJSONArray("regex")?.stringList() ?: emptyList(),
            exclude = o.optJSONArray("exclude")?.stringList() ?: emptyList()
        )
    }
}

object AdRules {
    @Volatile var ads: Set<String> = emptySet()
        private set
    @Volatile var rules: List<SniffRule> = emptyList()
        private set

    fun install(newAds: Collection<String>, newRules: List<SniffRule>) {
        ads = newAds.map { normHost(it) }.filter { it.isNotBlank() }.toSet()
        rules = newRules.filter { it.hosts.isNotEmpty() && (it.regex.isNotEmpty() || it.exclude.isNotEmpty()) }
    }

    /** 配置 JSON 的 ads + rules → (广告域名, 嗅探规则)；没有/格式不对回空。 */
    fun parseConfig(jsonText: String): Pair<List<String>, List<SniffRule>> {
        val root = parseJsonObjectOrNull(jsonText) ?: return emptyList<String>() to emptyList()
        val ads = root.optJSONArray("ads")?.stringList()?.map { normHost(it) }?.filter { it.isNotBlank() } ?: emptyList()
        val rules = root.optJSONArray("rules")?.mapJson { SniffRule.fromJson(it) } ?: emptyList()
        return ads to rules
    }

    /** 域名归一：去 scheme/路径/端口/前导点，转小写。配置里写裸域名或完整地址都认。 */
    internal fun normHost(s: String): String {
        var h = s.trim().lowercase()
        if (h.contains("://")) h = h.substringAfter("://")
        h = h.substringBefore('/').substringBefore('?').substringBefore('#')
        h = h.substringAfter('@').substringBefore(':').trim('.')
        return h
    }

    private fun hostMatches(host: String, pattern: String): Boolean {
        val p = normHost(pattern)
        return p.isNotBlank() && (host == p || host.endsWith(".$p"))
    }

    /** 地址的 host 是否在广告域名表里（含子域名）。 */
    fun isAdUrl(url: String): Boolean {
        if (ads.isEmpty()) return false
        val host = UrlUtil.hostOrNull(url)?.lowercase() ?: return false
        return ads.any { hostMatches(host, it) }
    }

    /**
     * rules 嗅探判定：host 命中某条规则时返回判定（true=媒体 / false=不是），没规则管这个 host 返回 null（走默认判定）。
     * exclude 优先于 regex；regex 写坏了当不命中，不崩。
     */
    fun sniffVerdict(url: String): Boolean? {
        if (rules.isEmpty()) return null
        val host = UrlUtil.hostOrNull(url)?.lowercase() ?: return null
        var matched = false
        for (r in rules) {
            if (r.hosts.none { hostMatches(host, it) }) continue
            matched = true
            if (r.exclude.any { runCatching { Regex(it, RegexOption.IGNORE_CASE).containsMatchIn(url) }.getOrDefault(false) }) return false
            if (r.regex.any { runCatching { Regex(it, RegexOption.IGNORE_CASE).containsMatchIn(url) }.getOrDefault(false) }) return true
        }
        return if (matched) false else null
    }
}
