package com.linas.zxys.data

import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/** 墙钟毫秒（System.currentTimeMillis 的 common 版）。 */
fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

/** "MM-dd HH:mm:ss" 本地时间（VodClient.noteSuggest 用）。 */
fun localTimeLabel(ms: Long = nowMs()): String {
    val t = kotlinx.datetime.Instant.fromEpochMilliseconds(ms).toLocalDateTime(TimeZone.currentSystemDefault())
    fun p(n: Int) = n.toString().padStart(2, '0')
    return "${p(t.monthNumber)}-${p(t.dayOfMonth)} ${p(t.hour)}:${p(t.minute)}:${p(t.second)}"
}

/** java.net.URLEncoder.encode(s, "UTF-8") 同款（表单编码：空格 → +，保留 . - * _）。 */
fun urlEncode(s: String): String {
    val sb = StringBuilder()
    for (b in s.encodeToByteArray()) {
        val c = b.toInt() and 0xFF
        val ch = c.toChar()
        when {
            ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '.' || ch == '-' || ch == '*' || ch == '_' -> sb.append(ch)
            ch == ' ' -> sb.append('+')
            else -> {
                sb.append('%')
                sb.append("0123456789ABCDEF"[c shr 4])
                sb.append("0123456789ABCDEF"[c and 0xF])
            }
        }
    }
    return sb.toString()
}

/** 严格 UTF-8 解码：遇到非法序列返回 null（VodClient.decodeText 的 REPORT 模式）。 */
fun decodeUtf8Strict(bytes: ByteArray): String? {
    var i = 0
    val n = bytes.size
    while (i < n) {
        val b = bytes[i].toInt() and 0xFF
        val need = when {
            b < 0x80 -> 0
            b in 0xC2..0xDF -> 1
            b in 0xE0..0xEF -> 2
            b in 0xF0..0xF4 -> 3
            else -> return null
        }
        for (k in 1..need) {
            if (i + k >= n) return null
            val c = bytes[i + k].toInt() and 0xFF
            if (c and 0xC0 != 0x80) return null
        }
        if (need == 2) {
            val c1 = bytes[i + 1].toInt() and 0xFF
            if (b == 0xE0 && c1 < 0xA0) return null
            if (b == 0xED && c1 > 0x9F) return null // 代理区
        } else if (need == 3) {
            val c1 = bytes[i + 1].toInt() and 0xFF
            if (b == 0xF0 && c1 < 0x90) return null
            if (b == 0xF4 && c1 > 0x8F) return null
        }
        i += need + 1
    }
    return bytes.decodeToString()
}

/**
 * 订阅正文解码：先按 UTF-8 严格解，解不动（GBK 编码的订阅）再按 GBK 解。来源 VodClient.decodeText。
 * 平台不支持 GBK 时（iOS）退回宽松 UTF-8。
 */
fun decodeText(bytes: ByteArray): String =
    decodeUtf8Strict(bytes) ?: decodeWithCharset(bytes, "GBK") ?: bytes.decodeToString()

/** 简单 hash 十六进制（文件名用，替代 Integer.toHexString(url.hashCode())；算法与 JVM String.hashCode 一致）。 */
fun javaStringHashHex(s: String): String {
    var h = 0
    for (c in s) h = 31 * h + c.code
    return h.toUInt().toString(16)
}

/** 随机 UUID 文本（替代 java.util.UUID.randomUUID）。 */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
fun randomId(): String = kotlin.uuid.Uuid.random().toString()
