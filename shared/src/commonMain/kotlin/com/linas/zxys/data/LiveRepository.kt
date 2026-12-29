package com.linas.zxys.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * 直播：拉全部订阅 → 解码（UTF-8/GBK）→ 解析 → 去重。来源 LiveScreen.kt reload()（界面里的数据部分）。
 */
class LiveRepository(val stores: Stores = Stores()) {
    companion object {
        /** 0.2.1：单个直播订阅最多 16MB（以前 64MB × 并发全量进内存，模拟器上可能 OOM 闪退）。 */
        const val LIVE_SUB_MAX_BYTES = 16 * 1024 * 1024
    }

    data class LoadResult(
        val channels: List<LiveChannel>,
        /** (订阅名, 原因)：拉不到的给真实原因，拉到但 0 个台的写“已拉到但没有台”。 */
        val failed: List<Pair<String, String>>,
        /** 全空时给界面的提示（非空时为 ""）。 */
        val error: String
    )

    suspend fun loadAll(onPartial: ((List<LiveChannel>) -> Unit)? = null): LoadResult = coroutineScope {
        val subs = stores.loadLiveSubs()
        val custom = stores.loadLiveCustom()
        // 2026-12-29：谁先拉到先显示，不等最慢/死掉的那条（以前 await 全部，iOS 一条死订阅转 120 秒）
        val done = kotlinx.coroutines.channels.Channel<Pair<LiveSubscription, Result<ByteArray>>>(subs.size.coerceAtLeast(1))
        subs.forEach { sub -> async {
            val r = kotlinx.coroutines.withTimeoutOrNull(PlatformProfile.liveFetchTimeoutMs + 5_000) { Http.fetchBytesResult(sub.url, sub.ua, maxBytes = LIVE_SUB_MAX_BYTES, timeoutMs = PlatformProfile.liveFetchTimeoutMs) } ?: Result.failure(FetchException(FetchError.Network, "连接超时"))
            done.send(sub to r)
        } }
        val results = mutableListOf<Pair<LiveSubscription, Result<ByteArray>>>()
        val partial = mutableListOf<LiveChannel>().apply { addAll(custom) }
        repeat(subs.size) {
            val (sub, r) = done.receive(); results.add(sub to r)
            if (onPartial != null) {
                r.getOrNull()?.let { bytes ->
                    val parsed = withContext(Dispatchers.Default) { PlaylistParser.parse(decodeText(bytes), sub.name) }
                    if (parsed.isNotEmpty()) { partial += parsed; onPartial(PlaylistParser.dedupe(partial)) }
                }
            }
        }
        val failed = mutableListOf<Pair<String, String>>()
        val emptyFetched = mutableListOf<String>()
        val all = mutableListOf<LiveChannel>()
        all += custom
        var tvgUrl = ""
        val distinct = withContext(Dispatchers.Default) {
            for ((sub, result) in results) {
                val text = result.getOrNull()?.let { decodeText(it) }
                if (text != null) {
                    if (tvgUrl.isEmpty()) ImportSniff.tvgUrlOf(text).takeIf { it.startsWith("http", true) }?.let { tvgUrl = it }
                    val parsed = PlaylistParser.parse(text, sub.name)
                    if (parsed.isEmpty()) emptyFetched.add(sub.name)
                    all += parsed
                } else failed.add(sub.name to VodClient.describeFailure(result.exceptionOrNull()))
            }
            PlaylistParser.dedupe(all)
        }
        EpgStore.playlistTvgUrl = tvgUrl
        val error = if (distinct.isEmpty()) when {
            subs.isEmpty() -> "还没有直播台，去设置里加订阅或自加台"
            failed.isEmpty() -> "已拉到但没有台"
            else -> "订阅都拉不到，检查网络/订阅地址"
        } else ""
        LoadResult(distinct, failed + emptyFetched.map { it to "已拉到但没有台" }, error)
    }

    /** 直播页的源名列表：订阅名 + 有自加台时的“自加”。来源 LiveScreen.kt sourceNames()。 */
    fun sourceNames(channels: List<LiveChannel>): List<String> =
        stores.loadLiveSubs().map { it.name } + if (channels.any { it.source == "自加" }) listOf("自加") else emptyList()

    /** 12.30：进页先认 last_live.json；没记过/源被删了就落第一个源。 */
    fun initialSource(channels: List<LiveChannel>): String {
        val names = sourceNames(channels)
        val saved = stores.loadLastLiveSub()
        return when {
            saved.isNotBlank() && names.contains(saved) -> saved
            names.isNotEmpty() -> names.first()
            else -> ""
        }
    }
}
