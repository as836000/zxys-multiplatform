package com.linas.zxys.ui.detail

import com.linas.zxys.data.forThisPlatform

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.ArrowBackIosNew
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.AltSource
import com.linas.zxys.data.Episode
import com.linas.zxys.data.FetchError
import com.linas.zxys.data.FetchException
import com.linas.zxys.data.MediaPrefetch
import com.linas.zxys.data.MediaUrls
import com.linas.zxys.data.NeedsSniffingException
import com.linas.zxys.data.PlayLine
import com.linas.zxys.data.PrefetchRequest
import com.linas.zxys.data.SearchFilter
import com.linas.zxys.data.VodClient
import com.linas.zxys.data.VodDetail
import com.linas.zxys.data.VodSource
import com.linas.zxys.data.WatchProgress
import com.linas.zxys.data.stripSourceDomainPrefix
import com.linas.zxys.data.ParseResolver
import com.linas.zxys.data.PlatformDirect
import com.linas.zxys.data.PlayerConfig
import com.linas.zxys.data.SniffBlackBox
import com.linas.zxys.data.SniffMatch
import com.linas.zxys.platform.WebSniff
import com.linas.zxys.ui.cast.SheetFrame
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.kit.*
import com.linas.zxys.ui.player.VodArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 详情：全幅剧照 + 左侧渐暗；海报、片名、元信息、简介；主按钮「继续 第 N 集 · 进度」；
 * 线路 chips（同源切换）；选集格子（进度下划线、「新」角标、倒序）；换源（聚合搜索里的同片其他源，找同一集续看）。
 * 逻辑来源旧版 VodScreens.DetailScreen（点集只解析被点那集、解析页先嗅探、Empty/Parse 自动跳聚合搜索）。
 */
@Composable
fun DetailScreen(route: Route.Detail) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val scope = rememberCoroutineScope()
    val src = route.src
    val item = route.item

    var detail by remember { mutableStateOf<VodDetail?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var resolving by remember { mutableStateOf(false) }
    var lineIdx by remember { mutableIntStateOf(0) }
    var reversed by remember { mutableStateOf(false) }
    var descExpanded by remember { mutableStateOf(false) }
    var reloadTick by remember { mutableIntStateOf(0) }
    // 审查第 15 条：进度按（源 api, vodId, 集名）认；老记录没有 sourceApi 的按 vodId 兜底
    val progress = remember {
        try { app.stores.loadProgress() } catch (_: Throwable) { emptyList() }
            .filter { (it.sourceApi == src.api || it.sourceApi.isEmpty()) && it.vodId == item.id }
    }
    val lastProg: WatchProgress? = remember { progress.maxByOrNull { it.updatedAt } }
    // 换源进来时要接着看的集（找同集）；否则最近一次断点
    val wantEp = route.focusEp.ifBlank { lastProg?.epName.orEmpty() }
    val wantPos = if (route.focusEp.isNotBlank()) route.focusPos else lastProg?.positionMs ?: 0L
    fun posOf(ep: String): Long = progress.firstOrNull { it.epName == ep }?.positionMs ?: if (ep == route.focusEp) route.focusPos else 0L
    fun fracOf(ep: String): Float = progress.firstOrNull { it.epName == ep }?.let { if (it.durationMs > 0) it.positionMs.toFloat() / it.durationMs else 0f } ?: 0f

    LaunchedEffect(reloadTick) {
        loading = true
        if (reloadTick > 0) error = ""
        val r = try { app.repo.detail(src, item.id) } catch (e: CancellationException) { throw e } catch (e: Throwable) { Result.failure(e) }
        r.onSuccess { d ->
            detail = d
            loading = false
            app.rememberPic(src.api, d.id.ifBlank { item.id }, d.pic.ifBlank { item.pic })
            // 有断点就落到断点那条线路
            if (wantEp.isNotBlank()) d.lines.indexOfFirst { l -> l.episodes.any { it.name == wantEp } }.takeIf { it >= 0 }?.let { lineIdx = it }
        }.onFailure { e ->
            loading = false
            error = VodClient.describeFailure(e)
            // 源里没有这部（Empty/Parse）且没有别的源可挑：跳聚合搜索（审查第 35 条：弹掉详情防死循环）
            val err = (e as? FetchException)?.error
            if (route.fromPoster && item.name.isNotBlank()) {
                // 0.4.32：海报一次点进来的，这个源打不开这部（不管什么错）→ 换成以前的聚合搜索页（12.49 兜底）
                app.toast("「${stripSourceDomainPrefix(src.name)}」打不开这部，已按片名搜全部源")
                app.replaceTop(Route.Search(prefill = item.name, origin = item))
            } else if ((err == FetchError.Empty || err == FetchError.Parse) && item.name.isNotBlank() && route.alts.isEmpty()) {
                app.replaceTop(Route.Search(prefill = item.name))
            }
        }
    }

    // 0.4.32：海报一次点进来的没经过聚合搜索结果页——后台照样按片名聚合搜（同搜索页的目标源、聚合开关），
    // 搜到同名片就填「换源」和播放兜底（以前这些来自结果页的 agg.items）。离开详情页自动取消。
    var alts by remember { mutableStateOf(route.alts) }
    LaunchedEffect(Unit) {
        if (!route.fromPoster || route.alts.isNotEmpty() || item.name.isBlank()) return@LaunchedEffect
        val sources = app.stores.loadVodSources().forThisPlatform().filter { it.enabled }
        val aggOn = app.stores.loadAggSearch()
        val targets0 = SearchFilter.searchTargets(sources, aggOn, src.id).filter { app.repo.isRunnable(it) }
        val targets = if (targets0.none { it.id == src.id }) targets0 + src else targets0
        if (targets.size < 2 && !aggOn) return@LaunchedEffect
        try {
            app.repo.searchAll(item.name, targets, includeBili = aggOn) { r, _ ->
                val found = SearchFilter.altsFor(r, item.copy(sourceId = item.sourceId.ifBlank { src.id }, sourceName = item.sourceName.ifBlank { src.name }))
                if (found.size > alts.size) alts = found
            }
        } catch (e: CancellationException) { throw e } catch (_: Throwable) { }
    }

    // Task 13：同片别的源（聚合搜索结果里来，跳过当前源；fix10 按源 id 认）
    val altSources: List<AltSource> = remember(alts) {
        val all = app.stores.loadVodSources()
        alts.mapNotNull { it2 ->
            val s = SearchFilter.findSourceFor(it2, all) ?: return@mapNotNull null
            if (s.id == src.id) null else AltSource(s.id, it2.id, it2.name)
        }.distinctBy { it.sourceApi }
    }

    /** 起播：把被点那集换成解析/嗅探到的地址，进播放页（详情弹掉）。 */
    fun launchPlayer(d: VodDetail, line: PlayLine, ep: Episode, url: String, headers: Map<String, String>, pos: Long) {
        val epIdx = line.episodes.indexOf(ep).coerceAtLeast(0)
        val eps = line.episodes.mapIndexed { i, e -> if (i == epIdx) Episode(e.name, url) else e }
        app.replaceTop(
            Route.Player(
                VodArgs(
                    title = d.name.ifBlank { item.name }, pic = d.pic.ifBlank { item.pic }, src = src, vodId = d.id.ifBlank { item.id },
                    lines = d.lines, lineIndex = d.lines.indexOf(line).coerceAtLeast(0), episodes = eps, index = epIdx,
                    resumeMs = pos, headers = headers, altSources = altSources,
                )
            )
        )
    }

    // 0.4.16（fix16 Task 20 / 12.46）：要网页嗅探的集——安卓开不挂界面的 WebView 嗅直链（WebSniff.host），嗅到回填起播
    var sniffTarget by remember { mutableStateOf<SniffTarget?>(null) }
    fun startSniff(d: VodDetail, line: PlayLine, ep: Episode, pos: Long, pageUrl: String) {
        // 12.40 黑匣子：新一次嗅探先清档，再记第一步
        SniffBlackBox.clear()
        SniffBlackBox.log("转嗅探 " + SniffMatch.desensitizeUrl(pageUrl))
        // 0.4.17：type 0 解析线路排前面逐条嗅探，原页面垫最后（旧版 12.52 同款队列）
        val queue = ParseResolver.sniffQueue(app.stores, line.name, pageUrl)
        SniffBlackBox.log("嗅探队列 ${queue.size} 条：" + queue.joinToString("、") { it.first })
        sniffTarget = SniffTarget(d, line, ep, pos, pageUrl, queue)
    }

    /** 嗅探结算（fix16 WebSniffScreen.finish + DetailScreen LaunchedEffect(sniffResult)）：null=取消（留在详情页），""=超时/失败，否则直链。 */
    fun onSniffFinished(t: SniffTarget, result: String?) {
        if (sniffTarget !== t) return
        sniffTarget = null
        SniffBlackBox.log("finish result=" + when {
            result == null -> "取消"
            result.isBlank() -> "空（超时）"
            else -> "有地址"
        })
        if (result == null) return
        SniffBlackBox.log("详情页收到嗅探结果 " + if (result.isBlank()) "空" else "有地址")
        if (result.isBlank()) {
            // 12.45：嗅探空手而回不自带兜底链——起播地址是未解析的原地址，播不了由播放页走同一条兜底链（同片其他线路 → 备选源）
            SniffBlackBox.log("嗅探空结果，交给播放器走同一条兜底链")
            launchPlayer(t.detail, t.line, t.ep, t.ep.url, emptyMap(), t.pos)
            return
        }
        SniffBlackBox.log("交给播放器 " + SniffMatch.desensitizeUrl(result))
        launchPlayer(t.detail, t.line, t.ep, result, emptyMap(), t.pos)
    }

    // 起播优化：焦点预解析——遥控停在集数上就后台 resolvePlay，点下去地址已备好。
    // 只对引擎源（CMS 直链不用解析）；停留 400ms 才打爬虫，快速划过不打；换集作废旧的。
    var preKey by remember { mutableStateOf("") }
    var preDeferred by remember { mutableStateOf<Deferred<Result<Pair<String, Map<String, String>>>>?>(null) }
    var preJob by remember { mutableStateOf<Job?>(null) }
    fun preResolve(line: PlayLine, ep: Episode) {
        if (!src.isEngineKind) return
        val key = line.name + "|" + ep.url
        if (key == preKey) return
        preJob?.cancel()
        preKey = key
        preDeferred = null
        preJob = scope.launch {
            delay(400)
            if (preKey != key) return@launch
            preDeferred = scope.async {
                try { app.repo.resolvePlay(src, line.name, ep.url) }
                catch (e: CancellationException) { throw e }
                catch (e: Throwable) { Result.failure(e) }
            }
        }
    }

    /** 点集只解析被点那一集，其余集播放页后台接着解析。12.50：进播放页时把详情弹掉（返回直接回结果列表）。 */
    fun play(d: VodDetail, line: PlayLine, ep: Episode, pos: Long) {
        if (resolving) return
        scope.launch {
            resolving = true
            try {
                var url = ep.url
                var headers: Map<String, String> = emptyMap()
                val webSniff = WebSniff.host != null
                if (src.isEngineKind) {
                    // 焦点预解析命中就等它（多半已解析完），没命中照常现解析
                    val key = line.name + "|" + ep.url
                    val pre = if (key == preKey) preDeferred else null
                    val r = pre?.await() ?: app.repo.resolvePlay(src, line.name, ep.url)
                    r.onSuccess { (u, h) -> url = u; headers = h }
                        .onFailure { e ->
                            if (e is NeedsSniffingException && e.pageUrl.isNotBlank()) {
                                // Task 20：parse=1 的线路——安卓开 WebView 嗅探直链，嗅到了回填起播（fix16）；
                                // 其他平台走静态解析队列（type 0 解析线路逐条试），抓不到也进播放器走同一条兜底链（12.45）
                                if (webSniff) {
                                    // 平台线直取优先，命中直接起播；未命中先静态解析（789，不开 WebView），
                                    // 还不行才进 WebView 嗅探队列（只嗅解析页，不加载平台原页面防闪退）
                                    PlatformDirect.resolve(e.pageUrl)?.let { direct ->
                                        launchPlayer(d, line, ep, direct, PlatformDirect.headersFor(e.pageUrl), pos)
                                        return@launch
                                    }
                                    val statik = ParseResolver.resolvePage(app.stores, line.name, e.pageUrl, skipDirect = true)
                                    if (MediaUrls.isPlayableMediaUrl(statik)) {
                                        launchPlayer(d, line, ep, statik, PlatformDirect.headersFor(e.pageUrl), pos)
                                        return@launch
                                    }
                                    startSniff(d, line, ep, pos, e.pageUrl)
                                    return@launch
                                }
                                url = ParseResolver.resolvePage(app.stores, line.name, e.pageUrl)
                                headers = PlatformDirect.headersFor(e.pageUrl).ifEmpty { PlatformDirect.headersFor(url) }
                            } else {
                                app.toast(if (e is NeedsSniffingException) "该线路需要嗅探解析，暂不支持直连播放" else "这集解析失败，换一集试试")
                                return@launch
                            }
                        }
                } else if (url.startsWith("http") && !MediaUrls.isPlayableMediaUrl(url)) {
                    // 12.46：CMS 解析页/平台线先解析再播（安卓 WebView 嗅探队列；其他平台静态解析队列）；空结果照样进播放器，播不了走兜底链
                    if (webSniff) {
                        PlatformDirect.resolve(ep.url)?.let { direct ->
                            launchPlayer(d, line, ep, direct, PlatformDirect.headersFor(ep.url), pos)
                            return@launch
                        }
                        val statik = ParseResolver.resolvePage(app.stores, line.name, ep.url, skipDirect = true)
                        if (MediaUrls.isPlayableMediaUrl(statik)) {
                            launchPlayer(d, line, ep, statik, PlatformDirect.headersFor(ep.url), pos)
                            return@launch
                        }
                        startSniff(d, line, ep, pos, ep.url)
                        return@launch
                    }
                    url = ParseResolver.resolvePage(app.stores, line.name, url)
                    headers = PlatformDirect.headersFor(ep.url).ifEmpty { PlatformDirect.headersFor(url) }
                }
                launchPlayer(d, line, ep, url, headers, pos)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                app.toast("起播失败：" + VodClient.describeFailure(e))
            } finally {
                resolving = false
            }
        }
    }

    // 「继续观看」进来：加载完自动按断点续播
    var autoPlayed by remember { mutableStateOf(false) }
    LaunchedEffect(detail) {
        val d = detail ?: return@LaunchedEffect
        if (!route.autoPlay || autoPlayed) return@LaunchedEffect
        autoPlayed = true
        val line = d.lines.firstOrNull { l -> l.episodes.any { it.name == wantEp } } ?: d.lines.firstOrNull() ?: return@LaunchedEffect
        val ep = SearchFilter.findSameEpisode(line.episodes, wantEp, -1) ?: line.episodes.firstOrNull() ?: return@LaunchedEffect
        play(d, line, ep, if (ep.name == wantEp) wantPos else 0L)
    }

    // 0.4.27 起播优化：详情刚加载完就预热最可能先播的那一集（断点集，没有就第一条线路第一集）——
    // 引擎源复用上面的焦点预解析（preResolve，同一份 Deferred 不重打爬虫），解析到直链后顺手交给平台预取
    // （去广告预处理 + 开头分片进缓存）；CMS 直链集本身就是媒体地址时直接预取原地址。用户点集走原路不受影响，
    // 离开详情页 scope 取消即止，不留后台尾巴。自动续播进来（autoPlay）它自己就会解析起播，这里跳过避免重复。
    LaunchedEffect(detail) {
        val d = detail ?: return@LaunchedEffect
        if (route.autoPlay) return@LaunchedEffect
        val line = d.lines.firstOrNull { l -> l.episodes.any { it.name == wantEp } } ?: d.lines.firstOrNull() ?: return@LaunchedEffect
        val ep = (if (wantEp.isNotBlank()) SearchFilter.findSameEpisode(line.episodes, wantEp, -1) else null)
            ?: line.episodes.firstOrNull() ?: return@LaunchedEffect
        if (src.isEngineKind) {
            preResolve(line, ep)
            val key = line.name + "|" + ep.url
            scope.launch {
                delay(500)
                if (preKey != key) return@launch
                val def = preDeferred ?: return@launch
                val r = try { def.await() } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
                if (preKey != key) return@launch
                val (u, h) = r?.getOrNull() ?: return@launch
                val ua = h.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: ""
                val ref = h.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: ""
                MediaPrefetch.prefetch(PrefetchRequest(url = u, headers = h, ua = ua, referer = ref, adFilter = app.adFilterOn))
            }
        } else if (ep.url.startsWith("http", true) && MediaUrls.isPlayableMediaUrl(ep.url)) {
            MediaPrefetch.prefetch(PrefetchRequest(url = ep.url, adFilter = app.adFilterOn))
        }
    }

    val primaryFocus = remember { FocusRequester() }
    Box(Modifier.fillMaxSize().background(c.page)) {
        val pic = detail?.pic?.ifBlank { null } ?: item.pic
        // Lin 2026-12-18：海报半透明全屏背景（App 根部铺），这里只留渐暗罩
        LaunchedEffect(pic, item.backdrop) {
            app.updatePosterBg(item.backdrop.ifBlank { com.linas.zxys.data.PosterUrl.hdChain(pic) })
        }
        if (tv) {
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to c.veil, 0.34f to c.veil, 0.62f to c.veil.copy(alpha = c.veil.alpha * 0.55f), 1f to Color.Transparent)))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color.Transparent, 0.55f to Color.Transparent, 1f to c.veil.copy(alpha = c.veil.alpha * 0.92f))))
        } else {
            Box(Modifier.fillMaxWidth().fillMaxHeight(0.42f).background(Brush.verticalGradient(0f to c.veil.copy(alpha = c.veil.alpha * 0.3f), 0.6f to c.veil.copy(alpha = c.veil.alpha * 0.6f), 1f to c.veil)))
        }

        val scroll = rememberScrollState()
        Column(
            Modifier.fillMaxSize().gentleWheel(scroll).verticalScroll(scroll, flingBehavior = rememberZxFling())
                .then(if (!tv) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier)
                .padding(horizontal = if (tv) 96.dp else 20.dp)
                .padding(top = if (tv) 44.dp else 8.dp, bottom = if (tv) 60.dp else 40.dp)
        ) {
            // 返回
            // 0.2.8：返回键做成玻璃胶囊，手机上至少 44dp 高（以前只有一行字那么高，常点不中）
            Row(
                Modifier.zxFocusable(RoundedCornerShape(50), { app.pop() }, 1.06f, glow = false)
                    .liquidGlass(RoundedCornerShape(50), GlassLevel.Clear)
                    .heightIn(min = 44.dp).padding(vertical = 8.dp, horizontal = if (tv) 22.dp else 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.ArrowBackIosNew, null, tint = c.text2, modifier = Modifier.size(if (tv) 20.dp else 18.dp))
                Text("返回", color = c.text2, fontSize = if (tv) 20.sp else 15.sp, modifier = Modifier.padding(start = 10.dp))
            }
            Spacer(Modifier.height(if (tv) 36.dp else if (pic.isNotBlank()) 120.dp else 12.dp))

            val d = detail
            // ---- 头部：海报 + 信息 ----
            Row {
                if (tv) {
                    Box(Modifier.width(300.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(14.dp)).background(Color(0xFF1A1C22))) {
                        ZxImage(pic, Modifier.fillMaxSize(), placeholderText = item.name)
                    }
                    Spacer(Modifier.width(56.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        d?.name?.ifBlank { null } ?: item.name, color = c.text, fontSize = if (tv) 68.sp else 32.sp, fontWeight = FontWeight.Black,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = if (tv) 80.sp else 40.sp
                    )
                    Spacer(Modifier.height(if (tv) 14.dp else 8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (tv) 16.dp else 8.dp)) {
                        val eps = d?.lines?.getOrNull(lineIdx)?.episodes?.size ?: 0
                        val meta = listOf(d?.year ?: item.year, d?.area.orEmpty(), item.typeName, if (eps > 1) "全 $eps 集" else "").filter { it.isNotBlank() }
                        meta.forEach { Text(it, color = c.text2, fontSize = if (tv) 20.sp else 13.sp, maxLines = 1) }
                        // 备注只在头部出现这一处（选集标题不再重复带），日期收短展示
                        if (item.remarks.isNotBlank()) Text(
                            prettyBadge(item.remarks), color = c.text2, fontSize = if (tv) 14.sp else 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.border(1.dp, c.line, RoundedCornerShape(50)).background(c.surface, RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 3.dp)
                        )
                    }
                    Text(
                        "来源 " + stripSourceDomainPrefix(src.name), color = c.accent, fontSize = if (tv) 16.sp else 13.sp,
                        modifier = Modifier.padding(top = if (tv) 10.dp else 6.dp)
                    )
                    if (!d?.content.isNullOrBlank()) {
                        Text(
                            d!!.content, color = c.text2, fontSize = if (tv) 20.sp else 14.sp, lineHeight = if (tv) 34.sp else 22.sp,
                            maxLines = if (descExpanded) Int.MAX_VALUE else if (tv) 2 else 4,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = if (tv) 18.dp else 12.dp).widthIn(max = 820.dp)
                        )
                        if (d!!.content.length > 90) Text(
                            if (descExpanded) "收起简介" else "展开简介", color = c.accent,
                            fontSize = if (tv) 16.sp else 13.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.zxFocusable(RoundedCornerShape(50), { descExpanded = !descExpanded }, 1.04f, glow = false)
                                .heightIn(min = 44.dp).wrapContentHeight().padding(horizontal = 10.dp)
                        )
                    }
                    val crew = listOfNotNull(d?.director?.ifBlank { null }?.let { "导演 $it" }, d?.actor?.ifBlank { null }?.let { "主演 $it" }).joinToString("  ·  ")
                    if (crew.isNotBlank()) Text(crew, color = c.text3, fontSize = if (tv) 16.sp else 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 12.dp).widthIn(max = 820.dp))
                    Spacer(Modifier.height(if (tv) 32.dp else 18.dp))
                    // ---- 主按钮 ----
                    // 0.2.8：手机一行放不下三个按钮（「继续 第12集 · 01:23:45」很长）→ 主按钮占满剩余宽度、去掉还没上线的「投到电视」
                    Row(Modifier.then(if (tv) Modifier else Modifier.fillMaxWidth()), horizontalArrangement = Arrangement.spacedBy(if (tv) 18.dp else 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        val line = d?.lines?.getOrNull(lineIdx)
                        val resumeEp = line?.let { SearchFilter.findSameEpisode(it.episodes, wantEp, -1) }?.takeIf { wantEp.isNotBlank() }
                        val noLine = d != null && (line == null || line.episodes.isEmpty())
                        val label = when {
                            d == null -> if (loading) "正在加载…" else "加载失败 · 点此重试"
                            resolving -> "正在解析…"
                            noLine -> "暂无线路 · 点此重试"
                            resumeEp != null && wantPos > 0 -> "继续 ${resumeEp.name} · ${formatTime(posOf(resumeEp.name).takeIf { it > 0 } ?: wantPos)}"
                            line?.episodes?.isNotEmpty() == true -> "播放 " + line.episodes.first().name
                            else -> "暂无可播放的集"
                        }
                        // 解析中/加载中主按钮压暗表忙（点了也不重复触发，play 里有 resolving 闸）
                        ZxButton(
                            label, Icons.Filled.PlayArrow, primary = true, focusRequester = primaryFocus,
                            modifier = (if (tv) Modifier else Modifier.weight(1f)).then(if (resolving || loading) Modifier.alpha(0.55f) else Modifier),
                            onClick = {
                                if (loading || resolving) return@ZxButton
                                val dd = d
                                if (dd == null || noLine) { reloadTick++; return@ZxButton }
                                val l = dd.lines.getOrNull(lineIdx) ?: return@ZxButton
                                val ep = resumeEp ?: l.episodes.firstOrNull() ?: return@ZxButton
                                play(dd, l, ep, if (resumeEp != null) posOf(ep.name).takeIf { it > 0 } ?: wantPos else 0L)
                            }
                        )
                        // 4期：ZXYS Cast（手机上是图标按钮，省位置）
                        val castReq = {
                            val dd = d
                            val l = dd?.lines?.getOrNull(lineIdx)
                            if (dd == null || l == null || l.episodes.isEmpty()) app.toast("还没加载出可播放的集")
                            else {
                                val ep = resumeEp ?: l.episodes.first()
                                val pos = if (resumeEp != null) posOf(ep.name).takeIf { it > 0 } ?: wantPos else 0L
                                app.openCast(com.linas.zxys.ui.cast.CastRequest(build = { _ ->
                                    com.linas.zxys.cast.CastMedia(
                                        title = dd.name.ifBlank { item.name }, pic = dd.pic.ifBlank { item.pic },
                                        source = com.linas.zxys.cast.CastSource.of(src), vodId = dd.id.ifBlank { item.id },
                                        lines = dd.lines.map { com.linas.zxys.cast.CastLine(it.name, it.episodes.map { e -> com.linas.zxys.cast.CastEp(e.name, e.url) }) },
                                        lineIndex = lineIdx, episodes = l.episodes.map { com.linas.zxys.cast.CastEp(it.name, it.url) },
                                        index = l.episodes.indexOf(ep).coerceAtLeast(0), positionMs = pos, adFilter = app.adFilterOn,
                                    )
                                }))
                            }
                        }
                        // 电视本身就是大屏，不显示「投到电视」；手机保留投屏图标
                        if (!tv) IconCircle(Icons.Outlined.Cast, castReq)
                    }
                }
            }
            // 0.2.8：只有 TV/大屏版式才自动落焦点（手机上自动聚焦会让主按钮一直是放大+白边的「焦点态」）
            // 进页即落播放键（加载中/失败也有落点；以前等 detail 到达才请求，慢加载还会抢用户已移走的焦点）
            LaunchedEffect(Unit) { if (tv) { delay(150); runCatching { primaryFocus.requestFocus() } } }

            when {
                // 加载提示只留主按钮一处，下面不再叠一个转圈
                loading -> Spacer(Modifier.height(if (tv) 40.dp else 24.dp))
                d == null -> Column(Modifier.fillMaxWidth().padding(top = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    EmptyHint(error.ifBlank { "详情加载失败" })
                    ZxButton("重试", onClick = { reloadTick++ })
                }
                else -> {
                    // ---- 线路 ----
                    if (d.lines.isEmpty()) {
                        Spacer(Modifier.height(if (tv) 48.dp else 24.dp))
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            EmptyHint("这个源暂时没有可播放的线路", detail = "可以换源，或稍后重试")
                            ZxButton("重试", primary = false, onClick = { reloadTick++ })
                        }
                    } else {
                        Spacer(Modifier.height(if (tv) 64.dp else 28.dp))
                        // 来源只在头部标一次，线路胶囊只写线路名（去域名前缀），不再每颗重复源名
                        SectionTitle("线路", "播不了自动换线，再换下一个源（每次10秒）")
                        Spacer(Modifier.height(if (tv) 20.dp else 12.dp))
                        val lineKeys = remember(d.lines) { FocusKeys.dedup(d.lines.map { it.name }) }
                        ZxLazyRow(horizontalArrangement = Arrangement.spacedBy(if (tv) 16.dp else 8.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                            items(d.lines.size, key = { lineKeys[it] }) { i ->
                                val l = d.lines[i]
                                ZxChip(stripSourceDomainPrefix(l.name).ifBlank { "线路${i + 1}" }, i == lineIdx, { lineIdx = i }, tail = "${l.episodes.size}集", check = true)
                            }
                        }
                    }
                    // ---- 换源（聚合搜索里同片其他源，找同一集续看） ----
                    if (alts.size > 1) {
                        Spacer(Modifier.height(if (tv) 28.dp else 16.dp))
                        SectionTitle("换源", "同一部片在其他源，换过去接着看这一集")
                        Spacer(Modifier.height(if (tv) 16.dp else 10.dp))
                        val all = remember { app.stores.loadVodSources() }
                        // 0.4.4：非安卓端跑不了的源不列（不再显示「仅安卓可用」灰条）；key 过 dedup，同源同片重复不撞 key 崩
                        val shownAlts = remember(alts, all) {
                            if (com.linas.zxys.data.PlatformProfile.showsEngineSources) alts
                            else alts.filter { a -> SearchFilter.findSourceFor(a, all)?.let { app.repo.isRunnable(it) } ?: true }
                        }
                        val altKeys = remember(shownAlts) { FocusKeys.dedup(shownAlts.map { it.sourceId + ":" + it.id + ":" + it.sourceName }) }
                        ZxLazyRow(horizontalArrangement = Arrangement.spacedBy(if (tv) 16.dp else 8.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                            items(shownAlts.size, key = { altKeys[it] }) { i ->
                                val alt = shownAlts[i]
                                val s: VodSource? = SearchFilter.findSourceFor(alt, all)
                                val cur = s?.id == src.id && alt.id == item.id
                                val ok = s != null && app.repo.isRunnable(s)
                                ZxChip(stripSourceDomainPrefix(alt.sourceName.ifBlank { s?.name ?: "?" }), cur, {
                                    if (!cur && s != null) {
                                        if (!ok) app.toast("${s.name}：${app.repo.spider.unavailableReason}")
                                        else {
                                            val curLine = d.lines.getOrNull(lineIdx)
                                            val ep = wantEp.ifBlank { curLine?.episodes?.firstOrNull()?.name.orEmpty() }
                                            app.replaceTop(Route.Detail(s, alt, alts, focusEp = ep, focusPos = posOf(ep)))
                                        }
                                    }
                                }, tail = if (!ok) "仅安卓可用" else "", check = true, dimmed = !ok)
                            }
                        }
                    }
                    // ---- 选集 ----
                    val line = d.lines.getOrNull(lineIdx)
                    if (line != null && line.episodes.isNotEmpty()) {
                        Spacer(Modifier.height(if (tv) 40.dp else 20.dp))
                        val eps = if (reversed) line.episodes.asReversed() else line.episodes
                        // 集数只在选集标题标一次（头部 meta 已有全N集时这里只留选集二字不重复报数）
                        SectionTitle(
                            "选集", if (line.episodes.size > 1) "" else "共 1 集",
                            trailing = { ZxChip(if (reversed) "⇅ 正序" else "⇅ 倒序", reversed, { reversed = !reversed }) }
                        )
                        Spacer(Modifier.height(if (tv) 20.dp else 12.dp))
                        // 长集名（综艺期数标题）少列宽格，不截断成省略号
                        val longNames = eps.any { it.name.length > 8 }
                        val cols = if (tv) (if (longNames) 6 else 12) else (if (longNames) 3 else 5)
                        val target = SearchFilter.findSameEpisode(line.episodes, wantEp, -1)?.takeIf { wantEp.isNotBlank() }
                        val targetIdx = if (target == null) -1 else eps.indexOf(target)
                        // 选集懒加载：先出到当前集所在行往后两行（至少 60 集），其余点「显示更多」再出，
                        // 千集剧不再一次全量组合卡首帧；当前集必在已出范围里并自动滚到它附近
                        var epShown by remember(lineIdx, reversed, line.episodes.size) {
                            mutableIntStateOf(maxOf(60, targetIdx + cols * 2 + 1).coerceAtMost(eps.size))
                        }
                        var locatedTarget by remember(lineIdx, reversed) { mutableStateOf(false) }
                        eps.take(epShown).chunked(cols).forEach { row ->
                            Row(Modifier.fillMaxWidth().padding(vertical = if (tv) 7.dp else 5.dp), horizontalArrangement = Arrangement.spacedBy(if (tv) 14.dp else 8.dp)) {
                                row.forEach { ep ->
                                    val isNew = ep === line.episodes.last() && line.episodes.size > 1 && item.remarks.contains("更新")
                                    val isTarget = ep == target
                                    EpisodeTile(
                                        ep.name, fracOf(ep.name), isTarget, isNew, tv,
                                        Modifier.weight(1f).then(
                                            if (isTarget) Modifier.onGloballyPositioned { coords ->
                                                if (!locatedTarget) {
                                                    locatedTarget = true
                                                    val y = coords.positionInWindow().y.toInt() + scroll.value - 240
                                                    if (y > scroll.value) scope.launch { runCatching { scroll.animateScrollTo(y) } }
                                                }
                                            } else Modifier
                                        ),
                                        onHighlight = { lit -> if (lit) preResolve(line, ep) }
                                    ) {
                                        play(d, line, ep, posOf(ep.name))
                                    }
                                }
                                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                        if (epShown < eps.size) Row(
                            Modifier.fillMaxWidth().padding(top = 14.dp),
                            horizontalArrangement = Arrangement.Center
                        ) {
                            ZxButton("显示更多集（还剩 ${eps.size - epShown} 集）", primary = false, onClick = {
                                epShown = (epShown + 120).coerceAtMost(eps.size)
                            })
                        }
                    }
                }
            }
        }
        // 0.4.16：嗅探弹窗（电视上是独立窗口，遥控焦点关在里面；返回 / 取消 = 不播、留在详情页）
        sniffTarget?.let { t ->
            key(t) { WebSniffSheet(t.queue) { r -> onSniffFinished(t, r) } }
        }
    }
}

/** 0.4.16：嗅探请求（fix16 SniffTarget：详情页把待播的集与线路上下文交给嗅探，嗅到直链回填起播）。 */
private class SniffTarget(val detail: VodDetail, val line: PlayLine, val ep: Episode, val pos: Long, val pageUrl: String, val queue: List<Pair<String, String>>)

/**
 * 0.4.16：fix16 WebSniffScreen 的界面与结算（WebView 在平台注入的 [WebSniff.host] 里，不挂到界面上）。
 * 拦到直链 / 超时（PlayerConfig.sniffTimeoutMs = 15 秒）/ 取消三路只结算一次；WebView 建不出来时显示原因，等超时后照常走兜底。
 */
@Composable
private fun WebSniffSheet(queue: List<Pair<String, String>>, onFinish: (String?) -> Unit) {
    val host = WebSniff.host ?: return
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val done = remember { booleanArrayOf(false) }
    val finishCb by rememberUpdatedState(onFinish)
    val finish: (String?) -> Unit = { r -> if (!done[0]) { done[0] = true; finishCb(r) } }
    var webError by remember { mutableStateOf<String?>(null) }
    var idx by remember { mutableIntStateOf(0) }
    val cancelFocus = remember { FocusRequester() }
    val cur = queue.getOrNull(idx)
    // 0.4.17：队列逐条轮询（type 0 解析线路在前、原页面垫最后）；单条仍是原来的 15 秒，多条每条 6 秒（起播优化）
    val perTimeout = if (queue.size <= 1) PlayerConfig.sniffTimeoutMs else PlayerConfig.sniffQueueTimeoutMs
    LaunchedEffect(Unit) { SniffBlackBox.log("嗅探页进入") }
    LaunchedEffect(idx) {
        val item = queue.getOrNull(idx) ?: return@LaunchedEffect
        SniffBlackBox.log("嗅探第 ${idx + 1}/${queue.size} 条：${item.first}")
        delay(perTimeout)
        if (done[0]) return@LaunchedEffect
        if (idx + 1 < queue.size) {
            SniffBlackBox.log("第 ${idx + 1} 条超时，换下一条")
            webError = null
            idx++
        } else {
            SniffBlackBox.log("嗅探超时")
            finish("")
        }
    }
    ZxBackHandler { finish(null) }
    if (cur != null) {
        key(idx) { host(cur.second, { u -> finish(u) }, { e -> webError = e }) }
    }
    SheetFrame(onClose = { finish(null) }, widthTv = 0.52f) {
        Text("正在嗅探播放地址…", color = c.text, fontSize = if (tv) 30.sp else 20.sp, fontWeight = FontWeight.Black, maxLines = 1)
        Text(
            if (queue.size > 1 && cur != null) "第 ${idx + 1}/${queue.size} 条：${cur.first}" else (cur?.second ?: ""),
            color = c.text3, fontSize = if (tv) 15.sp else 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp)
        )
        Spacer(Modifier.height(if (tv) 22.dp else 14.dp))
        val err = webError
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (err == null) {
                CircularProgressIndicator(color = c.accent, strokeWidth = 3.dp, modifier = Modifier.size(if (tv) 36.dp else 28.dp))
                Text("嗅到直链就开播，每条最多等 ${perTimeout / 1000} 秒", color = c.text2, fontSize = if (tv) 18.sp else 13.sp, modifier = Modifier.padding(start = 14.dp))
            } else {
                Text(err, color = c.text2, fontSize = if (tv) 18.sp else 13.sp)
            }
        }
        Spacer(Modifier.height(if (tv) 26.dp else 16.dp))
        ZxButton("取消", primary = false, focusRequester = cancelFocus, onClick = { finish(null) })
    }
    // 电视：焦点落「取消」（弹窗是独立窗口，遥控焦点不会跑回背后的详情页）
    LaunchedEffect(Unit) { delay(80); runCatching { cancelFocus.requestFocus() } }
}

/** 选集格子：当前（断点）集金边；有进度画金色下划线；最新一集「新」角标。 */
@Composable
private fun EpisodeTile(name: String, frac: Float, current: Boolean, isNew: Boolean, tv: Boolean, modifier: Modifier, onHighlight: ((Boolean) -> Unit)? = null, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(if (tv) 10.dp else 8.dp)
    Box(modifier) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = if (tv) 64.dp else 44.dp)
                .zxFocusable(shape, onClick, BUTTON_FOCUS_SCALE, onHighlight = onHighlight)
                .then(if (current) Modifier.clip(shape).background(c.accent.copy(alpha = 0.16f)).border(1.5.dp, c.accent, shape) else Modifier.liquidGlass(shape, GlassLevel.Clear)),
            contentAlignment = Alignment.Center
        ) {
            val shown = name.removePrefix("第").removeSuffix("集").ifBlank { name }
            Text(
                shown, color = if (current) c.text else if (frac > 0.97f) c.text3 else c.text,
                // 长集名两行完整显示、字号收一档，不截断
                fontSize = if (shown.length > 8) (if (tv) 16.sp else 12.sp) else (if (tv) 20.sp else 14.sp),
                fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp)
            )
            if (frac > 0f) Box(
                Modifier.align(Alignment.BottomCenter).padding(bottom = if (tv) 9.dp else 6.dp).fillMaxWidth(0.78f).height(3.dp)
                    .clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.18f))
            ) { Box(Modifier.fillMaxHeight().fillMaxWidth(frac.coerceIn(0f, 1f)).background(c.accent)) }
        }
        if (isNew) Text(
            "新", color = c.accentInk, fontSize = if (tv) 12.sp else 9.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = (-8).dp).clip(RoundedCornerShape(6.dp)).background(c.accent).padding(horizontal = 5.dp, vertical = 1.dp)
        )
    }
}
