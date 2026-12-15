package com.linas.zxys.platform

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 0.4.15：播放器崩溃护栏。播放内核协程里漏出的异常（含 Error：NoSuchMethodError / LinkageError 等）
 * 不再走线程默认处理器把进程带走：记进闪退日志（已拦下），把日志文本交给界面弹「闪退日志」窗，并让内核报错（外层自动换备用内核）。
 */
object PlayerCrashGuard {
    /** 拦下的崩溃日志文本（App 根部收集后弹 CrashDialog，弹完置 null）。 */
    val caught = MutableStateFlow<String?>(null)

    fun report(t: Throwable, where: String) {
        val text = try {
            com.linas.zxys.data.CrashLog.recordNonFatal(t)
            com.linas.zxys.data.CrashLog.trail("播放器护栏拦下（$where）：" + t::class.simpleName + " " + (t.message ?: "").take(160))
            com.linas.zxys.data.CrashLog.format(t, "$where（播放器护栏已拦下，没闪退）")
        } catch (_: Throwable) { "$where：$t" }
        caught.value = text
    }

    /** 给内核的 CoroutineScope 用：[onCrash] 里让内核进错误态（外层换备用内核）。 */
    fun handler(where: String, onCrash: (Throwable) -> Unit = {}): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, t ->
            report(t, where)
            try { onCrash(t) } catch (_: Throwable) { }
        }
}

/**
 * 0.4.15：系统原生内核（Media3/ExoPlayer）能不能用的判定（纯函数，单测覆盖）。
 * 天猫魔盒 YunOS 的 /system/framework/libyunosfw.jar 在启动类路径上带了旧版 Guava，
 * 它会盖住 APK 里的新版 Guava（父加载器优先），Media3 一建播放器就 NoSuchMethodError（ImmutableMap.Builder.buildOrThrow）。
 * [hasBuildOrThrow]：ImmutableMap.Builder 有没有 buildOrThrow()（Guava 31+）；[guavaFromSystem]：Guava 是不是系统加载器给的（不是 APK 自己的）。
 * 返回 null = 可用；否则是给用户看的一句原因。
 */
object NativeKernelProbe {
    fun decide(hasBuildOrThrow: Boolean, guavaFromSystem: Boolean, probeFailed: Boolean = false): String? = when {
        probeFailed -> "系统原生内核自检失败，本机固定用 libVLC"
        !hasBuildOrThrow -> "本机系统自带旧版组件（Guava）与系统原生内核冲突，固定用 libVLC"
        guavaFromSystem -> "本机系统组件（Guava）会盖住播放器自带的版本，为防闪退固定用 libVLC"
        else -> null
    }

    /** 运行时真碰上链接类错误（类/方法缺失、静态初始化失败）= 本机这套 Media3 用不了，本次运行不再试。 */
    fun isLinkageFailure(t: Throwable): Boolean {
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth < 6) {
            val n = c::class.simpleName ?: ""
            if (n == "NoSuchMethodError" || n == "NoSuchFieldError" || n == "NoClassDefFoundError" ||
                n == "ExceptionInInitializerError" || n == "IncompatibleClassChangeError" ||
                n == "AbstractMethodError" || n == "LinkageError" || n == "VerifyError" || n == "UnsatisfiedLinkError"
            ) return true
            c = c.cause; depth++
        }
        return false
    }
}
