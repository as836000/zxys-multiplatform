package com.linas.zxys.music

import com.linas.zxys.data.Stores
import com.linas.zxys.data.mapJson
import com.linas.zxys.data.optBoolean
import com.linas.zxys.data.optJSONArray
import com.linas.zxys.data.optJSONObject
import com.linas.zxys.data.optString
import com.linas.zxys.data.randomId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class MusicKind(val id: String, val label: String, val unit: String) {
    LX("lx", "洛雪音乐", "音源"),
    MF("mf", "MusicFree", "插件");

    companion object {
        fun of(id: String): MusicKind = entries.firstOrNull { it.id == id } ?: LX
    }
}

/** 洛雪平台（旧 LXPlatforms）。 */
object LxPlatforms {
    val ALL = listOf("kw", "kg", "tx", "wy", "mg")
    fun name(p: String) = when (p) { "kw" -> "酷我"; "kg" -> "酷狗"; "tx" -> "QQ音乐"; "wy" -> "网易云"; "mg" -> "咪咕"; else -> p }
    val QUALITY_DESC = listOf("flac24bit", "flac", "320k", "128k")
}

/** 一个洛雪自定义源（旧 LXSource）。脚本另存 music_lx_<id>.js。 */
data class LxSource(
    val id: String = randomId(),
    val name: String = "",
    val description: String = "",
    val version: String = "",
    val author: String = "",
    val homepage: String = "",
    val enabled: Boolean = true,
    /** uninitialized / initialized / failed */
    val initState: String = "uninitialized",
    val initError: String = "",
    val supported: Map<String, List<String>> = emptyMap(),
) {
    val stateLabel: String get() = when (initState) { "initialized" -> "已初始化"; "failed" -> "初始化失败：$initError"; else -> "未初始化" }
    val platformsSummary: String
        get() = if (supported.isEmpty()) "（未声明平台）" else supported.keys.sortedBy { LxPlatforms.ALL.indexOf(it).let { i -> if (i < 0) 99 else i } }.joinToString("、") { LxPlatforms.name(it) }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id); put("name", name); put("description", description); put("version", version); put("author", author); put("homepage", homepage)
        put("enabled", enabled); put("initState", initState); put("initError", initError)
        put("supported", JsonObject(supported.mapValues { (_, v) -> JsonArray(v.map { JsonPrimitive(it) }) }))
    }

    companion object {
        fun fromJson(o: JsonObject): LxSource? {
            val id = o.optString("id"); if (id.isBlank()) return null
            val sup = o.optJSONObject("supported")?.mapValues { (_, v) -> (v as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList() } ?: emptyMap()
            return LxSource(id, o.optString("name"), o.optString("description"), o.optString("version"), o.optString("author"), o.optString("homepage"),
                o.optBoolean("enabled", true), o.optString("initState", "uninitialized"), o.optString("initError"), sup)
        }

        /** 扫块注释，取含 @name 的那块（旧 ParseHeader）。 */
        fun parseHeader(script: String): LxSource {
            val head = script.take(8192)
            val block = Regex("""/\*[\s\S]*?\*/""").findAll(head).map { it.value }.firstOrNull { it.contains("@name") } ?: return LxSource()
            val vals = HashMap<String, String>()
            for (raw in block.split('\n')) {
                var line = raw.trim()
                if (line.endsWith("*/")) line = line.dropLast(2).trim()
                val m = Regex("""^\s*(?:/\*+|\*+)?\s*@(name|description|version|author|homepage)\b(.*)$""").find(line) ?: continue
                val k = m.groupValues[1].lowercase()
                if (k !in vals) vals[k] = m.groupValues[2].trim()
            }
            return LxSource(name = vals["name"].orEmpty(), description = vals["description"].orEmpty(), version = vals["version"].orEmpty(),
                author = vals["author"].orEmpty(), homepage = vals["homepage"].orEmpty())
        }
    }
}

/** 一个 MusicFree 插件（旧 MFPluginMeta）。脚本另存 music_mf_<id>.js。 */
data class MfPlugin(
    val id: String,
    val name: String,
    val platform: String,
    val version: String = "",
    val author: String = "",
    val supportedSearchTypes: List<String> = emptyList(),
    val enabled: Boolean = true,
    val hasSearch: Boolean = true,
    val userVariables: Map<String, String> = emptyMap(),
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id); put("name", name); put("platform", platform); put("version", version); put("author", author)
        put("supportedSearchTypes", JsonArray(supportedSearchTypes.map { JsonPrimitive(it) }))
        put("enabled", enabled); put("hasSearch", hasSearch)
        put("userVariables", JsonObject(userVariables.mapValues { JsonPrimitive(it.value) }))
    }

    companion object {
        fun fromJson(o: JsonObject): MfPlugin? {
            val id = o.optString("id"); if (id.isBlank()) return null
            return MfPlugin(
                id, o.optString("name"), o.optString("platform"), o.optString("version"), o.optString("author"),
                o.optJSONArray("supportedSearchTypes")?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList(),
                o.optBoolean("enabled", true), o.optBoolean("hasSearch", true),
                o.optJSONObject("userVariables")?.mapValues { (_, v) -> (v as? JsonPrimitive)?.content.orEmpty() } ?: emptyMap(),
            )
        }

        /** 旧 NormalizedId：小写字母数字保留，空白去掉，其它变下划线。 */
        fun normalizedId(platform: String): String {
            val sb = StringBuilder()
            for (c in platform.lowercase()) {
                when {
                    c.isLetterOrDigit() -> sb.append(c)
                    c == ' ' || c == '\n' || c == '\t' -> {}
                    else -> sb.append('_')
                }
            }
            return sb.toString().ifEmpty { "plugin" }
        }

        fun shortHash(s: String): String {
            var h = 0xcbf29ce484222325UL
            for (b in s.encodeToByteArray()) { h = h xor (b.toUByte().toULong()); h *= 0x100000001b3UL }
            return (h and 0xffffffUL).toString(16).padStart(6, '0')
        }
    }
}

/** 本机存储：music_lx_sources.json + music_lx_<id>.js；music_mf_plugins.json + music_mf_<id>.js（不在多端同步 / 导出范围）。 */
class MusicStore(private val stores: Stores) {
    fun lxAll(): List<LxSource> = stores.readArray("music_lx_sources.json").mapJson { LxSource.fromJson(it) }.filterNotNull()
    fun lxSave(list: List<LxSource>) { stores.writeArray("music_lx_sources.json", JsonArray(list.map { it.toJson() })) }
    fun lxScript(id: String): String? = stores.readRaw("music_lx_$id.js")
    fun lxEnabled(): List<LxSource> = lxAll().filter { it.enabled }
    fun lxGet(id: String): LxSource? = lxAll().firstOrNull { it.id == id }

    fun lxAdd(src: LxSource, script: String) = stores.transaction {
        stores.writeRaw("music_lx_${src.id}.js", script)
        lxSave(lxAll() + src)
    }

    fun lxUpdate(id: String, f: (LxSource) -> LxSource) = stores.transaction {
        lxSave(lxAll().map { if (it.id == id) f(it) else it })
    }

    fun lxDelete(id: String) = stores.transaction {
        lxSave(lxAll().filterNot { it.id == id })
        stores.deleteRaw("music_lx_$id.js")
    }

    /** 已启用音源声明过的平台（固定顺序）。没初始化过的源不知道支持啥，先不算。 */
    fun lxAvailablePlatforms(): List<String> {
        val set = lxEnabled().flatMap { s -> s.supported.filterValues { it.isNotEmpty() }.keys }.toSet()
        return LxPlatforms.ALL.filter { it in set }
    }

    fun lxSupporting(p: String): List<LxSource> = lxEnabled().filter { (it.supported[p] ?: emptyList()).isNotEmpty() }

    fun mfAll(): List<MfPlugin> = stores.readArray("music_mf_plugins.json").mapJson { MfPlugin.fromJson(it) }.filterNotNull()
    fun mfSave(list: List<MfPlugin>) { stores.writeArray("music_mf_plugins.json", JsonArray(list.map { it.toJson() })) }
    fun mfScript(id: String): String? = stores.readRaw("music_mf_$id.js")
    fun mfGet(id: String): MfPlugin? = mfAll().firstOrNull { it.id == id }
    fun mfEnabled(): List<MfPlugin> = mfAll().filter { it.enabled }

    fun mfPut(meta: MfPlugin, script: String) = stores.transaction {
        stores.writeRaw("music_mf_${meta.id}.js", script)
        val list = mfAll().toMutableList()
        val i = list.indexOfFirst { it.id == meta.id }
        if (i >= 0) list[i] = meta else list.add(meta)
        mfSave(list)
    }

    fun mfUpdate(id: String, f: (MfPlugin) -> MfPlugin) = stores.transaction { mfSave(mfAll().map { if (it.id == id) f(it) else it }) }

    fun mfDelete(id: String) = stores.transaction {
        mfSave(mfAll().filterNot { it.id == id })
        stores.deleteRaw("music_mf_$id.js")
    }

    fun enabledCount(k: MusicKind): Int = if (k == MusicKind.LX) lxEnabled().size else mfEnabled().size
}

/** 搜索结果里的一首（洛雪 / MF 共用）。[raw] 是交还给脚本取地址用的 JSON 文本。 */
data class MusicTrack(
    val kind: MusicKind,
    /** 洛雪：平台（kw…）；MF：插件 id。 */
    val source: String,
    val sourceName: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationSec: Int = 0,
    val cover: String = "",
    val raw: String,
) {
    val durationText: String get() = if (durationSec <= 0) "" else "${durationSec / 60}:${(durationSec % 60).toString().padStart(2, '0')}"
}
