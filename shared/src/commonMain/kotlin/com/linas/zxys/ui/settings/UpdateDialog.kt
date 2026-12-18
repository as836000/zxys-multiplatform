package com.linas.zxys.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.data.SelfUpdate
import com.linas.zxys.platform.AppInfo
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.LocalApp
import com.linas.zxys.ui.kit.*
import kotlinx.coroutines.delay

/**
 * 0.4.11「有新版本」弹窗（App 根部，播放页不弹）。
 * 安卓：立即更新（下载 → 核对包名 / 签名 → 系统安装器）；iOS / 桌面：打开下载页。都有「以后再说」（这个版本不再自动弹）。
 */
@Composable
fun UpdateDialog(f: SelfUpdate.Found, onClose: () -> Unit) {
    val app = LocalApp.current
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val uri = LocalUriHandler.current
    val mainFocus = remember { FocusRequester() }
    val canInstall = SelfUpdate.canSelfInstall && f.apk != null
    ZxBackHandler(enabled = true) { if (!app.updateBusy) onClose() }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f))
            // 不用 clickable 当遮罩：它本身是焦点目标，电视遥控会落到看不见的遮罩上（与 SheetFrame 同修）
            .pointerInput(Unit) { detectTapGestures { if (!app.updateBusy) onClose() } },
        contentAlignment = Alignment.Center
    ) {
        Column(
            Modifier.fillMaxWidth(if (tv) 0.5f else 0.9f)
                .liquidGlass(RoundedCornerShape(22.dp), GlassLevel.Thick, 0.94f)
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(if (tv) 32.dp else 20.dp)
        ) {
            Text("有新版本 ${f.version}", color = c.text, fontSize = if (tv) 30.sp else 20.sp, fontWeight = FontWeight.Black)
            Text(
                "当前 ${AppInfo.VERSION_NAME}（${AppInfo.VERSION_CODE}）→ ${f.version}" + (f.versionCode?.let { "（$it）" } ?: ""),
                color = c.text2, fontSize = if (tv) 17.sp else 13.sp, modifier = Modifier.padding(top = 8.dp)
            )
            Text(
                when {
                    canInstall -> "下载约 ${(f.apk!!.size / 1_000_000)} MB，下完调系统安装器覆盖安装（签名相同，设置和源都保留）。"
                    SelfUpdate.abi != null -> "这个版本没有适合本机的安装包，可以去下载页看看。"
                    else -> "这台设备不能自动安装，点「打开下载页」去下载。"
                },
                color = c.text3, fontSize = if (tv) 15.sp else 12.sp, modifier = Modifier.padding(top = 6.dp)
            )
            if (app.updateStatus.isNotBlank() && (app.updateBusy || app.updateStatus.startsWith("更新失败") || app.updateStatus.startsWith("请"))) {
                Text(app.updateStatus, color = c.accent, fontSize = if (tv) 17.sp else 13.sp, modifier = Modifier.padding(top = 10.dp))
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (canInstall) ZxButton(if (app.updateBusy) "下载中…" else "立即更新", primary = true, onClick = { if (!app.updateBusy) app.installUpdate(f) }, focusRequester = mainFocus)
                else ZxButton("打开下载页", primary = true, onClick = { runCatching { uri.openUri(f.pageUrl) }; onClose() }, focusRequester = mainFocus)
                ZxButton("以后再说", primary = false, onClick = { if (!app.updateBusy) { app.ignoreUpdate(f); onClose() } })
            }
        }
    }
    LaunchedEffect(Unit) { if (tv) { delay(150); runCatching { mainFocus.requestFocus() } } }
}
