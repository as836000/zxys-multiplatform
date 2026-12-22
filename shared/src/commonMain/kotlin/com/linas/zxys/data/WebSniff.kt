package com.linas.zxys.data

import okio.Path

/**
 * 0.4.16：spider 嗅探（parse=1）的地址判定——照搬 fix16 WebSniffScreen.isSniffMediaUrl（审查第 13 条）：
 * 只看地址的 path 部分、忽略大小写；m3u8 按「path 里含 .m3u8」放宽（有的站是 /x.m3u8/... 的写法），
 * mp4 要求 path 以 .mp4 结尾（查询参数里的 .mp4、xx.mp4.js 这类不算）。
 */
object SniffMatch {
    fun isSniffMediaUrl(url: String): Boolean {
        // 去广告名单制（对齐 OK）：ads 域名表命中直接不算媒体；rules 按域名判定优先于默认格式判定
        if (AdRules.isAdUrl(url)) return false
        AdRules.sniffVerdict(url)?.let { return it }
        val path = url.substringBefore('#').substringBefore('?').lowercase()
        return path.contains(".m3u8") || path.endsWith(".mp4")
    }

    /** fix16 PlayDiagnostics.desensitizeUrl：去掉 #/? 后面和账号信息，只记 scheme://host/path。 */
    fun desensitizeUrl(url: String): String {
        if (url.isBlank()) return "（无）"
        val clean = url.substringBefore("#").substringBefore("?")
        val schemeEnd = clean.indexOf("://")
        val noAuth = if (schemeEnd >= 0) {
            val rest = clean.substring(schemeEnd + 3)
            val slash = rest.indexOf('/')
            val hostPart = if (slash >= 0) rest.substring(0, slash) else rest
            val pathPart = if (slash >= 0) rest.substring(slash) else ""
            val host = hostPart.substringAfter('@')
            clean.substring(0, schemeEnd + 3) + host + pathPart
        } else {
            clean
        }
        return noAuth.ifBlank { "（无）" }
    }
}

/**
 * 0.4.16：嗅探黑匣子（fix16 data/SniffBlackBox.kt 照搬）——嗅探每走一步先写盘再执行下一步，
 * 原生崩了下次也能看出死在哪一步；新一次嗅探开始时清档。只记步骤和脱敏地址，文件只在本机。
 * 另外每一步同时记进崩溃足迹（CrashLog.trail），原生崩溃日志「最后几步」里能直接看到。
 */
object SniffBlackBox {
    private const val FILE = "sniff-blackbox.txt"
    private const val MAX_BYTES = 64 * 1024L
    private const val KEEP_BYTES = 32 * 1024L

    private fun file(): Path = platformFilesDir() / FILE

    fun log(step: String) {
        try {
            val time = try { localTimeLabel(nowMs()) } catch (_: Throwable) { "" }
            val fs = platformFileSystem()
            val f = file()
            // 审查第 21 条：超过上限只留后半段（按整行截）
            val size = try { fs.metadataOrNull(f)?.size ?: 0L } catch (_: Throwable) { 0L }
            if (size > MAX_BYTES) trimToTail(f)
            // 不用 use（iOS / Kotlin Native 上 okio.Sink 不是 AutoCloseable）：手动关
            val sink = fs.appendingSink(f, mustExist = false)
            try {
                val buf = okio.Buffer().writeUtf8("$time $step\n")
                sink.write(buf, buf.size)
                sink.flush()
            } finally {
                try { sink.close() } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
        }
        try { CrashLog.trail("嗅探：$step") } catch (_: Throwable) { }
    }

    fun readLast(maxLines: Int = 12): String = try {
        val fs = platformFileSystem()
        val f = file()
        if (!fs.exists(f)) "" else fs.read(f) { readUtf8() }.takeLast(MAX_BYTES.toInt())
            .lines().filter { it.isNotEmpty() }.takeLast(maxLines).joinToString("\n")
    } catch (_: Throwable) { "" }

    private fun trimToTail(f: Path) {
        try {
            val fs = platformFileSystem()
            val text = fs.read(f) { readUtf8() }
            val tail = text.takeLast(KEEP_BYTES.toInt())
            val nl = tail.indexOf('\n')
            fs.write(f) { writeUtf8(if (tail.length < text.length && nl >= 0) tail.substring(nl + 1) else tail) }
        } catch (_: Throwable) {
            try { platformFileSystem().delete(f) } catch (_: Throwable) { }
        }
    }

    fun clear() {
        try { platformFileSystem().delete(file()) } catch (_: Throwable) { }
    }
}
