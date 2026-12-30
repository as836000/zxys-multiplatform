package com.linas.zxys.data

import com.linas.zxys.platform.SpiderEngine
import com.linas.zxys.platform.createSpiderEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 按源 kind 分发的统一入口（2b 的 ViewModel 只调这里）：CMS → [VodClient]，jar/py → 平台 [SpiderEngine]。
 * 来源 VodScreens.kt 的 engineFor / VodViewModel.browse/fetchTypes/search 的分发部分 + resolveAltSourceLineEpisodes。
 */
class VodRepository(
    val stores: Stores = Stores(),
    val spider: SpiderEngine = createSpiderEngine()
) {
    /** v12：spider/jar 源走引擎，其余走 CMS；本平台跑不了的引擎源返回 null 并由 [isRunnable] 判灰。 */
    private fun engineFor(source: VodSource): SpiderEngine? = if (source.isEngineKind) spider else null

    /** 本平台能不能用这个源（桌面/iOS 的 jar/py 源 → false，界面灰显「仅安卓可用」）。 */
    fun isRunnable(source: VodSource): Boolean = !source.isEngineKind || spider.canRun(source)

    /** 浏览可用的源（启用 + api/引擎源）。来源 VodViewModel.loadApiSources。 */
    fun browsableSources(): List<VodSource> =
        stores.loadVodSources().forThisPlatform().filter { it.enabled && (it.kind == "api" || it.isEngineKind) }

    suspend fun types(src: VodSource): List<Pair<String, String>> {
        val engine = engineFor(src)
        if (engine != null) return engine.home(src).getOrElse { return emptyList() }
        return VodClient.fetchTypes(src.api, src.isXmlCms)
    }

    /** Task 8：引擎源空分类时取第一个分类的列表当推荐页。 */
    suspend fun browse(src: VodSource, type: String, page: Int, year: String = ""): Result<List<VodItem>> {
        val engine = engineFor(src)
        return if (engine != null) {
            var t = type
            if (t.isEmpty()) t = engine.home(src).getOrNull()?.firstOrNull()?.first ?: ""
            // 爬虫源没有 year 参数，本地按年份筛（年份行本就只在采集站这类 CMS 源出现）
            engine.browse(src, t, page).map { (items, _) ->
                items.filter { year.isBlank() || it.year.contains(year) }.map { it.copy(sourceId = src.id) }
            }
        } else VodClient.browse(src.api, src.name, type, page, src.id, src.isXmlCms, year)
    }

    suspend fun detail(src: VodSource, vodId: String): Result<VodDetail> {
        if (src.id == BiliDirect.SOURCE.id) return BiliDirect.detail(vodId)
        if (src.id == JuchangDirect.SOURCE.id) return JuchangDirect.detail(vodId)
        val engine = engineFor(src)
        return engine?.detail(src, vodId) ?: VodClient.detail(src.api, vodId, src.isXmlCms)
    }

    /** 单源搜索（结果带 sourceId）。 */
    suspend fun searchOne(src: VodSource, wd: String): Result<List<VodItem>> = try {
        val engine = engineFor(src)
        val r = engine?.search(src, wd) ?: VodClient.search(src.api, src.name, wd, src.id, src.isXmlCms)
        r.map { list -> list.map { it.copy(sourceId = src.id) } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * 聚合搜索（12.48 流式 + 每源 15 秒等待封顶）：每回来一个源就回调一次最新聚合结果与错误行。
     * 等待与执行分离由引擎自己保证（jar/py 引擎内部 detached async）；这里每源 withTimeoutOrNull。
     */
    suspend fun searchAll(
        wd: String,
        targets: List<VodSource>,
        includeBili: Boolean = true,
        onUpdate: (results: List<AggResult>, errors: List<String>) -> Unit
    ) = coroutineScope {
        val all = mutableListOf<VodItem>()
        val errs = mutableListOf<String>()
        val deferreds = targets.map { src -> src to async { searchOne(src, wd) } }
        // B站/剧场TV设备端直连（家里网络搜，采集站机房出口被风控/人机验证拦）：聚合搜索时并行带上，
        // 各自超时封顶、失败静默不报错行，不拖慢其他源。includeBili 是聚合直连总开关（界面聚合开关）。
        if (includeBili) {
            launch {
                val bili = try { BiliDirect.search(wd) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                if (bili.isNotEmpty()) {
                    all += bili
                    onUpdate(SearchFilter.aggregate(all.toList()), errs.toList())
                }
            }
            launch {
                val juchang = try { JuchangDirect.search(wd) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                if (juchang.isNotEmpty()) {
                    all += juchang
                    onUpdate(SearchFilter.aggregate(all.toList()), errs.toList())
                }
            }
        }
        deferreds.map { (src, d) ->
            launch {
                val res = withTimeoutOrNull(PlayerConfig.searchTimeoutMs) { d.await() }
                when {
                    res == null -> {
                        d.cancel()
                        errs += "${src.name}：搜索超时（${PlayerConfig.searchTimeoutMs / 1000} 秒）"
                    }
                    res.isSuccess -> all += res.getOrThrow()
                    else -> errs += "${src.name}：${VodClient.describeFailure(res.exceptionOrNull())}"
                }
                onUpdate(SearchFilter.aggregate(all.toList()), errs.toList())
            }
        }
    }

    /** 引擎源解析一集（CMS 源直接返回原地址）。 */
    suspend fun resolvePlay(src: VodSource, flag: String, playId: String): Result<Pair<String, Map<String, String>>> {
        val engine = engineFor(src) ?: return Result.success(playId to emptyMap())
        return engine.resolvePlay(src, flag, playId)
    }

    /**
     * Task 13 / 12.45 / 12.50：取备选源详情，把它全部线路里同一集的地址都解析出来（整段 30 秒超时）。
     * 来源 VodScreens.kt resolveAltSourceLineEpisodes。
     */
    suspend fun resolveAltSourceLineEpisodes(source: VodSource, vodId: String, epName: String, fallbackIndex: Int = -1): List<AltSourceEp> =
        withTimeoutOrNull(PlayerConfig.resolveTimeoutMs) {
            val engine = engineFor(source)
            // 统一走 detail() 分发：备选源可能是 B站/剧场TV合成直连源，直接打 CMS 接口拿不到详情
            val d = detail(source, vodId).getOrNull()
                ?: return@withTimeoutOrNull emptyList()
            val out = mutableListOf<AltSourceEp>()
            for (line in d.lines) {
                val ep = SearchFilter.findSameEpisode(line.episodes, epName, fallbackIndex) ?: continue
                if (engine != null) {
                    val r = engine.resolvePlay(source, line.name, ep.url)
                    val resolved = r.getOrNull()
                    if (resolved != null) {
                        out.add(AltSourceEp(line.name, Episode(ep.name, resolved.first)))
                    } else {
                        // 备选源这集是平台线（parse=1）：过静态解析队列，拿到直链才算可用候选
                        val e = r.exceptionOrNull()
                        if (e is NeedsSniffingException && e.pageUrl.isNotBlank()) {
                            val u = ParseResolver.resolvePage(stores, line.name, e.pageUrl)
                            if (MediaUrls.isPlayableMediaUrl(u)) out.add(AltSourceEp(line.name, Episode(ep.name, u)))
                        }
                    }
                } else if (ep.url.startsWith("http") && !MediaUrls.isPlayableMediaUrl(ep.url)) {
                    // CMS 平台线同理：解析出直链才进候选，解析不到不塞页面链接给播放器
                    val u = ParseResolver.resolvePage(stores, line.name, ep.url)
                    if (MediaUrls.isPlayableMediaUrl(u)) out.add(AltSourceEp(line.name, Episode(ep.name, u)))
                } else out.add(AltSourceEp(line.name, ep))
            }
            out
        } ?: emptyList()
}
