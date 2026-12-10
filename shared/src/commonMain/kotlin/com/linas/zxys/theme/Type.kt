package com.linas.zxys.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 字号参照方案：手机 36/17/13，TV 标题 92/68、正文 19–24。
 * TODO(第二期)：内置思源黑体 Noto Sans SC（compose resources），目前用系统默认无衬线字体。
 */
val ZxFont: FontFamily = FontFamily.SansSerif

fun zxTypography() = Typography(
    displayLarge = TextStyle(fontFamily = ZxFont, fontWeight = FontWeight.Black, fontSize = 92.sp, letterSpacing = 3.sp),
    displayMedium = TextStyle(fontFamily = ZxFont, fontWeight = FontWeight.Black, fontSize = 68.sp, letterSpacing = 2.sp),
    displaySmall = TextStyle(fontFamily = ZxFont, fontWeight = FontWeight.Black, fontSize = 36.sp, letterSpacing = 1.sp),
    headlineSmall = TextStyle(fontFamily = ZxFont, fontWeight = FontWeight.Bold, fontSize = 24.sp),
    titleLarge = TextStyle(fontFamily = ZxFont, fontWeight = FontWeight.Bold, fontSize = 22.sp),
    titleMedium = TextStyle(fontFamily = ZxFont, fontWeight = FontWeight.SemiBold, fontSize = 17.sp),
    titleSmall = TextStyle(fontFamily = ZxFont, fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
    bodyLarge = TextStyle(fontFamily = ZxFont, fontSize = 19.sp, lineHeight = 30.sp),
    bodyMedium = TextStyle(fontFamily = ZxFont, fontSize = 15.sp, lineHeight = 22.sp),
    bodySmall = TextStyle(fontFamily = ZxFont, fontSize = 13.sp),
    labelLarge = TextStyle(fontFamily = ZxFont, fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
    labelSmall = TextStyle(fontFamily = ZxFont, fontWeight = FontWeight.Bold, fontSize = 11.sp),
)
