package com.linas.zxys

import androidx.compose.ui.window.ComposeUIViewController
import platform.UIKit.UIViewController

/** Swift 侧调用：MainViewControllerKt.MainViewController() */
fun MainViewController(): UIViewController = ComposeUIViewController { App(isTv = false) }
