package com.linas.zxys.ui.settings

import com.linas.zxys.data.forThisPlatform

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBackIosNew
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.ImportOutcome
import com.linas.zxys.data.ImportStore
import com.linas.zxys.data.LiveSubscription
import com.linas.zxys.data.SourceTestState
import com.linas.zxys.data.SourceTestStatus
import com.linas.zxys.data.SourceTester
import com.linas.zxys.data.VodSource
import com.linas.zxys.data.statusText
import com.linas.zxys.platform.EngineCache
import com.linas.zxys.platform.ScanPush
import com.linas.zxys.platform.ScanPushHandle
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/**
 * 导入 / 源管理：导入配置（文本 / URL，可多行批量）、扫码推送（手机扫码粘贴，安卓/桌面）、导入历史（重导 / 点播直播分开删，
 * 删时清 py 脚本与 jar 缓存）、点播源（启用、删除、测速；jar/py 在非安卓灰显「仅安卓可用」）、直播订阅（测速、删除）。
 */
@Composable
fun SourcesScreen() {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var history by remember { mutableStateOf(app.stores.loadImportHistory()) }
    var sources by remember { mutableStateOf(app.stores.loadVodSources().forThisPlatform()) }
    var subs by remember { mutableStateOf(app.stores.loadLiveSubs()) }
    val vodTest = remember { mutableStateMapOf<String, SourceTestState>() }
    val liveTest = remember { mutableStateMapOf<String, SourceTestState>() }
    var testing by remember { mutableStateOf(false) }
    var push by remember { mutableStateOf<ScanPushHandle?>(null) }
    var lastPush by remember { mutableStateOf("") }

    fun refresh() {
        history = app.stores.loadImportHistory()
        sources = app.stores.loadVodSources().forThisPlatform()
        subs = app.stores.loadLiveSubs()
        app.vod.refreshSources()
    }

    suspend fun importText(raw: String): String {
        val r = try { ImportStore.importSourceText(app.stores, raw) } catch (e: CancellationException) { throw e } catch (e: Throwable) { ImportOutcome.Fail("导入失败：" + (e.message ?: e::class.simpleName ?: "")) }
        // 0.2.1：扫码推送是在局域网服务的后台线程里调进来的——改界面状态一律切回主线程（以前在后台线程改 Compose 状态，
        // 导入一半就可能崩）；刷新出错也只提示。
        withContext(Dispatchers.Main) {
            try {
                refresh()
                if (r is ImportOutcome.LiveOk || r.ok) app.liveState().reload()
                app.vod.ensureStarted()
            } catch (e: Throwable) {
                app.toast("导入后刷新出错：" + (e.message ?: ""))
            }
        }
        return r.message
    }

    // 扫码推送：进页起局域网小服务，退出就停（旧版 ScanPushServer）
    DisposableEffect(Unit) {
        push = ScanPush.start?.invoke { raw ->
            val m = importText(raw)
            lastPush = m
            m
        }
        onDispose { push?.stop() }
    }

    val pad = if (tv) 96.dp else 16.dp
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    LazyColumn(
        state = list,
        flingBehavior = rememberZxFling(),
        modifier = Modifier.fillMaxSize().background(c.page).gentleWheel(list).then(if (!tv) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier),
        contentPadding = PaddingValues(start = pad, end = pad, top = if (tv) 44.dp else 10.dp, bottom = 80.dp),
        verticalArrangement = Arrangement.spacedBy(if (tv) 12.dp else 8.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconCircle(Icons.Outlined.ArrowBackIosNew, { app.pop() })
                Spacer(Modifier.width(20.dp))
                Text("导入配置 · 源管理", color = c.text, fontSize = if (tv) 40.sp else 22.sp, fontWeight = FontWeight.Black)
            }
        }
        // ---- 导入 ----
        item {
            Row(Modifier.padding(top = if (tv) 24.dp else 12.dp), horizontalArrangement = Arrangement.spacedBy(if (tv) 40.dp else 12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("粘贴链接或 JSON（可多行批量，行首可写名字：非凡,https://…）", color = c.text2, fontSize = if (tv) 17.sp else 13.sp)
                    Spacer(Modifier.height(10.dp))
                    var focused by remember { mutableStateOf(false) }
                    BasicTextField(
                        text, { text = it },
                        textStyle = TextStyle(color = c.text, fontSize = if (tv) 19.sp else 14.sp, fontFamily = androidx.compose.material3.LocalTextStyle.current.fontFamily),
                        cursorBrush = SolidColor(c.accent),
                        modifier = Modifier.fillMaxWidth().heightIn(min = if (tv) 140.dp else 96.dp).liquidGlass(RoundedCornerShape(16.dp), GlassLevel.Regular)
                            .then(if (focused) Modifier.border(2.dp, c.accent, RoundedCornerShape(16.dp)) else Modifier)
                            .onFocusChanged { focused = it.isFocused }.padding(16.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        ZxButton(if (busy) "导入中…" else "导入", onClick = {
                            if (busy || text.isBlank()) return@ZxButton
                            busy = true
                            msg = "导入中…"
                            scope.launch {
                                msg = importText(text)
                                busy = false
                                if (!msg.startsWith("导入失败")) text = ""
                            }
                        })
                        if (msg.isNotBlank()) Text(msg, color = c.text2, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.weight(1f))
                    }
                }
                val p = push
                if (p != null && p.url.isNotBlank()) {
                    Column(
                        Modifier.width(if (tv) 300.dp else 130.dp).liquidGlass(RoundedCornerShape(18.dp), GlassLevel.Regular).padding(if (tv) 18.dp else 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        val m = remember(p) { p.qrMatrix() }
                        if (m != null) QrCode(m, Modifier.fillMaxWidth().aspectRatio(1f))
                        Text("手机扫码推送", color = c.text, fontSize = if (tv) 17.sp else 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
                        Text(p.url, color = c.text3, fontSize = if (tv) 12.sp else 9.sp, maxLines = 2)
                        Text("手机和盒子须在同一个 WiFi", color = c.text3, fontSize = if (tv) 12.sp else 9.sp)
                        if (lastPush.isNotBlank()) Text("刚推来：$lastPush", color = c.accent, fontSize = if (tv) 13.sp else 10.sp, maxLines = 3)
                    }
                }
            }
        }
        // ---- 导入历史 ----
        item { SectionHeader("导入历史", "重新导入 / 点播与直播分开删（删时清掉对应 py 脚本、jar 缓存）") }
        if (history.isEmpty()) item { Text("还没有导入过配置", color = c.text3, fontSize = if (tv) 16.sp else 13.sp) }
        itemsIndexed(history, key = { i, h -> "h:$i:$h" }) { _, raw ->
            RowCard {
                Text(displayOf(raw), color = c.text, fontSize = if (tv) 18.sp else 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                SmallAction("重导") {
                    scope.launch { msg = importText(raw); app.toast(msg) }
                }
                ConfirmAction("删点播") {
                    val r = ImportStore.deleteConfig(app.stores, raw, vodMode = true)
                    scope.launch { EngineCache.cleaner?.invoke(r.doomedSources) }
                    app.toast(r.message); refresh()
                }
                ConfirmAction("删直播") {
                    val r = ImportStore.deleteConfig(app.stores, raw, vodMode = false)
                    app.toast(r.message); refresh(); app.liveState().reload()
                }
            }
        }
        // ---- 点播源 ----
        item {
            SectionHeader("点播源 · ${sources.size}", "测速：拉一页列表看能不能用", trailing = {
                SmallAction(if (testing) "测速中…" else "一键测速") {
                    if (testing) return@SmallAction
                    testing = true
                    scope.launch {
                        try {
                            SourceTester(app.repo.spider).testVodSources(sources.filter { it.enabled }) { id, st -> vodTest[id] = st }
                            SourceTester(app.repo.spider).testLiveSubs(subs) { url, st -> liveTest[url] = st }
                        } finally { testing = false }
                    }
                }
            })
        }
        if (sources.isEmpty()) item { Text("还没有点播源", color = c.text3, fontSize = if (tv) 16.sp else 13.sp) }
        itemsIndexed(sources, key = { i, s -> "v:$i:" + s.id }) { _, s -> VodSourceRow(s, vodTest[s.id], { refresh() }) }
        // ---- 直播订阅 ----
        item { SectionHeader("直播订阅 · ${subs.size}", "") }
        if (subs.isEmpty()) item { Text("还没有直播订阅", color = c.text3, fontSize = if (tv) 16.sp else 13.sp) }
        itemsIndexed(subs, key = { i, s -> "l:$i:" + s.url }) { _, s ->
            RowCard {
                Column(Modifier.weight(1f)) {
                    Text(s.name.ifBlank { s.url }, color = c.text, fontSize = if (tv) 18.sp else 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(liveTest[s.url]?.statusText()?.replace("✗", "×") ?: s.url, color = statusColor(liveTest[s.url]), fontSize = if (tv) 14.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                ConfirmAction("删除") {
                    app.stores.deleteLiveSubsByUrls(listOf(s.url)); refresh(); app.liveState().reload()
                }
            }
        }
    }
}

@Composable
private fun VodSourceRow(s: VodSource, test: SourceTestState?, onChanged: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val runnable = app.repo.isRunnable(s)
    RowCard {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(s.name, color = if (runnable && s.enabled) c.text else c.text3, fontSize = if (tv) 18.sp else 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Tag(when (s.kind) { "jar" -> "JAR"; "spider" -> "PY"; "website" -> "网站"; else -> "接口" })
                if (!runnable) Tag(app.repo.spider.unavailableReason, gold = true)
                if (s.kind == "api" && s.isXmlCms) Tag("XML")
                if (!s.searchable) Tag("不参与搜索")
            }
            val line = test?.statusText()?.replace("✗", "×") ?: s.api.removePrefix("pasted:").take(80)
            Text(line, color = statusColor(test), fontSize = if (tv) 14.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        SmallAction(if (s.enabled) "已启用" else "已停用", highlight = s.enabled) {
            app.stores.setVodSourceEnabled(s.id, !s.enabled); onChanged()
        }
        ConfirmAction("删除") {
            val doomed = app.stores.loadVodSources().filter { it.id == s.id }
            if (app.stores.deleteVodSources(setOf(s.id))) {
                app.stores.pruneVodIdsFromMappings(setOf(s.id))
                app.scope.launch { EngineCache.cleaner?.invoke(doomed) }
            }
            onChanged()
        }
    }
}

@Composable
private fun statusColor(t: SourceTestState?): Color {
    val c = ZxTheme.colors
    return when (t?.status) {
        SourceTestStatus.OK -> Color(0xFF7BD88F)
        SourceTestStatus.FAILED -> Color(0xFFFF8A80)
        SourceTestStatus.TESTING -> c.accent
        else -> c.text3
    }
}

private fun displayOf(raw: String): String {
    val t = raw.trim().replace(Regex("\\s+"), " ")
    return if (t.startsWith("{") || t.startsWith("[")) "JSON 配置 · " + t.take(48) else t.take(90)
}

@Composable
private fun SectionHeader(title: String, sub: String, trailing: (@Composable () -> Unit)? = null) {
    val tv = LocalZxLayout.current.tv
    SectionTitle(title, sub, Modifier.padding(top = if (tv) 30.dp else 18.dp, bottom = 4.dp), trailing)
}

@Composable
private fun RowCard(content: @Composable RowScope.() -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    Row(
        Modifier.fillMaxWidth().liquidGlass(RoundedCornerShape(16.dp), GlassLevel.Regular)
            .padding(horizontal = if (tv) 24.dp else 14.dp, vertical = if (tv) 14.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (tv) 14.dp else 8.dp),
        content = content
    )
}

@Composable
private fun Tag(text: String, gold: Boolean = false) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    Text(
        text, color = if (gold) c.accent else c.text3, fontSize = if (tv) 12.sp else 9.sp, maxLines = 1,
        modifier = Modifier.padding(start = 8.dp).border(1.dp, if (gold) c.accent.copy(alpha = 0.5f) else c.line, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp)
    )
}

@Composable
private fun SmallAction(text: String, highlight: Boolean = false, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(50)
    Text(
        text, color = if (highlight) c.accent else c.text, fontSize = if (tv) 16.sp else 12.sp, fontWeight = FontWeight.Bold, maxLines = 1,
        modifier = Modifier.zxFocusable(shape, onClick, BUTTON_FOCUS_SCALE, glow = false).liquidGlass(shape, GlassLevel.Clear)
            .then(if (tv) Modifier else Modifier.heightIn(min = 36.dp).wrapContentHeight())
            .padding(horizontal = if (tv) 18.dp else 12.dp, vertical = if (tv) 9.dp else 6.dp)
    )
}

/** fix11：删除要按两下（第一下“上膛”变「确认删除」，焦点离开复位）。 */
@Composable
private fun ConfirmAction(text: String, onConfirm: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    var armed by remember { mutableStateOf(false) }
    // 0.2.8：手机触屏没有「焦点离开」，上膛后 3 秒自动复位（以前上膛后隔很久再点一下就直接删了）
    LaunchedEffect(armed) { if (armed) { kotlinx.coroutines.delay(3000); armed = false } }
    val shape = RoundedCornerShape(50)
    Text(
        if (armed) "确认$text" else text, color = if (armed) Color(0xFFFF8A80) else c.text2, fontSize = if (tv) 16.sp else 12.sp, fontWeight = FontWeight.Bold, maxLines = 1,
        modifier = Modifier.onFocusChanged { if (!it.hasFocus) armed = false }
            .zxFocusable(shape, { if (armed) { armed = false; onConfirm() } else armed = true }, BUTTON_FOCUS_SCALE, glow = false)
            .then(if (armed) Modifier.clip(shape).background(Color(0x33FF8A80)) else Modifier.liquidGlass(shape, GlassLevel.Clear))
            .then(if (tv) Modifier else Modifier.heightIn(min = 36.dp).wrapContentHeight())
            .padding(horizontal = if (tv) 18.dp else 12.dp, vertical = if (tv) 9.dp else 6.dp)
    )
}

@Composable
internal fun QrCode(m: Array<BooleanArray>, modifier: Modifier) {
    Canvas(modifier.clip(RoundedCornerShape(10.dp)).background(Color.White).padding(6.dp)) {
        val n = m.size
        if (n == 0) return@Canvas
        val cell = size.minDimension / n
        for (y in 0 until n) for (x in 0 until m[y].size) {
            if (m[y][x]) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}

@Suppress("unused")
private fun keep(l: LiveSubscription) = l
