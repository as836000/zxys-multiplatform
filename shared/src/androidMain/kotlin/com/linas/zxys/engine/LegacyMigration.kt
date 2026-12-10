package com.linas.zxys.engine

import android.content.Context
import com.linas.zxys.data.FavoriteLive
import com.linas.zxys.data.FavoriteVod
import com.linas.zxys.data.LiveSubscription
import com.linas.zxys.data.RadioStation
import com.linas.zxys.data.SavedLink
import com.linas.zxys.data.Stores
import com.linas.zxys.data.VodSource
import com.linas.zxys.data.WatchProgress
import com.linas.zxys.data.mapJson
import com.linas.zxys.data.optJSONArray
import com.linas.zxys.data.parseJsonOrNull
import com.russhwolf.settings.Settings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * 旧版 com.linas.tvplayer（fix16 / 12.50）数据 → KMP 版的迁移（数据迁移预留，计划第七节“首启迁移旧数据”）。
 *
 * 旧版数据全在 filesDir（Stores.kt 的 JSON 文件 + spider/ 下的 py 脚本 + jar/ 缓存），外加两份 SharedPreferences：
 * - "zxys_prefs"：tv_music_rate(float) / tv_music_quality(string) / tv_music_play_mode(string)（音乐，第五期用）
 * - "zxys_secrets"：EncryptedSharedPreferences（云盘/音乐台密码；主密钥绑在同一包名的 Keystore 里）
 *
 * 新版 Stores 的文件名与 JSON 结构和旧版一致，所以：
 * - 包名改回 com.linas.tvplayer 覆盖安装后（versionCode 65 起），文件原地就在 → [migrateIfNeeded] 只做校验/规整 + 偏好转换；
 * - 现在包名是 .next，读不到旧 app 的沙箱 → 先写好 [importFromDirectory]（从一个拷出来的旧 filesDir 目录导入，
 *   例如 adb backup / root 拷贝 / 以后旧版加的“导出”），首启时 [migrateIfNeeded] 会调用。
 * “zxys_secrets” 不跨包迁移（Keystore 主密钥带不走）；同包覆盖安装时 SecretStore 原样能读，不用转换。
 */
object LegacyMigration {
    const val LEGACY_PACKAGE = "com.linas.tvplayer"
    private const val FLAG_KEY = "legacy_migration_v1_done"

    /** 旧版 Stores 的持久文件（live_play.json 是点台交接临时文件，不迁）。 */
    val STORE_FILES = listOf(
        "vod_sources.json", "live_custom.json", "live_subs.json", "radio_stations.json",
        "watch_progress.json", "saved_links.json", "import_history.json", "search_history.json",
        "favorites.json", "playback.json", "tv_preview.json", "agg_search.json", "wallpaper.json",
        "last_vod.json", "last_live.json", "import_source_map.json", "update_check.json"
    )

    /** 旧版其他模块的文件（云盘/音乐台/KTV，第五期才有界面；先原样带过来，不解析）。 */
    val OTHER_FILES = listOf(
        "cloud_connections.json", "music_stations.json",
        "ktv_queue.json", "ktv_current.json", "ktv_sung_history.json"
    )

    data class Report(val copied: List<String>, val fixed: List<String>, val skipped: List<String>, val prefs: Map<String, String>) {
        override fun toString(): String =
            "迁移：拷贝 ${copied.size} 个文件，规整 ${fixed.size} 个，跳过 ${skipped.size} 个；偏好 ${prefs.keys.joinToString()}"
    }

    /**
     * 首启调用（ZxysApp.onCreate 之后、界面读数据之前）。只跑一次（标记存 multiplatform-settings）。
     * legacyDir 非空时先从它导入（.next 包名阶段的入口）；同包覆盖安装时 filesDir 本来就是旧数据，只做规整。
     */
    fun migrateIfNeeded(context: Context, legacyDir: File? = null, settings: Settings = Settings()): Report? {
        if (settings.getBoolean(FLAG_KEY, false)) return null
        val stores = Stores()
        val copied = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        if (legacyDir != null && legacyDir.isDirectory) {
            val r = importFromDirectory(legacyDir, context.filesDir)
            copied += r.first
            skipped += r.second
        }
        val fixed = normalizeInPlace(stores)
        val prefs = convertLegacyPrefs(context, settings)
        settings.putBoolean(FLAG_KEY, true)
        return Report(copied, fixed, skipped, prefs)
    }

    /**
     * 从一个旧版 filesDir 拷贝（或备份解出来的目录）导入：已知 JSON 文件逐个转换后写入，
     * spider/pasted-*.py（粘贴脚本源靠它，丢了源就废了）一并拷；jar/ 缓存不拷（会按需重下）。
     * 目标里已有的文件不覆盖（新版已有数据优先）。返回 (拷贝的, 跳过的)。
     */
    fun importFromDirectory(src: File, dstFilesDir: File): Pair<List<String>, List<String>> {
        val copied = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        for (name in STORE_FILES + OTHER_FILES) {
            val f = File(src, name)
            if (!f.isFile) continue
            val dst = File(dstFilesDir, name)
            if (dst.exists()) { skipped += "$name（新版已有）"; continue }
            val text = try { f.readText() } catch (_: Exception) { skipped += "$name（读不出）"; continue }
            val converted = if (name in STORE_FILES) convertStoreFile(name, text) else text
            if (converted == null) { skipped += "$name（不是合法 JSON）"; continue }
            try {
                dst.parentFile?.mkdirs()
                dst.writeText(converted)
                copied += name
            } catch (_: Exception) {
                skipped += "$name（写不进）"
            }
        }
        val spiderSrc = File(src, "spider")
        if (spiderSrc.isDirectory) {
            val spiderDst = File(dstFilesDir, "spider").apply { mkdirs() }
            spiderSrc.listFiles()?.filter { it.isFile && it.name.endsWith(".py") }?.forEach { py ->
                val dst = File(spiderDst, py.name)
                if (!dst.exists()) try {
                    py.copyTo(dst)
                    copied += "spider/${py.name}"
                } catch (_: Exception) {
                    skipped += "spider/${py.name}"
                }
            }
        }
        return copied to skipped
    }

    /**
     * 单个旧版 Stores 文件 → 新版文本。结构相同，所以这里是“过一遍模型再写回”：
     * 去掉坏元素（非对象）、补默认字段、纠正 xml.php 的 kind（老版本存成 website 的 XML 源）。
     * 解析不了返回 null（调用方跳过，不把坏文件带进来）。
     */
    fun convertStoreFile(name: String, text: String): String? {
        val el = parseJsonOrNull(text) ?: return null
        return when (name) {
            "vod_sources.json" -> (el as? JsonArray)?.mapJson { VodSource.fromJson(it) }
                ?.map { if (it.kind == "website" && it.api.lowercase().contains("xml.php")) it.copy(kind = "api") else it }
                ?.let { JsonArray(it.map { s -> s.toJson() }).toString() }
            "live_subs.json" -> (el as? JsonArray)?.mapJson { LiveSubscription.fromJson(it) }?.let { JsonArray(it.map { s -> s.toJson() }).toString() }
            "radio_stations.json" -> (el as? JsonArray)?.mapJson { RadioStation.fromJson(it) }?.let { JsonArray(it.map { s -> s.toJson() }).toString() }
            "watch_progress.json" -> (el as? JsonArray)?.mapJson { WatchProgress.fromJson(it) }?.take(20)?.let { JsonArray(it.map { s -> s.toJson() }).toString() }
            "saved_links.json" -> (el as? JsonArray)?.mapJson { SavedLink.fromJson(it) }?.let { JsonArray(it.map { s -> s.toJson() }).toString() }
            "favorites.json" -> (el as? JsonObject)?.let { o ->
                val vod = o.optJSONArray("vod")?.mapJson { FavoriteVod.fromJson(it) } ?: emptyList()
                val live = o.optJSONArray("live")?.mapJson { FavoriteLive.fromJson(it) } ?: emptyList()
                JsonObject(mapOf("vod" to JsonArray(vod.map { it.toJson() }), "live" to JsonArray(live.map { it.toJson() }))).toString()
            }
            "import_history.json", "search_history.json" -> (el as? JsonArray)?.let { arr ->
                JsonArray(arr.filterIsInstance<JsonPrimitive>().filter { it.isString && it.content.isNotBlank() }.distinct().take(20)).toString()
            }
            else -> el.toString() // 设置类小文件（[bool] / {...}）结构不变，原样
        }
    }

    /** 同包覆盖安装：filesDir 里就是旧数据，逐个过 [convertStoreFile] 规整（只在内容有变化时写回）。 */
    fun normalizeInPlace(stores: Stores): List<String> {
        val fixed = mutableListOf<String>()
        for (name in STORE_FILES) {
            val raw = stores.readRaw(name) ?: continue
            val conv = convertStoreFile(name, raw) ?: continue // 坏文件留给 Stores 的 .broken 机制
            if (conv != raw && parseJsonOrNull(conv) != parseJsonOrNull(raw)) {
                if (stores.writeRaw(name, conv)) fixed += name
            }
        }
        return fixed
    }

    /** "zxys_prefs" → multiplatform-settings（键名加 legacy. 前缀原样保存，第五期音乐模块读）。 */
    fun convertLegacyPrefs(context: Context, settings: Settings): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val prefs = context.getSharedPreferences("zxys_prefs", Context.MODE_PRIVATE)
        if (prefs.contains("tv_music_rate")) {
            val v = prefs.getFloat("tv_music_rate", 1f)
            settings.putFloat("legacy.tv_music_rate", v)
            out["tv_music_rate"] = v.toString()
        }
        for (k in listOf("tv_music_quality", "tv_music_play_mode")) {
            prefs.getString(k, null)?.let {
                settings.putString("legacy.$k", it)
                out[k] = it
            }
        }
        return out
    }
}
