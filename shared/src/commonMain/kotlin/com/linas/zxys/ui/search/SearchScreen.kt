package com.linas.zxys.ui.search

import com.linas.zxys.data.forThisPlatform

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBackIosNew
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.AggResult
import com.linas.zxys.data.SearchFilter
import com.linas.zxys.data.VodClient
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.VodSource
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.home.AggToggle
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val ALL = "\u0000全部结果"

/**
 * 搜索：聚合搜索流式出结果（12.48，每源 15 秒封顶）、精准过滤（全部结果 = exactMatches / 按源）。
 * 电视：OK 式三栏（历史 / 字母格子 / 建议），字母提交走 resolveSubmit（纯字母先转中文片名，转不了停在输入页提示）。
 * 手机 / 电脑：系统输入法直接打中文，原样搜。
 */
@Composable
fun SearchScreen(route: Route.Search) {
    val app = LocalApp.current
    val layout = LocalZxLayout.current
    val tv = layout.tv
    val keypad = layout.isTvDevice
    val c = ZxTheme.colors
    val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusMgr = androidx.compose.ui.platform.LocalFocusManager.current
    fun hideKeyboard() { if (!keypad) { kb?.hide(); focusMgr.clearFocus() } }

    // 状态挂会话（AppModel 按 Route 对象认）：进详情再返回，关键词/结果/滚动/选中源原样还在
    val session = app.searchSessionFor(route)
    var query by session::query
    var searched by session::searched
    var searching by session::searching
    var results by session::results
    var errors by session::errors
    var noSource by session::noSource
    var targetCount by session::targetCount
    var history by session::history
    var hot by session::hot
    var pool by session::pool
    var suggestions by session::suggestions
    var hint by session::hint
    var job by session::job
    val sources = remember { app.stores.loadVodSources().forThisPlatform().filter { it.enabled } }

    fun stopSearch() {
        job?.cancel()
        searching = false
    }

    fun doSearch(term: String) {
        val t = term.trim()
        if (t.isBlank()) return
        hideKeyboard()
        query = t
        hint = ""
        app.stores.recordSearchHistory(t)
        history = app.stores.loadSearchHistory()
        searched = true
        results = emptyList()
        errors = emptyList()
        noSource = ""
        targetCount = 0
        searching = false
        // 第二次搜索状态重置：不串上次选的源 / 打开过的卡 / 焦点已落标记，结果格子回顶（Results 里按 focusAsked 判）
        session.picked = null
        session.lastSel = null
        session.lastOpenedKey = ""
        session.focusAsked = false
        job?.cancel()
        val targets0 = SearchFilter.searchTargets(sources, app.stores.loadAggSearch(), app.stores.loadLastVod().first)
            .filter { app.repo.isRunnable(it) }
        // 0.4.2：从海报点进来的，海报所在的源一定参与搜索（哪怕它在配置里标了不参与搜索）
        val originSrc = route.origin?.takeIf { t == route.prefill }?.let { SearchFilter.findSourceFor(it, sources) }?.takeIf { app.repo.isRunnable(it) }
        val targets = if (originSrc != null && targets0.none { it.id == originSrc.id }) targets0 + originSrc else targets0
        if (targets.isEmpty()) {
            // 0.4.2：没有本端能用的点播源时说清原因（以前只显示「没搜到相关影片」）
            noSource = app.vod.noSourceHint() ?: "没有参与搜索的源（去「设置 → 点播 → 🏠」打开聚合搜索或换个源）"
            return
        }
        noSource = ""
        targetCount = targets.size
        searching = true
        // 跑在 app.scope：点进详情后搜索页销毁，流式结果继续出，返回时已是最新列表
        job = app.scope.launch {
            try {
                app.repo.searchAll(t, targets, includeBili = app.stores.loadAggSearch()) { r, e ->
                    results = r
                    errors = e
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            } finally {
                searching = false
                // 12.51：搜过的片名进词池，下次打首字母就能建议出来
                pool = (pool + results.map { it.name }).distinct()
            }
        }
    }

    fun submit() {
        val q = query.trim()
        if (q.isBlank()) return
        // 12.48/12.51：TV 字母格子 → 纯字母先转中文片名；转不了停在输入页提示点建议词
        val term = SearchFilter.resolveSubmit(q, keypad, SearchFilter.candidatePool(pool, hot, history))
        if (term == null) hint = "没找到“$q”对应的中文片名，点右边的建议词按中文搜" else doSearch(term)
    }

    // Lin 2026-12-18：海报半透明全屏背景——从海报跳来先用那张，结果出来换第一条/焦点条
    LaunchedEffect(Unit) {
        route.origin?.let { app.updatePosterBg(it.backdrop.ifBlank { com.linas.zxys.data.PosterUrl.hdChain(it.pic) }) }
    }
    // 进页：预填（海报跳过来）直接搜；拉热搜 + 各源首屏片名进词池（整体 5 秒封顶）。
    // 只在这一层搜索第一次进来时跑，从详情返回不重搜、不清结果。
    LaunchedEffect(Unit) {
        if (session.started) return@LaunchedEffect
        session.started = true
        history = app.stores.loadSearchHistory()
        pool = (app.vod.homeItems + app.vod.items).map { it.name }.distinct()
        if (route.prefill.isNotBlank()) doSearch(route.prefill)
        app.scope.launch { hot = try { VodClient.hotSearchTerms() } catch (e: CancellationException) { throw e } catch (_: Throwable) { emptyList() } }
        app.scope.launch {
            val union = withTimeoutOrNull(5_000) {
                app.repo.browsableSources().filter { app.repo.isRunnable(it) }.map { s ->
                    async { try { app.repo.browse(s, "", 1).getOrNull()?.map { it.name } ?: emptyList() } catch (e: CancellationException) { throw e } catch (_: Throwable) { emptyList() } }
                }.awaitAll().flatten()
            } ?: emptyList()
            pool = (pool + union).distinct()
        }
    }
    // 建议：本地拼音首字母匹配，300ms 防抖后拉联想
    val candidate = remember(pool, hot, history) { SearchFilter.candidatePool(pool, hot, history) }
    LaunchedEffect(query, candidate, hot, searched) {
        if (searched) return@LaunchedEffect
        // 空输入只出真热门词（腾讯热搜，拉不到用内置热门词表），不再拿首页片名冒充「大家在搜 / 热门」
        if (query.isBlank()) { suggestions = hot.distinct().take(12); return@LaunchedEffect }
        val local = SearchFilter.localMatches(query, candidate)
        suggestions = local
        delay(300)
        val remote = try { VodClient.suggestTitles(query).titles } catch (e: CancellationException) { throw e } catch (_: Throwable) { emptyList() }
        suggestions = SearchFilter.mergeSuggestions(local, remote)
    }
    // 0.4.20：点片子跳过来的搜索（首页推荐 / 详情没这部 → 按片名搜）：结果页不显示顶部搜索栏，返回直接回上一页
    val fromFilm = route.prefill.isNotBlank() && searched && query == route.prefill
    // 12.23：结果页按返回先回输入
    ZxBackHandler(enabled = searched && !fromFilm) { hideKeyboard(); stopSearch(); searched = false }

    val openItem: (AggResult, VodItem) -> Unit = { agg, item ->
        val src = SearchFilter.findSourceFor(item, sources)
        if (src == null) app.toast("找不到这个结果的源")
        else if (!app.repo.isRunnable(src)) app.toast("${src.name}：${app.repo.spider.unavailableReason}")
        else {
            session.lastOpenedKey = "${item.sourceId}:${item.sourceName}:${item.id}"
            app.push(Route.Detail(src, item, agg.items))
        }
    }

    Column(
        Modifier.fillMaxSize().background(c.page)
            .then(if (!tv) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier)
            .then(if (!keypad) Modifier.imePadding() else Modifier)
            .padding(top = if (tv) 44.dp else 4.dp)
    ) {
        // ---- 顶栏：返回 + 搜索框（0.4.20：点片子跳来的结果页不显示；触屏端只留返回圆钮，iPhone 没有返回键） ----
        if (fromFilm) {
            if (!layout.isTvDevice) Row(Modifier.fillMaxWidth().padding(horizontal = if (tv) 96.dp else 14.dp)) {
                IconCircle(Icons.Outlined.ArrowBackIosNew, { hideKeyboard(); app.pop() })
            }
        } else Row(Modifier.fillMaxWidth().padding(horizontal = if (tv) 96.dp else 14.dp), verticalAlignment = Alignment.CenterVertically) {
            IconCircle(Icons.Outlined.ArrowBackIosNew, { hideKeyboard(); app.pop() })
            Spacer(Modifier.width(if (tv) 24.dp else 10.dp))
            SearchField(query, editable = !keypad, tv = tv, modifier = Modifier.weight(1f), autoFocus = !keypad && route.prefill.isBlank(),
                onChange = { query = it; if (searched) { stopSearch(); searched = false } },
                onSubmit = { submit() },
                onClickWhenKeypad = { query = ""; searched = false; stopSearch() }, onHideKeyboard = { hideKeyboard() })
            // 0.4.38：聚合开关从影视页顶栏挪进搜索页（同一份 agg_search.json 存档，搜之前在这里切）
            Spacer(Modifier.width(if (tv) 20.dp else 10.dp))
            AggToggle()
            if (!keypad) {
                Spacer(Modifier.width(if (tv) 20.dp else 10.dp))
                ZxButton("搜索", Icons.Outlined.Search, primary = true, onClick = { submit() })
            }
        }
        if (hint.isNotBlank() && !searched) Text(hint, color = c.accent, fontSize = if (tv) 17.sp else 13.sp, modifier = Modifier.padding(horizontal = if (tv) 96.dp else 18.dp, vertical = 10.dp))
        Spacer(Modifier.height(if (fromFilm) (if (tv) 8.dp else 4.dp) else if (tv) 24.dp else 8.dp))

        if (!searched) {
            if (keypad) {
                TvInputArea(
                    query, history, suggestions, Modifier.weight(1f),
                    onKey = { k -> if (query.length < 20) query += k },
                    onDelete = { if (query.isNotEmpty()) query = query.dropLast(1) },
                    onClear = { query = "" },
                    onSubmit = { submit() },
                    onPick = { doSearch(it) },
                    onDeleteHistory = { app.stores.saveSearchHistory(history - it); history = app.stores.loadSearchHistory(); app.toast("已删除「$it」") },
                )
            } else {
                // 历史 + 建议可滚（键盘垫起后不被裁）；点空白收键盘（点胶囊走胶囊自己的点击，不误收）
                Column(
                    Modifier.weight(1f).fillMaxWidth()
                        .pointerInput(Unit) { detectTapGestures { hideKeyboard() } }
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = if (tv) 96.dp else 18.dp, vertical = 4.dp)
                ) {
                    if (history.isNotEmpty()) {
                        SectionTitle("搜索历史", "长按删一条", trailing = {
                            Text("清空", color = c.text2, fontSize = if (tv) 16.sp else 13.sp,
                                modifier = Modifier.zxFocusable(RoundedCornerShape(50), {
                                    app.stores.saveSearchHistory(emptyList()); history = emptyList(); app.toast("搜索历史已清空")
                                }, glow = false)
                                    .heightIn(min = 40.dp).wrapContentHeight().padding(horizontal = 12.dp))
                        })
                        Spacer(Modifier.height(12.dp))
                        FlowChips(history, onPick = { doSearch(it) }, onLongPick = { h ->
                            app.stores.saveSearchHistory(history - h); history = app.stores.loadSearchHistory(); app.toast("已删除「$h」")
                        })
                        Spacer(Modifier.height(if (tv) 28.dp else 18.dp))
                    }
                    if (suggestions.isNotEmpty()) {
                        SectionTitle(if (query.isBlank()) "热门搜索" else "建议")
                        Spacer(Modifier.height(12.dp))
                        FlowChips(suggestions, onPick = { doSearch(it) })
                    } else if (query.isBlank() && history.isEmpty()) {
                        Text("输入片名或演员开始搜索", color = c.text3, fontSize = if (tv) 17.sp else 13.sp)
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        } else {
            // 0.4.2：一条都没搜到时：零可用源 → 说清原因；全部源都报错 → 「搜索出错」；从海报进来的 → 可直接打开它所在的源
            val origin = route.origin?.takeIf { query == route.prefill }
            val originSrc = origin?.let { o -> SearchFilter.findSourceFor(o, sources)?.takeIf { app.repo.isRunnable(it) } }
            val emptyTitle = when {
                noSource.isNotBlank() -> "没有可用的点播源"
                errors.isNotEmpty() && errors.size >= targetCount -> "搜索出错，没拿到结果"
                else -> "没搜到相关影片"
            }
            Results(session, query, searching, results, if (noSource.isNotBlank()) listOf(noSource) else errors, tv, Modifier.weight(1f).then(if (!keypad) Modifier.pointerInput(Unit) { detectTapGestures { hideKeyboard() } } else Modifier), openItem, emptyTitle, onStop = { stopSearch(); if (fromFilm) app.pop() else searched = false }, emptyActionLabel = if (fromFilm) "返回" else "换个词重新搜",
                fallback = if (origin != null && originSrc != null) ({ fr -> ZxButton("直接打开「${originSrc.name}」里的这部", primary = true, focusRequester = fr, onClick = { app.push(Route.Detail(originSrc, origin)) }) }) else null)
        }
    }
}

@Composable
private fun FlowChips(items: List<String>, onPick: (String) -> Unit, onLongPick: ((String) -> Unit)? = null) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items.forEach { item ->
            if (onLongPick == null) {
                ZxChip(item, false, { onPick(item) })
            } else {
                val shape = RoundedCornerShape(50)
                Text(
                    item, color = c.text2, fontSize = if (tv) 19.sp else 14.sp, maxLines = 1,
                    modifier = Modifier.zxFocusable(shape, { onPick(item) }, BUTTON_FOCUS_SCALE, glow = false, onLongClick = { onLongPick(item) })
                        .clip(shape).liquidGlass(shape, GlassLevel.Clear)
                        .then(if (tv) Modifier else Modifier.heightIn(min = 36.dp))
                        .padding(horizontal = if (tv) 24.dp else 14.dp, vertical = if (tv) 11.dp else 8.dp)
                        .wrapContentHeight(),
                )
            }
        }
    }
}

@Composable
private fun SearchField(
    value: String, editable: Boolean, tv: Boolean, modifier: Modifier, autoFocus: Boolean,
    onChange: (String) -> Unit, onSubmit: () -> Unit, onClickWhenKeypad: () -> Unit, onHideKeyboard: () -> Unit = {},
) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(50)
    val fr = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier.height(if (tv) 64.dp else 44.dp).liquidGlass(shape, GlassLevel.Regular)
            .then(if (focused) Modifier.border(3.dp, ZxFocusAmber, shape) else Modifier)
            .then(if (!editable) Modifier.zxFocusable(shape, onClickWhenKeypad, 1.02f, glow = false) else Modifier)
            .padding(horizontal = if (tv) 26.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Outlined.Search, null, tint = c.text3, modifier = Modifier.size(if (tv) 26.dp else 18.dp))
        Spacer(Modifier.width(12.dp))
        if (editable) {
            BasicTextField(
                value, onChange, singleLine = true,
                textStyle = TextStyle(color = c.text, fontSize = if (tv) 22.sp else 16.sp, fontFamily = androidx.compose.material3.LocalTextStyle.current.fontFamily),
                cursorBrush = SolidColor(c.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                modifier = Modifier.weight(1f).focusRequester(fr).onFocusChanged { focused = it.isFocused },
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) Text("片名 / 演员", color = c.text3, fontSize = if (tv) 22.sp else 16.sp)
                        inner()
                    }
                }
            )
            if (autoFocus) LaunchedEffect(Unit) { delay(150); runCatching { fr.requestFocus() } }
            if (focused) Text("收起", color = c.accent, fontSize = if (tv) 16.sp else 13.sp,
                modifier = Modifier.zxFocusable(RoundedCornerShape(50), { onHideKeyboard() }, glow = false)
                    .heightIn(min = 40.dp).wrapContentHeight().padding(horizontal = 10.dp))
        } else {
            Text(
                value.ifBlank { "用下面的字母格子输片名首字母" }, color = if (value.isBlank()) c.text3 else c.text,
                fontSize = if (tv) 24.sp else 16.sp, fontWeight = if (value.isBlank()) FontWeight.Normal else FontWeight.Bold, letterSpacing = 2.sp
            )
        }
    }
}

/** TV 输入区：左 历史、中 字母格子（6×6：A–Z + 0–9，删除/搜索/清空）、右 建议（两列）。 */
@Composable
private fun TvInputArea(
    query: String, history: List<String>, suggestions: List<String>, modifier: Modifier,
    onKey: (String) -> Unit, onDelete: () -> Unit, onClear: () -> Unit, onSubmit: () -> Unit,
    onPick: (String) -> Unit, onDeleteHistory: (String) -> Unit,
) {
    val c = ZxTheme.colors
    val firstKey = remember { FocusRequester() }
    // 历史 / 建议 key 过 dedup（同词重复出现不撞 key 崩）
    val hist12 = remember(history) { history.take(12) }
    LaunchedEffect(Unit) { delay(120); runCatching { firstKey.requestFocus() } }
    Row(modifier.fillMaxWidth().padding(horizontal = 96.dp), horizontalArrangement = Arrangement.spacedBy(48.dp)) {
        // 历史
        Column(Modifier.weight(0.8f).fillMaxHeight()) {
            Text("搜索历史（长按删一条）", color = c.text2, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(14.dp))
            if (history.isEmpty()) Text("还没有搜过", color = c.text3, fontSize = 16.sp)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(10.dp)) {
                val (histList, histKeys) = FocusKeys.snapshot(hist12) { "h:$it" }
                itemsIndexed(histList, key = { i, _ -> histKeys[i] }) { _, h ->
                    val shape = RoundedCornerShape(12.dp)
                    Text(
                        h, color = c.text, fontSize = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().zxFocusable(shape, { onPick(h) }, 1.04f, glow = false, onLongClick = { onDeleteHistory(h) })
                            .liquidGlass(shape, GlassLevel.Clear).padding(horizontal = 18.dp, vertical = 12.dp)
                    )
                }
            }
        }
        // 字母格子
        Column(Modifier.weight(1.15f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val keys = ('A'..'Z').map { it.toString() } + ('0'..'9').map { it.toString() }
            for (row in 0 until 6) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (col in 0 until 6) {
                        val k = keys[row * 6 + col]
                        KeyCap(k, Modifier.weight(1f), if (row == 0 && col == 0) firstKey else null) { onKey(k) }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 4.dp)) {
                KeyCap("删除", Modifier.weight(1f)) { onDelete() }
                KeyCap("清空", Modifier.weight(1f)) { onClear() }
                KeyCap("搜索", Modifier.weight(1.4f), gold = true) { onSubmit() }
            }
            Text("输片名首字母，右边点建议词按中文名搜", color = c.text3, fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))
        }
        // 建议
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Text(if (query.isBlank()) "热门搜索" else "建议", color = c.text2, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(14.dp))
            LazyVerticalGrid(GridCells.Fixed(2), contentPadding = PaddingValues(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val (sugList, sugKeys) = FocusKeys.snapshot(suggestions) { "s:$it" }
                itemsIndexed(sugList, key = { i, _ -> sugKeys[i] }) { _, s ->
                    val shape = RoundedCornerShape(12.dp)
                    Text(
                        s, color = c.text, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.zxFocusable(shape, { onPick(s) }, 1.05f, glow = false).liquidGlass(shape, GlassLevel.Clear).padding(horizontal = 16.dp, vertical = 12.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun KeyCap(label: String, modifier: Modifier, fr: FocusRequester? = null, gold: Boolean = false, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier.height(58.dp).zxFocusable(shape, onClick, BUTTON_FOCUS_SCALE, fr).clip(shape)
            .then(if (gold) Modifier.background(c.accentGradient) else Modifier.liquidGlass(shape, GlassLevel.Clear)),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = if (gold) c.accentInk else c.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
    }
}

/** 结果：左列源（全部结果 + 各源，光标到了就切）+ 右侧海报格子；手机顶部源筛选 chip + 3 列格子。 */
@Composable
private fun Results(
    session: com.linas.zxys.ui.SearchSession,
    query: String, searching: Boolean, results: List<AggResult>, errors: List<String>, tv: Boolean, modifier: Modifier,
    open: (AggResult, VodItem) -> Unit,
    emptyTitle: String = "没搜到相关影片",
    onStop: () -> Unit = {},
    emptyActionLabel: String = "换个词重新搜",
    fallback: (@Composable (FocusRequester) -> Unit)? = null,
) {
    val c = ZxTheme.colors
    val exact = remember(results, query) { SearchFilter.exactMatches(results, query) }
    val names = remember(results, exact) {
        val ns = results.flatMap { it.items }.map { it.sourceName }.distinct()
        if (exact.isNotEmpty()) listOf(ALL) + ns else ns
    }
    // 源名 key 过 dedup（同名源 / 和「全部结果」哨兵撞名都不崩）
    var picked by session::picked
    val sel = picked?.takeIf { it in names } ?: names.firstOrNull()
    val shown = remember(results, sel, exact) {
        when (sel) {
            null -> emptyList()
            ALL -> exact
            else -> SearchFilter.resultsOfSource(results, sel)
        }
    }
    // 电视：结果一出来焦点落第一张卡（只一次，之后在左栏换源不抢焦点）；背景海报跟第一条
    val app = LocalApp.current
    val firstFocus = remember { FocusRequester() }
    val restoreFocus = remember { FocusRequester() }
    var focusAsked by session::focusAsked
    // 从详情返回：焦点落回刚才点开的那张卡（不是第一张）；首次进结果页 lastOpenedKey 为空，不抢
    LaunchedEffect(Unit) {
        if (tv && session.lastOpenedKey.isNotBlank()) {
            delay(200); runCatching { restoreFocus.requestFocus() }
        }
    }
    // 新一轮搜索（doSearch 已清 focusAsked / lastOpenedKey）：格子回顶；从详情返回 focusAsked 已是 true，不动滚动
    LaunchedEffect(query) {
        if (!focusAsked && session.lastOpenedKey.isBlank()) runCatching { session.gridState.scrollToItem(0) }
    }
    LaunchedEffect(query, shown.firstOrNull()?.second?.id, shown.isNotEmpty()) {
        shown.firstOrNull()?.let { (agg, it) ->
            app.updatePosterBg(it.backdrop.ifBlank { com.linas.zxys.data.PosterUrl.hdChain(it.pic.ifBlank { agg.pic }) })
        }
        if (tv && !focusAsked && shown.isNotEmpty()) {
            focusAsked = true
            delay(180); runCatching { firstFocus.requestFocus() }
        }
    }
    Column(modifier.fillMaxWidth()) {
        // 状态行定高占位：搜索中 / 搜完高度不变，结果出来不跳版
        Row(
            Modifier.fillMaxWidth().height(if (tv) 40.dp else 32.dp).padding(horizontal = if (tv) 96.dp else 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (searching) {
                CircularProgressIndicator(color = c.accent, strokeWidth = 2.dp, modifier = Modifier.size(if (tv) 22.dp else 16.dp))
                Text("正在搜索…已出 ${results.size} 部", color = c.text3, fontSize = if (tv) 17.sp else 13.sp, modifier = Modifier.padding(start = 12.dp))
            } else if (results.isNotEmpty()) {
                Text("共 ${results.size} 部", color = c.text3, fontSize = if (tv) 17.sp else 13.sp)
            }
        }
        if (results.isEmpty()) {
            if (searching) Column(Modifier.fillMaxWidth().weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                // 搜索中不空白：转圈 + 停止钮，电视焦点有落点（结果一出焦点转首卡）
                Loading(Modifier, "正在搜索「$query」…")
                Spacer(Modifier.height(20.dp))
                val stopFocus = remember { FocusRequester() }
                LaunchedEffect(Unit) { if (tv) { delay(150); runCatching { stopFocus.requestFocus() } } }
                ZxButton("停止搜索", primary = false, onClick = onStop, focusRequester = stopFocus)
            } else Column(Modifier.fillMaxWidth().weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                EmptyHint(emptyTitle, Modifier.fillMaxWidth(), errors.take(8).joinToString("\n"))
                LaunchedEffect(Unit) { if (tv) { delay(150); runCatching { firstFocus.requestFocus() } } }
                if (fallback != null) {
                    fallback.invoke(firstFocus)
                } else {
                    // 无结果也有焦点落点：电视遥控能直接回去换词，不用摸黑按返回
                    ZxButton(emptyActionLabel, primary = false, onClick = onStop, focusRequester = firstFocus)
                }
            }
            return@Column
        }
        fun label(n: String) = if (n == ALL) "全部结果" else n
        fun count(n: String) = if (n == ALL) exact.size else results.count { r -> r.items.any { it.sourceName == n } }
        // 换源才回顶部（手机与电视一致）；从详情返回 sel 没变，不动滚动位置
        LaunchedEffect(sel) {
            if (session.lastSel != null && session.lastSel != sel) runCatching { session.gridState.scrollToItem(0) }
            session.lastSel = sel
        }
        if (tv) {
            val grid = session.gridState
            Row(Modifier.weight(1f).padding(start = 96.dp, end = 96.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                LazyColumn(Modifier.width(300.dp), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(top = 10.dp, bottom = 20.dp, start = 8.dp, end = 8.dp)) {
                    // 0.4.32：key 不带下标（源名本来就不重复），结果流式进来时焦点不丢
                    val (nameList, nameKeys) = FocusKeys.snapshot(names) { "src:$it" }
                    itemsIndexed(nameList, key = { i, _ -> nameKeys[i] }) { _, n ->
                        val s = n == sel
                        val shape = RoundedCornerShape(14.dp)
                        Row(
                            Modifier.fillMaxWidth().zxFocusable(shape, { picked = n }, 1.04f, glow = false, onHighlight = { if (it) picked = n })
                                .then(if (s) Modifier.glassSelected(shape, c.accent) else Modifier.liquidGlass(shape, GlassLevel.Clear)).padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(label(n), color = if (s) Color.White else c.text, fontSize = 19.sp, fontWeight = if (s) FontWeight.Bold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text("${count(n)} 部", color = if (s) Color.White.copy(alpha = 0.75f) else c.text3, fontSize = 15.sp)
                        }
                    }
                }
                ResultGrid(shown, sel == ALL, GridCells.Fixed(5), grid, Modifier.weight(1f), open, firstFocus, restoreFocus, session.lastOpenedKey)
            }
        } else {
            ZxLazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                val (nameList, nameKeys) = FocusKeys.snapshot(names) { "src:$it" }
                itemsIndexed(nameList, key = { i, _ -> nameKeys[i] }) { _, n -> ZxChip(label(n), n == sel, { picked = n }, tail = "${count(n)}") }
            }
            ResultGrid(shown, sel == ALL, GridCells.Adaptive(104.dp), session.gridState, Modifier.weight(1f).padding(horizontal = 16.dp), open)
        }
    }
}

@Composable
private fun ResultGrid(
    shown: List<Pair<AggResult, VodItem>>, allMode: Boolean, cells: GridCells,
    state: androidx.compose.foundation.lazy.grid.LazyGridState, modifier: Modifier, open: (AggResult, VodItem) -> Unit,
    firstFocus: FocusRequester? = null, restoreFocus: FocusRequester? = null, lastOpenedKey: String = "",
) {
    val app = LocalApp.current
    val tv = LocalZxLayout.current.tv
    // 0.4.32：稳定 key（不带下标），聚合结果流式重排时遥控停着的卡不被当成删掉
    LazyVerticalGrid(
        cells, modifier.gentleWheel(state), state = state, flingBehavior = rememberZxFling(),
        contentPadding = PaddingValues(top = if (tv) 24.dp else 8.dp, bottom = 60.dp, start = if (tv) 12.dp else 6.dp, end = if (tv) 12.dp else 6.dp),
        horizontalArrangement = Arrangement.spacedBy(if (tv) 30.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (tv) 30.dp else 16.dp),
    ) {
        val (shownList, keys) = FocusKeys.snapshot(shown) { (_, it) -> "${it.sourceId}:${it.sourceName}:${it.id}" }
        itemsIndexed(shownList, key = { i, _ -> keys[i] }) { i, (agg, it) ->
            PosterCard(
                it.name,
                if (allMode) it.sourceName else if (agg.items.size > 1) "共 ${agg.items.size} 个源" else it.remarks,
                it.pic.ifBlank { agg.pic }, it.remarks, Dp.Unspecified, onClick = { open(agg, it) },
                focusRequester = if (keys[i] == lastOpenedKey && restoreFocus != null) restoreFocus else if (i == 0) firstFocus else null,
                onFocus = { app.updatePosterBg(it.backdrop.ifBlank { com.linas.zxys.data.PosterUrl.hdChain(it.pic.ifBlank { agg.pic }) }) }
            )
        }
    }
}

@Suppress("unused")
private fun unusedSource(s: VodSource) = s
