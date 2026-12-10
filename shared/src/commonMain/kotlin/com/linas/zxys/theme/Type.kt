package com.linas.zxys.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.linas.zxys.res.Res
import com.linas.zxys.res.noto_sans_sc_bold
import com.linas.zxys.res.noto_sans_sc_regular
import org.jetbrains.compose.resources.Font

/**
 * 四端统一内置思源黑体 Noto Sans SC（子集：通用规范汉字表一级字 3500 + GB2312 一级字 + 界面用字 + 字母数字，
 * 常规/粗体两档，各约 1.2MB）。Black/SemiBold 落到粗体，Medium 落到常规。
 */
@Composable
fun zxFontFamily(): FontFamily = FontFamily(
    Font(Res.font.noto_sans_sc_regular, FontWeight.Normal),
    Font(Res.font.noto_sans_sc_bold, FontWeight.Bold),
)

fun zxTypography(f: FontFamily) = Typography(
    displayLarge = TextStyle(fontFamily = f, fontWeight = FontWeight.Black, fontSize = 92.sp),
    displayMedium = TextStyle(fontFamily = f, fontWeight = FontWeight.Black, fontSize = 68.sp),
    displaySmall = TextStyle(fontFamily = f, fontWeight = FontWeight.Black, fontSize = 36.sp),
    headlineSmall = TextStyle(fontFamily = f, fontWeight = FontWeight.Bold, fontSize = 24.sp),
    titleLarge = TextStyle(fontFamily = f, fontWeight = FontWeight.Bold, fontSize = 22.sp),
    titleMedium = TextStyle(fontFamily = f, fontWeight = FontWeight.Bold, fontSize = 17.sp),
    titleSmall = TextStyle(fontFamily = f, fontWeight = FontWeight.Bold, fontSize = 15.sp),
    bodyLarge = TextStyle(fontFamily = f, fontSize = 19.sp, lineHeight = 30.sp),
    bodyMedium = TextStyle(fontFamily = f, fontSize = 15.sp, lineHeight = 22.sp),
    bodySmall = TextStyle(fontFamily = f, fontSize = 13.sp),
    labelLarge = TextStyle(fontFamily = f, fontWeight = FontWeight.Bold, fontSize = 15.sp),
    labelMedium = TextStyle(fontFamily = f, fontSize = 13.sp),
    labelSmall = TextStyle(fontFamily = f, fontWeight = FontWeight.Bold, fontSize = 11.sp),
)
