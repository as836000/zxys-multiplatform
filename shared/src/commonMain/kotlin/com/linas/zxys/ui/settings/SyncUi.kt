package com.linas.zxys.ui.settings

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.cast.SheetFrame
import com.linas.zxys.ui.cast.SheetTitle
import com.linas.zxys.ui.kit.*

// 0.4.20 多端同步（Lin 定局域网直连，不依附外部服务；实测后定别二维码了、直接配对码）：
// 接收端「接收同步」大字显示 6 位配对码，并只在这页开着时 UDP 广播自己（带配对码标识，
// 关页即停，不常驻广播）；手机（含 iPhone）「同步到电视」输入配对码，广播查询匹配的
// 接收端，找到直连推送，手动填地址保留作兜底。首次推接收端弹窗确认，记住后免确认。
// TV 焦点：行和按钮都走 zxFocusable（遥控上下左右+OK），输码/输地址弹窗照导入弹窗规矩——
// 焦点落输入框不弹输入法，按 OK 才弹，方向下直达「确定」。
@Composable
fun SyncSettings() {
    val app = LocalApp.current
    var showReceive by remember { mutableStateOf(false) }
    var showSend by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { app.refreshSyncTrusted() }
    SettingRow(
        "接收同步",
        "开接收显示配对码，手机输码把导入的源和音乐音源同步过来（同一个 WiFi）",
        "接收"
    ) { showReceive = true }
    SettingRow(
        "同步到电视",
        "输入接收页的 6 位配对码，把本机源地址和音乐音源脚本直连发过去（不含账号凭据和插件变量）",
        if (app.syncBusy) "…" else "同步"
    ) { showSend = true }
    // 已记住的发送设备：确认过的手机之后一键推免确认；删了下次要重新确认。删除要再点一次确认，防遥控误按。
    var pendingDelete by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pendingDelete) {
        if (pendingDelete != null) { kotlinx.coroutines.delay(4000); pendingDelete = null }
    }
    app.syncTrusted.forEach { (id, name) ->
        val confirming = pendingDelete == id
        SettingRow(
            "已记住：${name.ifBlank { "手机" }}",
            if (confirming) "再点一次确认删除，删了下次它同步过来要重新确认"
            else "这台设备同步过来免确认（带音乐脚本时仍会问一次）",
            if (confirming) "确认删除" else "删除"
        ) {
            if (confirming) { pendingDelete = null; app.removeSyncTrusted(id) } else pendingDelete = id
        }
    }
    if (app.syncStatus.isNotBlank()) {
        val c = ZxTheme.colors
        val tv = LocalZxLayout.current.tv
        Text(app.syncStatus, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
    }
    // 页内弹窗：关掉后焦点送回打开它的那一行（弹窗内另有焦点锁）
    rememberDialogFocusReturn(showReceive || showSend, enabled = LocalZxLayout.current.tv)
    if (showReceive) SyncReceiveSheet { showReceive = false }
    if (showSend) SyncSendDialog { showSend = false }
}

/** 接收页：打开即起服务大字显示配对码，关页即停广播。 */
@Composable
private fun SyncReceiveSheet(onClose: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val close = remember { FocusRequester() }
    // 先显示「正在开启」，服务真起不来才报错（以前首帧 handle 还没赋值就报起不来，是假报错）
    var attempted by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { app.startSyncReceive(); attempted = true }
    DisposableEffect(Unit) { onDispose { app.stopSyncReceive() } }
    val handle = app.syncReceive
    ZxBackHandler(enabled = true) { onClose() }
    SheetFrame(onClose, widthTv = 0.56f) {
      Column(Modifier.fillMaxWidth().zxFocusTrap()) {
        SheetTitle("接收同步", "手机「设置 → 多端同步 → 同步到电视」输入下面配对码，就能把源同步到这台")
        if (!attempted) {
            Text("正在开启接收…", color = c.text2, fontSize = if (tv) 18.sp else 14.sp)
        } else if (handle == null || handle.pairCode.isBlank()) {
            Text(
                app.syncStatus.ifBlank { "接收服务起不来，确认连着 WiFi 后关掉重开" },
                color = c.text2, fontSize = if (tv) 18.sp else 14.sp,
            )
        } else {
            Text("配对码", color = c.text3, fontSize = if (tv) 16.sp else 12.sp)
            // 配对码按可用宽度缩字号，小屏不溢出（6 位数字 + 字距估宽）
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val fit = (maxWidth.value / (handle.pairCode.length.coerceAtLeast(1) * 0.86f)).sp
                Text(
                    handle.pairCode, color = c.accent, maxLines = 1, softWrap = false,
                    fontSize = (if (tv) 76f else 52f).coerceAtMost(fit.value).sp, fontWeight = FontWeight.Black,
                    letterSpacing = if (tv) 14.sp else 8.sp,
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "同一个 WiFi。这页关掉就不再被发现，配对码也作废。",
                color = c.text2, fontSize = if (tv) 16.sp else 13.sp
            )
            if (handle.addressText.isNotBlank()) {
                Spacer(Modifier.height(14.dp))
                Text("手动填地址（兜底）", color = c.text3, fontSize = if (tv) 15.sp else 12.sp)
                Text(handle.addressText, color = c.text, fontSize = if (tv) 24.sp else 17.sp, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(20.dp))
        ZxButton("关闭", primary = true, onClick = onClose, focusRequester = close)
      }
    }
    ZxInitialFocus(close, enabled = tv)
}

/** 手机端同步：输入接收页的 6 位配对码查找并推送；手动填地址作兜底。 */
@Composable
private fun SyncSendDialog(onClose: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val remote = LocalZxLayout.current.isTvDevice
    var code by remember { mutableStateOf("") }
    var input by remember { mutableStateOf(app.syncLastTarget) }
    var focused by remember { mutableStateOf(false) }
    val codeFocus = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val ime = rememberZxIme()
    ZxBackHandler(enabled = true) { onClose() }

    fun confirmCode() {
        if (!tv) ime.hide()
        app.syncByPairCode(code) { ok -> if (ok) onClose() }
    }
    fun confirmAddress() {
        if (!tv) ime.hide()
        app.sendSyncTo(input) { ok -> if (ok) onClose() }
    }

    SheetFrame(onClose, widthTv = 0.62f) {
      Column(Modifier.fillMaxWidth().zxFocusTrap()) {
        SheetTitle("同步到电视", "电视/电脑先打开「接收同步」，输入它显示的 6 位配对码")
        BasicTextField(
            code, { code = it.filter { ch -> ch.isDigit() }.take(6) },
            singleLine = true,
            textStyle = TextStyle(color = c.text, fontSize = if (tv) 40.sp else 30.sp, fontWeight = FontWeight.Black, letterSpacing = 10.sp, fontFamily = androidx.compose.material3.LocalTextStyle.current.fontFamily),
            cursorBrush = SolidColor(c.accent),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                showKeyboardOnFocus = !remote
            ),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { confirmCode() }),
            modifier = Modifier.onPreviewKeyEvent {
                    when {
                        tv && it.type == KeyEventType.KeyDown && it.key == Key.DirectionDown ->
                            runCatching { confirmFocus.requestFocus() }.isSuccess
                        remote && (it.key == Key.DirectionCenter || it.key == Key.Enter || it.key == Key.NumPadEnter) -> {
                            if (it.type == KeyEventType.KeyUp) kb?.show()
                            true
                        }
                        else -> false
                    }
                }.fillMaxWidth().heightIn(min = if (tv) 84.dp else 64.dp)
                .liquidGlass(RoundedCornerShape(16.dp), GlassLevel.Regular)
                .then(if (focused) Modifier.border(3.dp, ZxFocusAmber, RoundedCornerShape(16.dp)) else Modifier)
                .focusRequester(codeFocus)
                .onFocusChanged { focused = it.isFocused }.padding(16.dp),
            decorationBox = { inner ->
                Box {
                    if (code.isEmpty()) Text("6 位配对码", color = c.text3, fontSize = if (tv) 32.sp else 24.sp, fontWeight = FontWeight.Bold)
                    inner()
                }
            }
        )
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ZxButton(
                when {
                    app.syncDiscovering -> "查找中…"
                    app.syncBusy -> "同步中…"
                    else -> "查找并同步"
                }, primary = true,
                modifier = Modifier.onPreviewKeyEvent {
                    if (tv && it.type == KeyEventType.KeyDown && it.key == Key.DirectionUp)
                        runCatching { codeFocus.requestFocus() }.isSuccess else false
                },
                focusRequester = confirmFocus,
                onClick = { confirmCode() }
            )
            ZxButton("取消", primary = false, onClick = onClose)
        }
        // 撞码找到多台时列出来点选
        if (app.syncTvs.size > 1) {
            Spacer(Modifier.height(14.dp))
            app.syncTvs.forEach { device ->
                ZxButton(
                    "${device.name}（${device.host}）", primary = false,
                    onClick = { app.sendSyncToTv(device) { ok -> if (ok) onClose() } }
                )
                Spacer(Modifier.height(10.dp))
            }
        }
        Spacer(Modifier.height(18.dp))
        Text(
            "手动填地址（兜底）：接收页显示的 IP:端口/令牌",
            color = c.text2, fontSize = if (tv) 16.sp else 12.sp
        )
        Spacer(Modifier.height(10.dp))
        BasicTextField(
            input, { input = it.trim().take(80) },
            singleLine = true,
            textStyle = TextStyle(color = c.text, fontSize = if (tv) 24.sp else 17.sp, fontWeight = FontWeight.Bold, fontFamily = androidx.compose.material3.LocalTextStyle.current.fontFamily),
            cursorBrush = SolidColor(c.accent),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                showKeyboardOnFocus = !remote
            ),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { confirmAddress() }),
            modifier = Modifier.fillMaxWidth().heightIn(min = if (tv) 64.dp else 52.dp)
                .liquidGlass(RoundedCornerShape(16.dp), GlassLevel.Regular)
                .padding(16.dp),
            decorationBox = { inner ->
                Box {
                    if (input.isEmpty()) Text("192.168.1.20:9960/令牌", color = c.text3, fontSize = if (tv) 24.sp else 17.sp, fontWeight = FontWeight.Bold)
                    inner()
                }
            }
        )
        Spacer(Modifier.height(12.dp))
        ZxButton("按地址同步", primary = false, onClick = { confirmAddress() })
      }
    }
    // TV 初始焦点落配对码输入框（不自动弹输入法，按 OK 才弹——导入弹窗同款规矩）
    ZxInitialFocus(codeFocus, enabled = tv)
}

/**
 * 接收端同步确认：首次允许后记住这台手机，之后一键推免确认（设置里可删）；
 * 带音乐音源脚本的包记住过的也要问一次，文案写明脚本个数，确认只管这一包。
 */
@Composable
fun SyncConfirmDialog(prompt: com.linas.zxys.ui.SyncConfirmPrompt) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val deny = remember { FocusRequester() }
    val hasMusic = prompt.lxCount + prompt.mfCount > 0
    ZxBackHandler(enabled = true) { prompt.answer.complete(false) }
    SheetFrame(onClose = { prompt.answer.complete(false) }, widthTv = 0.56f) {
      Column(Modifier.fillMaxWidth().zxFocusTrap()) {
        if (hasMusic) {
            SheetTitle("同步源和音乐音源", "「${prompt.deviceName}」想把它的点播源、直播订阅和音乐音源同步到这台电视")
            Text(
                "含音乐音源脚本：洛雪音源 ${prompt.lxCount} 个、MusicFree 插件 ${prompt.mfCount} 个，脚本会在这台上运行，只允许你信任的设备。" +
                    "MusicFree 插件的变量（可能含 cookie/令牌）不会同步，同步后变量为空，需要的话在这台重新填。" +
                    if (prompt.rememberDevice) "允许后会记住这台设备，之后不带脚本的同步不用再确认（设置 → 多端同步 可删除）；带脚本的还会再问。"
                    else "这次确认只管这一包，之后带脚本的同步还会再问。",
                color = c.text2, fontSize = if (tv) 16.sp else 12.sp
            )
        } else {
            SheetTitle("同步源地址", "「${prompt.deviceName}」想把它的点播源和直播订阅同步到这台电视")
            Text(
                "只同步源地址，不含账号凭据。允许后会记住这台设备，之后它同步过来不用再确认（带音乐脚本时仍会问一次，设置 → 多端同步 可删除）。",
                color = c.text2, fontSize = if (tv) 16.sp else 12.sp
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ZxButton(
                if (prompt.rememberDevice) "允许并记住" else "允许这一次",
                primary = true, onClick = { prompt.answer.complete(true) }
            )
            // 初始焦点落「拒绝」：遥控误按 OK 不会把陌生设备放进来，要允许得先移到左边
            ZxButton("拒绝", primary = false, focusRequester = deny, onClick = { prompt.answer.complete(false) })
        }
      }
    }
    ZxInitialFocus(deny, enabled = tv, key = prompt)
}
