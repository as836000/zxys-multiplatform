package com.linas.zxys.data

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** URL 百分号解码（+ 当空格；非法序列原样保留）。 */
fun urlDecode(s: String): String {
    if (!s.contains('%') && !s.contains('+')) return s
    val out = ArrayList<Byte>(s.length)
    var i = 0
    while (i < s.length) {
        val c = s[i]
        when {
            c == '+' -> { out.add(' '.code.toByte()); i++ }
            c == '%' && i + 2 < s.length && s.substring(i + 1, i + 3).toIntOrNull(16) != null -> {
                out.add(s.substring(i + 1, i + 3).toInt(16).toByte()); i += 3
            }
            else -> { for (b in c.toString().encodeToByteArray()) out.add(b); i++ }
        }
    }
    return out.toByteArray().decodeToString()
}

/**
 * 0.4.1：配置文本预处理（旧 WPF ConfigImporter.Unwrap 同款）：去 BOM；“xxx**Base64”或整段 Base64 包装的配置解包；
 * 前面混了别的字符（比如 HTML 包着）截到第一个 {。
 */
object ConfigText {
    fun unwrap(text: String): String {
        val t = text.trim().removePrefix("\uFEFF").trim()
        if (t.startsWith("{") || t.startsWith("[")) return t
        val star = t.lastIndexOf("**")
        if (star >= 0) tryBase64(t.substring(star + 2))?.let { return it.trim() }
        tryBase64(t)?.let { return it.trim() }
        val i = t.indexOf('{')
        if (i <= 0) return t
        // 0.4.5：只有截出来的确像配置才截（台单头里 catchup-source 的 {(b)yyyyMMdd…} 之类不是 JSON）
        val cut = t.substring(i)
        return if (parseJsonOrNull(cut) != null || Regex("\"(sites|lives|spider)\"\\s*:").containsMatchIn(cut)) cut else t
    }

    /** Base64（含 URL 安全字母表、缺填充）解出来像 JSON 或链接才算数，否则 null。 */
    @OptIn(ExperimentalEncodingApi::class)
    fun tryBase64(s0: String): String? {
        var s = s0.filterNot { it.isWhitespace() }
        if (s.length < 8) return null
        s = s.replace('-', '+').replace('_', '/')
        when (s.length % 4) { 2 -> s += "=="; 3 -> s += "="; 1 -> return null }
        return try {
            val text = Base64.decode(s).decodeToString().trim()
            if (text.startsWith("{") || text.startsWith("[") || text.startsWith("http")) text else null
        } catch (_: Exception) {
            null
        }
    }
}
