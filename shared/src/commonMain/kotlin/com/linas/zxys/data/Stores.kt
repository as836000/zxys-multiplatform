package com.linas.zxys.data

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.FileSystem
import okio.Path

/**
 * 本机 JSON 存储：源、订阅、断点、收藏、历史、设置。来源 android data/Stores.kt（fix16，529 行）。
 *
 * 文件名与 JSON 结构和旧版逐个一致（vod_sources.json、favorites.json、watch_progress.json …），
 * 所以旧版 filesDir 里的文件原样拷过来就能读（见 androidMain LegacyMigration）。
 * 规则照旧：同步落盘 + 原子写（tmp → rename，审查第 6 条）、坏文件另存 .broken、进程级锁与文本缓存
 *（审查第 7 条：多个 Stores 实例共享同一份缓存，读→改→写在同一把锁里）。
 *
 * dir / fs 可注入（测试用 FakeFileSystem）。
 */
class Stores(
    private val dir: Path = platformFilesDir(),
    private val fs: FileSystem = platformFileSystem()
) {
    companion object {
        private val LOCK = reentrantLock()
        private val textCache = HashMap<String, String>()
        private val PLAY_SPEEDS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)
    }

    init {
        try { fs.createDirectories(dir) } catch (_: Exception) { }
    }

    private fun cacheKey(name: String) = "$dir/$name"

    /** 审查第 7 条：把一串“读→改→写”放进同一把进程级锁。 */
    fun <T> transaction(block: () -> T): T = LOCK.withLock { block() }

    private fun readStoredText(name: String): String? {
        textCache[cacheKey(name)]?.let { return it }
        val f = dir / name
        if (!fs.exists(f)) return null
        return fs.read(f) { readUtf8() }
    }

    /** 审查第 6 条：原子写——先写 name.tmp，再 atomicMove 覆盖。 */
    private fun writeTextAtomic(name: String, text: String) {
        val target = dir / name
        val tmp = dir / "$name.tmp"
        fs.write(tmp) { writeUtf8(text) }
        try {
            fs.atomicMove(tmp, target)
        } catch (e: Exception) {
            try { fs.delete(target) } catch (_: Exception) { }
            try {
                fs.atomicMove(tmp, target)
            } catch (e2: Exception) {
                try { fs.delete(tmp) } catch (_: Exception) { }
                throw e2
            }
        }
    }

    private fun keepBrokenCopy(name: String) {
        try {
            val f = dir / name
            if (fs.exists(f)) fs.copy(f, dir / "$name.broken")
        } catch (_: Exception) {
        }
    }

    /** 盘上原文（迁移/调试用）。 */
    fun readRaw(name: String): String? = LOCK.withLock { try { readStoredText(name) } catch (_: Exception) { null } }

    /** 写原文（迁移用：旧版文件原样写入），成功返回 true。 */
    fun writeRaw(name: String, text: String): Boolean = LOCK.withLock {
        try {
            writeTextAtomic(name, text)
            textCache[cacheKey(name)] = text
            true
        } catch (_: Exception) {
            false
        }
    }

    fun exists(name: String): Boolean = fs.exists(dir / name)

    fun readArray(name: String): JsonArray = LOCK.withLock {
        val text = try { readStoredText(name) } catch (_: Exception) { null } ?: return@withLock JsonArray(emptyList())
        (parseJsonOrNull(text) as? JsonArray) ?: run {
            keepBrokenCopy(name)
            JsonArray(emptyList())
        }
    }

    fun writeArray(name: String, arr: JsonArray): Boolean = writeRaw(name, arr.toString())

    fun readObject(name: String): JsonObject = LOCK.withLock {
        val text = try { readStoredText(name) } catch (_: Exception) { null } ?: return@withLock JsonObject(emptyMap())
        (parseJsonOrNull(text) as? JsonObject) ?: run {
            keepBrokenCopy(name)
            JsonObject(emptyMap())
        }
    }

    fun writeObject(name: String, obj: JsonObject): Boolean = writeRaw(name, obj.toString())

    private fun JsonObject.with(key: String, value: JsonElement): JsonObject = JsonObject(this + (key to value))
    private fun JsonObject.without(key: String): JsonObject = JsonObject(this - key)

    // ---- 点播源 ----
    // 老版本 classify 不认 xml.php，XML 源会被存成网站；读出时自动纠正。
    fun loadVodSources(): List<VodSource> =
        readArray("vod_sources.json").mapJson { VodSource.fromJson(it) }.map {
            if (it.kind == "website" && it.api.lowercase().contains("xml.php")) it.copy(kind = "api") else it
        }

    fun saveVodSources(list: List<VodSource>) = writeArray("vod_sources.json", JsonArray(list.map { it.toJson() }))

    /** 12.12 / 12.25：删点播源（方法内重读再过滤）；上次用的源被删时清 last_vod.json。 */
    fun deleteVodSources(ids: Set<String>): Boolean = transaction {
        val kept = loadVodSources().filter { it.id !in ids }
        val ok = saveVodSources(kept)
        if (ok) {
            val (lastId, _) = loadLastVod()
            if (lastId.isNotEmpty() && kept.none { it.id == lastId }) writeObject("last_vod.json", JsonObject(emptyMap()))
        }
        ok
    }

    fun setVodSourceEnabled(id: String, enabled: Boolean): Boolean = transaction {
        val cur = loadVodSources()
        if (cur.none { it.id == id }) false
        else saveVodSources(cur.map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    /** 返回 (导入数, 跳过重复数, 格式不对数)。12.2 jar 按 api+ext 去重；12.24 同步 searchable；审查第 12 条补 py 的 ext。 */
    fun addVodSources(newItems: List<VodSource>): Triple<Int, Int, Int> = transaction {
        val cur = loadVodSources().toMutableList()
        val seen = cur.map { dedupKey(it) }.toMutableSet()
        var added = 0; var skipped = 0; var bad = 0
        for (s in newItems) {
            if (s.name.isBlank() || s.api.isBlank()) { bad++; continue }
            val key = dedupKey(s)
            if (seen.contains(key)) {
                skipped++
                if (s.searchableSet) {
                    val idx = cur.indexOfFirst { dedupKey(it) == key }
                    if (idx >= 0 && cur[idx].searchable != s.searchable) cur[idx] = cur[idx].copy(searchable = s.searchable)
                }
                // 0.4.1（旧 WPF Apply）：重导时配置写明是采集接口（type 0/1）的，把老的「网站」源纠正过来
                if (s.kind == "api" && s.cmsType >= 0) {
                    val idx = cur.indexOfFirst { dedupKey(it) == key }
                    if (idx >= 0 && (cur[idx].kind != "api" || cur[idx].cmsType != s.cmsType)) cur[idx] = cur[idx].copy(kind = "api", cmsType = s.cmsType)
                }
                if (s.kind == "spider" && s.ext.isNotBlank()) {
                    val idx = cur.indexOfFirst { dedupKey(it) == key }
                    if (idx >= 0 && cur[idx].kind == "spider" && cur[idx].ext.isBlank()) cur[idx] = cur[idx].copy(ext = s.ext)
                }
                continue
            }
            seen.add(key)
            cur.add(s.copy(id = randomId()))
            added++
        }
        saveVodSources(cur)
        Triple(added, skipped, bad)
    }

    private fun dedupKey(s: VodSource): String =
        if (s.kind == "jar") s.api.lowercase() + "|" + s.ext else s.api.lowercase()

    // ---- 直播 ----
    fun loadLiveCustom(): List<LiveChannel> =
        readArray("live_custom.json").mapJson { LiveChannel(it.optString("name"), it.optString("url"), source = "自加") }

    fun saveLiveCustom(list: List<LiveChannel>) =
        writeArray("live_custom.json", JsonArray(list.map { buildJsonObject { put("name", it.name); put("url", it.url) } }))

    fun loadLiveSubs(): List<LiveSubscription> = readArray("live_subs.json").mapJson { LiveSubscription.fromJson(it) }

    fun saveLiveSubs(list: List<LiveSubscription>) = writeArray("live_subs.json", JsonArray(list.map { it.toJson() }))

    // ---- 广播 ----
    fun loadRadio(): List<RadioStation> = readArray("radio_stations.json").mapJson { RadioStation.fromJson(it) }
    fun saveRadio(list: List<RadioStation>) = writeArray("radio_stations.json", JsonArray(list.map { it.toJson() }))

    // ---- 断点续播（最多 20 条，新在前；>15 秒、剩 >30 秒才记）----
    fun loadProgress(): List<WatchProgress> = readArray("watch_progress.json").mapJson { WatchProgress.fromJson(it) }

    fun progressFor(key: String): WatchProgress? = loadProgress().firstOrNull { it.key == key }

    fun saveProgress(
        key: String, title: String, url: String, posMs: Long, durMs: Long,
        sourceApi: String = "", vodId: String = "", epName: String = ""
    ) {
        if (posMs < 15_000) return
        if (durMs > 0 && durMs - posMs < 30_000) {
            removeProgress(key)
            return
        }
        transaction {
            val cur = loadProgress().filter { it.key != key }.toMutableList()
            cur.add(0, WatchProgress(key, title, url, posMs, durMs, nowMs(), sourceApi, vodId, epName))
            writeArray("watch_progress.json", JsonArray(cur.take(20).map { it.toJson() }))
        }
    }

    fun removeProgress(key: String) {
        transaction {
            val cur = loadProgress().filter { it.key != key }
            writeArray("watch_progress.json", JsonArray(cur.map { it.toJson() }))
        }
    }

    // ---- 已存链接（抓视频）----
    fun loadSavedLinks(): List<SavedLink> = readArray("saved_links.json").mapJson { SavedLink.fromJson(it) }
    fun saveSavedLinks(list: List<SavedLink>) = writeArray("saved_links.json", JsonArray(list.map { it.toJson() }))

    // ---- 导入历史：最近 20 条原文，新在前，去重 ----
    fun loadImportHistory(): List<String> = readArray("import_history.json").stringList()

    fun saveImportHistory(list: List<String>) =
        writeArray("import_history.json", stringArray(list.filter { it.isNotBlank() }.distinct().take(20)))

    fun recordImportHistory(raw: String) {
        transaction {
            val cur = loadImportHistory().toMutableList()
            cur.remove(raw)
            cur.add(0, raw)
            saveImportHistory(cur)
        }
    }

    // ---- 搜索历史（Task 15）：最近 20 条 ----
    fun loadSearchHistory(): List<String> = readArray("search_history.json").stringList()

    fun saveSearchHistory(list: List<String>) =
        writeArray("search_history.json", stringArray(list.filter { it.isNotBlank() }.distinct().take(20)))

    fun recordSearchHistory(term: String) {
        val t = term.trim()
        if (t.isEmpty()) return
        transaction {
            val cur = loadSearchHistory().toMutableList()
            cur.remove(t)
            cur.add(0, t)
            saveSearchHistory(cur)
        }
    }

    // ---- 收藏（Task 12）：favorites.json = {"vod": [...], "live": [...]} ----
    fun loadFavVods(): List<FavoriteVod> =
        readObject("favorites.json").optJSONArray("vod")?.mapJson { FavoriteVod.fromJson(it) } ?: emptyList()

    fun saveFavVods(list: List<FavoriteVod>) = transaction {
        writeObject("favorites.json", readObject("favorites.json").with("vod", JsonArray(list.map { it.toJson() })))
    }

    fun loadFavLives(): List<FavoriteLive> =
        readObject("favorites.json").optJSONArray("live")?.mapJson { FavoriteLive.fromJson(it) } ?: emptyList()

    fun saveFavLives(list: List<FavoriteLive>) = transaction {
        writeObject("favorites.json", readObject("favorites.json").with("live", JsonArray(list.map { it.toJson() })))
    }

    fun isFavVod(sourceApi: String, vodId: String): Boolean = loadFavVods().any { it.sourceApi == sourceApi && it.vodId == vodId }

    /** 收藏/取消收藏点播（按 sourceApi+vodId），返回切换后是否已收藏。 */
    fun toggleFavVod(fav: FavoriteVod): Boolean = transaction {
        val cur = loadFavVods()
        val exists = cur.any { it.sourceApi == fav.sourceApi && it.vodId == fav.vodId }
        saveFavVods(if (exists) cur.filterNot { it.sourceApi == fav.sourceApi && it.vodId == fav.vodId } else listOf(fav) + cur)
        !exists
    }

    // ---- 倍速（Task 14）：playback.json = {"speed": <float>} ----
    fun loadPlaySpeed(): Float {
        val f = readObject("playback.json").optDouble("speed", 1.0).toFloat()
        return if (f in PLAY_SPEEDS) f else 1.0f
    }

    fun savePlaySpeed(speed: Float) = writeObject("playback.json", buildJsonObject { put("speed", speed.toDouble()) })

    // ---- 电视界面预览开关：tv_preview.json = [bool] ----
    fun loadTvPreview(): Boolean = readArray("tv_preview.json").optBoolean(0, false)
    fun saveTvPreview(on: Boolean) = writeArray("tv_preview.json", JsonArray(listOf(JsonPrimitive(on))))

    // ---- fix9：聚合搜索开关（默认开）：agg_search.json = [bool] ----
    fun loadAggSearch(): Boolean = readArray("agg_search.json").optBoolean(0, true)
    fun saveAggSearch(on: Boolean) = writeArray("agg_search.json", JsonArray(listOf(JsonPrimitive(on))))

    // ---- 壁纸：12.16 起只留 "ocean"，旧 id 迁成 ocean 并写回 ----
    fun loadWallpaper(): String {
        val stored = readArray("wallpaper.json").optString(0, "").ifBlank { return "ocean" }
        if (stored != "ocean") {
            saveWallpaper("ocean")
            return "ocean"
        }
        return stored
    }

    fun saveWallpaper(id: String) = writeArray("wallpaper.json", stringArray(listOf(id)))

    // ---- 12.20：点播上次选的源+分类 ----
    fun loadLastVod(): Pair<String, String> {
        val o = readObject("last_vod.json")
        return o.optString("sourceId", "") to o.optString("type", "")
    }

    fun saveLastVod(sourceId: String, type: String) =
        writeObject("last_vod.json", buildJsonObject { put("sourceId", sourceId); put("type", type) })

    // ---- 12.29：直播上次选的源 ----
    fun loadLastLiveSub(): String = readObject("last_live.json").optString("name", "")
    fun saveLastLiveSub(name: String) = writeObject("last_live.json", buildJsonObject { put("name", name) })

    // ---- 12.35 直播点台交接（live_play.json；KMP 版播放页可能不再需要，保留读写以兼容）----
    fun saveLivePlayPayload(channelsJson: String, liveSourcesJson: String, linesJson: String, catchup: String, epgJson: String, ts: Long, allLinesJson: String = ""): Boolean =
        writeObject("live_play.json", buildJsonObject {
            put("channels", channelsJson); put("liveSources", liveSourcesJson); put("lines", linesJson)
            put("catchup", catchup); put("epg", epgJson); put("ts", ts); put("allLines", allLinesJson)
        })

    fun loadLivePlayPayload(): JsonObject = readObject("live_play.json")

    // ---- 12.36 导入配置映射：import_source_map.json = {key: {"vodIds": [...], "liveUrls": [...]}} ----
    fun loadImportSourceMap(): JsonObject = readObject("import_source_map.json")

    fun recordImportSourceMapping(key: String, vodIds: List<String>, liveUrls: List<String>) = transaction {
        val map = loadImportSourceMap()
        val cur = map.optJSONObject(key) ?: JsonObject(emptyMap())
        fun merged(field: String, add: List<String>): JsonArray {
            val set = LinkedHashSet<String>()
            set += cur.optJSONArray(field).stringList()
            set += add.filter { it.isNotBlank() }
            return stringArray(set.toList())
        }
        val next = cur.with("vodIds", merged("vodIds", vodIds)).with("liveUrls", merged("liveUrls", liveUrls))
        writeObject("import_source_map.json", map.with(key, next))
        Unit
    }

    fun importMappingFor(key: String): Pair<List<String>, List<String>> {
        val cur = loadImportSourceMap().optJSONObject(key) ?: return emptyList<String>() to emptyList()
        return cur.optJSONArray("vodIds").stringList() to cur.optJSONArray("liveUrls").stringList()
    }

    fun removeImportSourceMapping(key: String) {
        transaction { writeObject("import_source_map.json", loadImportSourceMap().without(key)) }
    }

    /** 12.44：只清映射里的一边（点播 vodIds 或直播 liveUrls）。 */
    fun clearImportMappingSide(key: String, vodSide: Boolean) {
        transaction {
            val map = loadImportSourceMap()
            val cur = map.optJSONObject(key)
            if (cur != null) {
                val next = if (vodSide) cur.with("vodIds", JsonArray(emptyList())) else cur.with("liveUrls", JsonArray(emptyList()))
                writeObject("import_source_map.json", map.with(key, next))
            }
        }
    }

    /** 12.46：被删的源 id 从全部 key 的 vodIds 里去掉。 */
    fun pruneVodIdsFromMappings(ids: Set<String>) {
        if (ids.isEmpty()) return
        transaction {
            var map = loadImportSourceMap()
            var changed = false
            for (key in map.keys.toList()) {
                val cur = map.optJSONObject(key) ?: continue
                val arr = cur.optJSONArray("vodIds") ?: continue
                val all = arr.stringList()
                val kept = all.filter { it !in ids }
                if (kept.size != arr.size) {
                    map = map.with(key, cur.with("vodIds", stringArray(kept)))
                    changed = true
                }
            }
            if (changed) writeObject("import_source_map.json", map)
        }
    }

    /** 12.36：按“配置声明的集合”在已存源里找对应 id（同 addVodSources 的 dedupKey）。 */
    fun vodIdsForSources(parsed: List<VodSource>): List<String> {
        val cur = loadVodSources()
        return parsed.mapNotNull { p -> cur.firstOrNull { dedupKey(it) == dedupKey(p) }?.id }.distinct()
    }

    /** 12.36：按 url 删直播订阅；last_live.json 记的订阅被删时清掉。 */
    fun deleteLiveSubsByUrls(urls: List<String>): Boolean = transaction {
        val cur = loadLiveSubs()
        val removed = cur.filter { it.url in urls }
        if (removed.isEmpty()) true
        else {
            val ok = saveLiveSubs(cur.filter { it.url !in urls })
            if (ok && removed.any { it.name == loadLastLiveSub() }) writeObject("last_live.json", JsonObject(emptyMap()))
            ok
        }
    }


    // ---- 本期：字幕/音轨按集记忆（subtitle_prefs.json = {key: {...}}，key = vod:源api:vodId:集名）----
    /** [audioLabel]/[subLabel] 为主匹配（换线路/换源时 id 可能变，label+语言更稳）；[audioId]/[subId] 为同线路直达。 */
    data class SubtitlePref(
        val audioId: String = "", val audioLabel: String = "", val audioLang: String = "",
        val subId: String = "", val subLabel: String = "", val subLang: String = "", val subOff: Boolean = false,
        val externalUri: String = "", val externalName: String = "",
        val fontScale: Float = 1f
    ) {
        fun toJson() = buildJsonObject {
            put("audioId", audioId); put("audioLabel", audioLabel); put("audioLang", audioLang)
            put("subId", subId); put("subLabel", subLabel); put("subLang", subLang); put("subOff", subOff)
            put("externalUri", externalUri); put("externalName", externalName); put("fontScale", fontScale.toDouble())
        }
        companion object {
            fun fromJson(o: JsonObject) = SubtitlePref(
                audioId = o.optString("audioId"), audioLabel = o.optString("audioLabel"), audioLang = o.optString("audioLang"),
                subId = o.optString("subId"), subLabel = o.optString("subLabel"), subLang = o.optString("subLang"),
                subOff = o.optBoolean("subOff"),
                externalUri = o.optString("externalUri"), externalName = o.optString("externalName"),
                fontScale = o.optDouble("fontScale", 1.0).toFloat().coerceIn(0.5f, 2.5f)
            )
        }
    }

    fun loadSubtitlePref(key: String): SubtitlePref? {
        if (key.isBlank()) return null
        val o = readObject("subtitle_prefs.json").optJSONObject(key) ?: return null
        return SubtitlePref.fromJson(o)
    }

    fun saveSubtitlePref(key: String, pref: SubtitlePref) {
        if (key.isBlank()) return
        transaction {
            val all = readObject("subtitle_prefs.json")
            writeObject("subtitle_prefs.json", all.with(key, pref.toJson()))
        }
    }

    // ---- 本期：配置导出/导入（一个 JSON：源配置 + 收藏 + 历史/断点 + 设置）----
    // 只导白名单文件（本机 Stores 的明文 JSON）；SecureStore/钥匙串里的秘密不走这里、不会被写进导出。
    // 导出含源地址/订阅地址，界面会提示妥善保管。
    private val backupFiles = listOf(
        "vod_sources.json", "live_subs.json", "live_custom.json", "radio_stations.json",
        "favorites.json", "watch_progress.json", "saved_links.json", "subtitle_prefs.json",
        "playback.json", "last_vod.json", "last_live.json", "wallpaper.json", "agg_search.json", "tv_preview.json"
    )
    private val backupScalarArrays = setOf("wallpaper.json", "agg_search.json", "tv_preview.json")

    fun exportBackupJson(): String = transaction {
        val files = buildJsonObject {
            for (name in backupFiles) {
                val raw = readStoredText(name) ?: continue
                val el = parseJsonOrNull(raw) ?: continue
                put(name, el)
            }
        }
        buildJsonObject {
            put("app", "zxys"); put("format", 1); put("exportedAt", nowMs())
            put("warning", "此文件包含源地址/订阅地址，请妥善保管，不要外传。")
            put("files", files)
        }.toString()
    }

    /**
     * 导入导出文件。[replace]=false 合并（默认，界面明说）：数组按各自键去重追加、同键对象以文件里的为准；
     * [replace]=true 替换：白名单文件用文件里的覆盖（文件里没有的项不动）。返回给用户看的结果句；格式不对抛 IllegalArgumentException。
     */
    fun importBackupJson(text: String, replace: Boolean): String = transaction {
        val root = parseJsonObjectOrNull(text) ?: throw IllegalArgumentException("不是有效的备份文件")
        if (root.optString("app") != "zxys") throw IllegalArgumentException("不是 zxys 配置备份文件")
        val files = root.optJSONObject("files") ?: throw IllegalArgumentException("备份文件缺少数据段")
        var touched = 0
        for (name in backupFiles) {
            val incoming = files[name] ?: continue
            // 形状不对的项跳过（不拿坏数据覆盖本机）
            if (name in backupScalarArrays) { if (incoming !is JsonArray) continue }
            else if (name == "favorites.json" || name == "subtitle_prefs.json" || name == "playback.json" || name == "last_vod.json" || name == "last_live.json") {
                if (incoming !is JsonObject) continue
            } else if (incoming !is JsonArray) continue
            val merged = if (replace) incoming else mergeBackup(name, incoming)
            if (writeRaw(name, merged.toString())) touched++
        }
        if (touched == 0) throw IllegalArgumentException("备份文件里没有可导入的数据")
        "已导入 $touched 类数据（${if (replace) "替换" else "合并"}）"
    }

    private fun mergeBackup(name: String, incoming: JsonElement): JsonElement {
        fun arrOf(el: JsonElement?): JsonArray = el as? JsonArray ?: JsonArray(emptyList())
        fun objKey(el: JsonElement, vararg fields: String): String {
            val o = el as? JsonObject ?: return el.toString()
            return fields.joinToString("\u0001") { o.optString(it) }
        }
        return when (name) {
            "vod_sources.json" -> {
                // 按老去重键 api(+jar ext)：同键以导入文件为准，其余保留
                val cur = loadVodSources()
                val byKey = LinkedHashMap<String, JsonObject>()
                for (v in cur) byKey[dedupKey(v)] = v.toJson()
                var added = 0
                for (o in arrOf(incoming).mapNotNull { it as? JsonObject }) {
                    val v = VodSource.fromJson(o)
                    if (v.name.isBlank() || v.api.isBlank()) continue
                    val k = dedupKey(v)
                    if (k !in byKey) { byKey[k] = v.copy(id = randomId()).toJson(); added++ } else byKey[k] = o
                }
                JsonArray(byKey.values.toList())
            }
            "watch_progress.json" -> {
                val byKey = LinkedHashMap<String, JsonObject>()
                for (o in readArray(name).mapNotNull { it as? JsonObject }) byKey[o.optString("key")] = o
                for (o in arrOf(incoming).mapNotNull { it as? JsonObject }) byKey[o.optString("key")] = o
                JsonArray(byKey.values.sortedByDescending { it.optLong("updatedAt") }.take(20))
            }
            "live_subs.json" -> JsonArray((readArray(name) + arrOf(incoming)).mapNotNull { it as? JsonElement }.distinctBy { objKey(it, "url") })
            "live_custom.json" -> JsonArray((readArray(name) + arrOf(incoming)).distinctBy { objKey(it, "url") })
            "radio_stations.json" -> JsonArray((readArray(name) + arrOf(incoming)).distinctBy { objKey(it, "url") })
            "saved_links.json" -> JsonArray((readArray(name) + arrOf(incoming)).distinctBy { objKey(it, "url") })
            "favorites.json" -> {
                val inc = incoming as JsonObject; val cur = readObject(name)
                val vod = LinkedHashMap<String, JsonElement>()
                for (e in arrOf(cur.optJSONArray("vod"))) vod[objKey(e, "sourceApi", "vodId")] = e
                for (e in arrOf(inc.optJSONArray("vod"))) vod[objKey(e, "sourceApi", "vodId")] = e
                val live = LinkedHashMap<String, JsonElement>()
                for (e in arrOf(cur.optJSONArray("live"))) live[objKey(e, "url")] = e
                for (e in arrOf(inc.optJSONArray("live"))) live[objKey(e, "url")] = e
                buildJsonObject { put("vod", JsonArray(vod.values.toList())); put("live", JsonArray(live.values.toList())) }
            }
            "subtitle_prefs.json" -> {
                val cur = readObject(name); val inc = incoming as JsonObject
                JsonObject(cur + inc)
            }
            else -> incoming // 设置类单值：合并也以导入文件为准
        }
    }

    // ---- 0.4.17：parses 解析接口（旧版 12.52 同款）----
    // 导入配置里带的 parses 存 parse_apis.json（按 url 去重并入）；默认五条线路开关存 parse_settings.json。
    fun loadParseApis(): List<ParseApi> =
        readArray("parse_apis.json").mapJson { ParseApi.fromJson(it) }.filter { it.url.startsWith("http") }

    fun saveParseApis(list: List<ParseApi>) =
        writeArray("parse_apis.json", JsonArray(list.map { it.toJson() }))

    /** 并入新导入的解析接口（url 去重，已有的不覆盖），返回新增个数。 */
    fun addParseApis(incoming: List<ParseApi>): Int = transaction {
        if (incoming.isEmpty()) return@transaction 0
        val cur = loadParseApis().toMutableList()
        val seen = cur.map { it.url.lowercase() }.toMutableSet()
        var n = 0
        for (api in incoming) {
            if (seen.add(api.url.lowercase())) {
                cur.add(api)
                n++
            }
        }
        if (n > 0) saveParseApis(cur)
        n
    }

    fun removeParseApi(url: String) = transaction {
        saveParseApis(loadParseApis().filterNot { it.url.equals(url, ignoreCase = true) })
    }

    fun loadParseDefaultsEnabled(): Boolean = readObject("parse_settings.json").optBoolean("defaults", true)

    fun saveParseDefaultsEnabled(on: Boolean) =
        writeObject("parse_settings.json", buildJsonObject { put("defaults", on) })

    // ---- 上次自动查新版的时间：update_check.json = [ms] ----
    fun loadLastUpdateCheck(): Long = readArray("update_check.json").optLong(0, 0)
    fun saveLastUpdateCheck(ms: Long) = writeArray("update_check.json", JsonArray(listOf(JsonPrimitive(ms))))
}
