package com.linas.zxys.ui.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.adb.AdbConnection
import com.linas.zxys.adb.AdbText
import com.linas.zxys.adb.AdbDevice
import com.linas.zxys.adb.InstallText
import com.linas.zxys.adb.TvAbi
import com.linas.zxys.adb.DeviceOwnerKind
import com.linas.zxys.adb.ApkSource
import com.linas.zxys.adb.TvToolbox
import com.linas.zxys.platform.FilePicker
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.cast.DeviceRow
import com.linas.zxys.ui.cast.GlassField
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 4期：电视工具箱（照搬 AtvBox：扫 5555 / 手输 IP / 记住设备；装 APK、一键装/升级 ZXYS；应用列表 打开/卸载；
 * 重启；遥控键（0.4.8 收进浮动按钮）；发文字。0.4.8 去掉截图）。ADB 协议纯 Kotlin（commonMain），手机 / 电脑 / iOS 同一份。
 */
@Composable
fun ToolboxScreen() {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val scope = rememberCoroutineScope()
    val saved by TvToolbox.devices.collectAsState()
    var found by remember { mutableStateOf<List<AdbDevice>>(emptyList()) }
    var scanText by remember { mutableStateOf("") }
    var manual by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<AdbDevice?>(saved.firstOrNull()) }
    var conn by remember { mutableStateOf<AdbConnection?>(null) }
    var busy by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    val back = remember { FocusRequester() }
    val pad = if (tv) 96.dp else 18.dp

    fun act(label: String, block: suspend (AdbConnection) -> String?) {
        if (busy.isNotBlank()) { app.toast("正在$busy，稍等"); return }
        val d = selected ?: return app.toast("先选一台设备")
        scope.launch {
            busy = label
            msg = ""
            try {
                val cn = conn?.takeIf { it.isConnected } ?: run {
                    msg = "正在连接电视…"
                    TvToolbox.connect(d) { msg = "请在电视上点「允许」（勾选「始终允许」，以后不用再点）" }.also { conn = it }
                }
                msg = ""
                block(cn)?.let { msg = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                msg = "$label 失败：" + (e.message ?: e::class.simpleName ?: "")
                if (label == "按键") app.toast(msg)
                if (conn?.isConnected != true) conn = null
            } finally {
                busy = ""
            }
        }
    }

    fun select(d: AdbDevice) {
        if (selected?.key != d.key) { conn = null; msg = "" }
        selected = d
        act("连接") { cn -> "已连接 ${cn.model.ifBlank { d.host }}" }
    }

    val scroll = rememberScrollState()
    Box(Modifier.fillMaxSize()) {
    Column(
        Modifier.fillMaxSize().background(c.page).imePadding().gentleWheel(scroll).verticalScroll(scroll, flingBehavior = rememberZxFling())
            .padding(horizontal = pad).padding(top = if (tv) 44.dp else 12.dp, bottom = if (tv) 60.dp else 120.dp)
            .then(if (tv) Modifier.widthIn(max = 1500.dp) else Modifier)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconCircle(Icons.Outlined.ArrowBackIosNew, { app.pop() }, focusRequester = back)
            Spacer(Modifier.width(20.dp))
            Column {
                Text("电视工具箱", color = c.text, fontSize = if (tv) 40.sp else 24.sp, fontWeight = FontWeight.Black)
                Text(com.linas.zxys.adb.AdbHelp.HINT, color = c.text2, fontSize = if (tv) 20.sp else 13.sp)
            }
        }
        Spacer(Modifier.height(if (tv) 24.dp else 14.dp))

        // ---------------- 设备 ----------------
        SectionLabel("设备")
        val all = (saved + found.filter { f -> saved.none { it.key == f.key } })
        if (all.isEmpty()) Text("还没有设备：扫描局域网，或手动输入电视 IP。", color = c.text3, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(bottom = 8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(if (tv) 10.dp else 8.dp)) {
            all.forEach { d ->
                val isSel = selected?.key == d.key
                DeviceRow(
                    title = d.label, sub = d.key + (if (d.model.isNotBlank() && d.name.isNotBlank()) " · ${d.model}" else "") + if (saved.any { it.key == d.key }) " · 已记住" else " · 扫描到",
                    action = when {
                        isSel && conn?.isConnected == true -> "已连接"
                        isSel && busy == "连接" -> "连接中…"
                        else -> "连接"
                    },
                    selected = isSel,
                    onLong = { TvToolbox.forget(d); if (isSel) { selected = null; conn = null }; app.toast("已忘记 ${d.label}") },
                ) { select(d) }
            }
        }
        Spacer(Modifier.height(12.dp))
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ZxButton(if (scanText.isNotBlank()) "扫描中 $scanText" else "扫描局域网 5555", Icons.Outlined.Radar, primary = all.isEmpty(), onClick = {
                if (scanText.isNotBlank()) return@ZxButton
                scope.launch {
                    scanText = "…"
                    found = runCatching { TvToolbox.scan { d, t -> scanText = "$d/$t" } }.getOrDefault(emptyList())
                    scanText = ""
                    app.toast(if (found.isEmpty()) "没扫到开着 5555 的设备" else "扫到 ${found.size} 台")
                }
            })
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val act1: () -> Unit = act1@{
                val d = TvToolbox.parseAddress(manual) ?: run { app.toast("地址格式不对"); return@act1 }
                TvToolbox.remember(d)
                manual = ""
                select(d)
            }
            GlassField(manual, { manual = it }, "手动输入 IP 或 IP:端口", Modifier.weight(1f), onDone = act1)
            ZxButton("添加", primary = false, onClick = act1)
        }

        val d = selected
        if (d != null) {
            Spacer(Modifier.height(if (tv) 26.dp else 16.dp))
            Text(
                (if (conn?.isConnected == true) "● 已连接 " else "○ 未连接 ") + d.label + (conn?.model?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                color = if (conn?.isConnected == true) c.accent else c.text2, fontSize = if (tv) 20.sp else 15.sp, fontWeight = FontWeight.Bold
            )
            if (busy.isNotBlank() || msg.isNotBlank()) Text(
                listOf(if (busy.isNotBlank() && busy != "安装" && busy != "装壳" && busy != "装桌面" && busy != "恢复桌面" && busy != "上传壁纸" && msg.isBlank()) "正在$busy…" else "", msg).filter { it.isNotBlank() }.joinToString("  "),
                color = c.text2, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(top = 6.dp)
            )
            Spacer(Modifier.height(10.dp))
            ToolboxActions(d, ::act)
        }
    }
    // 0.4.8：遥控收进右下角的小浮动按钮，点开才展开
    if (selected != null) FloatingRemote(Modifier.align(Alignment.BottomEnd).padding(end = if (tv) 48.dp else 16.dp, bottom = if (tv) 40.dp else 96.dp)) { code ->
        act("按键") { cn -> cn.keyevent(code); null }
    }
    }
    LaunchedEffect(Unit) { if (tv) { delay(150); runCatching { back.requestFocus() } } }
}

@Composable
private fun ToolboxActions(d: AdbDevice, act: (String, suspend (AdbConnection) -> String?) -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    // 0.4.8：安装分步状态：一行「现在在干什么」+ 一行电视信息 / 版本
    var step by remember { mutableStateOf("") }
    var info by remember { mutableStateOf("") }
    var reinstall by remember(d.key) { mutableStateOf(false) }
    var fail by remember(d.key) { mutableStateOf("") }
    var localApk by remember { mutableStateOf<ApkSource?>(null) }
    var desktopApk by remember { mutableStateOf<ApkSource?>(null) }
    // 0.4.29：待上传的壁纸文件 + 已校验出的完整目标路径（图片进 static、mp4 进 dynamic）
    var wallpaperFile by remember { mutableStateOf<ApkSource?>(null) }
    var wallpaperTarget by remember { mutableStateOf("") }
    var desktopLink by remember { mutableStateOf("") }
    var deskStep by remember { mutableStateOf("") }
    var deskFail by remember { mutableStateOf("") }
    var origHome by remember(d.key) { mutableStateOf(TvToolbox.homeOriginal(d.key)) }
    // 0.4.24：冻结/解冻的两步确认（""=没待确认 / "freeze"=待确认冻结 / "unfreeze"=待确认解冻）；冻哪个包在按钮上写全名
    var freezeArm by remember(d.key) { mutableStateOf("") }
    // 0.4.29：设置设备所有者的两步确认 + 魔盒自动更新（系统升级包）的状态回读与两步确认；自动更新必须先回读到包存在才出现冻/解冻按钮
    var ownerArm by remember(d.key) { mutableStateOf("") }
    var otaState by remember(d.key) { mutableStateOf("") } // ""=还没读 / missing=不在这台电视上 / enabled=在且未冻 / disabled=在且已冻
    var otaArm by remember(d.key) { mutableStateOf("") }
    val pickScope = rememberCoroutineScope()
    // 拖进来的文件（桌面）
    DisposableEffect(Unit) {
        FilePicker.onDropped = { load ->
            pickScope.launch {
                val apk = try { load() } catch (e: CancellationException) { throw e } catch (e: Throwable) { app.toast(if (e is com.linas.zxys.adb.AdbException) e.message ?: "读不了这个文件" else "读不了这个文件：${e.message ?: ""}"); null }
                if (apk != null) { localApk = apk; info = ""; step = "" }
            }
        }
        onDispose { FilePicker.onDropped = null }
    }
    var text by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<String>>(emptyList()) }
    var armed by remember { mutableStateOf("") }

    fun pct(a: Long, b: Long) = if (b > 0) "${(a * 100 / b).coerceIn(0, 100)}%" else InstallText.mb(a)

    suspend fun installApk(cn: AdbConnection, apk: ApkSource, label: String = apk.name): String {
        try {
            TvToolbox.install(cn, apk) { p ->
                step = when (p.stage) {
                    TvToolbox.Stage.Transfer -> listOf(
                        if (p.note.isNotBlank()) p.note else "正在传输",
                        pct(p.done, p.total),
                        InstallText.speed(p.bytesPerSec),
                        InstallText.eta(p.total - p.done, p.bytesPerSec),
                    ).filter { it.isNotBlank() }.joinToString(" · ")
                    TvToolbox.Stage.Installing -> "正在安装…（老电视可能要 1～2 分钟）"
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            step = ""
            throw com.linas.zxys.adb.AdbException((e.message ?: "未知错误") + nextStep(e.message.orEmpty()))
        }
        step = "安装完成 ✓"
        return "$label 安装完成"
    }

    // ---- 给电视装桌面：记原桌面 → 查兼容 → 装 → 找入口 → 试设默认并回读验证。只改默认选择，绝不禁用原桌面 ----
    suspend fun installDesktopApk(cn: AdbConnection, apk: ApkSource, knownComponent: String? = null): String {
        deskFail = ""
        val ti = cn.tvInfo()
        info = "电视：${ti.summary.ifBlank { "未知系统" }}"
        TvToolbox.desktopIncompatibleReason(ti, apk.name)?.let { why ->
            deskStep = ""; deskFail = why; return why
        }
        val before = runCatching { cn.listPackages(true) }.getOrDefault(emptyList())
        val original = runCatching { cn.homeActivity() }.getOrNull()
        if (original != null) {
            TvToolbox.rememberHomeOriginal(d.key, original)
            origHome = original
        }
        deskStep = "正在把桌面装到电视上…"
        installApk(cn, apk, "桌面 ${apk.name}")
        step = ""
        deskStep = "装好了，正在找桌面入口…"
        val after = runCatching { cn.listPackages(true) }.getOrDefault(emptyList())
        var component: String? = null
        // 0.4.23：已知入口（如内置自有桌面）先把它的包加入候选试 dumpsys —— 电视上早就装过它时它不在安装前后差集里，
        // 只靠差集就永远轮不到它、直接误报「没找到入口」。
        val knownPkg = knownComponent?.takeIf { AdbText.isSafeComponent(it) }?.let { AdbText.packageOfComponent(it) }
        val candidates = mutableListOf<String>()
        if (knownPkg != null && knownPkg in after) candidates += knownPkg
        candidates += after.filter { it !in before && it !in candidates }
        for (p in candidates) {
            component = cn.homeComponentForPackage(p)
            if (component != null) break
        }
        // dumpsys 还是读不到、但该包确实已在电视上 → 直接用已知入口
        if (component == null && knownComponent != null && knownPkg != null && knownPkg in after) component = knownComponent
        // 文件名兜底改后缀匹配：下载缓存名可能带哈希前缀，本地选同名包同样生效（0.4.23，不再精确核对）
        if (component == null && TvToolbox.isOurDesktopApk(apk.name)) component = TvToolbox.OUR_DESKTOP_COMPONENT
        if (component == null) {
            deskStep = ""
            val why = "桌面已装到电视上，但没找到它的桌面入口，没自动设默认。请在电视上打开一次这个桌面（在应用列表里找它），按遥控器主页键，系统询问时选它并点「始终」；想换回原来的可点「恢复原桌面」。" +
                (if (ti.sdk in 1..23) " 这台电视是安卓 ${ti.release.ifBlank { ti.sdk.toString() }}，老系统读入口靠 dumpsys，可能要手动打开一次。" else "") +
                (original?.let { " 原来的默认桌面是：$it（不会被禁用）。" } ?: "")
            deskFail = why
            return why
        }
        deskStep = "找到桌面入口 $component，正在设为默认桌面…"
        val res = cn.ensureHomeActivity(component, ti.sdk) { deskStep = it }
        deskStep = ""
        return if (res.done) {
            "桌面已装好并设为默认 ✓（$component）" +
                (if (res.via == "chooser") "\n电视上已记下「始终」；按遥控器主页键试试，进的是不是新桌面。" else "\n按遥控器主页键试试；想换回原来的，进工具箱点「恢复原桌面」。") +
                (original?.let { "\n原来的桌面已记下：$it，不会被禁用。" } ?: "") +
                "\n${res.detail}"
        } else {
            val why = "桌面已装到电视上，但没能自动设成默认。${res.detail}。下一步：在电视上打开一次这个桌面，按遥控器主页键，弹出选桌面时选它并点「始终」；选择框不弹时，先打开一次这个桌面，再点「冻结原桌面」（会先显示全包名确认）；或者去系统设置里选默认桌面。原来的桌面不会被禁用，随时可点「恢复原桌面」或「解冻原桌面」。"
            deskFail = why
            why
        }
    }

    fun restoreDesktop() {
        val orig = TvToolbox.homeOriginal(d.key) ?: run { app.toast("还没记下原桌面，先装一次桌面再试恢复"); return }
        deskFail = ""
        act("恢复桌面") { cn ->
            deskStep = "正在恢复原来的默认桌面…"
            val sdk = runCatching { cn.tvInfo() }.getOrNull()?.sdk ?: 0
            val res = cn.ensureHomeActivity(orig, sdk) { deskStep = it }
            deskStep = ""
            if (res.done) "已恢复原来的默认桌面 ✓（$orig）\n${res.detail}"
            else {
                val why = "没能自动恢复默认桌面。${res.detail}。下一步：在电视上打开原来的桌面，按遥控器主页键，弹出选桌面时选它并点「始终」；原来的桌面组件：$orig"
                deskFail = why
                why
            }
        }
    }

    // 0.4.12：一键装的失败原因就显示在按钮下面（以前只写在页面顶部的小字状态行，手机上往下翻到安装区就看不见 → 像是点了没反应），并给「重试」
    fun oneTap() {
        fail = ""
        act("装壳") { cn ->
            try {
                step = "正在读取电视信息…"
                info = ""
                val ti = cn.tvInfo()
                info = "电视：${ti.summary.ifBlank { "未知系统" }}"
                TvToolbox.unsupportedReason(ti)?.let { why -> step = ""; fail = why; return@act why }
                val abi = TvAbi.pick(ti.abis)
                if (abi == null && ti.abis.isNotEmpty()) {
                    step = ""
                    val why = "装不了：电视 CPU 是 ${ti.abis.joinToString("/")}，壳只有 ARM 版（arm64-v8a / armeabi-v7a）"
                    fail = why
                    return@act why
                }
                val chosen = abi ?: TvAbi.V7A
                info += " → 选用 $chosen 安装包" + if (abi == null) "（没读到 CPU 类型，按 32 位装）" else if (ti.abis.none { it == chosen }) "（电视报 ${ti.abis.joinToString("/")}，按 32 位装）" else ""
                step = "正在查找最新版本…"
                val rel = TvToolbox.latestZxys(chosen, ti)
                val installed = ti.installedName?.let { n -> "$n" + (ti.installedCode?.let { "（$it）" } ?: "") }
                val upToDate = TvToolbox.isUpToDate(ti, rel)
                info += "\n" + when (upToDate) {
                    null -> "电视上还没装壳，最新版 ${rel.version}"
                    true -> "电视上已是最新（$installed）"
                    false -> "可升级到 ${rel.version}（电视上是 $installed）"
                }
                if (upToDate == true && !reinstall) {
                    step = ""
                    reinstall = true
                    return@act "已是最新，不用升级。要重装请再点一次「重新安装」"
                }
                reinstall = false
                step = "正在下载 ${rel.version}…" + if (rel.size > 0) "（${InstallText.mb(rel.size)}）" else ""
                val dlMeter = com.linas.zxys.adb.SpeedMeter()
                var firstCb = true
                val apk = try {
                    TvToolbox.download(rel.url, rel.name, rel.size) { s, t ->
                        val cached = firstCb && t > 0 && s >= t
                        firstCb = false
                        step = if (cached) "已下载过，直接用缓存"
                        else listOf("正在下载 ${rel.version}", pct(s, t), InstallText.speed(dlMeter.add(com.linas.zxys.data.nowMs(), s))).filter { it.isNotBlank() }.joinToString(" · ")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    throw com.linas.zxys.adb.AdbException("下载失败：${e.message ?: e::class.simpleName ?: "未知错误"}（没下完的部分已保留，点「重试」接着下）")
                }
                if (rel.abi != null && apk.name.contains("arm", true) && !apk.name.contains(rel.abi, true)) throw com.linas.zxys.adb.AdbException("下载的包和电视 CPU 不符")
                installApk(cn, apk, "壳 ${rel.version}（${rel.abi ?: "通用包"}）")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                step = ""
                fail = "装壳失败：" + (e.message ?: e::class.simpleName ?: "未知错误")
                throw e
            }
        }
    }

    // ---------------- 安装 ----------------
    SectionLabel("安装")
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ZxButton(if (reinstall) "重新安装 壳" else "一键装 / 升级 壳", Icons.Outlined.SystemUpdateAlt, primary = true, onClick = { oneTap() })
        // 0.4.9：「安装本机 APK」（替换原来的「从链接装」）：系统文件选择器 / 文件对话框选 .apk（或含 apk 的 .zip），
        // 先显示文件名和大小，点「安装」再走同一条 WiFi ADB 快速推送 + 分步状态
        FilePicker.pickApk?.let { pick ->
            ZxButton("安装本机 APK", Icons.Outlined.FolderOpen, primary = false, onClick = {
                pickScope.launch {
                    val apk = try { pick() } catch (e: CancellationException) { throw e } catch (e: Throwable) { app.toast(if (e is com.linas.zxys.adb.AdbException) e.message ?: "读不了这个文件" else "读不了这个文件：${e.message ?: ""}"); null }
                    if (apk == null) return@launch
                    if (!apk.name.endsWith(".apk", true)) { app.toast("请选 .apk 文件（或里面带 apk 的 .zip）"); return@launch }
                    localApk = apk
                    info = ""; step = ""
                }
            })
        }
    }
    // 0.4.9：电脑上也可以把 APK 直接拖到工具箱里（见 FilePicker.dropApk）
    val la = localApk
    if (la != null) {
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("将安装：${la.name}（${InstallText.mb(la.size)}）", color = c.text, fontSize = if (tv) 18.sp else 14.sp, modifier = Modifier.weight(1f))
            ZxButton("安装", Icons.Outlined.SystemUpdateAlt, primary = true, onClick = {
                localApk = null
                act("安装") { cn ->
                    info = ""
                    installApk(cn, la)
                }
            })
            ZxButton("取消", primary = false, onClick = { localApk = null })
        }
    }
    if (info.isNotBlank()) Text(info, color = c.text2, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(top = 8.dp))
    if (step.isNotBlank()) Text(step, color = c.accent, fontSize = if (tv) 18.sp else 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
    if (fail.isNotBlank()) {
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(fail, color = Color(0xFFFF8A80), fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            if (!fail.startsWith("装不了")) ZxButton("重试", Icons.Outlined.SystemUpdateAlt, primary = false, onClick = { oneTap() })
        }
    }

    // ---------------- 电视桌面 ----------------
    SectionLabel("电视桌面")
    Text(
        "一键下载并装我们的电视桌面（v0.1.2，约 11 MB），或装你自己的桌面 APK，并试着设为默认桌面。原来的桌面会提前记下、不会被禁用，想换回来点「恢复原桌面」。老盒子（安卓 6）设默认时电视上会弹选择框，选新桌面再点「始终」就好，工具箱会等你点完并回读确认。若选择框不弹或总是跳回原桌面：先在电视上打开一次咱们桌面，再点「冻结原桌面」——会先显示原桌面全包名、两次点击确认；冻结只是停用不删，点「解冻原桌面」即回来。",
        color = c.text2, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(bottom = 8.dp)
    )
    Text(
        "0.4.29 新增：点「设置设备所有者」可把原助手（com.zxys.homeowner）设为这台电视的设备所有者。执行前先回读当前所有者——已有所有者直接拒绝并显示是谁，读不到就停手不发命令；设完再回读，回读到 homeowner 才算成功，电视原始返回原样显示。「魔盒自动更新」管理云OS 系统升级包 com.yunos.osupdate：先点「读取自动更新状态」回读它在这台电视上实际存不存在、冻没冻，在了才出现冻结/解冻按钮（两次点击确认，只停用不删除，随时可解冻恢复）。绝不会把咱们桌面 com.zxys.tvdesktop 当冻结目标，也不会自动删除或自动解冻任何东西。",
        color = c.text2, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(bottom = 8.dp)
    )
    Text(
        "上传壁纸：选一张图片或一个 mp4，工具箱按扩展名和文件头双重校验——图片只推到 /sdcard/ZXYS/wallpapers/static/，mp4 只推到 /sdcard/ZXYS/wallpapers/dynamic/，类型对不上、伪装过的会直接拒绝；推完回读电视上的文件大小核对，目标完整路径和电视原始返回都会显示。",
        color = c.text2, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(bottom = 8.dp)
    )
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ZxButton("下载我们的桌面并设默认", Icons.Outlined.Home, primary = true, onClick = {
            act("装桌面") { cn ->
                deskStep = "正在下载我们的桌面（v0.1.2）…"
                val apk = TvToolbox.download(TvToolbox.OUR_DESKTOP_URL, TvToolbox.OUR_DESKTOP_NAME, TvToolbox.OUR_DESKTOP_SIZE) { s, t ->
                    deskStep = if (t > 0 && s >= t) "已下载过，直接用缓存" else "正在下载我们的桌面 " + pct(s, t)
                }
                installDesktopApk(cn, apk, TvToolbox.OUR_DESKTOP_COMPONENT)
            }
        })
        FilePicker.pickApk?.let { pick ->
            ZxButton("给电视装桌面", Icons.Outlined.Home, primary = false, onClick = {
                pickScope.launch {
                    val apk = try { pick() } catch (e: CancellationException) { throw e } catch (e: Throwable) { app.toast(if (e is com.linas.zxys.adb.AdbException) e.message ?: "读不了这个文件" else "读不了这个文件：${e.message ?: ""}"); null }
                    if (apk == null) return@launch
                    if (!apk.name.endsWith(".apk", true)) { app.toast("请选 .apk 文件（或里面带 apk 的 .zip）"); return@launch }
                    desktopApk = apk
                    deskStep = ""; deskFail = ""
                }
            })
        }
        // 0.4.29：上传壁纸到电视桌面壁纸目录——先选文件并双路校验，校验过了才显示完整目标路径和确认按钮
        FilePicker.pickWallpaperFile?.let { pick ->
            ZxButton("上传壁纸到电视", Icons.Outlined.FolderOpen, primary = false, onClick = {
                pickScope.launch {
                    val wf = try { pick() } catch (e: CancellationException) { throw e } catch (e: Throwable) { app.toast(if (e is com.linas.zxys.adb.AdbException) e.message ?: "读不了这个文件" else "读不了这个文件：${e.message ?: ""}"); null }
                    if (wf == null) return@launch
                    val route = try { TvToolbox.wallpaperRouteFor(wf) } catch (e: CancellationException) { throw e } catch (e: Throwable) { TvToolbox.WallpaperRoute.Reject("读不了这个文件：${e.message ?: ""}") }
                    when (route) {
                        is TvToolbox.WallpaperRoute.Reject -> { wallpaperFile = null; wallpaperTarget = ""; deskFail = route.reason }
                        is TvToolbox.WallpaperRoute.Ok -> { wallpaperFile = wf; wallpaperTarget = route.remotePath; deskFail = "" }
                    }
                }
            })
        }
        if (origHome != null) ZxButton("恢复原桌面", Icons.Outlined.Refresh, primary = false, onClick = { restoreDesktop() })
        // 0.4.24：冻结原桌面（停用不删）——先回读当前默认桌面并记下全包名，才出现冻结/解冻按钮；绝不自动冻、不动咱们桌面
        ZxButton("读取当前默认桌面", Icons.Outlined.Home, primary = false, onClick = {
            freezeArm = ""
            act("读默认桌面") { cn ->
                val h = (try { cn.homeActivity() } catch (e: CancellationException) { throw e } catch (e: Exception) { null })
                    ?: (try { cn.preferredHome(alwaysOnly = false) } catch (e: CancellationException) { throw e } catch (e: Exception) { null })
                if (h == null) {
                    "读不到当前默认桌面（电视没回话这类信息）。冻结前必须确认全包名：先在电视上打开一次原桌面，或在电脑上查到全名再说，工具箱不会猜包名就冻。"
                } else {
                    val pkg = AdbText.packageOfComponent(h)
                    val ownPkg = TvToolbox.OUR_DESKTOP_COMPONENT.substringBefore('/')
                    if (pkg != null && pkg != ownPkg) {
                        TvToolbox.rememberHomeOriginal(d.key, h)
                        origHome = h
                        "当前默认桌面：$h\n包名：$pkg\n已记下为原桌面，下面可点「冻结原桌面」试试（两次点击确认）。咱们桌面（$ownPkg）不会被冻。"
                    } else {
                        "当前默认桌面：$h\n这已经是咱们自己的桌面了，不用冻结。想换回原来的点「恢复原桌面」。"
                    }
                }
            }
        })
        val origPkgFrozen = origHome?.let { AdbText.packageOfComponent(it) }?.takeIf { it != TvToolbox.OUR_DESKTOP_COMPONENT.substringBefore('/') }
        if (origHome != null && origPkgFrozen != null) {
            ZxButton(if (freezeArm == "freeze") "确认冻结 $origPkgFrozen" else "冻结原桌面", Icons.Outlined.Block, primary = false, onClick = {
                if (freezeArm != "freeze") { freezeArm = "freeze"; return@ZxButton }
                freezeArm = ""
                act("冻结原桌面") { cn ->
                    deskStep = "正在冻结原桌面 $origPkgFrozen…"
                    val raw = cn.setPackageEnabled(origPkgFrozen, false)
                    val disabled = runCatching { cn.disabledPackages() }.getOrDefault(emptyList()).contains(origPkgFrozen)
                    deskStep = ""
                    if (disabled) "已冻结原桌面 ✓（$origPkgFrozen）\n电视原话：${raw.ifBlank { "（电视没有回话）" }}\n现在按遥控器主页键试试，应进咱们桌面；重启后也一样。想恢复点「解冻原桌面」。" else "冻结后回读没看到它在停用列表里，可能被这台系统拒绝，什么都没改。\n电视原话：${raw.ifBlank { "（电视没有回话）" }}"
                }
            })
            ZxButton(if (freezeArm == "unfreeze") "确认解冻 $origPkgFrozen" else "解冻原桌面", Icons.Outlined.PlayArrow, primary = false, onClick = {
                if (freezeArm != "unfreeze") { freezeArm = "unfreeze"; return@ZxButton }
                freezeArm = ""
                act("解冻原桌面") { cn ->
                    deskStep = "正在解冻原桌面 $origPkgFrozen…"
                    val raw = cn.setPackageEnabled(origPkgFrozen, true)
                    val disabled = runCatching { cn.disabledPackages() }.getOrDefault(emptyList()).contains(origPkgFrozen)
                    deskStep = ""
                    if (!disabled) "已解冻原桌面 ✓（$origPkgFrozen）\n电视原话：${raw.ifBlank { "（电视没有回话）" }}\n想设回默认点「恢复原桌面」。" else "解冻后回读它还在停用列表里，可能没解成。\n电视原话：${raw.ifBlank { "（电视没有回话）" }}"
                }
            })
        }
        // 0.4.29：设置设备所有者（原助手 homeowner）——先回读、已有所有者拒绝重复设、两步确认、设完再回读才报成功，原始返回原样显示
        ZxButton("读取设备所有者", Icons.Outlined.AdminPanelSettings, primary = false, onClick = {
            ownerArm = ""
            act("读设备所有者") { cn ->
                val r = cn.deviceOwner()
                when (r.kind) {
                    DeviceOwnerKind.HOMEOWNER -> "当前设备所有者已经是 homeowner（${r.component ?: r.pkg ?: TvToolbox.HOMEOWNER_PACKAGE}），不用重复设置，点「设置设备所有者」也会直接拒绝。\n原始返回：${r.raw.ifBlank { "（电视没有回话）" }}"
                    DeviceOwnerKind.OTHER -> "当前设备所有者是：${r.component ?: r.pkg ?: "（认出了所有者但没读全）"}\n不是这次要设的 homeowner，系统同一时间只允许一个所有者。\n原始返回：${r.raw.ifBlank { "（电视没有回话）" }}"
                    DeviceOwnerKind.NONE -> "当前没有设备所有者，可以点「设置设备所有者」把它设为 homeowner（会先回读确认再发命令）。\n原始返回：${r.raw.ifBlank { "（电视没有回话）" }}"
                    DeviceOwnerKind.UNKNOWN -> "读不到当前设备所有者：${r.raw.ifBlank { "（电视没有回话）" }}\n读不到时工具箱不会假装「没有所有者」就去设置。"
                }
            }
        })
        ZxButton(if (ownerArm == "owner") "确认设置设备所有者" else "设置设备所有者", Icons.Outlined.AdminPanelSettings, primary = false, onClick = {
            if (ownerArm != "owner") { ownerArm = "owner"; app.toast("再点一次「确认设置设备所有者」才发送；发送前还会回读一次，已有所有者直接拒绝"); return@ZxButton }
            ownerArm = ""
            act("设置设备所有者") { cn ->
                deskStep = "正在回读当前设备所有者…"
                val res = cn.setDeviceOwnerHomeowner(TvToolbox.HOMEOWNER_COMPONENT) { deskStep = it }
                deskStep = ""
                when (res.via) {
                    "already" -> "设备所有者已经是 homeowner 了，无需重复设置 ✓\n${res.detail}"
                    "dpm" -> "已设为设备所有者 ✓（${TvToolbox.HOMEOWNER_PACKAGE}，回读已确认）\n${res.detail}\n注：手机工具箱经 ADB 发命令，和电脑 ADB 是同一种连接方式，但这台电视上是否同样生效还要真机验，上面回读结果才是准数。"
                    "exists" -> "没设置：这台电视已经有设备所有者，拒绝重复设置，什么都没发。\n${res.detail}"
                    "unread" -> "没设置：读不到当前设备所有者，不确定有没有，为免误设这次停手了，什么都没发。\n${res.detail}"
                    else -> "没设成（回读没有确认到 homeowner），没有假装成功。\n${res.detail}"
                }
            }
        })
        // 0.4.29：魔盒自动更新（云OS 系统升级包 com.yunos.osupdate）——先 pm path 回读包在这台电视上存不存在，在了才给冻/解冻（两次确认，只停用不删，绝不自动删冻）
        ZxButton("读取自动更新状态", Icons.Outlined.SystemUpdateAlt, primary = false, onClick = {
            otaArm = ""
            act("读自动更新状态") { cn ->
                val pkg = TvToolbox.OTA_UPDATE_PACKAGE
                val path = cn.packagePath(pkg)
                if (!path.contains("package:")) {
                    otaState = "missing"
                    "这台电视上没读到系统升级包 $pkg，什么都没冻结。\n电视原话：${path.ifBlank { "（电视没有回话）" }}\n（工具箱的应用列表只列第三方应用，系统升级包是系统应用、不在那张列表里；若确定这台是云OS魔盒，可在电脑上用 pm list packages 查这一行再告诉我。）"
                } else {
                    val disabled = runCatching { cn.disabledPackages() }.getOrDefault(emptyList()).contains(pkg)
                    otaState = if (disabled) "disabled" else "enabled"
                    if (disabled) "系统升级包 $pkg 在这台电视上，现在是冻结状态（在停用列表里）。想恢复系统自动更新点「解冻自动更新」。" else "系统升级包 $pkg 在这台电视上，现在没被冻结。点「冻结自动更新」可停用它、不再自动升级（只停用不删除，两次点击确认，随时可解冻）。"
                }
            }
        })
        if (otaState == "enabled") {
            val otaPkg = TvToolbox.OTA_UPDATE_PACKAGE
            ZxButton(if (otaArm == "freeze") "确认冻结 $otaPkg" else "冻结自动更新", Icons.Outlined.Block, primary = false, onClick = {
                if (otaArm != "freeze") { otaArm = "freeze"; return@ZxButton }
                otaArm = ""
                act("冻结自动更新") { cn ->
                    deskStep = "正在冻结系统升级包 $otaPkg…"
                    val raw = cn.setPackageEnabled(otaPkg, false)
                    val disabled = runCatching { cn.disabledPackages() }.getOrDefault(emptyList()).contains(otaPkg)
                    deskStep = ""
                    if (disabled) { otaState = "disabled"; "已冻结系统升级包 ✓（$otaPkg）\n电视原话：${raw.ifBlank { "（电视没有回话）" }}\n这台电视不再自动升级系统；想恢复点「解冻自动更新」。" } else "冻结后回读没看到它在停用列表里，可能被这台系统拒绝，什么都没改。\n电视原话：${raw.ifBlank { "（电视没有回话）" }}"
                }
            })
        }
        if (otaState == "disabled") {
            val otaPkg = TvToolbox.OTA_UPDATE_PACKAGE
            ZxButton(if (otaArm == "unfreeze") "确认解冻 $otaPkg" else "解冻自动更新", Icons.Outlined.PlayArrow, primary = false, onClick = {
                if (otaArm != "unfreeze") { otaArm = "unfreeze"; return@ZxButton }
                otaArm = ""
                act("解冻自动更新") { cn ->
                    deskStep = "正在解冻系统升级包 $otaPkg…"
                    val raw = cn.setPackageEnabled(otaPkg, true)
                    val disabled = runCatching { cn.disabledPackages() }.getOrDefault(emptyList()).contains(otaPkg)
                    deskStep = ""
                    if (!disabled) { otaState = "enabled"; "已解冻系统升级包 ✓（$otaPkg）\n电视原话：${raw.ifBlank { "（电视没有回话）" }}\n系统自动更新恢复了。" } else "解冻后回读它还在停用列表里，可能没解成。\n电视原话：${raw.ifBlank { "（电视没有回话）" }}"
                }
            })
        }
    }
    Spacer(Modifier.height(10.dp))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassField(desktopLink, { desktopLink = it }, "粘贴桌面 APK 直链（.apk 或 .zip）", Modifier.weight(1f))
        ZxButton("下载并装桌面", Icons.Outlined.SystemUpdateAlt, primary = false, onClick = {
            val url = desktopLink.trim()
            if (!url.startsWith("http", true)) { app.toast("先粘贴完整的下载链接"); return@ZxButton }
            act("装桌面") { cn ->
                deskStep = "正在下载桌面 APK…"
                val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "desktop.apk" }
                val apk = TvToolbox.download(url, name) { s, t ->
                    deskStep = if (t > 0 && s >= t) "已下载过，直接用缓存" else "正在下载桌面 APK " + pct(s, t)
                }
                installDesktopApk(cn, apk)
            }
        })
    }
    val da = desktopApk
    if (da != null) {
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("将装为电视桌面：${da.name}（${InstallText.mb(da.size)}）", color = c.text, fontSize = if (tv) 18.sp else 14.sp, modifier = Modifier.weight(1f))
            ZxButton("装到电视并设默认", Icons.Outlined.Home, primary = true, onClick = {
                desktopApk = null
                act("装桌面") { cn -> installDesktopApk(cn, da) }
            })
            ZxButton("取消", primary = false, onClick = { desktopApk = null })
        }
    }
    // 0.4.29：壁纸已选好并校验通过——显示完整目标路径，点确认才推；推送中进度走 deskStep，失败原样显示
    val wf = wallpaperFile
    if (wf != null) {
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("将上传壁纸：${wf.name}（${InstallText.mb(wf.size)}）→ $wallpaperTarget", color = c.text, fontSize = if (tv) 18.sp else 14.sp, modifier = Modifier.weight(1f))
            ZxButton("确认上传到电视壁纸", Icons.Outlined.FolderOpen, primary = true, onClick = {
                wallpaperFile = null
                val target = wallpaperTarget
                wallpaperTarget = ""
                act("上传壁纸") { cn ->
                    deskStep = "正在把壁纸上传到电视…"
                    try {
                        val out = TvToolbox.pushWallpaper(cn, wf) { pr ->
                            deskStep = if (pr.stage == TvToolbox.Stage.Transfer) "正在上传壁纸 ${pct(pr.done, pr.total)}（→ $target）" else "传完了，正在回读核对大小…"
                        }
                        out
                    } finally {
                        deskStep = ""
                    }
                }
            })
            ZxButton("取消", primary = false, onClick = { wallpaperFile = null; wallpaperTarget = "" })
        }
    }
    if (deskStep.isNotBlank()) Text(deskStep, color = c.accent, fontSize = if (tv) 18.sp else 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
    if (deskFail.isNotBlank()) Text(deskFail, color = Color(0xFFFF8A80), fontSize = if (tv) 17.sp else 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
    if (origHome != null) Text("原来的默认桌面：$origHome", color = c.text3, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(top = 6.dp))

    // ---------------- 发文字 ----------------
    SectionLabel("发送文字")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val act3: () -> Unit = act3@{
            val t = text
            if (t.isBlank()) return@act3
            act("发文字") { cn -> cn.text(t); text = ""; "已发送" }
        }
        GlassField(text, { text = it }, "先在电视上点进输入框，再在这里输入（中文需电视输入法支持 adb 输入）", Modifier.weight(1f), onDone = act3)
        ZxButton("发送", primary = false, onClick = act3)
    }

    // ---------------- 应用 ----------------
    SectionLabel("应用")
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ZxButton(if (apps.isEmpty()) "读取已装应用" else "刷新（${apps.size}）", Icons.Outlined.Apps, primary = false, onClick = {
            act("读应用列表") { cn -> apps = cn.listPackages(true); if (apps.isEmpty()) "没有第三方应用" else null }
        })
        ZxButton(if (armed == "reboot") "再点一次确认重启" else "重启电视", Icons.Outlined.RestartAlt, primary = false, onClick = {
            if (armed != "reboot") { armed = "reboot"; return@ZxButton }
            armed = ""
            act("重启") { cn -> cn.reboot(); TvToolbox.disconnect(d); "已发送重启，电视重启后重新连接" }
        })
    }
    if (apps.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            apps.forEach { pkg ->
                Row(
                    Modifier.fillMaxWidth().liquidGlass(RoundedCornerShape(12.dp), GlassLevel.Clear).padding(horizontal = 14.dp, vertical = if (tv) 8.dp else 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(pkg + if (pkg == TvToolbox.ZXYS_PACKAGE) "（壳）" else "", color = c.text, fontSize = if (tv) 16.sp else 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    ZxChip("打开", selected = false, onClick = { act("打开") { cn -> cn.launch(pkg); "已在电视上打开 $pkg" } })
                    ZxChip(if (armed == pkg) "确认卸载" else "卸载", selected = armed == pkg, onClick = {
                        if (armed != pkg) { armed = pkg; return@ZxChip }
                        armed = ""
                        act("卸载") { cn -> val r = cn.uninstall(pkg); apps = apps - pkg; "卸载 $pkg：$r" }
                    })
                }
            }
        }
    }
}

/** 0.4.8：失败后的下一步（按原因给一句）。 */
private fun nextStep(m: String): String = when {
    m.contains("Permission") || m.contains("权限") || m.contains("拒绝") || m.contains("不允许") ->
        "。这台电视不让远程改默认桌面，请在电视上打开新桌面，按主页键，弹出选桌面时选它并点「始终」"
    m.contains("超时") -> "。确认电视开着网络调试、和这台设备在同一个 WiFi，重新连接后再点一次"
    m.contains("连接断了") || m.contains("没有回应") || m.contains("连不上") -> "。确认电视开着、和这台设备在同一个 WiFi，再点一次"
    m.contains("下载") -> ""
    m.contains("请到电视上看看") -> ""
    m.contains("卸载") || m.contains("清理") || m.contains("允许安装") || m.contains("再点一次") -> ""
    else -> "。可以再点一次重试"
}

/** 0.4.8：遥控（右下角小圆钮，点开展开方向键 + 常用键，再点收起）。 */
@Composable
private fun FloatingRemote(modifier: Modifier, key: (Int) -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    var open by remember { mutableStateOf(false) }
    Column(modifier, horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (open) {
            Column(
                Modifier.liquidGlass(RoundedCornerShape(22.dp), GlassLevel.Thick).padding(if (tv) 16.dp else 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Key(Icons.Outlined.KeyboardArrowUp, "") { key(TvToolbox.Keys.UP) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Key(Icons.Outlined.KeyboardArrowLeft, "") { key(TvToolbox.Keys.LEFT) }
                    Key(Icons.Outlined.RadioButtonChecked, "确定") { key(TvToolbox.Keys.OK) }
                    Key(Icons.Outlined.KeyboardArrowRight, "") { key(TvToolbox.Keys.RIGHT) }
                }
                Key(Icons.Outlined.KeyboardArrowDown, "") { key(TvToolbox.Keys.DOWN) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Key(Icons.Outlined.ArrowBack, "返回") { key(TvToolbox.Keys.BACK) }
                    Key(Icons.Outlined.Home, "主页") { key(TvToolbox.Keys.HOME) }
                    Key(Icons.Outlined.Menu, "菜单") { key(TvToolbox.Keys.MENU) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Key(Icons.Outlined.VolumeDown, "音量-") { key(TvToolbox.Keys.VOL_DOWN) }
                    Key(Icons.Outlined.PlayArrow, "播放") { key(TvToolbox.Keys.PLAY_PAUSE) }
                    Key(Icons.Outlined.VolumeUp, "音量+") { key(TvToolbox.Keys.VOL_UP) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Key(Icons.Outlined.VolumeOff, "静音") { key(TvToolbox.Keys.MUTE) }
                    Key(Icons.Outlined.Settings, "设置") { key(TvToolbox.Keys.SETTINGS) }
                    Key(Icons.Outlined.PowerSettingsNew, "电源") { key(TvToolbox.Keys.POWER) }
                }
            }
        }
        val shape = androidx.compose.foundation.shape.CircleShape
        Box(
            Modifier.size(if (tv) 72.dp else 56.dp).zxFocusable(shape, { open = !open }, BUTTON_FOCUS_SCALE)
                .then(if (open) Modifier.glassSelected(shape, c.accent) else Modifier.liquidGlass(shape, GlassLevel.Thick)),
            contentAlignment = Alignment.Center
        ) {
            Icon(if (open) Icons.Outlined.Close else Icons.Outlined.SettingsRemote, if (open) "收起遥控" else "遥控", tint = if (open) Color.White else c.text, modifier = Modifier.size(if (tv) 32.dp else 26.dp))
        }
    }
}

@Composable
private fun SectionLabel(t: String) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    Text(t, color = c.accent, fontSize = if (tv) 18.sp else 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp, modifier = Modifier.padding(top = if (tv) 26.dp else 16.dp, bottom = 10.dp))
}

@Composable
private fun Key(icon: ImageVector, label: String, onClick: () -> Unit) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier.width(if (tv) 96.dp else 64.dp).zxFocusable(shape, onClick, BUTTON_FOCUS_SCALE).liquidGlass(shape, GlassLevel.Regular)
            .padding(vertical = if (tv) 12.dp else 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, null, tint = c.text, modifier = Modifier.size(if (tv) 28.dp else 20.dp))
        if (label.isNotBlank()) Text(label, color = c.text2, fontSize = if (tv) 13.sp else 10.sp, maxLines = 1, modifier = Modifier.padding(top = 2.dp))
    }
}
