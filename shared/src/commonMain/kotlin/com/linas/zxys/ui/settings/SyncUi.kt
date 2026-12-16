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
import com.linas.zxys.data.CrashLog
import com.linas.zxys.data.MultiSync
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.cast.QrSheet
import com.linas.zxys.ui.cast.SheetFrame
import com.linas.zxys.ui.cast.SheetTitle
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.delay

/*
 * 0.4.20 多端同步（Lin 定）：设置里填/生成同步码，手机导入源后点「同步到其他设备」，
 * 电视填同一个码后打开 App 自动收到。同步码显示二维码方便扫；配对后记住，可退出/换码。
 * TV 焦点：行和按钮都走 zxFocusable（遥控上下左右+OK），输码弹窗照导入弹窗规矩——
 * 焦点落输入框不弹输入法，按 OK 才弹，方向下直达「确定」。
 */
@Composable
fun SyncSettings() {
    val app = LocalApp.current
    var showQr by remember { mutableStateOf(false) }
    var showInput by remember { mutableStateOf(false) }
    val code = app.syncCode
    if (code.isBlank()) {
        SettingRow(
            "生成同步码",
            "手机和电视用同一个同步码，手机导入的源一键同步到电视",
            if (app.syncBusy) "…" else "生成"
        ) { app.createSyncCode() }
        SettingRow("输入同步码", "在其他设备上已经有同步码了，填进来配对", "输入") { showInput = true }
    } else {
        SettingRow("同步码", "其他设备填这个码就能收到本机同步的源；配对后记住，不用再输", code) { showQr = true }
        SettingRow(
            "同步到其他设备",
            "把本机点播源和直播订阅的地址发出去（只地址，不含凭据）",
            if (app.syncBusy) "…" else "同步"
        ) { app.pushSync() }
        SettingRow(
            "立即同步",
            "拉取其他设备最新同步的源并合并导入（不覆盖本机已有的）；打开 App 也会自动拉",
            if (app.syncBusy) "…" else "拉取"
        ) { app.pullSync() }
        SettingRow("退出 / 换码", "退出后本机不再自动同步，源不受影响", "退出") { app.exitSync() }
    }
    if (app.syncStatus.isNotBlank()) {
        val c = ZxTheme.colors
        val tv = LocalZxLayout.current.tv
        Text(app.syncStatus, color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
    }
    if (showQr && code.isNotBlank()) {
        val text = MultiSync.pairUrl(code)
        val m = remember(text) { CrashLog.qrMatrix?.invoke(text) }
        QrSheet(
            "同步码 $code",
            "在其他设备的「设置 → 多端同步 → 输入同步码」填这个码；\n手机扫二维码是进文件快传同一房间。\n$text",
            m
        ) { showQr = false }
    }
    if (showInput) SyncCodeDialog { showInput = false }
}

@Composable
private fun SyncCodeDialog(onClose: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val remote = LocalZxLayout.current.isTvDevice
    var input by remember { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    val inputFocus = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    val kb = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    ZxBackHandler(enabled = true) { onClose() }

    fun confirm() {
        if (!tv) kb?.hide()
        app.pairSyncCode(input) { ok -> if (ok) onClose() }
    }

    SheetFrame(onClose, widthTv = 0.62f) {
        SheetTitle("输入同步码", "12 位，形如 ABCD-EFGH-JKMN")
        Text(
            if (tv) "遥控移到输入框按 OK 弹输入法打字；大小写和横线不用管"
            else "填其他设备上显示的同步码，大小写和横线不用管",
            color = c.text2, fontSize = if (tv) 16.sp else 12.sp
        )
        Spacer(Modifier.height(12.dp))
        BasicTextField(
            input, { input = it.uppercase().take(16) },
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
                    if (input.isEmpty()) Text("ABCD-EFGH-JKMN", color = c.text3, fontSize = if (tv) 26.sp else 18.sp, fontWeight = FontWeight.Bold)
                    inner()
                }
            }
        )
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ZxButton(
                if (app.syncBusy) "校验中…" else "确定", primary = true,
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
