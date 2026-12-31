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
import com.linas.zxys.platform.platformName
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.Route
import com.linas.zxys.ui.home.Logo
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.launch

/** 设置：源与导入（fix16 式两行）、投屏与电视、关于。0.4.2 去掉「播放」「界面」「诊断」（崩溃日志仍在启动时自动弹出）。 */
@Composable
fun SettingsScreen(standalone: Boolean) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val first = remember { FocusRequester() }
    val liveFirst = remember { FocusRequester() }
    val vodHome = remember { FocusRequester() }
    val vodHistory = remember { FocusRequester() }
    val liveHome = remember { FocusRequester() }
    val liveHistory = remember { FocusRequester() }
    // 导入弹窗关掉后把焦点送回打开它的那个按钮（行 / 首页 / 历史各自记明确的 FocusRequester，逐帧重试送达）
    var opener by remember { mutableStateOf<FocusRequester?>(null) }
    var sheetWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(app.importSheet) {
        if (app.importSheet != null) sheetWasOpen = true
        else if (sheetWasOpen) {
            sheetWasOpen = false
            if (tv) opener?.requestFocusWhenReady()
        }
    }
    // 设置页没海报：清掉海报背景露出默认壁纸
    LaunchedEffect(Unit) { app.updatePosterBg("") }
    val pad = if (tv) 96.dp else 18.dp
    val scroll = rememberScrollState()
    val ime = rememberZxIme()
    Column(
        Modifier.fillMaxSize().background(if (standalone) c.page else Color.Transparent).zxDismissImeOnBlankTap(ime).gentleWheel(scroll).verticalScroll(scroll, flingBehavior = rememberZxFling())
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
            OkImportRow("点播", vodUrl, first, vodHome, vodHistory,
                onOpen = { opener = first; app.openImport(ImportSheetKind.Import, ImportMode.VOD) },
                onHome = { opener = vodHome; app.openImport(ImportSheetKind.Home, ImportMode.VOD) },
                onHistory = { opener = vodHistory; app.openImport(ImportSheetKind.History, ImportMode.VOD) })
            OkImportRow("直播", liveUrl, liveFirst, liveHome, liveHistory,
                onOpen = { opener = liveFirst; app.openImport(ImportSheetKind.Import, ImportMode.LIVE) },
                onHome = { opener = liveHome; app.openImport(ImportSheetKind.Home, ImportMode.LIVE) },
                onHistory = { opener = liveHistory; app.openImport(ImportSheetKind.History, ImportMode.LIVE) })
        }
        // 0.4.20：多端同步源地址（Lin 定局域网直连）：电视接收、手机扫码直推
        Group("多端同步") {
            SyncSettings()
        }
        // 播放内核：默认先播哪个由平台定（Windows / 安卓 0.4.28 起默认备用，Mac / iOS 默认系统原生；用户选过以存档为准），播不了自动换另一个
        Group("播放") {
            if (com.linas.zxys.platform.NativePlayers.factory != null) {
                SettingRow(
                    "播放内核",
                    "默认先播「${app.playerKernel.label}」；播不了会自动换另一个内核（系统原生 ${com.linas.zxys.platform.nativePlayerName()} / 备用 ${com.linas.zxys.platform.backupPlayerName()}）",
                    app.playerKernel.label,
                ) {
                    val next = if (app.playerKernel == com.linas.zxys.platform.PlayerKernel.Native) com.linas.zxys.platform.PlayerKernel.Backup else com.linas.zxys.platform.PlayerKernel.Native
                    app.changePlayerKernel(next)
                    app.toast("默认播放内核：${next.label}")
                }
            } else {
                // 本机只有备用内核（系统原生用不了或本平台没注入）：只说一句原因，不放假开关
                SettingRow(
                    "播放内核",
                    com.linas.zxys.platform.NativePlayers.unavailableReason ?: "本机只有备用内核",
                    com.linas.zxys.platform.backupPlayerName(), onClick = null,
                )
            }
            // 画质增强：高质量缩放+轻锐化（MPV/VLC 内核生效；ExoPlayer/AVPlayer 直出画面无滤镜管线）。
            // 默认关，盒子性能敏感；开了下次起播生效，卡就关掉。
            // 音量均衡：默认开（采集/直播音量忽大忽小）；VLC/MPV 滤镜 + 安卓 Exo 系统均衡，AVPlayer/桌面原生不生效。
            SettingRow(
                "音量均衡",
                "响的压低、小的拉高，点播直播都管；备用内核和安卓系统原生内核生效，AVPlayer 与桌面系统原生不生效（切备用内核）",
                if (app.audioNormalize) "已开" else "已关", toggle = app.audioNormalize,
            ) {
                app.changeAudioNormalize(!app.audioNormalize)
                app.toast(if (app.audioNormalize) "音量均衡已开，下次起播生效" else "音量均衡已关")
            }
            SettingRow(
                "去广告",
                "按导入配置的广告域名名单拦，插播段只删证据明确的短段；播出问题就关掉",
                if (app.adFilterOn) "已开" else "已关", toggle = app.adFilterOn,
            ) {
                app.changeAdFilter(!app.adFilterOn)
                app.toast(if (app.adFilterOn) "去广告已开，下次起播生效" else "去广告已关")
            }
            SettingRow(
                "画质增强（超分/锐化）",
                "低清片放大更锐：MPV 高质量缩放、VLC 锐化滤镜；系统原生内核不生效。费性能，盒子卡就关",
                if (app.videoEnhance) "已开" else "已关", toggle = app.videoEnhance,
            ) {
                app.changeVideoEnhance(!app.videoEnhance)
                app.toast(if (app.videoEnhance) "画质增强已开，下次起播生效" else "画质增强已关")
            }
        }
        // 0.4.18：解析接口区藏起来不显示（Lin 定）；解析功能保留，默认线路照常工作
        Group("投屏与电视") {
            CastSettings()
        }
        Group("关于") {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                Logo(big = tv)
                Text("  在线影视 · 统一版", color = c.text2, fontSize = if (tv) 20.sp else 14.sp)
            }
            InfoLine("版本", "${AppInfo.VERSION_NAME}（${AppInfo.VERSION_CODE}）")
            InfoLine("本版标记", "12-31：洛雪搜歌+界面细化")
            // 0.4.11：检查更新（安卓下载后系统安装器覆盖装；iOS / 电脑打开下载页）
            SettingRow(
                "检查更新",
                app.updateStatus.ifBlank { if (com.linas.zxys.data.SelfUpdate.canSelfInstall) "从 GitHub 下载新版并覆盖安装（启动时每天自动查一次）" else "有新版时提示并打开下载页（启动时每天自动查一次）" },
                if (app.updateBusy) "检查中…" else "检查",
                onClick = if (app.updateBusy) null else ({ app.checkUpdate(manual = true) }),
            )
            InfoLine("平台", platformName())
            // 播放内核只在上面「播放」组一行显示，关于里不再重复一行
            // 0.4.2：非安卓端 jar/py 一律隐藏（不提）
            if (com.linas.zxys.data.PlatformProfile.showsEngineSources || com.linas.zxys.data.PlatformProfile.showsPySources)
                InfoLine("jar / py 源", when {
                    app.repo.spider.supportsJar && app.repo.spider.supportsPy -> "本机可用"
                    app.repo.spider.supportsPy -> "py 本机可用，jar 借电视"
                    else -> app.repo.spider.unavailableReason
                })
            InfoLine("说明", "纯外壳：不带内置源、不登录，源和订阅只存本机")
        }
    }
    ZxInitialFocus(first, enabled = tv)
}

@Composable
fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    Text(title, color = c.accent, fontSize = if (tv) 18.sp else 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp, modifier = Modifier.padding(top = if (tv) 26.dp else 16.dp, bottom = 10.dp))
    Column(verticalArrangement = Arrangement.spacedBy(if (tv) 10.dp else 8.dp), content = content)
}

@Composable
fun SettingRow(title: String, sub: String, value: String, fr: FocusRequester? = null, toggle: Boolean? = null, onClick: (() -> Unit)?) {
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
        if (toggle != null) {
            // 开关行画真开关控件（整行可点切换，控件本身不单独占焦点）
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp)) {
                Text(if (toggle) "已开" else "已关", color = if (toggle) c.accent else c.text3, fontSize = if (tv) 16.sp else 12.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(10.dp))
                Box(
                    Modifier.width(if (tv) 58.dp else 46.dp).height(if (tv) 32.dp else 26.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (toggle) c.accent else Color.White.copy(alpha = 0.16f))
                        .border(1.dp, Color.White.copy(alpha = if (toggle) 0.35f else 0.22f), RoundedCornerShape(50))
                        .padding(3.dp),
                    contentAlignment = if (toggle) Alignment.CenterEnd else Alignment.CenterStart,
                ) {
                    Box(Modifier.size(if (tv) 24.dp else 18.dp).clip(RoundedCornerShape(50)).background(Color.White))
                }
            }
        } else if (value.isNotBlank()) Text(
            if (onClick != null) "$value ›" else value, color = c.text2, fontSize = if (tv) 18.sp else 13.sp, fontWeight = FontWeight.Bold,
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
            if (recvOn) "已开" else "已关", toggle = recvOn
        ) {
            recvOn = !recvOn
            val on = recvOn
            app.scope.launch { if (!R.setEnabled(app, on) && on) app.toast("开启失败：" + R.lastError) }
        }
        if (running && com.linas.zxys.data.CrashLog.qrMatrix != null) {
            SettingRow("扫码连接这台电视", "手机系统相机扫二维码，直接打开壳并找到这台电视（含工具箱的 ADB 地址）", "显示") { showQr = true }
        }
        var paired by remember { mutableStateOf(com.linas.zxys.cast.Cast.store.load().clients.size) }
        var confirmClear by remember { mutableStateOf(false) }
        LaunchedEffect(confirmClear) {
            if (confirmClear) { kotlinx.coroutines.delay(4000); confirmClear = false }
        }
        SettingRow(
            "已配对的设备",
            when {
                paired == 0 -> "还没有设备配对过"
                confirmClear -> "再点一次确认清除 $paired 台配对，清除后再连要在电视上重新确认"
                else -> "$paired 台可免确认投屏；清除后再连要在电视上重新确认"
            },
            if (paired > 0) (if (confirmClear) "确认清除" else "清除") else "",
            onClick = if (paired == 0) null else ({
                if (confirmClear) {
                    confirmClear = false; R.revokeAll(); paired = 0; app.toast("已清除配对")
                } else confirmClear = true
            }),
        )
    }
    SettingRow("投到电视 / 遥控", "找同一 WiFi 下装了壳的电视", "打开") { app.openCast() }
    if (app.repo.spider is com.linas.zxys.cast.TvBackedSpiderEngine && com.linas.zxys.data.PlatformProfile.showsEngineSources) {
        var useTv by remember { mutableStateOf(com.linas.zxys.cast.Cast.store.load().useTvEngine) }
        val avail by com.linas.zxys.cast.Cast.engineAvailable.collectAsState()
        SettingRow(
            "电视当引擎（jar / py 源）",
            "本机跑不了 jar/py 源时，借已配对的安卓电视运行（同一 WiFi）。现在：" + if (avail) "已连上电视，可用" else "没连上电视，这类源灰显",
            if (useTv) "已开" else "已关", toggle = useTv
        ) {
            useTv = !useTv
            com.linas.zxys.cast.Cast.setUseTvEngine(useTv)
        }
    }
    SettingRow("电视工具箱", "WiFi ADB：一键装/升级壳、装 APK、应用管理、遥控、发文字、重启", "进入") { app.push(Route.Toolbox) }
    // 扫码弹窗关掉后焦点送回打开它的那一行
    rememberDialogFocusReturn(showQr, enabled = LocalZxLayout.current.tv)
    if (showQr) {
        val text = remember { R.qrText() }
        val m = remember(text) { if (text.isBlank()) null else com.linas.zxys.data.CrashLog.qrMatrix?.invoke(text) }
        com.linas.zxys.ui.cast.QrSheet("手机扫码连接这台电视", "用手机系统相机或扫码 app 扫；手机要装壳、和电视在同一个 WiFi。\n$text", m) { showQr = false }
    }
}
