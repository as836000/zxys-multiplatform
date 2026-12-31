package com.linas.zxys.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.linas.zxys.theme.ZxTheme
import com.linas.zxys.ui.MusicConfirmPrompt
import com.linas.zxys.ui.cast.SheetFrame
import com.linas.zxys.ui.cast.SheetTitle
import com.linas.zxys.ui.kit.LocalZxLayout
import com.linas.zxys.ui.kit.ZxBackHandler
import com.linas.zxys.ui.kit.ZxButton
import kotlinx.coroutines.delay

/** 音乐音源订阅确认/结果弹窗（导入确认个数、自动跟新确认、失败逐条回显共用）。 */
@Composable
fun MusicConfirmDialog(prompt: MusicConfirmPrompt) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val confirm = remember { FocusRequester() }
    ZxBackHandler(enabled = true) { prompt.answer.complete(false) }
    SheetFrame(onClose = { prompt.answer.complete(false) }, widthTv = 0.56f) {
        SheetTitle(prompt.title, "")
        Text(prompt.body, color = c.text2, fontSize = if (tv) 17.sp else 13.sp, lineHeight = if (tv) 26.sp else 20.sp)
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ZxButton(prompt.confirmLabel, primary = true, focusRequester = confirm, onClick = { prompt.answer.complete(true) })
            prompt.cancelLabel?.let { label ->
                ZxButton(label, primary = false, onClick = { prompt.answer.complete(false) })
            }
        }
    }
    LaunchedEffect(prompt) {
        delay(150)
        runCatching { confirm.requestFocus() }
    }
}
