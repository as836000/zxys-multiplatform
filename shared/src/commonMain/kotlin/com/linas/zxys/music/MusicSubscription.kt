package com.linas.zxys.music

import com.linas.zxys.data.Stores
import com.linas.zxys.data.decodeText
import com.linas.zxys.data.nowMs
import com.linas.zxys.data.optJSONArray
import com.linas.zxys.data.optBoolean
import com.linas.zxys.data.optJSONObject
import com.linas.zxys.data.optLong
import com.linas.zxys.data.optString
import com.linas.zxys.data.parseJsonObjectOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.ByteString.Companion.encodeUtf8

/**
 * 采集订阅 config.json 的 music 段：[{name, kind: lx|mf, url, enabled}]，只带脚本链接不带脚本本体。
 * 导入时先并行下载脚本、按内容哈希和本机比对：已装同内容不弹窗不重装；
 * 有新增 / 内容变了 / 订阅里删了的，才弹窗确认个数再装。单条失败只记那一条，不中断其余。
 * 进音乐页自动跟新（限频 6 小时）：拉已导入的采集订阅只看 music 段，列表没变静默，拉不到静默。
 */
data class MusicSubEntry(val name: String, val kind: String, val url: String, val enabled: Boolean = true) {
    val key: String get() = "$kind|$url"
    val kindLabel: String get() = if (kind == "mf") "MusicFree 插件" else "洛雪音源"
}

/** 本机已按订阅装好的一条（owned = 是订阅装进来的，订阅删了它才跟着删；手动装的同脚本不删）。 */
data class MusicSubInstalled(
    val name: String, val kind: String, val url: String, val enabled: Boolean,
    val hash: String, val id: String, val owned: Boolean,
) {
    val key: String get() = "$kind|$url"
    fun asEntry() = MusicSubEntry(name, kind, url, enabled)
}

class MusicSubState(
    val configUrls: List<String> = emptyList(),
    val lastCheckMs: Long = 0L,
    val declinedFingerprint: String = "",
    val installed: List<MusicSubInstalled> = emptyList(),
)

/** 一条预下载好的脚本（script 为空 = 下载/校验失败，error 说明原因）。 */
class MusicSubPrepared(
    val entry: MusicSubEntry,
    val script: String,
    val hash: String,
    val error: String,
    /** 本机已有同内容脚本的 id（非空 = 已装，不用重装，只同步启用状态）。 */
    val existingId: String,
) {
    val failed: Boolean get() = error.isNotBlank()
    val needsInstall: Boolean get() = !failed && existingId.isBlank()
}

/** 一次订阅处理计划：要装的、要移除的、失败的都在里面，弹窗确认后 apply。 */
class MusicSubPlan(
    val entries: List<MusicSubEntry>,
    val prepared: List<MusicSubPrepared>,
    val removals: List<MusicSubInstalled>,
    val configUrl: String,
) {
    val fingerprint: String get() = MusicSubscription.fingerprint(entries)
    val installCount: Int get() = prepared.count { it.needsInstall }
    val alreadyCount: Int get() = prepared.count { !it.failed && it.existingId.isNotBlank() }
    val failures: List<MusicSubPrepared> get() = prepared.filter { it.failed }
    /** 有要装/要移除的才需要弹窗；全是已装同内容或全失败都不弹（失败逐条回显）。 */
    val needsConfirm: Boolean get() = installCount > 0 || removals.isNotEmpty()
}

class MusicSubResult(val installed: Int, val already: Int, val removed: Int, val lines: List<String>) {
    val failures: List<String> get() = lines.filter { it.contains("：失败") }
}

object MusicSubscription {
    private const val STATE_FILE = "music_sub_state.json"
    const val AUTO_CHECK_MS = 6L * 3600_000L

    /**
     * 解析 config 根对象里的 music 数组；没有 music 段回 null。
     * 空数组不等于「订阅把音源全删了」：服务端 music 段暂时为空、条目全被过滤时，
     * 也会解析出空数组——空数组永不产生 removals，绝不据此删本机已装插件（prepare/apply 两层都挡）。
     */
    fun parseEntries(root: JsonObject?): List<MusicSubEntry>? {
        val arr = root?.optJSONArray("music") ?: return null
        val out = ArrayList<MusicSubEntry>()
        val seen = HashSet<String>()
        for (i in 0 until arr.size) {
            val o = arr.optJSONObject(i) ?: continue
            val kind = when (o.optString("kind").trim().lowercase()) {
                "lx", "luoxue" -> "lx"
                "mf", "musicfree" -> "mf"
                else -> continue
            }
            val url = o.optString("url").trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            val name = o.optString("name").trim().ifBlank { if (kind == "mf") "MusicFree 插件" else "洛雪音源" }
            val e = MusicSubEntry(name, kind, url, o.optBoolean("enabled", true))
            if (seen.add(e.key)) out.add(e)
        }
        return out
    }

    fun parseEntriesFromText(text: String): List<MusicSubEntry>? = parseEntries(parseJsonObjectOrNull(text.trim()))

    /** 列表指纹（名字不算，改名不算变化；顺序不算）。 */
    fun fingerprint(entries: List<MusicSubEntry>): String =
        entries.map { "${it.kind}|${it.url}|${it.enabled}" }.sorted().joinToString("\n").encodeUtf8().sha256().hex()

    fun shouldAutoCheck(lastCheckMs: Long, now: Long = nowMs()): Boolean =
        lastCheckMs <= 0L || now < lastCheckMs || now - lastCheckMs >= AUTO_CHECK_MS

    // ---------- 本机状态 ----------

    fun loadState(stores: Stores): MusicSubState {
        val o = stores.readObject(STATE_FILE)
        val urls = o.optJSONArray("configUrls")?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { u -> u.isNotBlank() } } ?: emptyList()
        val inst = ArrayList<MusicSubInstalled>()
        val arr = o.optJSONArray("installed")
        if (arr != null) for (i in 0 until arr.size) {
            val e = arr.optJSONObject(i) ?: continue
            val kind = e.optString("kind"); val url = e.optString("url")
            if ((kind != "lx" && kind != "mf") || url.isBlank()) continue
            inst.add(
                MusicSubInstalled(
                    e.optString("name"), kind, url, e.optBoolean("enabled", true),
                    e.optString("hash"), e.optString("id"), e.optBoolean("owned", false),
                )
            )
        }
        return MusicSubState(urls, o.optLong("lastCheckMs", 0L), o.optString("declined"), inst)
    }

    fun saveState(stores: Stores, st: MusicSubState) {
        stores.writeObject(STATE_FILE, buildJsonObject {
            put("configUrls", JsonArray(st.configUrls.map { JsonPrimitive(it) }))
            put("lastCheckMs", st.lastCheckMs)
            put("declined", st.declinedFingerprint)
            put("installed", JsonArray(st.installed.map { e ->
                buildJsonObject {
                    put("name", e.name); put("kind", e.kind); put("url", e.url); put("enabled", e.enabled)
                    put("hash", e.hash); put("id", e.id); put("owned", e.owned)
                }
            }))
        })
    }

    /** 记下带 music 段的订阅地址，自动跟新时拉它（最近的排前面，最多记 5 条）。 */
    fun rememberConfigUrl(stores: Stores, url: String) {
        val u = url.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) return
        val st = loadState(stores)
        val urls = (listOf(u) + st.configUrls.filter { it != u }).take(5)
        if (urls != st.configUrls) saveState(stores, MusicSubState(urls, st.lastCheckMs, st.declinedFingerprint, st.installed))
    }

    /**
     * 自动跟新要拉的候选：只用记下的 configUrls（导入时确认带 music 段才记）。
     * 不再拿导入历史里的 http 配置兜底——历史里混着没 music 段/旧订阅，
     * 拉到空 music 数组会把本机插件误判成「订阅里全删了」。
     */
    fun configCandidates(stores: Stores): List<String> =
        loadState(stores).configUrls.distinct().take(6)

    fun markChecked(stores: Stores) {
        val st = loadState(stores)
        saveState(stores, MusicSubState(st.configUrls, nowMs(), st.declinedFingerprint, st.installed))
    }

    fun markDeclined(stores: Stores, plan: MusicSubPlan, checked: Boolean) {
        val st = loadState(stores)
        val urls = if (plan.configUrl.isBlank()) st.configUrls
            else (listOf(plan.configUrl) + st.configUrls.filter { it != plan.configUrl }).take(5)
        saveState(stores, MusicSubState(urls, if (checked) nowMs() else st.lastCheckMs, plan.fingerprint, st.installed))
    }

    // ---------- 预下载 + 比对 ----------

    private fun normalize(kind: String, script: String): String =
        if (kind == "lx") script.trim().trimStart('\uFEFF') else script.trimStart('\uFEFF')

    private suspend fun downloadScript(entry: MusicSubEntry): String {
        val r = ScriptHttp.send("GET", entry.url, emptyMap(), null, null, 20_000)
        if (r.status !in 200..299) throw MusicException("下载失败：HTTP ${r.status}")
        if (r.bytes.size > 5 * 1024 * 1024) throw MusicException("脚本太大了，超过 5MB")
        val text = decodeText(r.bytes)
        val head = text.trimStart().take(200).lowercase()
        if (head.startsWith("<!doctype html") || head.startsWith("<html")) throw MusicException("链接返回的是网页而不是脚本")
        if (text.isBlank()) throw MusicException("脚本内容是空的")
        return text
    }

    /**
     * 并行下载全部脚本并和本机比对（不装任何东西）。
     * MF 条目若指向订阅 JSON（plugins 列表）而不是单个脚本，内容哈希对不上任何已装插件，
     * 按要装处理，apply 时走 MfEngine.importAuto 逐个装。
     */
    suspend fun prepare(stores: Stores, entries: List<MusicSubEntry>, configUrl: String): MusicSubPlan {
        val store = MusicStore(stores)
        val lxHashes = store.lxAll().mapNotNull { s -> store.lxScript(s.id)?.let { scriptHash(normalize("lx", it)) to s.id } }.toMap()
        val mfHashes = store.mfAll().mapNotNull { p -> store.mfScript(p.id)?.let { scriptHash(normalize("mf", it)) to p.id } }.toMap()
        val gate = Semaphore(4)
        val prepared = coroutineScope {
            entries.map { e ->
                async {
                    gate.withPermit {
                        try {
                            val raw = downloadScript(e)
                            val script = normalize(e.kind, raw)
                            if (e.kind == "lx" && !script.contains("lx") && !script.contains("globalThis") && !script.contains("EVENT_NAMES"))
                                throw MusicException("这不像洛雪音源脚本")
                            val hash = scriptHash(script)
                            val existing = (if (e.kind == "lx") lxHashes[hash] else mfHashes[hash]).orEmpty()
                            MusicSubPrepared(e, script, hash, "", existing)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Throwable) {
                            MusicSubPrepared(e, "", "", (ex.message ?: "下载失败").take(80), "")
                        }
                    }
                }
            }.awaitAll()
        }
        val st = loadState(stores)
        val keys = entries.map { it.key }.toSet()
        // 空数组保护（plan 层）：music 段为空永不产生 removals，不删本机已装插件
        val removals = if (entries.isEmpty()) emptyList()
            else st.installed.filter { it.key !in keys && it.owned }
        return MusicSubPlan(entries, prepared, removals, configUrl)
    }

    // ---------- 安装 ----------

    /**
     * 按计划安装（确认后或无变化静默同步时调）。逐条处理、失败只记那一条；
     * 状态里只留真正装好的，失败的保留旧记录（下次检查还会重试），
     * 订阅里删掉且是订阅装的跟着删，手动装的同脚本不动。
     */
    suspend fun apply(stores: Stores, plan: MusicSubPlan, checked: Boolean): MusicSubResult {
        val store = MusicStore(stores)
        val st = loadState(stores)
        val oldByKey = st.installed.associateBy { it.key }
        val kept = ArrayList<MusicSubInstalled>()
        val lines = ArrayList<String>()
        var installed = 0
        var already = 0
        for (p in plan.prepared) {
            val e = p.entry
            val old = oldByKey[e.key]
            if (p.failed) {
                lines.add("${e.name}：失败（${p.error}）")
                if (old != null) kept.add(old)
                continue
            }
            try {
                if (p.existingId.isNotBlank()) {
                    // 已装同内容：只把启用状态落成订阅里写的，不重装不堆重复
                    if (e.kind == "lx") {
                        val cur = store.lxGet(p.existingId)
                        if (cur != null && cur.enabled != e.enabled) {
                            store.lxUpdate(p.existingId) {
                                it.copy(enabled = e.enabled, initState = if (e.enabled) "uninitialized" else it.initState)
                            }
                            if (!e.enabled) LxEngine.unload(p.existingId)
                        }
                    } else {
                        val cur = store.mfGet(p.existingId)
                        if (cur != null && cur.enabled != e.enabled) {
                            store.mfUpdate(p.existingId) { it.copy(enabled = e.enabled) }
                            if (!e.enabled) MfEngine.unload(p.existingId)
                        }
                    }
                    already++
                    lines.add("${e.name}：已装同内容，跳过")
                    kept.add(MusicSubInstalled(e.name, e.kind, e.url, e.enabled, p.hash, p.existingId, old?.takeIf { it.id == p.existingId }?.owned ?: false))
                } else if (e.kind == "lx") {
                    var meta = LxSource.parseHeader(p.script)
                    if (meta.name.isBlank()) meta = meta.copy(name = e.name)
                    meta = meta.copy(enabled = e.enabled)
                    val isNew = store.lxImportSync(meta, p.script)
                    val id = store.lxAll().firstOrNull { s -> store.lxScript(s.id)?.let { scriptHash(normalize("lx", it)) } == p.hash }?.id.orEmpty()
                    installed++
                    lines.add("${e.name}：已安装")
                    kept.add(MusicSubInstalled(e.name, e.kind, e.url, e.enabled, p.hash, id, isNew || (old?.owned ?: false)))
                } else if (MfEngine.subscriptionEntries(p.script) != null) {
                    // MF 条目指向订阅 JSON：走现成 importAuto 逐个装，启用状态没法逐个对位，只报结果
                    val rs = MfEngine.importAuto(store, e.url)
                    installed++
                    lines.add("${e.name}：" + rs.joinToString("；"))
                    kept.add(MusicSubInstalled(e.name, e.kind, e.url, e.enabled, p.hash, "", old?.owned ?: false))
                } else {
                    val existedBefore = store.mfAll().map { it.id }.toSet()
                    val meta = MfEngine.importPlugin(store, p.script)
                    if (meta.enabled != e.enabled) store.mfUpdate(meta.id) { it.copy(enabled = e.enabled) }
                    if (!e.enabled) MfEngine.unload(meta.id)
                    installed++
                    lines.add("${e.name}：已安装 v${meta.version}")
                    kept.add(
                        MusicSubInstalled(
                            e.name, e.kind, e.url, e.enabled, p.hash, meta.id,
                            meta.id !in existedBefore || (old?.takeIf { it.id == meta.id }?.owned ?: false),
                        )
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Throwable) {
                lines.add("${e.name}：失败（${(ex.message ?: "安装失败").take(80)}）")
                if (old != null) kept.add(old)
            }
        }
        // 空数组保护（apply 层）：哪怕 plan 里带了 removals，entries 为空也一条不删，
        // 且已装记录原样保留（不然 kept 为空会把 installed 记录一并清掉）
        if (plan.entries.isEmpty()) {
            val keptKeys = kept.map { it.key }.toSet()
            kept.addAll(st.installed.filter { it.key !in keptKeys })
        }
        var removed = 0
        for (r in if (plan.entries.isEmpty()) emptyList() else plan.removals) {
            try {
                if (r.kind == "lx") {
                    if (r.id.isNotBlank() && store.lxGet(r.id) != null) { store.lxDelete(r.id); LxEngine.unload(r.id); removed++ }
                } else {
                    if (r.id.isNotBlank() && store.mfGet(r.id) != null) { store.mfDelete(r.id); MfEngine.unload(r.id); removed++ }
                }
                lines.add("${r.name}：订阅里已删，跟着移除")
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Throwable) {
                kept.add(r)
            }
        }
        val urls = if (plan.configUrl.isBlank()) st.configUrls
            else (listOf(plan.configUrl) + st.configUrls.filter { it != plan.configUrl }).take(5)
        saveState(
            stores,
            MusicSubState(
                urls,
                if (checked) nowMs() else st.lastCheckMs,
                if (st.declinedFingerprint == plan.fingerprint) "" else st.declinedFingerprint,
                kept,
            ),
        )
        return MusicSubResult(installed, already, removed, lines)
    }
}
