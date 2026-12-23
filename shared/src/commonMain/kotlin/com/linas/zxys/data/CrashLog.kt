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
    private fun renderSoftFile() = dir() / "render_software.txt"

    /** 0.2.4：时间标签失败（老系统缺 java.time 等）不能连累日志本身。 */
    private fun safeTime(): String = try { localTimeLabel(nowMs()) } catch (_: Throwable) { "时间未知" }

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
        sb.append("壳 ").append(com.linas.zxys.platform.AppInfo.VERSION_NAME).append(" · ")
            .append(com.linas.zxys.platform.platformName()).append('\n')
        sb.append("时间：").append(safeTime()).append('\n')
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
        // 0.2.4：先收会话标记，format 万一再出错也不会被当成「原生崩溃」
        delete(sessionFile())
        val body = try { format(t, thread) } catch (e: Throwable) { "壳 ${com.linas.zxys.platform.AppInfo.VERSION_NAME}\n" + t.toString() + "\n（格式化堆栈失败：$e）\n" }
        writeText(fatalFile(), body + "\n最后几步：\n" + trailText() + "\n")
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
        delete(fatalFile()); delete(errorFile()); delete(seenFile()); delete(renderSoftFile())
    }

    // ---- 原生崩溃哨兵 ----
    // 0.2.3：每个 key 一个哨兵文件。0.2.2 之前共用一个 risky_pending.txt，jar/py 收尾时 endRisky() 会把
    // 同时进行的播放器哨兵一起删掉，播放器原生崩了也留不下记录（蓝叠上「没有崩溃日志」就是这么来的）。
    private fun keyFile(key: String) = dir() / ("risky_" + key.hashCode().toUInt().toString(16) + ".txt")

    /** 高危原生操作开始（key 例：jar:<jarUrl>）。同一个 key 再调一次 = 更新走到哪一步。 */
    fun beginRisky(key: String, what: String) {
        writeText(keyFile(key), "$key\n$what")
        trail(what)
    }
    /** 旧接口：只收旧版共用哨兵文件。新代码用 [endRisky] (key)。 */
    fun endRisky() = delete(pendingFile())
    /** 只收掉自己那个哨兵。 */
    fun endRisky(key: String) = delete(keyFile(key))

    // ---- 0.2.3：前台会话标记 + 最近几步足迹 ----
    // 进前台写 session 标记、全部界面退到后台删掉；下次启动标记还在 = 上次在前台被干掉了
    // （原生崩溃 / 系统杀进程，Java 抓不到）。足迹只记最近 [TRAIL_MAX] 条，同步写盘，进程死了也留得住。
    private fun sessionFile() = dir() / "session_alive.txt"
    private fun trailFile() = dir() / "trail.txt"
    private const val TRAIL_MAX = 20
    private var startChecked = false

    /** 记一步足迹（主线程 / 后台都可调；很轻，一行字）。 */
    fun trail(step: String) {
        try {
            // 不加锁：足迹只是诊断用，偶尔并发丢一行无所谓（commonMain 没有 synchronized）。
            val old = readText(trailFile())?.lines()?.filter { it.isNotBlank() } ?: emptyList()
            val line = safeTime() + "  " + redact(step.replace('\n', ' '))
            writeText(trailFile(), (old.takeLast(TRAIL_MAX - 1) + line).joinToString("\n"))
        } catch (_: Throwable) {
        }
    }

    private fun trailText(): String = readText(trailFile())?.takeIf { it.isNotBlank() } ?: "（无）"

    /** 有界面进前台（安卓：第一个 Activity onStart）。内容记「启动时刻|最近存活时刻」，供渲染降级判定「是不是刚启动就崩」。 */
    fun sessionForeground() { val t = nowMs(); writeText(sessionFile(), "$t|$t") }
    /** 桌面心跳：只更新存活时刻。用了很久才异常退出的，存活时刻离启动很远，渲染降级判定不会误判。 */
    fun sessionHeartbeat() {
        val start = readText(sessionFile())?.substringBefore('|')?.toLongOrNull() ?: return
        writeText(sessionFile(), "$start|${nowMs()}")
    }
    /** 全部界面退后台（安卓：最后一个 Activity onStop）——正常离开。正常退出顺带清掉软件渲染降级标记。 */
    fun sessionBackground() { delete(sessionFile()); delete(renderSoftFile()) }

    /**
     * 0.2.6：原生崩溃没有 Java 堆栈，靠平台补一段系统日志（安卓：本进程能读到的 logcat，
     * 里面有 libc 的「Fatal signal … in tid … (线程名)」和 backtrace）。由平台在 onAppStart 前挂上。
     */
    var nativeLogProvider: (() -> String?)? = null

    /** 启动时调一次（安卓 Application.onCreate 里尽早调；AppModel 取弹窗时还会再调，只跑一次）。 */
    fun onAppStart() = checkPendingOnStart()

    private fun header(): String =
        "壳 ${com.linas.zxys.platform.AppInfo.VERSION_NAME} · ${com.linas.zxys.platform.platformName()}\n"

    private fun checkPendingOnStart() {
        if (startChecked) return
        startChecked = true
        val fs = try { platformFileSystem() } catch (_: Throwable) { return }
        val pendings = ArrayList<String>()
        readText(pendingFile())?.let { pendings += it }
        delete(pendingFile())
        try {
            if (fs.exists(dir())) {
                for (f in fs.list(dir())) {
                    if (f.name.startsWith("risky_") && f.name != "risky_pending.txt") {
                        readText(f)?.let { pendings += it }
                        delete(f)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        val sessionDied = readText(sessionFile()) != null
        delete(sessionFile())
        if (pendings.isEmpty() && !sessionDied) {
            delete(trailFile())
            return
        }
        val sb = StringBuilder(header())
        val cur = blocked().toMutableSet()
        // 0.2.6/0.2.7：先捞系统日志；认出是 jar 自带原生库崩的（已隔离），就别再冤枉播放器去关硬解
        val nativeLog = try { nativeLogProvider?.invoke()?.takeIf { it.isNotBlank() } } catch (_: Throwable) { null }
        val jarSoCulprit = nativeLog?.startsWith("已隔离") == true
        if (pendings.isEmpty()) {
            sb.append("上次在前台异常退出（原生崩溃或被系统杀掉，没有 Java 堆栈）。\n")
        }
        for (p in pendings) {
            val key = p.substringBefore('\n')
            val what = p.substringAfter('\n', "")
            if (jarSoCulprit && key.startsWith("vlc:")) {
                sb.append("上次在「$what」时异常退出，但现场是 jar 原生库崩的，播放器设置不动。\n")
                continue
            }
            val action = if (key.startsWith("vlc:")) "播放器已自动切到兼容模式（软解）"
            else "已暂时停用：${redact(key)}"
            sb.append("上次在「$what」时异常退出（原生崩溃，没有 Java 堆栈）。\n").append(action).append('\n')
            cur.add(key)
        }
        if (pendings.isNotEmpty() || jarSoCulprit) sb.append("可在设置 →「上次崩溃日志」里点「解除停用」再试。\n")
        sb.append("\n最后几步：\n").append(trailText()).append('\n')
        // 0.2.6：附上系统日志里的崩溃现场（读不到就算了，不影响上面的内容）
        nativeLog?.let { sb.append("\n系统日志（崩溃现场）：\n").append(redact(it)).append('\n') }
        writeText(fatalFile(), sb.toString())
        delete(seenFile())
        delete(trailFile())
        if (cur.isNotEmpty()) writeText(blockedFile(), cur.joinToString("\n"))
    }

    fun blocked(): Set<String> = readText(blockedFile())?.lines()?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
    fun isBlocked(key: String): Boolean = key in blocked()
    /** 0.2.7：平台额外的“解除停用”（安卓：放开被隔离的 jar 原生库）。 */
    var onUnblockAll: (() -> Unit)? = null
    /** 0.2.7：平台那边有没有被停用/隔离的东西（决定要不要显示「解除停用」）。 */
    var hasPlatformBlocked: (() -> Boolean)? = null
    // ---- 0.3.1：jar 原生库默认隔离的总开关（见 NativeLibPolicy）----
    private fun allowNativeFile() = dir() / "allow_jar_native.txt"
    /** 设置「允许 jar 原生库（可能闪退）」：开 = 默认隔离规则全部放行。 */
    var allowJarNative: Boolean
        get() = readText(allowNativeFile()) != null
        set(v) {
            if (v) writeText(allowNativeFile(), "1") else delete(allowNativeFile())
            try { onJarNativePolicyChanged?.invoke() } catch (_: Throwable) { }
        }
    /** 平台（安卓）在开关变化后重新布置占位。 */
    var onJarNativePolicyChanged: (() -> Unit)? = null
    /** 平台说明当前默认规则（安卓：是否 ARM 转译）；null = 本平台没有 jar 原生库这回事。 */
    var jarNativeInfo: (() -> String)? = null

    fun anyBlocked(): Boolean = blocked().isNotEmpty() || (try { hasPlatformBlocked?.invoke() } catch (_: Throwable) { null } == true)
    fun unblockAll() {
        delete(blockedFile()); delete(renderSoftFile())
        try { onUnblockAll?.invoke() } catch (_: Throwable) { }
    }

    // ---- Windows OpenGL 渲染原生崩溃降级（桌面 chooseRenderApi 用）----
    // 现象：默认 Direct3D 起不来时 Skiko 退到 OpenGL，刚启动就在 OpenGL 上原生崩溃（无 Java 堆栈）。
    // 命中时桌面端那一次启动改软件渲染（一次性、不落盘锁），下次启动自动重试硬件；判定收紧见下。

    /**
     * 纯判断（可测）：只认「启动后短时间内死在 OpenGL 渲染」。
     * 会话标记还在（上次没正常退出）+ 最后一条渲染足迹是 OPENGL + 渲染时刻（足迹里 @epoch 毫秒）
     * 在会话启动后 [windowMs] 内 + 心跳存活时刻离启动也不超过 [windowMs]（真的是刚启动就死的）。
     * 用了很久才异常退出（强杀/更新覆盖/双开都算）不降级——
     * 2026-12-23 Lin 实测：旧判定把这种误判锁进软件渲染 3 天，版本号没升「升版失效」不触发，循环误判拖动卡。
     * 没有 @epoch 的旧足迹一律不降级。
     */
    fun openGlCrashDowngrade(sessionAlive: Boolean, trail: String, sessionStartMs: Long = 0L, lastAliveMs: Long = 0L, windowMs: Long = 120_000L): Boolean {
        if (!sessionAlive || sessionStartMs <= 0L) return false
        if (lastAliveMs - sessionStartMs > windowMs) return false
        val lastRender = trail.lines().map { it.trim() }.filter { it.contains("渲染") }.lastOrNull() ?: return false
        if (!lastRender.contains("OPENGL", ignoreCase = true)) return false
        val at = lastRender.substringAfterLast('@', "").trim().toLongOrNull() ?: return false
        return at - sessionStartMs in 0..windowMs
    }

    /** 上次是不是刚启动就死在 OpenGL 渲染上（会话标记 + 足迹都在本进程启动选择渲染方式时还没被清理）。 */
    fun lastCrashWasOpenGlRender(): Boolean {
        val parts = readText(sessionFile())?.trim()?.split('|') ?: return false
        val start = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val alive = parts.getOrNull(1)?.toLongOrNull() ?: start
        return openGlCrashDowngrade(sessionAlive = start > 0L, trail = trailText(), sessionStartMs = start, lastAliveMs = alive)
    }

    /**
     * 旧版软件渲染降级标记一律作废：降级只用一次（命中的那次启动走软件渲染，不再落盘锁），
     * 下次启动自动重试硬件；正常退出也清（见 sessionBackground）。启动选渲染方式前调一次清掉存量标记，
     * 升级后立刻恢复硬件渲染，不用等过期、不用点「清除记录」。
     */
    fun clearRenderSoftwareMark() = delete(renderSoftFile())
}
