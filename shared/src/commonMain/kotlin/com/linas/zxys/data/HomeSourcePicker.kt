package com.linas.zxys.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 0.4.20：导入后自动把「第一个真能出海报的源」定为点播首页源（用户手动选过首页源就不动）。
 * 按源列表顺序探：拉首页（和首页「热门」同一个 repo.browse(src, "", 1)），取前几条有 pic 的，真去下一张图（像图才算）；
 * 一批并行 [batch] 个、按顺序取第一个成功的，最多探 [maxSources] 个，免得老盒子一口气起一堆爬虫。
 */
object HomeSourcePicker {
    const val maxSources = 10
    const val batch = 3
    const val perSourceTimeoutMs = 15_000L
    const val imageTimeoutMs = 8_000L

    /** 在 [sources]（已按顺序、已滤掉本端跑不了的）里找第一个 probe 为真的；都不行回 null。 */
    suspend fun pick(sources: List<VodSource>, probe: suspend (VodSource) -> Boolean): VodSource? = coroutineScope {
        val list = sources.take(maxSources)
        for (chunk in list.chunked(batch)) {
            val oks = chunk.map { s ->
                async {
                    try { withTimeoutOrNull(perSourceTimeoutMs) { probe(s) } ?: false } catch (e: CancellationException) { throw e } catch (_: Throwable) { false }
                }
            }.awaitAll()
            val i = oks.indexOfFirst { it }
            if (i >= 0) return@coroutineScope chunk[i]
        }
        null
    }

    /** 首页列表里要试的海报（有 pic 的前 [max] 条）。 */
    fun posterPics(items: List<VodItem>, max: Int = 3): List<String> =
        items.map { it.pic.trim() }.filter { it.isNotBlank() && PosterUrl.candidates(it).isNotEmpty() }.distinct().take(max)

    /** 一个 pic 字段的候选里有一条能下回一张图就算能用（和 ZxImage 同一条兜底链、同样的请求头）。 */
    suspend fun imageWorks(pic: String, fetch: suspend (PosterUrl.Candidate) -> Http.RawResponse? = ::fetchImage): Boolean {
        for (c in PosterUrl.candidates(pic).take(4)) {
            val r = try { fetch(c) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null } ?: continue
            if (r.code in 200..299 && PosterUrl.looksLikeImage(r.bytes, r.contentType)) return true
        }
        return false
    }

    private suspend fun fetchImage(c: PosterUrl.Candidate): Http.RawResponse? =
        withTimeoutOrNull(imageTimeoutMs) { Http.rawGet(c.url, imageTimeoutMs, 8 * 1024 * 1024, c.headers) }

    /** 一个源：首页有带海报的条目，且其中至少一张真能下回来。 */
    suspend fun sourceHasPosters(items: List<VodItem>, works: suspend (String) -> Boolean = { imageWorks(it) }): Boolean {
        for (p in posterPics(items)) if (works(p)) return true
        return false
    }
}
