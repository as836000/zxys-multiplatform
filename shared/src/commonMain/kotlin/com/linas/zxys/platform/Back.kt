package com.linas.zxys.platform

import androidx.compose.runtime.Composable

/** 系统返回键：安卓走 OnBackPressedDispatcher，其他平台空实现（桌面在根部监听 Esc）。 */
@Composable
expect fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit)
