package com.linas.tvplayer.next

import android.app.Application
import android.util.Log
import com.linas.tvplayer.next.py.PyEngine
import com.linas.zxys.engine.LegacyMigration
import com.linas.zxys.engine.ZxysAndroid
import java.io.File

class ZxysApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 数据层/引擎初始化（TlsTrust、JarEngine 只存 context）。
        ZxysAndroid.init(this)
        // 0.2.1：全局崩溃捕获（堆栈写 files/crash/last_crash.txt，下次启动弹窗 / 设置里可看）
        com.linas.zxys.data.installCrashHandler()
        // 0.2.3：先认上次有没有在前台死掉（原生崩溃），再挂前台会话标记 + 足迹
        // 0.2.6：上次原生崩溃时，从 logcat 里捞崩溃现场（7.x 起应用只能读到自己 uid 的日志，正好够用）
        com.linas.zxys.data.CrashLog.nativeLogProvider = { readCrashLogcat(this) }
        // 0.2.7：jar 自带原生库导致的崩溃，隔离那个 .so（每次启动重新挡一遍；解除停用时一起放开）
        // 0.3.1：改成事前隔离——已知弹幕库默认挡，ARM 转译机（蓝叠）jar 自带的第三方库默认全挡（NativeLibGuard）
        com.linas.zxys.engine.NativeLibGuard.init(this)
        com.linas.zxys.data.CrashLog.onAppStart()
        com.linas.zxys.data.CrashLog.trail(
            "启动 · 安卓 ${android.os.Build.VERSION.RELEASE} · ABI ${android.os.Build.SUPPORTED_ABIS.joinToString("/")} · ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"
        )
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(a: android.app.Activity) {
                if (started++ == 0) com.linas.zxys.data.CrashLog.sessionForeground()
            }
            override fun onActivityStopped(a: android.app.Activity) {
                if (--started <= 0) { started = 0; com.linas.zxys.data.CrashLog.sessionBackground() }
            }
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
            override fun onActivityResumed(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })
        // py 引擎：只存 context，首次调用才启动 Python（冷启动 1–3 秒）。
        PyEngine.init(this)
        ZxysAndroid.pyEngine = PyEngine
        // 删配置后清引擎缓存（旧版 ImportScreen：py 删脚本、jar 删 jar 缓存）
        com.linas.zxys.platform.EngineCache.cleaner = { doomed ->
            for (s in doomed) {
                try {
                    when (s.kind) {
                        "spider" -> PyEngine.deleteScript(s.api)
                        "jar" -> if (s.jarUrl.isNotBlank()) com.linas.zxys.engine.JarEngine.deleteJarCache(s.jarUrl)
                    }
                } catch (e: Exception) {
                    Log.w("ZxysApp", "清缓存失败：${e.message}")
                }
            }
        }
        // 首启迁移旧版数据（只跑一次）。现在包名是 .next，读不到旧 app 沙箱：
        // 如果把旧版 filesDir 拷到 Android/data/<包名>/files/legacy-import/ 下，就从那里导入；
        // 包名改回 com.linas.tvplayer 覆盖安装后，filesDir 原地就是旧数据，这里只做规整。
        try {
            val legacyDir = getExternalFilesDir(null)?.let { File(it, "legacy-import") }?.takeIf { it.isDirectory }
            LegacyMigration.migrateIfNeeded(this, legacyDir)?.let { Log.i("ZxysApp", it.toString()) }
        } catch (e: Exception) {
            Log.w("ZxysApp", "旧数据迁移失败：${e.message}")
        }
    }
}

/**
 * 0.2.6：读 logcat 里和崩溃有关的行：libc 的 Fatal signal、DEBUG 的 backtrace / Abort message、
 * AndroidRuntime、Houdini 转译报错；外加最后 20 行兜底。最多 3 秒、最多 140 行。
 */
private fun readCrashLogcat(ctx: android.content.Context): String? {
    return try {
        // 0.4.6：显式读 crash 缓冲区（原生崩溃的 backtrace / AndroidRuntime 堆栈在这里；部分 ROM / 蓝叠默认不带它），
        // 读不了就退回默认缓冲区
        val snapshot = runLogcat(listOf("logcat", "-d", "-v", "threadtime", "-b", "main", "-b", "system", "-b", "crash", "-t", "3000"))
            .takeIf { it.isNotEmpty() && !(it.size < 3 && it.any { l -> l.contains("Unable to open log device") || l.contains("Permission denied") }) }
            ?: runLogcat(listOf("logcat", "-d", "-v", "threadtime", "-t", "3000"))
        val exitInfo = lastExitReason(ctx)
        if (snapshot.isEmpty()) return exitInfo
        val keys = listOf(
            "Fatal signal", " F libc", " F DEBUG", "backtrace", "Abort message", "SIGSEGV", "SIGABRT",
            "SIGILL", "SIGBUS", "houdini", "Houdini", "AndroidRuntime", "FATAL", "native crash",
            "lowmemorykiller", "Process com.linas", "OutOfMemory", "Out of memory"
        )
        val hit = snapshot.filter { l -> keys.any { l.contains(it) } || Regex(" F [A-Za-z]").containsMatchIn(l) }
        val out = (hit.takeLast(120) + listOf("—— 最后 20 行 ——") + snapshot.takeLast(20))
        val culprit = com.linas.zxys.data.NativeLibPolicy.findCulprit(snapshot)
        val head = if (culprit != null) {
            com.linas.zxys.engine.NativeLibGuard.addLearned(culprit)
            "已隔离 jar 自带的原生库：${culprit.substringAfterLast('/')}（崩溃前一刻刚加载它；对应源的弹幕等附加功能可能不可用，其他照常）\n"
        } else ""
        (exitInfo?.let { it + "\n" } ?: "") + head + out.joinToString("\n")
    } catch (_: Throwable) {
        null
    }
}

/** 0.4.6：系统记下的上一次进程退出原因（安卓 11+：被内存不足杀 / 原生崩溃 / 信号 / ANR，带当时内存占用）。
 * 蓝叠等环境里崩溃那一刻的 logcat 常常已经读不到，这条至少说明是怎么没的。 */
private fun lastExitReason(ctx: android.content.Context): String? {
    if (android.os.Build.VERSION.SDK_INT < 30) return null
    return try {
        val am = ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val list = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 3)
        val e = list.firstOrNull() ?: return null
        val reason = when (e.reason) {
            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足被系统杀掉"
            android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃（native）"
            android.app.ApplicationExitInfo.REASON_CRASH -> "Java 崩溃"
            android.app.ApplicationExitInfo.REASON_SIGNALED -> "被信号杀掉（signal ${e.status}）"
            android.app.ApplicationExitInfo.REASON_ANR -> "无响应（ANR）"
            android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "资源占用过高被杀"
            android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "自己退出（status ${e.status}）"
            android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "用户 / 系统强行停止"
            android.app.ApplicationExitInfo.REASON_OTHER -> "其他"
            else -> "原因码 ${e.reason}"
        }
        val t = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(e.timestamp))
        val trace = try {
            if (e.reason == android.app.ApplicationExitInfo.REASON_ANR)
                e.traceInputStream?.bufferedReader()?.useLines { it.take(40).joinToString("\n") }
            else null
        } catch (_: Throwable) { null }
        "上次退出（系统记录）：$t · $reason · pss ${e.pss / 1024}MB rss ${e.rss / 1024}MB · ${e.description ?: ""}" +
            (trace?.let { "\n$it" } ?: "")
    } catch (_: Throwable) {
        null
    }
}

private fun runLogcat(cmd: List<String>): List<String> {
    return try {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val lines: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
        val reader = Thread {
            try {
                proc.inputStream.bufferedReader().useLines { seq -> seq.forEach { lines.add(it) } }
            } catch (_: Throwable) {
            }
        }
        reader.start()
        reader.join(3000)
        try { proc.destroy() } catch (_: Throwable) { }
        synchronized(lines) { ArrayList(lines) }
    } catch (_: Throwable) {
        emptyList()
    }
}
