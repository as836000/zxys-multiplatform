package com.linas.zxys.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.ImportOutcome
import com.linas.zxys.data.ImportStore
import com.linas.zxys.data.MultiRepoEntry
import com.linas.zxys.data.PlatformProfile
import com.linas.zxys.data.SourceTestState
import com.linas.zxys.data.SourceTestStatus
import com.linas.zxys.data.SourceTester
import com.linas.zxys.data.Stores
import com.linas.zxys.data.forThisPlatform
import com.linas.zxys.data.statusText
import com.linas.zxys.platform.EngineCache
import com.linas.zxys.platform.ScanPush
import com.linas.zxys.platform.ScanPushHandle
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.AppModel
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.cast.SheetFrame
import com.linas.zxys.ui.cast.SheetTitle
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// 0.4.2：导入改回安卓旧版 fix16 那一种（OK 影视式），三端统一：
//  - 设置页「点播」「直播」各一行：右边显示当前配置地址，后面两个小方钮（首页 / 历史）；
//  - 点行本身 → 导入弹窗（扫码推送二维码 + 输入框 + 选择/确定/取消 + 已导列表，“删”只删从哪边进的那一侧）；
//  - 首页 → 点播源 / 直播订阅列表收纳在这里（选首页源、删除、测速、聚合搜索开关），不再在导入页单独摆两大块；
//  - 历史 → 导入过的配置，点一条重新导入。
// 导入逻辑（解析、报错）不动，仍走 0.4.1 的 ImportStore（各端按 PlatformProfile 走旧版行为）。

enum class ImportMode { VOD, LIVE }

enum class ImportSheetKind { Import, Home, History }

data class ImportSheetReq(val kind: ImportSheetKind, val mode: ImportMode)

/** 显示用：链接原样，粘贴的 JSON 显示前 20 字（fix16 ImportRows.displayOf）。 */
fun configDisplay(raw: String): String {
    val t = raw.trim()
    return if (t.startsWith("http://") || t.startsWith("https://")) t
    else "粘贴的配置（" + t.replace(Regex("\\s+"), " ").take(20) + "…）"
}

/** 最近一条带了点播源（live=false）或直播订阅（live=true）的导入配置；都没有就取历史第一条（fix16 currentConfigOf）。 */
fun currentConfigOf(stores: Stores, live: Boolean): String = try {
    val history = stores.loadImportHistory()
    val hit = history.firstOrNull { key ->
        val (vodIds, liveUrls) = stores.importMappingFor(key)
        if (live) liveUrls.isNotEmpty() else vodIds.isNotEmpty()
    }
    hit ?: history.firstOrNull().orEmpty()
} catch (e: CancellationException) {
    throw e
} catch (_: Throwable) {
    ""
}

/** 导入并刷新各页（扫码推送从后台线程进来，刷新一律切主线程）。 */
suspend fun importAndRefresh(app: AppModel, raw: String, mode: ImportMode? = null): ImportOutcome {
    val r0 = try {
        ImportStore.importSourceText(app.stores, raw)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        ImportOutcome.Fail("导入失败：" + (e.message ?: e::class.simpleName ?: ""))
    }
    // 0.4.5：点播入口导进来的是直播台单 → 照样按直播加，并说一声
    val r = if (mode == ImportMode.VOD && r0 is ImportOutcome.LiveOk && r0.message.startsWith("已加直播订阅"))
        ImportOutcome.LiveOk("这是直播台单，" + r0.message) else r0
    // music 段异步下载比对弹窗确认，不拖慢导入主流程（结果文案已带音源个数）
    if (r.hasMusicSegment) app.handleMusicImport(r.musicEntries, r.musicConfigUrl)
    withContext(Dispatchers.Main) {
        try {
            app.vod.refreshSources()
            if (r is ImportOutcome.LiveOk || r.ok) app.liveState().reload()
            app.vod.ensureStarted()
            // 0.4.20：导进了点播源 → 自动把第一个能出海报的源定为首页源（手动选过的不动）
            if (r.ok && r !is ImportOutcome.LiveOk) app.vod.autoPickHomeSource()
            app.importTick++
        } catch (e: Throwable) {
            app.toast("导入后刷新出错：" + (e.message ?: ""))
        }
    }
    return r
}

/** fix9 OkImportRow：一行 = [标签  当前配置地址]  [🏠] [⟲]。 */
@Composable
fun OkImportRow(label: String, url: String, fr: FocusRequester? = null, homeFr: FocusRequester? = null, historyFr: FocusRequester? = null, onOpen: () -> Unit, onHome: () -> Unit, onHistory: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 18.dp else 14.dp)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (tv) 14.dp else 8.dp)) {
        Row(
            Modifier.weight(1f).zxFocusable(shape, onOpen, 1.02f, fr, glow = false).liquidGlass(shape, GlassLevel.Regular)
                .heightIn(min = if (tv) 72.dp else 52.dp).padding(horizontal = if (tv) 28.dp else 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label, color = c.text, fontSize = if (tv) 21.sp else 15.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(if (tv) 20.dp else 12.dp))
            Text(
                if (url.isBlank()) "还没导入，点这里导入" else configDisplay(url),
                color = if (url.isBlank()) c.text3 else c.text2, fontSize = if (tv) 17.sp else 13.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.weight(1f)
            )
        }
        SquareIcon(Icons.Outlined.Home, homeFr, onHome)
        SquareIcon(Icons.Outlined.History, historyFr, onHistory)
    }
}

@Composable
private fun SquareIcon(icon: ImageVector, fr: FocusRequester? = null, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 16.dp else 12.dp)
    Box(
        Modifier.size(if (tv) 72.dp else 52.dp).zxFocusable(shape, onClick, BUTTON_FOCUS_SCALE, fr, glow = false).liquidGlass(shape, GlassLevel.Regular),
        contentAlignment = Alignment.Center
    ) { Icon(icon, null, tint = c.text, modifier = Modifier.size(if (tv) 30.dp else 22.dp)) }
}

/** 全局弹层入口（App 根部画）。 */
@Composable
fun ImportSheetHost(req: ImportSheetReq, onClose: () -> Unit) {
    when (req.kind) {
        ImportSheetKind.Import -> ImportDialog(req.mode, onClose)
        ImportSheetKind.Home -> HomePickDialog(req.mode, onClose)
        ImportSheetKind.History -> ImportHistoryDialog(req.mode, onClose)
    }
}

// ---------------- 导入弹窗（fix16 ImportDialog） ----------------

@Composable
fun ImportDialog(mode: ImportMode, onClose: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var msgOk by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(app.stores.loadImportHistory()) }
    var selected by remember { mutableStateOf(history.firstOrNull()) }
    var push by remember { mutableStateOf<ScanPushHandle?>(null) }
    var lastPush by remember { mutableStateOf("") }
    var pushRestart by remember { mutableStateOf(0) }
    val inputFocus = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    val remote = LocalZxLayout.current.isTvDevice
    // 0.4.15：已导列表每行「删」的焦点（删完把焦点送到下一条的「删」，连删不用回头找）
    var focusDelAt by remember { mutableStateOf(-1) }
    // 多仓：认出后列条目点选（返回先收列表，再按才关弹窗）
    var multi by remember { mutableStateOf<List<MultiRepoEntry>?>(null) }
    val multiFocus = remember { FocusRequester() }
    val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val ime = rememberZxIme()
    // 当前生效的配置（打勾标它；导入 / 删除后刷新，别标到旧的那条）
    var current by remember { mutableStateOf(currentConfigOf(app.stores, live = mode == ImportMode.LIVE)) }
    var importJob by remember { mutableStateOf<Job?>(null) }
    fun cancelImport() {
        importJob?.cancel()
        importJob = null
        busy = false
        msg = "已取消导入（取消前已导入的部分可能已生效）"
        msgOk = false
    }
    ZxBackHandler(enabled = true) {
        when {
            busy -> cancelImport()
            multi != null -> {
                multi = null
                // 多仓列表收起后焦点送回确定键（聚焦项被删会丢焦）
                if (tv) scope.launch { confirmFocus.requestFocusWhenReady() }
            }
            else -> onClose()
        }
    }

    fun reloadHistory() {
        history = app.stores.loadImportHistory()
        if (selected !in history) selected = history.firstOrNull()
        current = currentConfigOf(app.stores, live = mode == ImportMode.LIVE)
    }

    // 扫码推送：弹窗开着时起局域网小服务，关掉就停（fix16 同款；iOS 没有这项）
    DisposableEffect(pushRestart) {
        push = try {
            ScanPush.start?.invoke { raw ->
                val r = importAndRefresh(app, raw)
                withContext(Dispatchers.Main) { lastPush = r.message; reloadHistory() }
                r.message
            }
        } catch (_: Throwable) { null }
        onDispose { push?.stop() }
    }

    fun doImport(rawInput: String) {
        // 0.4.4：点「确定」/ 键盘「完成」先收键盘（iOS 上键盘会盖住结果提示）
        // TV：不能 clearFocus（遥控器焦点会被收走、再也找不到落点）；输入框为空时导入下面选中的已导配置
        if (!tv) ime.hide()
        if (busy) return
        val raw = if (rawInput.isBlank() && tv) selected.orEmpty() else rawInput
        if (raw.isBlank()) {
            msg = if (tv) "先在下面选一条已导配置导入，或用手机扫码推送一条" else "先粘贴点东西"
            msgOk = false; return
        }
        busy = true
        msg = "导入中…（点「取消」可停）"
        msgOk = true
        importJob = scope.launch {
            try {
                val r = importAndRefresh(app, raw, mode)
                msg = r.message
                if (r is ImportOutcome.MultiRepo) {
                    multi = r.entries
                    msgOk = true
                } else {
                    msgOk = r.ok || r is ImportOutcome.LiveOk
                    if (msgOk) { input = ""; multi = null }
                }
                reloadHistory()
            } catch (e: CancellationException) {
                msg = "已取消导入（取消前已导入的部分可能已生效）"
                msgOk = false
                reloadHistory()
                throw e
            } finally { busy = false; importJob = null }
        }
    }

    SheetFrame(onClose, widthTv = 0.72f) {
      Column(Modifier.fillMaxWidth().zxFocusTrap()) {
        SheetTitle("导入源", if (mode == ImportMode.VOD) "点播" else "直播")
        val p = push
        if (p != null && p.url.isNotBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 12.dp)) {
                val m = remember(p) { p.qrMatrix() }
                // TV 上二维码要够大（沙发上 2~3 米手机相机扫）：300dp（原 150dp 在电视设计宽 1920 下只有约 150 物理像素，扫不动）
                if (m != null) QrCode(m, Modifier.size(if (tv) 300.dp else 120.dp))
                Column(Modifier.padding(start = 16.dp)) {
                    Text(
                        if (tv) "用手机相机扫上面的二维码，网页里粘贴源地址再点提交，不用遥控器打字" else "用手机扫码，或在浏览器打开",
                        color = c.text, fontSize = if (tv) 18.sp else 13.sp
                    )
                    Text(p.url.trimEnd('/'), color = c.text, fontSize = if (tv) 20.sp else 13.sp, fontWeight = FontWeight.Bold, maxLines = 2)
                    Text("手机和本机须在同一个 WiFi", color = c.text3, fontSize = if (tv) 15.sp else 11.sp, modifier = Modifier.padding(top = 6.dp))
                    if (lastPush.isNotBlank()) Text("手机刚推来一条：$lastPush", color = Color(0xFF7BD88F), fontSize = if (tv) 16.sp else 11.sp, maxLines = 3, modifier = Modifier.padding(top = 6.dp))
                    else if (tv) Text("推送成功后这里会显示结果；本弹窗关着时服务就停了", color = c.text3, fontSize = if (tv) 15.sp else 11.sp, modifier = Modifier.padding(top = 6.dp))
                }
            }
        } else if (ScanPush.start != null) {
            // 扫码服务起不来 / 拿不到局域网 IP 时不能静默把二维码藏掉：电视上只剩粘贴框就等于没法导入。
            // 明说原因、给重试，并提示下面的已导列表可用遥控器直接导入。
            Column(Modifier.padding(bottom = 12.dp)) {
                Text(
                    if (p == null) "扫码推送服务没起来（端口被占或启动失败）。切到别的网络/关掉占用端口的程序后可重试；" +
                        "也可以直接在下面已导列表里选一条，用遥控器按 OK 导入。"
                    else "拿不到本机局域网地址，扫码推送用不了。先确认已连 WiFi/网络，再重试；" +
                        "也可以直接在下面已导列表里选一条，用遥控器按 OK 导入。",
                    color = c.text, fontSize = if (tv) 17.sp else 13.sp
                )
                Spacer(Modifier.height(10.dp))
                ZxButton("重新启动扫码服务", primary = false, onClick = { pushRestart++ })
            }
        }
        Text(
            if (tv) "导入方式：① 手机扫码推送（上面，推荐）② 在下面已导列表里选一条按 OK 直接导入 ③ 输入框里手动输（需电视自带键盘，多数电视不可靠，仅作备用）"
            else "粘贴链接或 JSON：点播源 JSON、直播订阅、采集接口都认；一行一个可批量导入，行首可写名字，如：非凡,https://api.ffzyapi.com/api.php/provide/vod/",
            color = c.text2, fontSize = if (tv) 16.sp else 12.sp
        )
        Spacer(Modifier.height(10.dp))
        var focused by remember { mutableStateOf(false) }
        BasicTextField(
            input, { input = it },
            // TV 上单行：多行输入框会把遥控方向键吃成移光标，焦点出不去、也找不到「确定」。
            // 单行时上下键不被文本编辑消费，焦点能正常在 输入框→按钮→已导列表 间移动；批量导入走手机网页。
            singleLine = tv,
            textStyle = TextStyle(color = c.text, fontSize = if (tv) 19.sp else 14.sp, fontFamily = androidx.compose.material3.LocalTextStyle.current.fontFamily),
            cursorBrush = SolidColor(c.accent),
            // 0.4.4：键盘回车键 =「完成」→ 直接导入（粘贴多行批量不受影响；手打换行用不上）
            // 0.4.15（fix16 12.15 规矩）：电视上焦点落到输入框 / 按「下」经过时不弹输入法，按 OK 才弹
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done, showKeyboardOnFocus = !remote),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { doImport(input) }),
            modifier = Modifier.onPreviewKeyEvent {
                    when {
                        // TV：遥控「下」直接落到「确定」（预览拦截先于输入框自己的光标移动）；单行下输入框本身也不吃上下键
                        tv && it.type == KeyEventType.KeyDown && it.key == Key.DirectionDown -> runCatching { confirmFocus.requestFocus() }.isSuccess
                        // 遥控 OK = 调起输入法（系统输入法；fix16 同款）
                        remote && (it.key == Key.DirectionCenter || it.key == Key.Enter || it.key == Key.NumPadEnter) -> {
                            if (it.type == KeyEventType.KeyUp) kb?.show()
                            true
                        }
                        else -> false
                    }
                }.fillMaxWidth().heightIn(min = if (tv) 64.dp else 88.dp, max = if (tv) 96.dp else 180.dp)
                .liquidGlass(RoundedCornerShape(16.dp), GlassLevel.Regular)
                .then(if (focused) Modifier.border(3.dp, ZxFocusAmber, RoundedCornerShape(16.dp)) else Modifier)
                .focusRequester(inputFocus)
                .onFocusChanged { focused = it.isFocused }.padding(14.dp),
            decorationBox = { inner ->
                Box {
                    if (input.isEmpty()) Text(if (tv) "备用手动输入：链接或 JSON（一行）" else "粘贴链接或 JSON（可多行批量）", color = c.text3, fontSize = if (tv) 19.sp else 14.sp)
                    inner()
                }
            }
        )
        if (msg.isNotBlank()) Text(
            msg, color = if (msgOk) Color(0xFF7BD88F) else Color(0xFFFF8A80), fontSize = if (tv) 16.sp else 12.sp,
            modifier = Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color.Black.copy(alpha = 0.25f)).padding(10.dp)
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // 选择：把已导列表里选中的那条（默认最新一条）填进输入框
            ZxButton("选择", primary = false, onClick = { selected?.let { input = it } })
            ZxButton(
                if (busy) "导入中…" else "确定", primary = true,
                modifier = Modifier.onPreviewKeyEvent {
                    if (tv && it.type == KeyEventType.KeyDown && it.key == Key.DirectionUp) runCatching { inputFocus.requestFocus() }.isSuccess else false
                },
                focusRequester = confirmFocus,
                onClick = { doImport(input) }
            )
            // 导入中点取消 = 停下导入并给出结果提示（留在弹窗里），不是直接关掉装没事
            ZxButton(if (busy) "取消导入" else "取消", primary = false, onClick = { if (busy) cancelImport() else onClose() })
        }
        // 多仓条目：点一条按普通配置地址导入；遥控上下选、OK 导入（焦点亮绿圈）
        multi?.let { entries ->
            Spacer(Modifier.height(if (tv) 22.dp else 14.dp))
            Text("多仓：选一条导入（共 ${entries.size} 条）", color = c.text, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            // 弹窗里不再嵌套懒列表（外层 SheetFrame 本身可滚）：整列组合 + key 去重，重复条目不撞 key 崩
            val entryKeys = remember(entries) { FocusKeys.dedup(entries.map { it.name + "|" + it.url }) }
            Column(
                Modifier.fillMaxWidth().heightIn(max = if (tv) 420.dp else 300.dp)
                    .verticalScroll(rememberScrollState()).padding(vertical = 8.dp, horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                entries.forEachIndexed { i, e -> key(entryKeys[i]) {
                    val shape = RoundedCornerShape(12.dp)
                    Column(
                        Modifier.fillMaxWidth()
                            .zxFocusable(shape, { if (!busy) doImport(e.url) }, 1.02f, if (i == 0) multiFocus else null, glow = false)
                            .liquidGlass(shape, GlassLevel.Regular)
                            .padding(horizontal = 12.dp, vertical = if (tv) 12.dp else 9.dp)
                    ) {
                        Text(e.name, color = c.text, fontSize = if (tv) 16.sp else 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(e.url, color = c.text3, fontSize = if (tv) 13.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } }
            }
            ZxInitialFocus(multiFocus, enabled = tv, key = entries)
        }
        Spacer(Modifier.height(if (tv) 22.dp else 14.dp))
        Text(
            if (history.isEmpty()) "还没有已导配置"
            else if (mode == ImportMode.VOD) if (tv) "已导列表（遥控器选一条按 OK 直接导入；“删”只删该配置的点播源，直播订阅不动）" else "已导列表（点一条填进输入框；“删”只删该配置的点播源，直播订阅不动）"
            else if (tv) "已导列表（遥控器选一条按 OK 直接导入；“删”只删该配置的直播订阅，点播源不动）"
            else "已导列表（点一条填进输入框；“删”只删该配置的直播订阅，点播源不动）",
            color = c.text, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        // 已导列表整列组合；key 不带下标（带下标时删一条后面全部换身份、焦点丢掉），重复链接按出现序号区分
        val historyKeys = remember(history) { FocusKeys.dedup(history) }
        val currentIdx = history.indexOf(current)
        Column(
            Modifier.fillMaxWidth().heightIn(max = if (tv) 420.dp else 300.dp)
                .verticalScroll(rememberScrollState()).padding(vertical = 8.dp, horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            history.forEachIndexed { i, h -> key(historyKeys[i]) {
                    val shape = RoundedCornerShape(12.dp)
                    val delFocus = remember { FocusRequester() }
                    if (focusDelAt == i) LaunchedEffect(focusDelAt, history.size) {
                        delFocus.requestFocusWhenReady(); focusDelAt = -1
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            // 打勾只标当前生效的那一条（重复链接只标第一条）
                            configDisplay(h) + if (i == currentIdx) "  ✓" else "",
                            color = c.text, fontSize = if (tv) 16.sp else 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            // TV：选一条按 OK 就直接导入（不用再回头找「确定」、更不用打字）；手机仍是填进输入框
                            modifier = Modifier.weight(1f).zxFocusable(shape, { selected = h; if (tv) doImport(h) else input = h }, 1.02f, glow = false)
                                .then(if (h == selected) Modifier.glassSelected(shape, c.accent.copy(alpha = 0.22f)) else Modifier.liquidGlass(shape, GlassLevel.Clear))
                                .padding(horizontal = 12.dp, vertical = if (tv) 12.dp else 9.dp)
                        )
                        ConfirmAction("删", delFocus) {
                            if (busy) return@ConfirmAction
                            val r = try { ImportStore.deleteConfig(app.stores, h, vodMode = mode == ImportMode.VOD) } catch (e: Throwable) { null }
                            if (r == null) { msg = "删除失败"; msgOk = false; return@ConfirmAction }
                            app.scope.launch { try { EngineCache.cleaner?.invoke(r.doomedSources) } catch (_: Throwable) { } }
                            msg = r.message; msgOk = true
                            reloadHistory()
                            // 留在弹窗里：焦点到下一条（删的是最后一条就到上一条；删空了回输入框）
                            if (history.isEmpty()) { if (tv) scope.launch { inputFocus.requestFocusWhenReady() } }
                            else focusDelAt = i.coerceAtMost(history.size - 1)
                            app.vod.refreshSources()
                            if (mode == ImportMode.LIVE) app.liveState().reload()
                            app.importTick++
                        }
                    }
            } }
        }
      }
    }
    // 电视上弹窗一出焦点落到输入框（不自动弹输入法，按 OK 才弹，fix16 规矩）；关弹窗后回焦由设置页按打开按钮恢复。
    ZxInitialFocus(inputFocus, enabled = tv)
}

// ---------------- 首页：点播源 / 直播订阅（收纳在这里） ----------------

@Composable
fun HomePickDialog(mode: ImportMode, onClose: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    // 0.4.15「删一下回去一下」：删完留在弹窗、焦点到下一行的「删除」（最后一行则上一行；删空了回顶部按钮）
    var focusDelAt by remember { mutableStateOf(-1) }
    fun afterDelete(i: Int, left: Int) {
        if (left == 0) scope.launch { firstFocus.requestFocusWhenReady() }
        else focusDelAt = i.coerceAtMost(left - 1)
    }
    val test = remember { mutableStateMapOf<String, SourceTestState>() }
    var testing by remember { mutableStateOf(false) }
    ZxBackHandler(enabled = true) { onClose() }
    if (mode == ImportMode.VOD) {
        var sources by remember { mutableStateOf(app.stores.loadVodSources().forThisPlatform()) }
        var cur by remember { mutableStateOf(app.vod.current?.id ?: app.stores.loadLastVod().first) }
        var agg by remember { mutableStateOf(app.stores.loadAggSearch()) }
        SheetFrame(onClose, widthTv = 0.66f) {
          Column(Modifier.fillMaxWidth().zxFocusTrap()) {
            SheetTitle("点播首页源 · ${sources.size}", "点一个设为点播页默认打开的源；删除要按两下")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(bottom = 10.dp)) {
                SmallAction("聚合搜索：" + if (agg) "开" else "关", highlight = agg, fr = firstFocus) { agg = !agg; app.stores.saveAggSearch(agg) }
                SmallAction(if (testing) "测速中…" else "一键测速") {
                    if (testing) return@SmallAction
                    testing = true
                    scope.launch {
                        try { SourceTester(app.repo.spider).testVodSources(sources.filter { it.enabled }) { id, st -> test[id] = st } } finally { testing = false }
                    }
                }
            }
            if (sources.isEmpty()) Text(app.vod.noSourceHint() ?: "还没有点播源", color = c.text3, fontSize = if (tv) 16.sp else 13.sp)
            val srcKeys = remember(sources) { FocusKeys.dedup(sources.map { it.id }) }
            Column(
                Modifier.fillMaxWidth().heightIn(max = if (tv) 520.dp else 380.dp)
                    .verticalScroll(rememberScrollState()).padding(vertical = 8.dp, horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                sources.forEachIndexed { i, s -> key(srcKeys[i]) {
                        val delFocus = remember { FocusRequester() }
                        if (focusDelAt == i) LaunchedEffect(focusDelAt, sources.size) { delFocus.requestFocusWhenReady(); focusDelAt = -1 }
                        val runnable = app.repo.isRunnable(s)
                        val sub = test[s.id]?.statusText()?.replace("✗", "×")
                            ?: listOfNotNull(
                                if (!runnable) app.repo.spider.unavailableReason else null,
                                if (!s.enabled) "已停用（点一下启用并设为首页）" else null,
                                if (s.kind == "api" && s.isXmlCms) "XML" else null,
                                if (!s.searchable) "不参与搜索" else null,
                            ).joinToString(" · ").ifBlank { s.api.removePrefix("pasted:").take(60) }
                        PickRow(s.name, sub, s.id == cur, statusColor(test[s.id]), dim = !runnable || !s.enabled, delFocus = delFocus, onPick = {
                            if (!runnable) { app.toast("${s.name}：${app.repo.spider.unavailableReason}"); return@PickRow }
                            if (!s.enabled) app.stores.setVodSourceEnabled(s.id, true)
                            app.vod.refreshSources()
                            val fresh = app.vod.sources.firstOrNull { it.id == s.id } ?: s
                            app.vod.selectSource(fresh)
                            cur = s.id
                            onClose()
                        }) {
                            val doomed = app.stores.loadVodSources().filter { it.id == s.id }
                            if (app.stores.deleteVodSources(setOf(s.id))) {
                                app.stores.pruneVodIdsFromMappings(setOf(s.id))
                                app.scope.launch { try { EngineCache.cleaner?.invoke(doomed) } catch (_: Throwable) { } }
                            }
                            sources = app.stores.loadVodSources().forThisPlatform()
                            app.vod.refreshSources()
                            app.vod.ensureStarted()
                            app.importTick++
                            afterDelete(i, sources.size)
                        }
                } }
            }
          }
        }
    } else {
        var subs by remember { mutableStateOf(app.stores.loadLiveSubs()) }
        var cur by remember { mutableStateOf(app.stores.loadLastLiveSub()) }
        SheetFrame(onClose, widthTv = 0.66f) {
          Column(Modifier.fillMaxWidth().zxFocusTrap()) {
            SheetTitle("直播首页订阅 · ${subs.size}", "点一个设为直播页默认的订阅；删除要按两下")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(bottom = 10.dp)) {
                SmallAction(if (testing) "测速中…" else "一键测速", fr = firstFocus) {
                    if (testing) return@SmallAction
                    testing = true
                    scope.launch { try { SourceTester(app.repo.spider).testLiveSubs(subs) { url, st -> test[url] = st } } finally { testing = false } }
                }
            }
            if (subs.isEmpty()) Text("还没有直播订阅", color = c.text3, fontSize = if (tv) 16.sp else 13.sp)
            val curIdx = subs.indexOfFirst { it.name == cur }
            val subKeys = remember(subs) { FocusKeys.dedup(subs.map { it.url }) }
            Column(
                Modifier.fillMaxWidth().heightIn(max = if (tv) 520.dp else 380.dp)
                    .verticalScroll(rememberScrollState()).padding(vertical = 8.dp, horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                subs.forEachIndexed { i, s -> key(subKeys[i]) {
                        val delFocus = remember { FocusRequester() }
                        if (focusDelAt == i) LaunchedEffect(focusDelAt, subs.size) { delFocus.requestFocusWhenReady(); focusDelAt = -1 }
                        val name = s.name.ifBlank { s.url }
                        // 打勾只标当前订阅那一条（同名订阅不全标）
                        PickRow(name, test[s.url]?.statusText()?.replace("✗", "×") ?: s.url, i == curIdx, statusColor(test[s.url]), dim = false, delFocus = delFocus, onPick = {
                            app.stores.saveLastLiveSub(s.name)
                            val st = app.liveState()
                            if (s.name in st.sourceNames) st.selectSource(s.name)
                            cur = s.name
                            onClose()
                        }) {
                            app.stores.deleteLiveSubsByUrls(listOf(s.url))
                            subs = app.stores.loadLiveSubs()
                            if (s.name == cur) { val next = subs.firstOrNull()?.name ?: ""; app.stores.saveLastLiveSub(next); cur = next }
                            app.liveState().reload()
                            app.importTick++
                            afterDelete(i, subs.size)
                        }
                } }
            }
          }
        }
    }
    // 初始焦点落在第一个动作上，向下即可到列表行。
    ZxInitialFocus(firstFocus, enabled = tv)
}

@Composable
private fun PickRow(title: String, sub: String, selected: Boolean, subColor: Color, dim: Boolean, delFocus: FocusRequester? = null, onPick: () -> Unit, onDelete: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 16.dp else 12.dp)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(
            Modifier.weight(1f).zxFocusable(shape, onPick, 1.02f, glow = false)
                .then(if (selected) Modifier.glassSelected(shape, c.accent.copy(alpha = 0.22f)) else Modifier.liquidGlass(shape, GlassLevel.Regular))
                .padding(horizontal = if (tv) 22.dp else 14.dp, vertical = if (tv) 12.dp else 9.dp)
        ) {
            Text(title + if (selected) "  ✓" else "", color = if (dim) c.text3 else c.text, fontSize = if (tv) 18.sp else 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotBlank()) Text(sub, color = subColor, fontSize = if (tv) 14.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        ConfirmAction("删除", delFocus, onDelete)
    }
}

// ---------------- 历史：导入历史（点一条重新导入） ----------------

@Composable
fun ImportHistoryDialog(mode: ImportMode, onClose: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val scope = rememberCoroutineScope()
    var history by remember { mutableStateOf(app.stores.loadImportHistory()) }
    // 当前生效配置：导入成功后立刻刷新，打勾标到新导入的那条（以前开弹窗时算一次，换了还标旧的）
    var current by remember { mutableStateOf(currentConfigOf(app.stores, live = mode == ImportMode.LIVE)) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var multi by remember { mutableStateOf<List<MultiRepoEntry>?>(null) }
    var importJob by remember { mutableStateOf<Job?>(null) }
    val firstFocus = remember { FocusRequester() }
    val multiFocus = remember { FocusRequester() }
    fun cancelImport() {
        importJob?.cancel()
        importJob = null
        busy = false
        msg = "已取消导入（取消前已导入的部分可能已生效）"
    }
    fun doImport(raw: String) {
        if (busy) return
        busy = true
        msg = "导入中…（点「取消导入」可停）"
        importJob = scope.launch {
            try {
                val r = importAndRefresh(app, raw)
                msg = r.message
                if (r is ImportOutcome.MultiRepo) multi = r.entries
                else if (r.ok || r is ImportOutcome.LiveOk) multi = null
                history = app.stores.loadImportHistory()
                current = currentConfigOf(app.stores, live = mode == ImportMode.LIVE)
            } catch (e: CancellationException) {
                msg = "已取消导入（取消前已导入的部分可能已生效）"
                history = app.stores.loadImportHistory()
                current = currentConfigOf(app.stores, live = mode == ImportMode.LIVE)
                throw e
            } finally { busy = false; importJob = null }
        }
    }
    ZxBackHandler(enabled = true) {
        when {
            busy -> cancelImport()
            multi != null -> {
                multi = null
                if (tv) scope.launch { firstFocus.requestFocusWhenReady() }
            }
            else -> onClose()
        }
    }
    SheetFrame(onClose, widthTv = 0.66f) {
      Column(Modifier.fillMaxWidth().zxFocusTrap()) {
        SheetTitle("导入历史", "点一条重新导入（换配置）")
        if (msg.isNotBlank()) Text(msg, color = c.text2, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(bottom = 8.dp))
        if (history.isEmpty()) Text("还没有导入过配置", color = c.text3, fontSize = if (tv) 16.sp else 13.sp)
        val historyKeys = remember(history) { FocusKeys.dedup(history) }
        val currentIdx = history.indexOf(current)
        Column(
            Modifier.fillMaxWidth().heightIn(max = if (tv) 460.dp else 340.dp)
                .verticalScroll(rememberScrollState()).padding(vertical = 8.dp, horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            history.forEachIndexed { i, raw -> key(historyKeys[i]) {
                val shape = RoundedCornerShape(if (tv) 16.dp else 12.dp)
                // 打勾只标当前生效的那一条（重复链接只标第一条）
                val sel = i == currentIdx
                Text(
                    configDisplay(raw) + if (sel) "  ✓" else "", color = c.text, fontSize = if (tv) 17.sp else 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().zxFocusable(shape, { doImport(raw) }, 1.02f, if (i == 0) firstFocus else null, glow = false)
                        .then(if (sel) Modifier.glassSelected(shape, c.accent.copy(alpha = 0.22f)) else Modifier.liquidGlass(shape, GlassLevel.Regular))
                        .padding(horizontal = if (tv) 22.dp else 14.dp, vertical = if (tv) 14.dp else 11.dp)
                )
            } }
        }
        multi?.let { entries ->
            Spacer(Modifier.height(14.dp))
            Text("多仓：选一条导入（共 ${entries.size} 条）", color = c.text, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            val entryKeys = remember(entries) { FocusKeys.dedup(entries.map { it.name + "|" + it.url }) }
            Column(
                Modifier.fillMaxWidth().heightIn(max = if (tv) 420.dp else 300.dp)
                    .verticalScroll(rememberScrollState()).padding(vertical = 8.dp, horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                entries.forEachIndexed { i, e -> key(entryKeys[i]) {
                    val shape = RoundedCornerShape(if (tv) 16.dp else 12.dp)
                    Column(
                        Modifier.fillMaxWidth().zxFocusable(shape, { doImport(e.url) }, 1.02f, if (i == 0) multiFocus else null, glow = false)
                            .liquidGlass(shape, GlassLevel.Regular)
                            .padding(horizontal = if (tv) 22.dp else 14.dp, vertical = if (tv) 12.dp else 9.dp)
                    ) {
                        Text(e.name, color = c.text, fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(e.url, color = c.text3, fontSize = if (tv) 13.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } }
            }
            ZxInitialFocus(multiFocus, enabled = tv, key = entries)
        }
        Spacer(Modifier.height(14.dp))
        ZxButton(
            if (busy) "取消导入" else "关闭", primary = false,
            onClick = { if (busy) cancelImport() else onClose() },
            focusRequester = if (history.isEmpty()) firstFocus else null,
        )
      }
    }
    ZxInitialFocus(firstFocus, enabled = tv)
}

// ---------------- 小部件（原 SourcesScreen 里的） ----------------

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

@Composable
internal fun SmallAction(text: String, highlight: Boolean = false, fr: FocusRequester? = null, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(50)
    Text(
        text, color = if (highlight) c.accent else c.text, fontSize = if (tv) 16.sp else 12.sp, fontWeight = FontWeight.Bold, maxLines = 1,
        modifier = Modifier.zxFocusable(shape, onClick, BUTTON_FOCUS_SCALE, fr, glow = false).liquidGlass(shape, GlassLevel.Clear)
            .then(if (tv) Modifier else Modifier.heightIn(min = 36.dp).wrapContentHeight())
            .padding(horizontal = if (tv) 18.dp else 12.dp, vertical = if (tv) 9.dp else 6.dp)
    )
}

/** fix11：删除要按两下（第一下“上膛”变「确认…」，焦点离开 / 3 秒后复位）。 */
@Composable
internal fun ConfirmAction(text: String, fr: FocusRequester? = null, onConfirm: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) { if (armed) { delay(3000); armed = false } }
    val shape = RoundedCornerShape(50)
    Text(
        if (armed) "确认$text" else text, color = if (armed) Color(0xFFFF8A80) else c.text2, fontSize = if (tv) 16.sp else 12.sp, fontWeight = FontWeight.Bold, maxLines = 1,
        modifier = Modifier.onFocusChanged { if (!it.hasFocus) armed = false }
            .zxFocusable(shape, { if (armed) { armed = false; onConfirm() } else armed = true }, BUTTON_FOCUS_SCALE, fr, glow = false)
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
