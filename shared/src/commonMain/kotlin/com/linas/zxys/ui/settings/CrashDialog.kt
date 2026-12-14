package com.linas.zxys.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.CrashLog
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.delay

/**
 * 0.2.1：崩溃日志弹窗（启动时有没看过的崩溃自动弹；设置 →「上次崩溃日志」也能打开）。
 * 复制 / 扫码（手机扫二维码看全文，TV 上不好复制）/ 解除停用（原生崩溃时停用的 jar）/ 清除。
 */
@Composable
fun CrashDialog(text: String, onClose: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val clip = LocalClipboardManager.current
    var showQr by remember { mutableStateOf(false) }
    val closeFocus = remember { FocusRequester() }
    val qr = remember(text, showQr) { if (showQr) CrashLog.qrMatrix?.invoke(qrText(text)) else null }
    ZxBackHandler(enabled = true) { onClose() }
    Box(
        // 0.2.8：点弹窗外面就关（以前点外面没反应，手机上只能找「关闭」）
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f))
            // 不用 clickable 当遮罩：它本身是焦点目标，电视遥控会落到看不见的遮罩上（与 SheetFrame 同修）
            .pointerInput(Unit) { detectTapGestures { onClose() } },
        contentAlignment = Alignment.Center
    ) {
        Column(
            Modifier.fillMaxWidth(if (tv) 0.7f else 0.94f).fillMaxHeight(0.82f)
                .liquidGlass(RoundedCornerShape(22.dp), GlassLevel.Thick, 0.94f)
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(if (tv) 32.dp else 18.dp)
        ) {
            Text("上次闪退日志", color = c.text, fontSize = if (tv) 30.sp else 20.sp, fontWeight = FontWeight.Black)
            Text("复制或扫码发给开发者；日志里的播放地址已隐去，只留域名。", color = c.text2, fontSize = if (tv) 16.sp else 12.sp, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    text, color = c.text2, fontSize = if (tv) 14.sp else 11.sp, lineHeight = if (tv) 20.sp else 15.sp,
                    modifier = Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(12.dp)).background(c.bg)
                        .verticalScroll(rememberScrollState()).padding(12.dp)
                )
                if (qr != null) QrCode(qr, Modifier.size(if (tv) 320.dp else 180.dp).align(Alignment.CenterVertically))
            }
            Spacer(Modifier.height(14.dp))
            // 0.2.8：按钮多时自动换行（手机上 5 个按钮以前挤出屏幕）
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ZxButton("关闭", primary = true, onClick = onClose, focusRequester = closeFocus)
                ZxButton("复制", primary = false, onClick = {
                    runCatching { clip.setText(AnnotatedString(text)) }
                    app.toast("已复制")
                })
                if (CrashLog.qrMatrix != null) ZxButton(if (showQr) "收起二维码" else "扫码查看", primary = false, onClick = { showQr = !showQr })
                if (CrashLog.anyBlocked()) ZxButton("解除停用", primary = false, onClick = {
                    CrashLog.unblockAll(); app.toast("已解除，下次用到会重新加载")
                })
                ZxButton("清除记录", primary = false, onClick = { CrashLog.clear(); onClose() })
            }
        }
    }
    LaunchedEffect(Unit) { if (tv) { delay(150); runCatching { closeFocus.requestFocus() } } }
}

/** 二维码装得下的长度（UTF-8 约 2900 字节，留余量；中文 3 字节）。 */
private fun qrText(text: String): String {
    var t = text
    while (t.encodeToByteArray().size > 2200 && t.length > 50) t = t.take((t.length * 0.85).toInt())
    return t
}
