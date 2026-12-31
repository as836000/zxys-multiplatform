package com.linas.zxys.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.linas.zxys.ui.kit.ZxInitialFocus
import com.linas.zxys.ui.kit.zxFocusTrap

/** 音乐音源订阅确认/结果弹窗（导入确认个数、自动跟新确认、失败逐条回显共用）。 */
@Composable
fun MusicConfirmDialog(prompt: MusicConfirmPrompt) {
    val c = ZxTheme.colors
    val tv = LocalZxLayout.current.tv
    val initial = remember { FocusRequester() }
    ZxBackHandler(enabled = true) { prompt.answer.complete(false) }
    SheetFrame(onClose = { prompt.answer.complete(false) }, widthTv = 0.56f) {
      Column(Modifier.fillMaxWidth().zxFocusTrap()) {
        SheetTitle(prompt.title, "")
        Text(prompt.body, color = c.text2, fontSize = if (tv) 17.sp else 13.sp, lineHeight = if (tv) 26.sp else 20.sp)
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // 有取消钮时初始焦点落取消（装脚本类确认防误按）；只有确认钮的结果弹窗落确认
            ZxButton(
                prompt.confirmLabel, primary = true,
                focusRequester = if (prompt.cancelLabel == null) initial else null,
                onClick = { prompt.answer.complete(true) },
            )
            prompt.cancelLabel?.let { label ->
                ZxButton(label, primary = false, focusRequester = initial, onClick = { prompt.answer.complete(false) })
            }
        }
      }
    }
    ZxInitialFocus(initial, enabled = tv, key = prompt)
}
