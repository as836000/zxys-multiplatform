package com.linas.zxys.data

/**
 * 0.3.1：jar 爬虫自带原生库（.so）的放行规则——纯逻辑，四端共用、可单测。
 * 真正挡文件的是安卓的 NativeLibGuard（shared/androidMain）。
 *
 * 背景：蓝叠（x86 + Houdini 转译 ARM）上，「玩偶哥哥」等 jar 在起播后台线程里 System.load
 * cache/danMugo_v7.so（弹幕模块），1 秒内 SIGILL → 整个 App 闪退。0.2.7 只能「崩一次、下次启动再隔离」，
 * 0.3.1 改成预防：
 *  - 任何设备：已知弹幕/附加库（[BLACKLIST]）默认隔离；
 *  - ARM 转译设备（native bridge）：jar 放出来的第三方 .so 默认全部隔离；
 *  - Guard 解密库（文件名含 guard，如 wexguard_v7.so）是 jar 能跑的前提，不隔离（它崩了还有 0.2.1 的原生崩溃哨兵兜底）；
 *  - 设置里「允许 jar 原生库（可能闪退）」打开后以上默认规则全部放行（崩溃后学到的隔离名单另算，靠「解除停用」清）。
 */
object NativeLibPolicy {
    /** 已知弹幕 / 附加功能原生库（文件名小写匹配）。 */
    val BLACKLIST: List<Regex> = listOf(
        Regex("""^danmugo.*\.so$"""),
        Regex("""^(lib)?danmu.*\.so$"""),
        Regex("""^.*danmaku.*\.so$"""),
    )

    /** 启动时就在 cache/ 与 files/ 根目录占位的文件名（jar 释放前先挡住；匹配 [BLACKLIST] 的常见变体）。 */
    val PRESEED_NAMES: List<String> = listOf(
        "danMugo.so", "danMugo_v7.so", "danMugo_v8.so", "danMugo_v7a.so", "danMugo_arm.so",
        "danMugo_arm64.so", "danMugo_x86.so", "danMugo_x64.so", "libdanMugo.so", "libdanMugo_v7.so", "libdanMugo_v8.so",
    )

    /** jar 能跑的前提：Guard 解密库。 */
    private val ESSENTIAL = Regex("""^.*guard.*\.so$""")

    fun baseName(path: String): String = path.trimEnd('/').substringAfterLast('/')

    fun isBlacklisted(fileName: String): Boolean {
        val n = baseName(fileName).lowercase()
        return BLACKLIST.any { it.matches(n) }
    }

    fun isEssential(fileName: String): Boolean = ESSENTIAL.matches(baseName(fileName).lowercase())

    /**
     * 这个 jar 原生库默认要不要隔离。
     * @param nativeBridge 本机是不是 ARM 转译（[isNativeBridge]）
     * @param allowJarNative 设置里「允许 jar 原生库」
     */
    fun shouldBlock(fileName: String, nativeBridge: Boolean, allowJarNative: Boolean): Boolean {
        val n = baseName(fileName)
        if (!n.lowercase().endsWith(".so")) return false
        if (allowJarNative) return false
        if (isEssential(n)) return false
        if (isBlacklisted(n)) return true
        return nativeBridge
    }

    /**
     * 判定本机是不是靠 native bridge（Houdini / libndk_translation）跑 ARM 代码：
     * - ro.dalvik.vm.native.bridge 非空且不是 "0"；或
     * - 首选 ABI 是 x86/x86_64，而本进程实际跑的是 ARM（APK 只带 ARM 库时，x86 设备上整个进程都是转译的）；或
     * - 首选 ABI 是 x86/x86_64 且系统里有 libhoudini / libndk_translation。
     * @param processAbi 本进程跑的 ABI（安卓：nativeLibraryDir 末段 arm/arm64/x86/x86_64，或 os.arch）
     */
    fun isNativeBridge(
        supportedAbis: List<String>,
        processAbi: String?,
        bridgeProp: String?,
        hasTranslatorLib: Boolean = false,
    ): Boolean {
        val prop = bridgeProp?.trim().orEmpty()
        if (prop.isNotEmpty() && prop != "0") return true
        val primaryX86 = supportedAbis.firstOrNull()?.lowercase()?.startsWith("x86") == true
        if (!primaryX86) return false
        val p = processAbi?.trim()?.lowercase().orEmpty()
        if (p.startsWith("arm") || p == "aarch64") return true
        return hasTranslatorLib
    }

    /** ELF 头里的 e_machine（偏移 18，小端）；不是 ELF 返回 null。3=x86 62=x86_64 40=ARM 183=AArch64。 */
    fun elfMachine(header: ByteArray): Int? {
        if (header.size < 20) return null
        if (header[0] != 0x7F.toByte() || header[1] != 'E'.code.toByte() || header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()) return null
        val little = header[5].toInt() == 1
        val a = header[18].toInt() and 0xFF
        val b = header[19].toInt() and 0xFF
        return if (little) a or (b shl 8) else (a shl 8) or b
    }

    fun isArmMachine(machine: Int?): Boolean = machine == 40 || machine == 183

    /**
     * 0.2.7（挪到这里便于单测）：从 logcat（threadtime 格式）里找「崩溃前 3 秒内、同进程刚加载的、
     * 不在 APK / 系统目录里的 .so」。
     */
    fun findCulprit(lines: List<String>): String? {
        val fatalIdx = lines.indexOfLast { it.contains("Fatal signal") }
        if (fatalIdx < 0) return null
        val (fatalT, fatalPid) = parseLogLine(lines[fatalIdx]) ?: return null
        for (i in fatalIdx - 1 downTo 0) {
            val l = lines[i]
            val (t, pid) = parseLogLine(l) ?: continue
            if (fatalT - t > 3000) break
            if (pid != fatalPid) continue
            val so = addedRe.find(l)?.groupValues?.get(1) ?: continue
            if (so.startsWith("/data/app/") || so.startsWith("/system/") || so.startsWith("/vendor/")) continue
            return so
        }
        return null
    }

    private val lineRe = Regex("""^(\d\d-\d\d) (\d\d):(\d\d):(\d\d)\.(\d{3})\s+(\d+)\s+\d+\s+\w\s+""")
    private val addedRe = Regex("""Added shared library (\S+\.so)""")

    private fun parseLogLine(l: String): Pair<Long, String>? {
        val m = lineRe.find(l) ?: return null
        val g = m.groupValues
        return Pair(((g[2].toLong() * 60 + g[3].toLong()) * 60 + g[4].toLong()) * 1000 + g[5].toLong(), g[6])
    }
}
