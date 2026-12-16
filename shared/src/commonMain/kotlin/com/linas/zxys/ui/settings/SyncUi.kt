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
import com.linas.zxys.ui.cast.QrSheet
import com.linas.zxys.ui.cast.SheetFrame
import com.linas.zxys.ui.cast.SheetTitle
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.delay

/*
 * 0.4.20 多端同步（Lin 定局域网直连，不依附外部服务）：两个入口——
 * 电视端「接收同步」开本机服务显示二维码，并只在这页开着时 UDP 广播自己（关页即停，
 * 不常驻广播）；手机端「同步到电视」点开时搜索电视，列出来点一台直接推，
 * 扫码/手动填地址保留作兜底。首次推电视弹窗确认，确认后记住这台手机免确认。
 * TV 焦点：行和按钮都走 zxFocusable（遥控上下左右+OK），输地址弹窗照导入弹窗规矩——
 * 焦点落输入框不弹输入法，按 OK 才弹，方向下直达「确定」。
 */
@Composable
fun SyncSettings() {
    val app = LocalApp.current
    var showReceive by remember { mutableStateOf(false) }
    var showSend by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { app.refreshSyncTrusted() }
    SettingRow(
        "接收同步",
        "电视开接收，手机自动找到这台把导入的源同步过来（同一个 WiFi）",
        "接收"
    ) { showReceive = true }
    SettingRow(
        "同步到电视",
        "自动找电视，点一台把本机源地址直连发过去（只地址，不含凭据）",
        if (app.syncBusy) "…" else "同步"
    ) { showSend = true }
    // 已记住的发送设备：确认过的手机之后一键推免确认；删了下次要重新确认。
    app.syncTrusted.forEach { (id, name) ->
        SettingRow(
            "已记住：${name.ifBlank { "手机" }}",
            "这台设备同步过来免确认",
            "删除"
        ) { app.removeSyncTrusted(id) }
    }
    if (app.syncStatus.isNotBlank()) {
        val c = ZxTheme.colors
        val tv = LocalZxLayout.current.tv
        Text(app.syncStatus, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
    }
    if (showReceive) SyncReceiveSheet { showReceive = false }
    if (showSend) SyncSendDialog { showSend = false }
}

/** 电视端接收页：打开即起服务显示二维码，收到或关闭即停（令牌一次性）。 */
@Composable
private fun SyncReceiveSheet(onClose: () -> Unit) {
    val app = LocalApp.current
    LaunchedEffect(Unit) { app.startSyncReceive() }
    DisposableEffect(Unit) { onDispose { app.stopSyncReceive() } }
    val handle = app.syncReceive
    // 收到同步包后 AppModel 清掉句柄，这里自动关页（状态行会报收到几条）。
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(handle) {
        if (handle != null) started = true
        else if (started) onClose()
    }
    val url = handle?.url.orEmpty()
    val address = url.removePrefix("zxys://sync?h=").let { q ->
        val m = q.split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
        if (m["h"].isNullOrBlank()) "" else "${m["h"]}:${m["p"]}/${m["t"]}"
    }
    QrSheet(
        "接收同步",
        if (url.isBlank()) "接收服务起不来，确认连着 WiFi 后关掉重开"
        else "手机「设置 → 多端同步 → 同步到电视」会自动找到这台，点一下就推过来；\n也可以用手机系统相机扫二维码，或手动填：\n$address\n这页关掉就不再被发现",
        remember(url) { handle?.qrMatrix() }
    ) { onClose() }
}

/** 手机端同步：打开时搜索电视（电视须开着接收页），点一台直接推；手动填地址作兜底。 */
@Composable
private fun SyncSendDialog(onClose: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val remote = LocalZxLayout.current.isTvDevice
    var input by remember { mutableStateOf(app.syncLastTarget) }
    var focused by remember { mutableStateOf(false) }
    val inputFocus = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    ZxBackHandler(enabled = true) { onClose() }

    fun confirm() {
        if (!tv) kb?.hide()
        app.sendSyncTo(input) { ok -> if (ok) onClose() }
    }

    LaunchedEffect(Unit) { app.discoverSyncTvs() }
    SheetFrame(onClose, widthTv = 0.62f) {
        SheetTitle("同步到电视", "电视先打开「接收同步」，这里会自动找到它")
        // 自动发现列表：点一台直接推（首次电视弹窗确认，之后免确认）
        when {
            app.syncDiscovering -> Text(
                "正在找电视…", color = c.text2, fontSize = if (tv) 16.sp else 12.sp
            )
            app.syncTvs.isEmpty() -> Text(
                "没找到电视：确认电视开着「接收同步」、同一个 WiFi，再点重新搜索；也可以扫电视二维码或手动填地址",
                color = c.text2, fontSize = if (tv) 16.sp else 12.sp
            )
            else -> app.syncTvs.forEach { tvDevice ->
                ZxButton(
                    "${tvDevice.name}（${tvDevice.host}）", primary = true,
                    onClick = { app.sendSyncToTv(tvDevice) { ok -> if (ok) onClose() } }
                )
                Spacer(Modifier.height(10.dp))
            }
        }
        Spacer(Modifier.height(6.dp))
        ZxButton(
            if (app.syncDiscovering) "搜索中…" else "重新搜索", primary = false,
            onClick = { app.discoverSyncTvs() }
        )
        Spacer(Modifier.height(14.dp))
        Text(
            if (tv) "遥控移到输入框按 OK 弹输入法打字；形如 192.168.1.20:9960/令牌"
            else "形如 192.168.1.20:9960/令牌；也可以直接用系统相机扫电视二维码",
            color = c.text2, fontSize = if (tv) 16.sp else 12.sp
        )
        Spacer(Modifier.height(12.dp))
        BasicTextField(
            input, { input = it.trim().take(80) },
            singleLine = true,
            textStyle = TextStyle(color = c.text, fontSize = if (tv) 26.sp else 18.sp, fontWeight = FontWeight.Bold, fontFamily = androidx.compose.material3.LocalTextStyle.current.fontFamily),
            cursorBrush = SolidColor(c.accent),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                showKeyboardOnFocus = !remote
            ),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { confirm() }),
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
                }.fillMaxWidth().heightIn(min = if (tv) 72.dp else 56.dp)
                .liquidGlass(RoundedCornerShape(16.dp), GlassLevel.Regular)
                .then(if (focused) Modifier.border(2.dp, c.accent, RoundedCornerShape(16.dp)) else Modifier)
                .focusRequester(inputFocus)
                .onFocusChanged { focused = it.isFocused }.padding(16.dp),
            decorationBox = { inner ->
                Box {
                    if (input.isEmpty()) Text("192.168.1.20:9960/令牌", color = c.text3, fontSize = if (tv) 26.sp else 18.sp, fontWeight = FontWeight.Bold)
                    inner()
                }
            }
        )
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ZxButton(
                if (app.syncBusy) "同步中…" else "确定", primary = true,
                modifier = Modifier.onPreviewKeyEvent {
                    if (tv && it.type == KeyEventType.KeyDown && it.key == Key.DirectionUp)
                        runCatching { inputFocus.requestFocus() }.isSuccess else false
                },
                focusRequester = confirmFocus,
                onClick = { confirm() }
            )
            ZxButton("取消", primary = false, onClick = onClose)
        }
    }
    // TV 初始焦点落输入框（不自动弹输入法，按 OK 才弹——导入弹窗同款规矩）
    LaunchedEffect(Unit) {
        delay(200)
        runCatching { inputFocus.requestFocus() }
    }
}

/** 电视端首次同步确认：允许后记住这台手机，之后一键推免确认（设置里可删）。 */
@Composable
fun SyncConfirmDialog(prompt: com.linas.zxys.ui.SyncConfirmPrompt) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val allow = remember { FocusRequester() }
    ZxBackHandler(enabled = true) { prompt.answer.complete(false) }
    SheetFrame(onClose = { prompt.answer.complete(false) }, widthTv = 0.56f) {
        SheetTitle("同步源地址", "「${prompt.deviceName}」想把它的点播源和直播订阅同步到这台电视")
        Text(
            "只同步源地址，不含账号凭据。允许后会记住这台设备，之后它同步过来不用再确认（设置 → 多端同步 可删除）。",
            color = c.text2, fontSize = if (tv) 16.sp else 12.sp
        )
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ZxButton("允许并记住", primary = true, focusRequester = allow, onClick = { prompt.answer.complete(true) })
            ZxButton("拒绝", primary = false, onClick = { prompt.answer.complete(false) })
        }
    }
    LaunchedEffect(prompt) {
        delay(150)
        runCatching { allow.requestFocus() }
    }
}
