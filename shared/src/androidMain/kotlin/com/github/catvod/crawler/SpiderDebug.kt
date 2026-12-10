package com.github.catvod.crawler

import android.util.Log

/**
 * 12.9：宿主提供的 TVBox jar 爬虫日志类。
 * jar（DexClassLoader 加载）链接时需要这个类存在，包名类名必须一字不差。
 * 方法签名按 Dex 的 method 表（只有 log(String) 与 log(Throwable) 两个引用）：
 * jar 的 Init.init() → startFloatBall() 会注册 ActivityLifecycleCallbacks，
 * 之后每次 Activity 回到前台都调 SpiderDebug.log——12.8 没这个类，
 * 主线程直接 NoClassDefFoundError 闪退（引擎的 try/catch 拦不住，不在调 spider 的路径上）。
 * 实现只写 logcat，别的什么都不做。
 */
object SpiderDebug {
    // 审查第 18 条：参数可空——jar 常写 SpiderDebug.log(e.getMessage())，message 为 null 时
    // Kotlin 的非空入参检查会在主线程（ActivityLifecycleCallbacks 里）抛 NPE 闪退。
    @JvmStatic
    fun log(msg: String?) {
        try {
            Log.d("SpiderDebug", msg ?: "null")
        } catch (_: Throwable) {
        }
    }

    @JvmStatic
    fun log(t: Throwable?) {
        try {
            Log.d("SpiderDebug", if (t == null) "null" else Log.getStackTraceString(t))
        } catch (_: Throwable) {
        }
    }
}
