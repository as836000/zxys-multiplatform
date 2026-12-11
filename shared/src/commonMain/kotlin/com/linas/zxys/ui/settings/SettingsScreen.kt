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

private val SPEEDS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
private val BACKDROP_NAMES = listOf("关闭", "暗", "标准", "亮")

/** 设置：源与导入入口、播放器相关、界面（焦点描边）、版本信息。 */
@Composable
fun SettingsScreen(standalone: Boolean) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    var agg by remember { mutableStateOf(app.stores.loadAggSearch()) }
    var speed by remember { mutableStateOf(app.stores.loadPlaySpeed()) }
    val first = remember { FocusRequester() }
    val engineName = remember { runCatching { PlayerEngines.create(false).also { it.release() }.name }.getOrDefault("—") }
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

        Group("源与导入") {
            SettingRow("导入配置 / 源管理", "点播源、直播订阅、导入历史、源测速、扫码推送", "进入", first) { app.push(Route.Sources) }
        }
        Group("播放") {
            SettingRow("去插播广告", "点播起播前去掉 m3u8 里的插播广告段（播放页「去广告」胶囊同一个开关）", if (app.adFilterOn) "已开" else "已关") { app.changeAdFilter(!app.adFilterOn) }
            SettingRow("聚合搜索", "开：搜所有参与搜索的源；关：只搜当前源", if (agg) "已开" else "已关") { agg = !agg; app.stores.saveAggSearch(agg) }
            SettingRow("默认倍速", "播放页里改的倍速也会记住", formatSpeed(speed)) {
                val i = SPEEDS.indexOf(speed)
                speed = SPEEDS[(if (i < 0) 1 else i + 1) % SPEEDS.size]
                app.stores.savePlaySpeed(speed)
            }
            SettingRow("起播判死 / 卡死恢复", "35 秒没起播且 20 秒无动静才算失败；卡 7 秒软恢复、再 8 秒原地重开（fix16 参数）", "固定", onClick = null)
            SettingRow("失败换线", "同地址重试一次 → 同源换下一条线路，不自动换到别的源", "固定", onClick = null)
        }
        Group("界面") {
            SettingRow("焦点细白描边", "关掉就是纯放大 + 柔光", if (app.focusOutline) "已开" else "已关") { app.changeFocusOutline(!app.focusOutline) }
            // 0.3.1：背景图亮度（点一下换一档：标准 → 亮 → 关 → 暗 → 标准）
            SettingRow("背景图", "原创科幻背景（夜幕琥珀）；觉得晃眼就调暗或关掉", BACKDROP_NAMES[app.backdropLevel.coerceIn(0, 3)]) {
                app.changeBackdrop(when (app.backdropLevel) { 2 -> 3; 3 -> 0; 0 -> 1; else -> 2 })
            }
        }
        Group("投屏与电视") {
            CastSettings()
        }
        Group("诊断") {
            // 0.3.1：jar 自带原生库（弹幕 danMugo 等）默认隔离；只在有 jar 引擎的平台（安卓）显示
            com.linas.zxys.data.CrashLog.jarNativeInfo?.let { infoFn ->
                var allowNative by remember { mutableStateOf(com.linas.zxys.data.CrashLog.allowJarNative) }
                val info = remember { runCatching { infoFn() }.getOrDefault("") }
                SettingRow(
                    "允许 jar 原生库（可能闪退）",
                    if (allowNative) "已放行 jar 自带的全部原生库：弹幕等附加功能可用，但在转译环境（蓝叠等）可能闪退"
                    else "$info。打开后不再隔离（下次加载 jar 生效）",
                    if (allowNative) "已开" else "已关"
                ) {
                    allowNative = !allowNative
                    com.linas.zxys.data.CrashLog.allowJarNative = allowNative
                    app.toast(if (allowNative) "已允许 jar 原生库，闪退的话再关掉" else "已恢复默认隔离")
                }
            }
            SettingRow("上次崩溃日志", "闪退后下次启动会自动弹出；这里可以再看、复制或扫码", if (com.linas.zxys.data.CrashLog.lastCrash() != null) "查看" else "没有") {
                val t = com.linas.zxys.data.CrashLog.lastCrash() ?: com.linas.zxys.data.CrashLog.lastError()
                if (t == null) app.toast("没有崩溃记录") else app.crashText = t
            }
        }
        Group("关于") {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                Logo(big = tv)
                Text("  在线影视 · 统一版", color = c.text2, fontSize = if (tv) 20.sp else 14.sp)
            }
            InfoLine("版本", "${AppInfo.VERSION_NAME}（${AppInfo.VERSION_CODE}）")
            InfoLine("平台", platformName())
            InfoLine("播放内核", engineName)
            InfoLine("jar / py 源", if (app.repo.spider.supportsJar) "本机可用" else app.repo.spider.unavailableReason)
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
            if (sub.isNotBlank()) Text(sub, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(top = 4.dp))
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
            if (running) "ZXYS Cast 已开 · ${R.tvName()} · ${addr.ifBlank { "端口 9958" }}" + (if (clients.isNotEmpty()) " · 已连：" + clients.joinToString("、") else "")
            else if (recvOn && R.lastError.isNotBlank()) "开启失败：${R.lastError}" else "手机 / 电脑可把影片投到这台设备、遥控它、借它跑 jar/py 源",
            if (recvOn) "已开" else "已关"
        ) {
            recvOn = !recvOn
            val on = recvOn
            app.scope.launch { if (!R.setEnabled(app, on) && on) app.toast("开启失败：" + R.lastError) }
        }
        if (running && com.linas.zxys.data.CrashLog.qrMatrix != null) {
            SettingRow("扫码连接这台电视", "手机系统相机扫二维码，直接打开 ZXYS 并找到这台电视（含工具箱的 ADB 地址）", "显示") { showQr = true }
        }
        var paired by remember { mutableStateOf(com.linas.zxys.cast.Cast.store.load().clients.size) }
        SettingRow("已配对的设备", if (paired > 0) "$paired 台可免确认投屏；清除后再连要在电视上重新确认" else "还没有设备配对过", if (paired > 0) "清除" else "") {
            if (paired > 0) { R.revokeAll(); paired = 0; app.toast("已清除配对") }
        }
    }
    SettingRow("投到电视 / 遥控", "找同一 WiFi 下装了 ZXYS 的电视", "打开") { app.openCast() }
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
    SettingRow("电视工具箱", "WiFi ADB：一键装/升级 ZXYS、装 APK、应用管理、截图、遥控、发文字、重启", "进入") { app.push(Route.Toolbox) }
    if (showQr) {
        val text = remember { R.qrText() }
        val m = remember(text) { if (text.isBlank()) null else com.linas.zxys.data.CrashLog.qrMatrix?.invoke(text) }
        com.linas.zxys.ui.cast.QrSheet("手机扫码连接这台电视", "用手机系统相机或扫码 app 扫；手机要装 ZXYS、和电视在同一个 WiFi。\n$text", m) { showQr = false }
    }
}
