package com.linas.zxys.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBackIosNew
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.platform.AppInfo
import com.linas.zxys.platform.PlayerEngines
import com.linas.zxys.platform.platformName
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.home.Logo
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 设置：源与导入（fix16 式两行）、投屏与电视、关于。0.4.2 去掉「播放」「界面」「诊断」（崩溃日志仍在启动时自动弹出）。 */
@Composable
fun SettingsScreen(standalone: Boolean) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val first = remember { FocusRequester() }
    val liveFirst = remember { FocusRequester() }
    // 导入弹窗关掉后把焦点送回打开它的那一行（弹窗本身在 App 根部叠层，设置行一直在下面组合里、能直接 requestFocus）
    var opener by remember { mutableStateOf<FocusRequester?>(null) }
    var sheetWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(app.importSheet) {
        if (app.importSheet != null) sheetWasOpen = true
        else if (sheetWasOpen) {
            sheetWasOpen = false
            if (tv) { delay(150); runCatching { opener?.requestFocus() } }
        }
    }
    val pad = if (tv) 96.dp else 18.dp
    val scroll = rememberScrollState()
    Column(
        Modifier.fillMaxSize().background(if (standalone) c.page else Color.Transparent).gentleWheel(scroll).verticalScroll(scroll, flingBehavior = rememberZxFling())
            .padding(horizontal = pad)
            .padding(top = if (tv) (if (standalone) 44.dp else 132.dp) else 12.dp, bottom = if (tv) 60.dp else 120.dp)
            .then(if (tv) Modifier.widthIn(max = 1300.dp) else Modifier)
    ) {
        if (standalone) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconCircle(Icons.Outlined.ArrowBackIosNew, { app.pop() })
                Spacer(Modifier.width(20.dp))
                Text("设置", color = c.text, fontSize = if (tv) 40.sp else 24.sp, fontWeight = FontWeight.Black)
            }
            Spacer(Modifier.height(if (tv) 36.dp else 18.dp))
        } else if (!tv) {
            Text("我的", color = c.text, fontSize = 24.sp, fontWeight = FontWeight.Black, modifier = Modifier.padding(bottom = 16.dp))
        }

        // 0.4.2：导入改回安卓旧版 fix16（OK 影视式）——点播 / 直播各一行 + 🏠 首页源 + ⟲ 历史，点行开导入弹窗；
        // 点播源 / 直播订阅列表收进 🏠 里。用户 2026-12-11：设置里不要「播放」「界面」「诊断」三块。
        val tick = app.importTick
        val vodUrl = remember(tick, app.importSheet) { currentConfigOf(app.stores, live = false) }
        val liveUrl = remember(tick, app.importSheet) { currentConfigOf(app.stores, live = true) }
        Group("源与导入") {
            OkImportRow("点播", vodUrl, first,
                onOpen = { opener = first; app.openImport(ImportSheetKind.Import, ImportMode.VOD) },
                onHome = { opener = first; app.openImport(ImportSheetKind.Home, ImportMode.VOD) },
                onHistory = { opener = first; app.openImport(ImportSheetKind.History, ImportMode.VOD) })
            OkImportRow("直播", liveUrl, liveFirst,
                onOpen = { opener = liveFirst; app.openImport(ImportSheetKind.Import, ImportMode.LIVE) },
                onHome = { opener = liveFirst; app.openImport(ImportSheetKind.Home, ImportMode.LIVE) },
                onHistory = { opener = liveFirst; app.openImport(ImportSheetKind.History, ImportMode.LIVE) })
        }
        // 0.4.9：播放内核（用户要求加回这一项）：系统原生默认，播不了自动换备用
        if (com.linas.zxys.platform.NativePlayers.factory != null) Group("播放") {
            SettingRow(
                "播放内核",
                "系统原生（${com.linas.zxys.platform.nativePlayerName()}）更省电更流畅；播不了会自动换备用（${com.linas.zxys.platform.backupPlayerName()}）",
                app.playerKernel.label,
            ) {
                val next = if (app.playerKernel == com.linas.zxys.platform.PlayerKernel.Native) com.linas.zxys.platform.PlayerKernel.Backup else com.linas.zxys.platform.PlayerKernel.Native
                app.changePlayerKernel(next)
                app.toast("默认播放内核：${next.label}")
            }
        } else com.linas.zxys.platform.NativePlayers.unavailableReason?.let { why ->
            // 0.4.15：本机系统原生内核用不了（如天猫魔盒 YunOS 旧组件冲突）：只说一句原因，不放假开关
            Group("播放") {
                SettingRow("播放内核", why, com.linas.zxys.platform.backupPlayerName(), onClick = null)
            }
        }
        // 本期：配置导出/导入（一个 JSON：源+订阅、收藏、历史/断点、设置；不含钥匙串秘密）
        Group("备份") {
            val scope = rememberCoroutineScope()
            SettingRow(
                "导出配置到文件",
                "源地址/订阅地址都在里面，请妥善保管、不要外传",
                "导出",
            ) {
                val saver = com.linas.zxys.platform.BackupFiles.saveText
                if (saver == null) app.toast("此平台暂未接入系统保存入口（安卓可用）")
                else scope.launch {
                    val ok = runCatching { saver("zxys-backup.json", app.stores.exportBackupJson()) }.getOrDefault(false)
                    app.toast(if (ok) "配置已导出" else "导出已取消")
                }
            }
            SettingRow(
                "导入配置（合并）",
                "默认：把文件里的源/收藏/历史并进来，同键以文件为准，其余保留",
                "导入",
            ) {
                val opener = com.linas.zxys.platform.BackupFiles.openText
                if (opener == null) app.toast("此平台暂未接入系统打开入口（安卓可用）")
                else scope.launch {
                    val text = runCatching { opener() }.getOrNull()
                    if (text != null) {
                        val msg = runCatching { app.stores.importBackupJson(text, replace = false) }
                        app.toast(msg.getOrElse { "导入失败：${it.message ?: "文件不对"}" })
                        if (msg.isSuccess) app.importTick++
                    }
                }
            }
            SettingRow(
                "导入配置（替换）",
                "用文件覆盖本机同类数据（文件里没有的项不动）",
                "替换",
            ) {
                val opener = com.linas.zxys.platform.BackupFiles.openText
                if (opener == null) app.toast("此平台暂未接入系统打开入口（安卓可用）")
                else scope.launch {
                    val text = runCatching { opener() }.getOrNull()
                    if (text != null) {
                        val msg = runCatching { app.stores.importBackupJson(text, replace = true) }
                        app.toast(msg.getOrElse { "导入失败：${it.message ?: "文件不对"}" })
                        if (msg.isSuccess) app.importTick++
                    }
                }
            }
        }
        // 0.4.17：parses 解析接口（旧版 12.52 同款）：默认五条开关 + 导入的列表可逐条删
        Group("解析接口") {
            var defaultsOn by remember { mutableStateOf(app.stores.loadParseDefaultsEnabled()) }
            var imported by remember(app.importTick) { mutableStateOf(app.stores.loadParseApis()) }
            SettingRow(
                "默认解析线路",
                "会员站链接（爱奇艺/腾讯/优酷/芒果）先过解析再播；关掉就只用导入配置里带的 parses",
                if (defaultsOn) "已开" else "已关",
            ) {
                defaultsOn = !defaultsOn
                app.stores.saveParseDefaultsEnabled(defaultsOn)
            }
            if (imported.isEmpty()) {
                SettingRow("导入的解析接口", "还没有；导入带 parses 的接口配置后会出现在这里", "", onClick = null)
            } else {
                imported.forEach { api ->
                    SettingRow(
                        api.name.ifBlank { "解析接口" },
                        "type ${api.type} · ${api.url}",
                        "删除",
                    ) {
                        app.stores.removeParseApi(api.url)
                        imported = app.stores.loadParseApis()
                        app.toast("已删除解析接口：${api.name}")
                    }
                }
            }
        }
        Group("投屏与电视") {
            CastSettings()
        }
        Group("关于") {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                Logo(big = tv)
                Text("  在线影视 · 统一版", color = c.text2, fontSize = if (tv) 20.sp else 14.sp)
            }
            InfoLine("版本", "${AppInfo.VERSION_NAME}（${AppInfo.VERSION_CODE}）")
            // 0.4.11：检查更新（安卓下载后系统安装器覆盖装；iOS / 电脑打开下载页）
            SettingRow(
                "检查更新",
                app.updateStatus.ifBlank { if (com.linas.zxys.data.SelfUpdate.canSelfInstall) "从 GitHub 下载新版并覆盖安装（启动时每天自动查一次）" else "有新版时提示并打开下载页（启动时每天自动查一次）" },
                if (app.updateBusy) "…" else "检查",
            ) { app.checkUpdate(manual = true) }
            InfoLine("平台", platformName())
            InfoLine("播放内核", if (com.linas.zxys.platform.NativePlayers.factory != null) "系统原生（${com.linas.zxys.platform.nativePlayerName()}）+ 备用（${com.linas.zxys.platform.backupPlayerName()}）" else com.linas.zxys.platform.backupPlayerName())
            // 0.4.2：非安卓端 jar/py 一律隐藏（不提）
            if (com.linas.zxys.data.PlatformProfile.showsEngineSources) InfoLine("jar / py 源", if (app.repo.spider.supportsJar) "本机可用" else app.repo.spider.unavailableReason)
            InfoLine("说明", "纯外壳：不带内置源、不登录，源和订阅只存本机")
        }
    }
    if (standalone && tv) LaunchedEffect(Unit) { delay(120); runCatching { first.requestFocus() } }
}

@Composable
fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    Text(title, color = c.accent, fontSize = if (tv) 18.sp else 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp, modifier = Modifier.padding(top = if (tv) 26.dp else 16.dp, bottom = 10.dp))
    Column(verticalArrangement = Arrangement.spacedBy(if (tv) 10.dp else 8.dp), content = content)
}

@Composable
fun SettingRow(title: String, sub: String, value: String, fr: FocusRequester? = null, onClick: (() -> Unit)?) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(if (tv) 18.dp else 14.dp)
    Row(
        // 0.2.8：液态玻璃；只读项（「固定」）不再可点、不抢焦点
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.zxFocusable(shape, onClick, 1.02f, fr, glow = false) else Modifier)
            .liquidGlass(shape, if (onClick != null) GlassLevel.Regular else GlassLevel.Clear)
            .padding(horizontal = if (tv) 28.dp else 16.dp, vertical = if (tv) 20.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = c.text, fontSize = if (tv) 21.sp else 15.sp, fontWeight = FontWeight.Bold)
            if (sub.isNotBlank()) Text(sub, color = c.text3, fontSize = if (tv) 15.sp else 13.sp, modifier = Modifier.padding(top = 4.dp))
        }
        if (value.isNotBlank()) Text(
            if (onClick != null && value != "已开" && value != "已关") "$value ›" else value, color = if (value == "已开") c.accent else c.text2, fontSize = if (tv) 18.sp else 13.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 16.dp)
        )
    }
}

@Composable
private fun InfoLine(k: String, v: String) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    Row(Modifier.padding(vertical = 4.dp)) {
        Text(k, color = c.text3, fontSize = if (tv) 17.sp else 13.sp, modifier = Modifier.width(if (tv) 160.dp else 90.dp))
        Text(v, color = c.text2, fontSize = if (tv) 17.sp else 13.sp)
    }
}

/** 4期：投屏（ZXYS Cast）接收端开关、扫码连接、配对管理、电视当引擎、电视工具箱入口。 */
@Composable
private fun CastSettings() {
    val app = LocalApp.current
    val R = com.linas.zxys.ui.cast.CastReceiver
    val running by R.running.collectAsState()
    val clients by R.clients.collectAsState()
    var showQr by remember { mutableStateOf(false) }
    if (R.supported) {
        var recvOn by remember { mutableStateOf(R.isOnFor(app)) }
        val addr = remember(running) { if (running) R.address() else "" }
        SettingRow(
            "允许被投屏（本机当电视）",
            if (running) "壳投屏已开 · ${R.tvName()} · ${addr.ifBlank { "端口 9958" }}" + (if (clients.isNotEmpty()) " · 已连：" + clients.joinToString("、") else "")
            else if (recvOn && R.lastError.isNotBlank()) "开启失败：${R.lastError}" else "手机 / 电脑可把影片投到这台设备、遥控它" + (if (com.linas.zxys.data.PlatformProfile.showsEngineSources) "、借它跑 jar/py 源" else ""),
            if (recvOn) "已开" else "已关"
        ) {
            recvOn = !recvOn
            val on = recvOn
            app.scope.launch { if (!R.setEnabled(app, on) && on) app.toast("开启失败：" + R.lastError) }
        }
        if (running && com.linas.zxys.data.CrashLog.qrMatrix != null) {
            SettingRow("扫码连接这台电视", "手机系统相机扫二维码，直接打开壳并找到这台电视（含工具箱的 ADB 地址）", "显示") { showQr = true }
        }
        var paired by remember { mutableStateOf(com.linas.zxys.cast.Cast.store.load().clients.size) }
        SettingRow("已配对的设备", if (paired > 0) "$paired 台可免确认投屏；清除后再连要在电视上重新确认" else "还没有设备配对过", if (paired > 0) "清除" else "") {
            if (paired > 0) { R.revokeAll(); paired = 0; app.toast("已清除配对") }
        }
    }
    SettingRow("投到电视 / 遥控", "找同一 WiFi 下装了壳的电视", "打开") { app.openCast() }
    if (app.repo.spider is com.linas.zxys.cast.TvBackedSpiderEngine && com.linas.zxys.data.PlatformProfile.showsEngineSources) {
        var useTv by remember { mutableStateOf(com.linas.zxys.cast.Cast.store.load().useTvEngine) }
        val avail by com.linas.zxys.cast.Cast.engineAvailable.collectAsState()
        SettingRow(
            "电视当引擎（jar / py 源）",
            "本机跑不了 jar/py 源时，借已配对的安卓电视运行（同一 WiFi）。现在：" + if (avail) "已连上电视，可用" else "没连上电视，这类源灰显",
            if (useTv) "已开" else "已关"
        ) {
            useTv = !useTv
            com.linas.zxys.cast.Cast.setUseTvEngine(useTv)
        }
    }
    SettingRow("电视工具箱", "WiFi ADB：一键装/升级壳、装 APK、应用管理、遥控、发文字、重启", "进入") { app.push(Route.Toolbox) }
    if (showQr) {
        val text = remember { R.qrText() }
        val m = remember(text) { if (text.isBlank()) null else com.linas.zxys.data.CrashLog.qrMatrix?.invoke(text) }
        com.linas.zxys.ui.cast.QrSheet("手机扫码连接这台电视", "用手机系统相机或扫码 app 扫；手机要装壳、和电视在同一个 WiFi。\n$text", m) { showQr = false }
    }
}
