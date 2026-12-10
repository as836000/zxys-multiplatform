package com.linas.zxys.data

import okio.Path

/**
 * 0.2.1 热修：崩溃日志（同 fix16 CrashReporter 的思路，四端共用）。
 *
 * - 致命：JVM 平台在启动时 [installCrashHandler]（jvmShared）挂 Thread.setDefaultUncaughtExceptionHandler，
 *   把堆栈写到 files/crash/last_crash.txt，再交给系统（照常退出）。下次启动 App 根部弹窗显示，可复制 / 扫码看，
 *   设置页「上次崩溃日志」也能看。
 * - 非致命：协程里漏出来的异常（AppModel 作用域的 CoroutineExceptionHandler）记到 last_error.txt，界面只提示不崩。
 * - 原生崩溃（Java 抓不到，比如 jar 的 Guard .so 在模拟器上段错误）：高危原生操作前 [beginRisky] 写哨兵，
 *   做完 [endRisky] 删掉；下次启动发现哨兵还在 = 上次死在这一步，转成崩溃日志，并记下这个 jar 先停用（[isBlocked]），
 *   避免一打开就闪退的死循环。
 */
object CrashLog {
    private fun dir(): Path = platformFilesDir() / "crash"
    private fun fatalFile() = dir() / "last_crash.txt"
    private fun errorFile() = dir() / "last_error.txt"
    private fun pendingFile() = dir() / "risky_pending.txt"
    private fun blockedFile() = dir() / "blocked.txt"
    private fun seenFile() = dir() / "last_crash.seen"

    /** 二维码点阵（jvm 平台注入 zxing；没有就不显示「扫码」）。 */
    var qrMatrix: ((String) -> Array<BooleanArray>?)? = null

    private fun readText(p: Path): String? = try {
        val fs = platformFileSystem()
        if (fs.exists(p)) fs.read(p) { readUtf8() } else null
    } catch (_: Throwable) { null }

    private fun writeText(p: Path, text: String) {
        try {
            val fs = platformFileSystem()
            fs.createDirectories(dir())
            fs.write(p) { writeUtf8(text) }
        } catch (_: Throwable) {
        }
    }

    private fun delete(p: Path) { try { platformFileSystem().delete(p) } catch (_: Throwable) { } }

    /** 堆栈文本（cause 链限深 8，防环）。 */
    fun format(t: Throwable, thread: String = ""): String {
        val sb = StringBuilder()
        sb.append("ZXYS ").append(com.linas.zxys.platform.AppInfo.VERSION_NAME).append(" · ")
            .append(com.linas.zxys.platform.platformName()).append('\n')
        sb.append("时间：").append(localTimeLabel(nowMs())).append('\n')
        if (thread.isNotBlank()) sb.append("线程：").append(thread).append('\n')
        val seen = HashSet<Int>()
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth < 8 && seen.add(c.hashCode())) {
            if (depth > 0) sb.append("Caused by: ")
            sb.append(c.stackTraceToString().lineSequence().take(if (depth == 0) 60 else 25).joinToString("\n")).append('\n')
            c = c.cause
            depth++
        }
        return redact(sb.toString())
    }

    /** 播放地址里的 token/key 之类别写进日志（fix16 CrashReporter.redact 同款思路：只留域名）。 */
    private fun redact(s: String): String =
        s.replace(Regex("""(https?://[^/\s"']+)[^\s"']*""")) { it.groupValues[1] + "/…" }

    fun recordFatal(t: Throwable, thread: String) {
        writeText(fatalFile(), format(t, thread))
        delete(seenFile())
    }

    /** 后台线程异常（已拦下，进程没退）。 */
    fun recordBackground(t: Throwable, thread: String) {
        writeText(errorFile(), format(t, "$thread（后台线程，已拦下，没闪退）"))
    }

    fun recordNonFatal(t: Throwable) {
        writeText(errorFile(), format(t, "协程（已拦下，没闪退）"))
    }

    /** 设置页看的：上次崩溃（没有则 null）。 */
    fun lastCrash(): String? = readText(fatalFile())?.takeIf { it.isNotBlank() }
    fun lastError(): String? = readText(errorFile())?.takeIf { it.isNotBlank() }

    /** 启动时调：有没看过的崩溃就返回（弹一次窗）。 */
    fun takeUnseen(): String? {
        checkPendingOnStart()
        val t = lastCrash() ?: return null
        if (readText(seenFile()) != null) return null
        writeText(seenFile(), "1")
        return t
    }

    fun clear() {
        delete(fatalFile()); delete(errorFile()); delete(seenFile())
    }

    // ---- 原生崩溃哨兵 ----
    /** 高危原生操作开始（key 例：jar:<jarUrl>）。 */
    fun beginRisky(key: String, what: String) = writeText(pendingFile(), "$key\n$what")
    fun endRisky() = delete(pendingFile())

    private fun checkPendingOnStart() {
        val p = readText(pendingFile()) ?: return
        delete(pendingFile())
        val key = p.substringBefore('\n')
        val what = p.substringAfter('\n', "")
        writeText(
            fatalFile(),
            "ZXYS ${com.linas.zxys.platform.AppInfo.VERSION_NAME} · ${com.linas.zxys.platform.platformName()}\n" +
                "上次在「$what」时异常退出（原生崩溃，没有 Java 堆栈）。\n" +
                "已暂时停用：${redact(key)}\n可在设置 →「上次崩溃日志」里点「解除停用」再试。\n"
        )
        delete(seenFile())
        val cur = blocked().toMutableSet()
        if (cur.add(key)) writeText(blockedFile(), cur.joinToString("\n"))
    }

    fun blocked(): Set<String> = readText(blockedFile())?.lines()?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
    fun isBlocked(key: String): Boolean = key in blocked()
    fun unblockAll() = delete(blockedFile())
}
