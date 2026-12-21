package com.linas.zxys.adb

import com.linas.zxys.net.Bytes

/**
 * 4期：ADB 传输协议（AOSP system/core/adb/protocol.txt），参考 AtvBox 的 Swift ADBProtocol/ADBConnection。
 * 消息头 24 字节全小端：command, arg0, arg1, data_length, data_checksum, magic(= command ^ 0xffffffff)；
 * checksum = 载荷各字节之和（新版 adb 不校验，但老盒子要）。
 */
object Adb {
    const val VERSION = 0x01000000
    const val MAX_DATA = 256 * 1024
    const val SYNC_DATA_MAX = 64 * 1024

    const val A_SYNC = 0x434e5953
    const val A_CNXN = 0x4e584e43
    const val A_AUTH = 0x48545541
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257
    const val A_STLS = 0x534c5453

    const val AUTH_TOKEN = 1
    const val AUTH_SIGNATURE = 2
    const val AUTH_RSAPUBLICKEY = 3

    fun name(cmd: Int): String = when (cmd) {
        A_SYNC -> "SYNC"; A_CNXN -> "CNXN"; A_AUTH -> "AUTH"; A_OPEN -> "OPEN"
        A_OKAY -> "OKAY"; A_CLSE -> "CLSE"; A_WRTE -> "WRTE"; A_STLS -> "STLS"
        else -> cmd.toString(16)
    }

    fun cstr(s: String): ByteArray = s.encodeToByteArray() + 0
}

class AdbMessage(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray = ByteArray(0)) {
    fun encode(): ByteArray {
        val out = ByteArray(24 + data.size)
        Bytes.putLe32(out, 0, command)
        Bytes.putLe32(out, 4, arg0)
        Bytes.putLe32(out, 8, arg1)
        Bytes.putLe32(out, 12, data.size)
        Bytes.putLe32(out, 16, checksum(data))
        Bytes.putLe32(out, 20, command xor -1)
        data.copyInto(out, 24)
        return out
    }

    override fun toString(): String = "${Adb.name(command)}($arg0,$arg1,${data.size}B)"

    companion object {
        fun checksum(d: ByteArray): Int {
            var s = 0
            for (b in d) s += b.toInt() and 0xFF
            return s
        }

        /** 解 24 字节头：返回 (command, arg0, arg1, 载荷长度)；magic 不对抛异常。 */
        fun parseHeader(h: ByteArray): IntArray {
            require(h.size >= 24)
            val cmd = Bytes.readLe32(h, 0)
            val magic = Bytes.readLe32(h, 20)
            if (magic != (cmd xor -1)) throw IllegalStateException("ADB 报文头校验失败")
            return intArrayOf(cmd, Bytes.readLe32(h, 4), Bytes.readLe32(h, 8), Bytes.readLe32(h, 12))
        }

        fun decode(all: ByteArray): AdbMessage {
            val h = parseHeader(all)
            return AdbMessage(h[0], h[1], h[2], all.copyOfRange(24, 24 + h[3]))
        }
    }
}

/** sync 子协议的一条：id(4 字符) + 长度 LE + 内容。 */
object AdbSyncMsg {
    fun make(id: String, payload: ByteArray): ByteArray = id.encodeToByteArray() + Bytes.le32(payload.size) + payload
    fun header(id: String, len: Int): ByteArray = id.encodeToByteArray() + Bytes.le32(len)
}

/** 0.4.29：设备所有者（Device Owner）回读结论。[UNKNOWN] = 读不到/认不出，绝不能当「无所有者」往下设。 */
enum class DeviceOwnerKind { NONE, HOMEOWNER, OTHER, UNKNOWN }

/** 0.4.29：设备所有者回读结果。[raw] 是与所有者相关的原始输出片段（限长），原样显示给用户看。 */
data class DeviceOwnerRead(
    val kind: DeviceOwnerKind,
    val component: String? = null,
    val pkg: String? = null,
    val raw: String = "",
)

/** adb 的 input text：空格 → %s，并单引号包起来（单引号本身转义）。 */
object AdbText {
    fun inputTextCommand(text: String): String {
        val esc = text.replace(" ", "%s").replace("'", "'\\''")
        return "input text '$esc'"
    }

    /**
     * 0.4.20：发到电视的文字 / 链接。以前整串一条 `input text`，链接常常到电视上缺一截或干脆没有：
     *  - 安卓 `input text` 逐字按虚拟键盘的键码注入，键盘上没有的字（中文、全角符号、emoji）一个都打不出——
     *    整条命令报 Exception 退出，**一个字都不落**（而界面照样提示「已发送」）。
     *  - 粘贴来的链接常带换行 / 制表符：换行注入成回车键，输入框当场提交，后半截丢掉。
     *  - 长串一口气注入，老盒子（安卓 5/6、YunOS）的输入法来不及收，会吞字（越长越容易丢后半截）。
     * 现在：去掉首尾空白、换行 / 制表符；像链接的（xxx://… 或 www.…）把空格、中文等非 ASCII 按 UTF-8 百分号编码
     *（浏览器 / 播放器都认，链接本身不变）；再按 [chunk] 个字一段，用 `;` 串成一条 shell 命令依次注入（一次 ADB 往返）。
     * & ? # = ; | 等符号都在单引号里，电视上的 shell 不会解释。
     */
    fun sendTextCommand(text: String, chunk: Int = 24): String {
        val t = normalizeForTv(text)
        if (t.isEmpty()) return ""
        return chunked(t, chunk).joinToString(";") { inputTextCommand(it) }
    }

    /** 像不像链接：有 scheme://，或 www. 开头。 */
    fun looksLikeLink(text: String): Boolean {
        val t = text.trim()
        return Regex("^[A-Za-z][A-Za-z0-9+.-]*://\\S").containsMatchIn(t) || t.startsWith("www.", ignoreCase = true)
    }

    internal fun normalizeForTv(text: String): String {
        val t = text.trim()
        return if (looksLikeLink(t)) {
            // 链接里本不该有空白：换行 / 制表符直接去掉；中间的空格、中文按百分号编码
            val noCtl = t.filter { it != '\r' && it != '\n' && it != '\t' }
            val sb = StringBuilder()
            for (ch in noCtl) {
                if (ch.code in 0x21..0x7E) sb.append(ch)
                else for (b in ch.toString().encodeToByteArray()) {
                    val v = b.toInt() and 0xFF
                    sb.append('%').append("0123456789ABCDEF"[v shr 4]).append("0123456789ABCDEF"[v and 15])
                }
            }
            sb.toString()
        } else t.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
    }

    /** 切段：不把 %XX 拆开、不在 "%s" 中间断（input text 只在同一段里把 %s 当空格）。 */
    internal fun chunked(t: String, size: Int): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < t.length) {
            var end = minOf(i + size, t.length)
            // 段尾落在 %X / % 上就往前退到 % 之前（%XX 三个字符一起走）
            val pct = t.lastIndexOf('%', end - 1)
            if (pct >= i && pct > end - 3 && end < t.length && pct > i) end = pct
            out += t.substring(i, end)
            i = end
        }
        return out
    }

    /** 电视上 input 报错（键盘打不出某个字、命令不存在）时的输出 → 给用户的原因；没报错回 null。 */
    fun inputError(out: String): String? {
        val o = out.trim()
        if (o.isEmpty()) return null
        return when {
            o.contains("Exception", true) || o.contains("Error", true) ->
                "电视没收下（电视输入法打不出其中的字，如中文 / 全角符号）"
            o.contains("not found", true) || o.contains("inaccessible", true) -> "电视上没有 input 命令"
            else -> null
        }
    }

    /** CNXN 横幅里的型号：device::ro.product.name=x;ro.product.model=y;… */
    fun modelOf(banner: String): String =
        banner.split(';').firstOrNull { it.contains("ro.product.model=") }?.substringAfter("ro.product.model=")?.trim() ?: ""

    /** 0.4.8：CNXN 横幅 device::…;features=cmd,shell_v2,… → 特性集合。 */
    fun featuresOf(banner: String): Set<String> =
        banner.split(';').firstOrNull { it.trim().startsWith("features=") }?.substringAfter("features=")?.split(',')?.map { it.trim() }?.filter { it.isNotBlank() }?.toSet()
            ?: emptySet()

    /** pm list packages 输出 → 包名列表（排序）。 */
    fun parsePackages(out: String): List<String> =
        out.lines().map { it.trim() }.filter { it.startsWith("package:") }.map { it.removePrefix("package:").substringAfterLast('=').trim() }
            .filter { it.isNotBlank() }.distinct().sorted()

    // ---- 电视桌面（HOME）：解析默认桌面 / 某个包的桌面入口 ----
    private val componentRe = Regex("([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)/[A-Za-z0-9_.$]+")

    /** 组件名能不能直接拼进 shell 命令（只许包名/类名字符；读不出的、带空格引号的绝不拼）。 */
    fun isSafeComponent(c: String): Boolean =
        c.length in 4..300 && componentRe.matchEntire(c) != null

    /** 组件 → 包名（认不出 null）。已知入口（如自有桌面）先把包加进候选查 dumpsys 时用。 */
    fun packageOfComponent(c: String): String? =
        componentRe.matchEntire(c.trim())?.groupValues?.get(1)

    /**
     * 0.4.24：全名组件 → 短名写法（类名以包名为前缀时），如
     * com.zxys.tvdesktop/com.zxys.tvdesktop.DesktopActivity → com.zxys.tvdesktop/.DesktopActivity。
     * 个别厂商 ROM（云OS）的 cmd 只认短名、认全名却静默失败，两写法都试、试完回读确认才算数。
     */
    fun shortComponent(c: String): String {
        val pkg = packageOfComponent(c.trim()) ?: return c
        val cls = c.substringAfter('/', "")
        return if (cls.startsWith("$pkg.")) "$pkg/${cls.removePrefix(pkg)}" else c
    }


    // ---- 设备所有者（Device Owner，0.4.29）----

    /**
     * 0.4.29：`dpm set-device-owner <扁平化组件>` 命令构造。组件先过 isSafeComponent（只许包名/类名字符），
     * 带空格、引号、命令拼接符的直接拒，绝不拼进 shell。扁平写法两种都合法（全名 / 短名），调用方两写法都试、
     * 每试完立刻回读确认（沿用设默认桌面的口径）。
     */
    fun deviceOwnerSetCommand(component: String): String {
        require(isSafeComponent(component)) { "设备所有者组件名不安全" }
        return "dpm set-device-owner $component"
    }

    /**
     * 0.4.29：解析设备所有者输出（`dpm get-device-owner` 的回话，或 `dumpsys device_policy` 里所有者那一段）。
     * 只认「所有者」那一段附近的内容：整份 dumpsys 里别处组件再多也不会被误认成所有者（段落按缩进收，
     * 遇到同级下一个段头即停，最多看 13 行）。
     * - 明说「No device owner」/「Device owner: null」之类且段里没有所有者组件 → NONE
     * - 段里出现 homeowner 包（组件或 packageName=）→ HOMEOWNER（组件尽量展开全名）
     * - 段里出现别的组件 / packageName= → OTHER
     * - 读不出、认不出（空输出、命令不存在的报错文案、别的 ROM 怪格式）→ UNKNOWN。
     *   UNKNOWN 时调用方必须停手，不得假装「无所有者」就去设置。
     */
    fun parseDeviceOwner(out: String, homeownerPkg: String = TvToolbox.HOMEOWNER_PACKAGE): DeviceOwnerRead {
        val lines = out.lines()
        fun excerpt(l0: List<String>) = l0.map { it.trim() }.filter { it.isNotBlank() }.joinToString("\n").take(400)
        if (lines.none { it.isNotBlank() }) return DeviceOwnerRead(DeviceOwnerKind.UNKNOWN, raw = "")
        // 单行就是个扁平组件（个别 ROM 的 get-device-owner 只吐这一行）
        val only = out.trim()
        if (!only.contains("\n") && isSafeComponent(only)) {
            val pkg = packageOfComponent(only)
            val full = expandComponent(componentRe.matchEntire(only)!!, pkg!!)
            return DeviceOwnerRead(
                if (pkg == homeownerPkg) DeviceOwnerKind.HOMEOWNER else DeviceOwnerKind.OTHER,
                full, pkg, only
            )
        }
        val segStart = lines.indexOfFirst {
            Regex("(?i)device[\\s-]*owner|mdeviceowner").containsMatchIn(it)
        }
        if (segStart < 0) return DeviceOwnerRead(DeviceOwnerKind.UNKNOWN, raw = excerpt(lines).take(200))
        val headerIndent = lines[segStart].takeWhile { it == ' ' || it == '\t' }.length
        var segEnd = segStart + 1
        while (segEnd < lines.size && segEnd < segStart + 13) {
            val l = lines[segEnd]
            if (l.isBlank()) { segEnd++; continue }
            val ind = l.takeWhile { it == ' ' || it == '\t' }.length
            if (ind <= headerIndent) break
            segEnd++
        }
        val seg = lines.subList(segStart, segEnd)
        val segText = seg.joinToString("\n")
        val segLower = segText.lowercase()
        // 段里所有组件（展开相对类名）；homeowner 优先于别的组件
        val comps = componentRe.findAll(segText).map { expandComponent(it, it.groupValues[1]) }.distinct().toList()
        val homeComp = comps.firstOrNull { packageOfComponent(it) == homeownerPkg }
        if (homeComp != null) return DeviceOwnerRead(DeviceOwnerKind.HOMEOWNER, homeComp, homeownerPkg, excerpt(seg))
        val pkgNameRe = Regex("packageName=([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)")
        val pkgNames = pkgNameRe.findAll(segText).map { it.groupValues[1] }.distinct().toList()
        if (homeownerPkg in pkgNames) {
            return DeviceOwnerRead(DeviceOwnerKind.HOMEOWNER, null, homeownerPkg, excerpt(seg))
        }
        comps.firstOrNull()?.let {
            return DeviceOwnerRead(DeviceOwnerKind.OTHER, it, packageOfComponent(it), excerpt(seg))
        }
        pkgNames.firstOrNull()?.let {
            return DeviceOwnerRead(DeviceOwnerKind.OTHER, null, it, excerpt(seg))
        }
        val nonePhrases = listOf("no device owner", "device owner is not set", "device owner not set", "not a device owner")
        if (nonePhrases.any { it in segLower } ||
            Regex("(?i)device[\\s-]*owner\\s*[:=]\\s*(null|none)\\b").containsMatchIn(segText) ||
            Regex("(?i)mdeviceowner\\s*[:=]\\s*(null|none)\\b").containsMatchIn(segText)
        ) {
            return DeviceOwnerRead(DeviceOwnerKind.NONE, raw = excerpt(seg))
        }
        return DeviceOwnerRead(DeviceOwnerKind.UNKNOWN, raw = excerpt(seg))
    }

    /** 包名能不能直接拼进 shell 命令（冻结/解冻前校验，只许包名字符）。 */
    fun isSafePackage(p: String): Boolean =
        p.length in 3..200 && Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+").matches(p)

    /** `cmd package resolve-activity --brief ... HOME` 输出 → 组件（相对类名展开成全名）；认不出 null。 */
    fun parseHomeResolve(out: String): String? {
        for (line in out.lines().reversed()) {
            val m = componentRe.find(line.trim()) ?: continue
            val pkg = m.groupValues[1]
            val act = m.value.substringAfter('/')
            return if (act.startsWith(".")) "$pkg/$pkg$act" else "$pkg/$act"
        }
        return null
    }

    private fun expandComponent(m: MatchResult, pkg: String): String {
        val act = m.value.substringAfter('/')
        return if (act.startsWith(".")) "$pkg/$pkg$act" else "$pkg/$act"
    }

    /**
     * dumpsys 包信息里找该包声明的 HOME 入口。按「过滤器块」认：块头是组件行（hex + pkg/类名 + filter），
     * 块身是紧跟的 Action/Category 明细行（或新版的 Categories 小段），块尾遇到下一个组件行/段头为止。
     * 这样两种格式都认：
     * - 新版 Resolver Table：category.HOME 段头下面是组件行，段头本身也算 HOME 标记；
     * - 安卓 6 旧格式：按 Action 分组、没有段头，组件行后跟 Category "…HOME" 明细行，段间还有空行。
     * 只返回块身带 HOME 且包名对得上的第一个组件，邻居包的块不会被误认。
     */
    fun parseHomeComponent(dumpsysOut: String, pkg: String): String? {
        var curPkg: String? = null
        var curComp: String? = null
        var curHome = false
        var inHomeSegment = false
        fun flush(): String? = if (curHome && curPkg == pkg) curComp else null
        for (raw in dumpsysOut.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line == "--") continue
            if (line.contains("Resolver Table")) {
                flush()?.let { return it }
                curPkg = null; curComp = null; curHome = false; inHomeSegment = false
                continue
            }
            if (line.startsWith("android.intent.category.") && line.endsWith(":")) {
                flush()?.let { return it }
                curPkg = null; curComp = null; curHome = false
                inHomeSegment = line.startsWith("android.intent.category.HOME")
                continue
            }
            if (line.startsWith("android.intent.action.") && line.endsWith(":")) {
                flush()?.let { return it }
                curPkg = null; curComp = null; curHome = false; inHomeSegment = false
                continue
            }
            val m = componentRe.find(line)
            // 组件行两种：带 filter 的全量行，或折叠模式下只有 hex + 短名的标签行（安卓 6 resolver 表按 Action 分组时是后者，明细在后面的 Activities 段）
            val isCompLine = m != null && (line.contains(" filter ") || Regex("^[0-9a-fA-F]+\\s+\\S+/\\S+").containsMatchIn(line))
            if (isCompLine && m != null) {
                flush()?.let { return it }
                curPkg = m.groupValues[1]
                curComp = expandComponent(m, m.groupValues[1])
                curHome = inHomeSegment
                continue
            }
            // 块身明细行：Category "…HOME"、裸的 android.intent.category.HOME（Categories 小段）、Action 行
            if (curComp != null && line.contains("android.intent.category.HOME")) curHome = true
        }
        return flush()
    }

    /**
     * `dumpsys package preferred`（安卓 6 没有 cmd 时读当前默认桌面靠它）→ 首选 HOME 组件。
     * 格式：Action MAIN 的入口块里，组件行后跟 mMatch=/mAlways= 行，最后 Category: "android.intent.category.HOME"。
     * alwaysOnly=true 只认 mAlways=true 的「始终」记录（弹选择框后回读必须用它，防把「上次选过」当成已设好）。
     */
    fun parsePreferredHome(out: String, alwaysOnly: Boolean = true): String? {
        val recorded = mutableListOf<Pair<String, Boolean>>()
        var pending: String? = null
        var pendingAlways = false
        var seenMatch = false
        var actionMain = false
        var inSelected = false
        for (raw in out.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("Selected from") -> inSelected = true
                line.contains("mMatch=") -> {
                    pendingAlways = line.contains("mAlways=true")
                    seenMatch = true
                    inSelected = false
                }
                line.startsWith("Action:") -> {
                    actionMain = line.contains("android.intent.action.MAIN")
                    inSelected = false
                }
                line.startsWith("Category:") -> {
                    if (line.contains("android.intent.category.HOME") && pending != null && actionMain) {
                        recorded.add(pending!! to pendingAlways)
                        pending = null; pendingAlways = false; seenMatch = false; actionMain = false
                    }
                    inSelected = false
                }
                line == "android.intent.action.MAIN:" -> actionMain = true
                line.startsWith("android.intent.action.") && line.endsWith(":") -> actionMain = false
                inSelected -> Unit // Selected from 里的候选组件不是这一条首选的组件本身
                else -> {
                    // 新一条记录的组件行（上一条已见过 mMatch）→ 换 pending，免得把上一条非 HOME 记录认到这一条头上
                    val m = componentRe.find(line)
                    if (m != null && (pending == null || seenMatch)) {
                        pending = expandComponent(m, m.groupValues[1])
                        pendingAlways = false; seenMatch = false; actionMain = false
                    }
                }
            }
        }
        if (recorded.isEmpty()) {
            // 兜底：preferred-xml 的 <item name="pkg/.Act">…<cat name="…HOME"/>
            val itemRe = Regex("<item name=\"([^\"]+)\"")
            var cand: String? = null
            for (raw in out.lines()) {
                val line = raw.trim()
                itemRe.find(line)?.let { mm ->
                    val m = componentRe.find(mm.groupValues[1])
                    cand = m?.let { expandComponent(it, it.groupValues[1]) }
                }
                if (cand != null && line.contains("android.intent.category.HOME") && (line.contains("<cat") || line.contains("Category"))) {
                    recorded.add(cand!! to true); cand = null
                }
            }
        }
        if (recorded.isEmpty()) return null
        return (recorded.firstOrNull { it.second } ?: if (alwaysOnly) null else recorded.firstOrNull())?.first
    }
}

/** 0.4.8：电视的系统 / CPU / 已装版本（一条 shell 读全）。 */
data class TvInfo(
    val sdk: Int,
    val release: String,
    val abis: List<String>,
    val installedCode: Int?,
    val installedName: String?,
) {
    /** 「安卓 7.1 · 32 位」之类。 */
    val summary: String
        get() {
            val bits = when {
                abis.any { it.contains("64") } -> "64 位"
                abis.isNotEmpty() -> "32 位"
                else -> ""
            }
            return listOf(if (release.isNotBlank()) "安卓 $release" else if (sdk > 0) "SDK $sdk" else "", bits).filter { it.isNotBlank() }.joinToString(" · ")
        }
}

/** 0.4.8：装到电视上的包按电视 CPU 选（arm64-v8a / armeabi-v7a）。 */
object TvAbi {
    const val V8A = "arm64-v8a"
    const val V7A = "armeabi-v7a"
    const val INFO_CMD =
        "echo ZX_SDK=`getprop ro.build.version.sdk`; echo ZX_REL=`getprop ro.build.version.release`; " +
            "echo ZX_ABILIST=`getprop ro.product.cpu.abilist`; echo ZX_ABI=`getprop ro.product.cpu.abi`; echo ZX_ABI2=`getprop ro.product.cpu.abi2`; " +
            // 0.4.12：没装时不跑 dumpsys（个别老 ROM 不认包名过滤会把整个包数据库吐出来，4K 包的老盒子 20 秒读不完 → 命令超时）
            "P=`pm path com.linas.tvplayer.next 2>/dev/null`; [ -n \"\$P\" ] && dumpsys package com.linas.tvplayer.next 2>/dev/null; echo ZX_END"

    /** 0.4.12：上面那条超时时的退路：只读系统 / CPU（不读已装版本）。 */
    const val PROPS_CMD =
        "echo ZX_SDK=`getprop ro.build.version.sdk`; echo ZX_REL=`getprop ro.build.version.release`; " +
            "echo ZX_ABILIST=`getprop ro.product.cpu.abilist`; echo ZX_ABI=`getprop ro.product.cpu.abi`; echo ZX_ABI2=`getprop ro.product.cpu.abi2`; echo ZX_END"

    fun parseInfo(out: String): TvInfo {
        fun v(k: String) = out.lines().firstOrNull { it.trim().startsWith("$k=") }?.trim()?.substringAfter("$k=")?.trim().orEmpty()
        // 0.4.12：getprop 没这个属性时输出空行；老 shell（pty）是 \r\n 行尾（lines()+trim 已处理）
        val list = v("ZX_ABILIST").split(',').map { it.trim() }.filter { it.isNotBlank() }
        // abilist 是安卓 5.0 起才有；老系统退到 cpu.abi / abi2。64 位内核 + 32 位系统的盒子 abilist 只列 32 位 → 自然选 v7a
        val abis = list.ifEmpty { listOf(v("ZX_ABI"), v("ZX_ABI2")).filter { it.isNotBlank() } }
        // 只认「Package [com.linas.tvplayer.next]」那一段（没装时 dumpsys 也会打一些别的东西）
        val sec = out.substringAfter("Package [com.linas.tvplayer.next]", "")
        val code = Regex("versionCode=(\\d+)").find(sec)?.groupValues?.get(1)?.toIntOrNull()
        val name = Regex("versionName=([^\\s]+)").find(sec)?.groupValues?.get(1)
        return TvInfo(v("ZX_SDK").toIntOrNull() ?: 0, v("ZX_REL"), abis, code, name)
    }

    /**
     * 按电视 abilist 顺序取第一个我们有的包；x86 盒子（带 ARM 转译）也会列 armeabi-v7a。
     * 0.4.12：老盒子只报 armeabi（cpu.abi / abi2 写得不规范的安卓 4/5 盒子常见）→ 按 32 位 v7a 装。没有 ARM 就 null。
     */
    fun pick(abis: List<String>): String? {
        val norm = abis.map { it.trim().lowercase() }
        return norm.firstOrNull { it == V8A || it == V7A } ?: if (norm.any { it == "armeabi" || it.startsWith("armeabi") || it == "arm" }) V7A else null
    }
}

/** 0.4.8：版本比较 + pm 失败原因（短中文 + 下一步）。 */
object InstallText {
    /** "0.4.10" > "0.4.9"；非数字段忽略。 */
    fun compareVersions(a: String, b: String): Int {
        val x = a.removePrefix("v").split('.', '-').map { it.toIntOrNull() ?: 0 }
        val y = b.removePrefix("v").split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }

    /** pm / cmd package 的输出 → 给用户看的一句话。 */
    fun explainFailure(out: String): String {
        val code = Regex("(INSTALL_[A-Z_]+)").find(out)?.groupValues?.get(1) ?: ""
        val why = when {
            code == "INSTALL_FAILED_VERSION_DOWNGRADE" -> "电视上的版本比这个包新。要装旧版，先在「应用」里卸载电视上的再装"
            code == "INSTALL_FAILED_UPDATE_INCOMPATIBLE" || code == "INSTALL_FAILED_INCONSISTENT_CERTIFICATES" || code == "INSTALL_FAILED_SHARED_USER_INCOMPATIBLE" ->
                "电视上已装的同名应用签名不同。先在「应用」里卸载它，再装"
            code == "INSTALL_FAILED_INSUFFICIENT_STORAGE" || out.contains("No space left", true) -> "电视存储空间不够。清理一些应用或缓存后再试"
            code == "INSTALL_FAILED_NO_MATCHING_ABIS" || code == "INSTALL_FAILED_CPU_ABI_INCOMPATIBLE" -> "安装包和电视 CPU 不匹配（32/64 位）"
            code == "INSTALL_FAILED_OLDER_SDK" -> "电视系统太旧，装不了这个版本（壳 0.4.12 起支持安卓 5.0；更老的电视装不了）"
            code.startsWith("INSTALL_PARSE_FAILED") || code == "INSTALL_FAILED_INVALID_APK" -> "安装包不完整或损坏。已删掉缓存，请再点一次重新下载"
            code == "INSTALL_FAILED_USER_RESTRICTED" || code == "INSTALL_FAILED_VERIFICATION_FAILURE" || code == "INSTALL_FAILED_ABORTED" ->
                "电视拒绝了安装（可能弹了确认框或开了安装限制）。在电视上允许安装未知来源后再试"
            code == "INSTALL_FAILED_ALREADY_EXISTS" -> "电视上已有这个应用，覆盖失败。先卸载再装"
            code.isNotBlank() -> "电视返回 $code"
            else -> out.lines().map { it.trim() }.firstOrNull { it.isNotBlank() && !it.startsWith("ZXYS_EXIT") }?.take(120) ?: "未知错误"
        }
        return why
    }

    fun isCorruptFailure(out: String): Boolean =
        Regex("INSTALL_PARSE_FAILED|INSTALL_FAILED_INVALID_APK").containsMatchIn(out)

    /** 1536000 → "1.5 MB"。 */
    fun mb(bytes: Long): String {
        val m = bytes / 1_048_576.0
        return if (m >= 10) "${m.toInt()} MB" else "${(m * 10).toInt() / 10.0} MB"
    }

    fun speed(bps: Double): String = when {
        bps <= 0 -> ""
        bps >= 1_048_576 -> "${((bps / 1_048_576) * 10).toInt() / 10.0} MB/s"
        else -> "${(bps / 1024).toInt()} KB/s"
    }

    fun eta(remaining: Long, bps: Double): String {
        if (bps <= 1 || remaining <= 0) return ""
        val s = (remaining / bps).toInt()
        return if (s >= 60) "还剩 ${s / 60} 分 ${s % 60} 秒" else "还剩 $s 秒"
    }
}

/** 0.4.8：滑动窗口测速（最近 ~3 秒）。 */
class SpeedMeter(private val windowMs: Long = 3000) {
    private val ts = ArrayDeque<Pair<Long, Long>>()
    fun add(nowMs: Long, total: Long): Double {
        ts.addLast(nowMs to total)
        while (ts.size > 2 && nowMs - ts.first().first > windowMs) ts.removeFirst()
        val (t0, b0) = ts.first()
        val dt = nowMs - t0
        return if (dt < 200) 0.0 else (total - b0) * 1000.0 / dt
    }
}
