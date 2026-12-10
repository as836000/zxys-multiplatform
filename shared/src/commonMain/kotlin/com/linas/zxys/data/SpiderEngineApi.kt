package com.linas.zxys.data

import kotlinx.coroutines.withTimeoutOrNull

/**
 * 爬虫引擎共享接口——py 引擎（安卓 PyEngine，Chaquopy）与 jar 引擎（安卓 JarEngine）实现同一套。
 * 来源 android data/SpiderEngineApi.kt（12.2 / 12.51 / 审查第 3、5 条），放进 commonMain：
 * 桌面/iOS 的实现是“仅安卓可用”的 stub，以后的“电视当引擎”（第四期）也实现这个接口。
 */
interface SpiderEngineApi {
    suspend fun home(source: VodSource): Result<List<Pair<String, String>>>
    /** 返回 (条目, 总页数)。 */
    suspend fun browse(source: VodSource, tid: String, pg: Int): Result<Pair<List<VodItem>, Int>>
    suspend fun search(source: VodSource, wd: String): Result<List<VodItem>>
    suspend fun detail(source: VodSource, vodId: String): Result<VodDetail>
    /** 返回 (直链, 请求头)；要嗅探时失败为 [NeedsSniffingException]。 */
    suspend fun resolvePlay(source: VodSource, flag: String, playId: String): Result<Pair<String, Map<String, String>>>

    /**
     * 逐集 resolve：直链写回各集 url，失败的集数剔除；headers 取第一个解析成功集的；
     * 第三个值 = 本线路存在需要嗅探的集数。整线路总超时 120 秒（超时返回已解析的部分）。
     * 审查第 5 条：resolvedIndices 里的下标跳过；没传时只跳过“一看就是媒体直链”的 http 地址，
     * http 地址解析失败保留原地址，非 http 的 playId 解析失败剔除。
     */
    suspend fun resolveLine(
        source: VodSource,
        line: PlayLine,
        resolvedIndices: Set<Int>? = null,
        onEpisodeResolved: ((Int, String) -> Unit)? = null
    ): Triple<PlayLine, Map<String, String>, Boolean> {
        var headers: Map<String, String> = emptyMap()
        var hasSniffing = false
        val kept = mutableListOf<Episode>()
        var nextIndex = 0
        withTimeoutOrNull(120_000) {
            for ((index, ep) in line.episodes.withIndex()) {
                nextIndex = index
                val isHttp = ep.url.startsWith("http")
                val skip = if (resolvedIndices != null) index in resolvedIndices
                else isHttp && MediaUrls.looksLikeMediaUrl(ep.url)
                if (skip) {
                    kept += ep
                    continue
                }
                val res = resolvePlay(source, line.name, ep.url)
                if (res.isSuccess) {
                    val (url, h) = res.getOrThrow()
                    if (headers.isEmpty()) headers = h
                    kept += Episode(ep.name, url)
                    if (url != ep.url) onEpisodeResolved?.invoke(index, url)
                } else {
                    if (res.exceptionOrNull() is NeedsSniffingException) hasSniffing = true
                    if (isHttp) kept += ep
                }
                nextIndex = index + 1
            }
        }
        for (i in nextIndex until line.episodes.size) {
            val ep = line.episodes[i]
            if (ep.url.startsWith("http") && kept.none { it === ep }) kept += ep
        }
        return Triple(PlayLine(line.name, kept), headers, hasSniffing)
    }
}
