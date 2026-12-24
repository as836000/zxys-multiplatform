package com.linas.zxys.engine

import android.content.Context
import android.os.Build
import android.os.FileObserver
import android.util.Log
import com.linas.zxys.data.CrashLog
import com.linas.zxys.data.NativeLibPolicy
import java.io.File
import java.util.zip.ZipFile

/**
 * 0.3.1：jar 爬虫自带原生库的「事前」隔离（0.2.7 只能崩一次、下次启动再隔离）。
 *
 * 挡法沿用 0.2.7：在 .so 该落地的路径上放一个**非空占位目录**（里面一个 .zxys_blocked）。
 * jar 再释放：FileOutputStream 打不开目录、File.delete() 删不掉非空目录 → 只抛 Java 异常；
 * jar 若跳过释放直接 System.load(目录) → UnsatisfiedLinkError。后台线程的异常被全局处理器拦下只结束那条线程，
 * 爬虫调用线程上的异常被 JarEngine.callSpider 的 runCatching 收住——源的其他功能照常，进程不再被 SIGILL 拖死。
 *
 * 四道关：
 *  1. 启动 / 开关变化时：崩溃学到的路径（crash/so_quarantine.txt）+ 已知弹幕库常见文件名在 cache/、files/ 根目录先占位；
 *  2. 每次加载 jar 前：扫 jar 的 zip 条目，凡是要隔离的 *.so，按文件名在 cache/、files/ 占位；
 *  3. FileObserver 盯 cache/、files/ 根目录：新出现的 .so（CREATE/写完/改名进来）立刻删掉换占位；
 *  4. 加载完、每次爬虫调用后再扫一遍（cache 两层、files 与 app_* 一层），漏网的下次用前挡住。
 * Guard 解密库（*guard_v7/v8.so）、Chaquopy、APK 自带库不碰。
 */
object NativeLibGuard {
    private const val TAG = "NativeLibGuard"
    private const val MARK = ".zxys_blocked"
    private const val KIND_AUTO = "auto"
    private const val KIND_CRASH = "crash"

    @Volatile private var appCtx: Context? = null
    @Volatile var nativeBridge: Boolean = false
        private set
    private val observers = ArrayList<FileObserver>()
    /** jar 初始化（Init.init + 爬虫 init）进行中的数量：这期间新出现的非黑名单库视为 jar 运行必需（Guard 等），记下放行。 */
    private val initDepth = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var initAllowCache: MutableSet<String>? = null
    @Volatile private var lastSweep = 0L

    fun init(context: Context) {
        val ctx = context.applicationContext ?: context
        appCtx = ctx
        nativeBridge = try { detectNativeBridge(ctx) } catch (_: Throwable) { false }
        // 0.4.10：转译机（蓝叠等）上系统原生 ExoPlayer（纯 Java + 系统 MediaCodec，不经过转译）是更稳的默认，
        // 但机器慢，0.4.9 的 10 s / 4.5 s 没出画面就换 libVLC（ARM 原生库全程跑在 houdini 里）——日志里就是这么换过去的。
        // 放宽到点播 25 s、直播 15 s；真报错仍会换 VLC。
        if (nativeBridge) {
            com.linas.zxys.platform.NativePlayers.vodTimeoutMs = 25_000L
            com.linas.zxys.platform.NativePlayers.liveTimeoutMs = 15_000L
            // 蓝叠实测闪退链：Exo 无首帧自动翻 ARM libVLC，houdini 里原生崩。
            // 转译机默认系统 Exo（纯 Java+系统解码不经转译），且不自动翻备用；手动切保留。
            com.linas.zxys.platform.NativePlayers.defaultKernel = com.linas.zxys.platform.PlayerKernel.Native
            com.linas.zxys.platform.NativePlayers.noBackupAutoSwitch = true
            com.linas.zxys.platform.NativePlayers.translatedKernel = true
            com.linas.zxys.data.DisplayCaps.hevcHw = false
        }
        CrashLog.onJarNativePolicyChanged = { refresh() }
        CrashLog.onUnblockAll = { clearLearned() }
        CrashLog.hasPlatformBlocked = { learned().isNotEmpty() }
        CrashLog.jarNativeInfo = { info() }
        refresh()
        startWatching(ctx)
    }

    /**
     * 0.4.2：设置里的「诊断」整块去掉了，「允许 jar 原生库」开关跟着删——一律走默认安全规则
     * （转译设备隔离 jar 第三方 .so、任何设备隔离弹幕库、Guard 解密库放行）。以前打开过开关的存值不再生效，
     * 免得没有入口关掉。
     */
    private fun allow(): Boolean = false

    fun info(): String = if (nativeBridge)
        "本机是 ARM 转译环境（蓝叠 / x86 模拟器等）：默认隔离 jar 自带的全部原生库（弹幕等附加功能不可用，Guard 解密库除外）"
    else "默认只隔离已知会闪退的弹幕库（danMugo 等）"

    // ---------- 检测 ----------

    private fun detectNativeBridge(ctx: Context): Boolean {
        val abis = Build.SUPPORTED_ABIS.toList()
        val procAbi = try { File(ctx.applicationInfo.nativeLibraryDir).name } catch (_: Throwable) { null }
            ?: System.getProperty("os.arch")
        val prop = sysProp("ro.dalvik.vm.native.bridge")
        val tr = listOf(
            "/system/lib/libhoudini.so", "/system/lib64/libhoudini.so",
            "/system/lib/libndk_translation.so", "/system/lib64/libndk_translation.so",
        ).any { try { File(it).exists() } catch (_: Throwable) { false } }
        val r = NativeLibPolicy.isNativeBridge(abis, procAbi, prop, tr)
        Log.i(TAG, "abis=$abis proc=$procAbi bridge=$prop translator=$tr → nativeBridge=$r")
        return r
    }

    private fun sysProp(key: String): String? = try {
        val c = Class.forName("android.os.SystemProperties")
        c.getMethod("get", String::class.java).invoke(null, key) as? String
    } catch (_: Throwable) {
        try {
            val p = ProcessBuilder("getprop", key).redirectErrorStream(true).start()
            val s = p.inputStream.bufferedReader().readText().trim()
            p.destroy(); s
        } catch (_: Throwable) { null }
    }

    // ---------- 占位 ----------

    private fun ownPath(ctx: Context, p: String): Boolean =
        p.startsWith(ctx.applicationInfo.dataDir) || p.startsWith("/data/user/0/${ctx.packageName}/") ||
            p.startsWith("/data/data/${ctx.packageName}/")

    /** 在 f 的位置放占位目录（已有的真 .so 文件先删）。返回是否真的拦了一个文件。 */
    private fun block(f: File, kind: String): Boolean {
        var removed = false
        try {
            if (f.isFile) { removed = f.delete() }
            if (!f.exists()) f.mkdirs()
            if (f.isDirectory) {
                val m = File(f, MARK)
                if (!m.exists()) m.writeText(kind)
            }
        } catch (_: Throwable) { }
        return removed
    }

    private fun isPlaceholder(f: File) = f.isDirectory && File(f, MARK).isFile
    private fun placeholderKind(f: File) = try { File(f, MARK).readText().trim() } catch (_: Throwable) { "" }

    private fun roots(ctx: Context): List<File> = listOfNotNull(ctx.cacheDir, ctx.filesDir)

    /** 重新布置：学到的 + （开关没开时）默认规则；开关开了就撤掉默认占位。 */
    @Synchronized
    fun refresh() {
        val ctx = appCtx ?: return
        for (p in learned()) {
            if (ownPath(ctx, p)) block(File(p), KIND_CRASH)
        }
        if (allow()) {
            removeAutoPlaceholders(ctx)
        } else {
            for (dir in roots(ctx)) for (n in NativeLibPolicy.PRESEED_NAMES) block(File(dir, n), KIND_AUTO)
            sweep(force = true)
        }
    }

    private fun removeAutoPlaceholders(ctx: Context) {
        val learnedSet = learned().toSet()
        forEachCandidate(ctx) { f ->
            if (isPlaceholder(f) && placeholderKind(f) == KIND_AUTO && f.absolutePath !in learnedSet) {
                try { f.deleteRecursively() } catch (_: Throwable) { }
            }
        }
    }

    // ---------- jar 初始化窗口 ----------

    fun beginJarInit() { initDepth.incrementAndGet() }
    fun endJarInit() { if (initDepth.decrementAndGet() < 0) initDepth.set(0) }

    private fun initAllowFile(): File? = appCtx?.let { File(it.filesDir, "crash/so_init_allow.txt") }

    private fun initAllow(): MutableSet<String> {
        initAllowCache?.let { return it }
        val s = java.util.Collections.synchronizedSet(HashSet<String>())
        try { initAllowFile()?.takeIf { it.exists() }?.readLines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.let { s.addAll(it) } } catch (_: Throwable) { }
        initAllowCache = s
        return s
    }

    private fun rememberInitLib(name: String) {
        val set = initAllow()
        if (set.add(name)) {
            try {
                val f = initAllowFile() ?: return
                f.parentFile?.mkdirs()
                f.writeText(synchronized(set) { set.joinToString("\n") })
            } catch (_: Throwable) { }
            Log.i(TAG, "jar 初始化阶段加载的库，放行：$name")
        }
    }

    /**
     * 此刻要不要挡这个文件名。黑名单任何时候都挡；转译机上的其他库：jar 初始化阶段出现的记为必需放行，
     * 之后（起播、弹幕等后台功能）新出现的一律挡。
     */
    private fun shouldBlockNow(name: String): Boolean {
        if (!NativeLibPolicy.shouldBlock(name, nativeBridge, allow())) return false
        if (NativeLibPolicy.isBlacklisted(name)) return true
        if (initDepth.get() > 0) { rememberInitLib(name); return false }
        return name !in initAllow()
    }

    // ---------- 加载 jar 前 ----------

    /** 加载 jar 前：jar 里带的 .so 按文件名先占位（jar 释放到 cache/ 或 files/ 根目录时写不进去）。 */
    fun beforeJarLoad(jarFile: File) {
        val ctx = appCtx ?: return
        if (allow()) return
        try {
            ZipFile(jarFile).use { zip ->
                val e = zip.entries()
                while (e.hasMoreElements()) {
                    val name = e.nextElement().name
                    if (!name.lowercase().endsWith(".so")) continue
                    val base = NativeLibPolicy.baseName(name)
                    // 加载前只预占黑名单库：转译机上其余库要等 jar 初始化完再判（Guard 之类初始化必需的库不能误挡）
                    if (!NativeLibPolicy.isBlacklisted(base)) continue
                    for (dir in roots(ctx)) block(File(dir, base), KIND_AUTO)
                }
            }
        } catch (_: Throwable) { }
        sweep(force = true)
    }

    // ---------- 扫描 ----------

    private val skipDirs = Regex("""(?i)^(chaquopy|image_cache|coil.*|okhttp.*|http.*|webview.*|odex|oat|jar)$""")

    private fun forEachCandidate(ctx: Context, fn: (File) -> Unit) {
        fun walk(dir: File, depth: Int) {
            val list = try { dir.listFiles() } catch (_: Throwable) { null } ?: return
            for (f in list) {
                if (f.name.lowercase().endsWith(".so")) { fn(f); continue }
                if (depth > 1 && f.isDirectory && !skipDirs.matches(f.name)) walk(f, depth - 1)
            }
        }
        ctx.cacheDir?.let { walk(it, 2) }
        ctx.filesDir?.let { walk(it, 1) }
        // getDir("xxx") 建的 app_* 目录（有的 jar 把库放这里）
        try {
            File(ctx.applicationInfo.dataDir).listFiles()?.filter { it.isDirectory && it.name.startsWith("app_") && !it.name.startsWith("app_webview") }
                ?.forEach { walk(it, 1) }
        } catch (_: Throwable) { }
    }

    /** 扫一遍：要隔离的真 .so 文件删掉换占位。最多 2 秒一次（force 除外）。 */
    fun sweep(force: Boolean = false) {
        val ctx = appCtx ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastSweep < 2000) return
        lastSweep = now
        if (allow()) return
        if (initDepth.get() > 0) return
        try {
            forEachCandidate(ctx) { f ->
                if (f.isFile && shouldBlockNow(f.name)) {
                    if (block(f, KIND_AUTO)) note(f)
                }
            }
        } catch (_: Throwable) { }
    }

    private fun note(f: File) {
        Log.w(TAG, "已拦下 jar 原生库：${f.absolutePath}")
        try { CrashLog.trail("已拦下 jar 原生库 ${f.name}（防闪退）") } catch (_: Throwable) { }
    }

    // ---------- 实时盯 ----------

    @Suppress("DEPRECATION")
    private fun startWatching(ctx: Context) {
        synchronized(observers) {
            if (observers.isNotEmpty()) return
            for (dir in roots(ctx)) {
                try {
                    val path = dir.absolutePath
                    val ob = object : FileObserver(path, CREATE or CLOSE_WRITE or MOVED_TO) {
                        override fun onEvent(event: Int, name: String?) {
                            if (name == null || !name.lowercase().endsWith(".so")) return
                            if (!shouldBlockNow(name)) return
                            val f = File(path, name)
                            if (f.isFile && block(f, KIND_AUTO)) note(f)
                        }
                    }
                    ob.startWatching()
                    observers.add(ob) // 持有强引用，不然被回收就不盯了
                } catch (_: Throwable) { }
            }
        }
    }

    // ---------- 崩溃后学到的（0.2.7） ----------

    private fun listFile(): File? = appCtx?.let { File(it.filesDir, "crash/so_quarantine.txt") }

    fun learned(): List<String> = try {
        listFile()?.takeIf { it.exists() }?.readLines()?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
    } catch (_: Throwable) { emptyList() }

    fun addLearned(path: String) {
        try {
            val lf = listFile() ?: return
            val cur = learned().toMutableSet()
            if (cur.add(path)) {
                lf.parentFile?.mkdirs()
                lf.writeText(cur.joinToString("\n"))
            }
        } catch (_: Throwable) { }
        refresh()
    }

    @Synchronized
    fun clearLearned() {
        for (p in learned()) {
            try { File(p).takeIf { isPlaceholder(it) }?.deleteRecursively() } catch (_: Throwable) { }
        }
        try { listFile()?.delete() } catch (_: Throwable) { }
        // 默认规则照旧（开关「允许 jar 原生库」另管）
        refresh()
    }
}
