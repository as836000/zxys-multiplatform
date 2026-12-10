package com.linas.zxys.data

/**
 * 纯 Kotlin 的 URL 小工具（替代 java.net.URL / java.net.URI 在 commonMain 里的用法）。
 */
object UrlUtil {
    private val SCHEME_RE = Regex("^[A-Za-z][A-Za-z0-9+.\\-]*:")

    /** java.net.URL(url).host 同款：解析不了返回 null。 */
    fun hostOrNull(url: String): String? {
        val idx = url.indexOf("://")
        if (idx <= 0) return null
        val scheme = url.substring(0, idx)
        if (scheme.isEmpty() || !scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) return null
        val rest = url.substring(idx + 3)
        val authority = rest.substring(0, rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it })
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.startsWith("[")) return hostPort.substringBefore(']') + "]"
        return hostPort.substringBefore(':')
    }

    /** RFC 3986 相对地址解析（java.net.URI.resolve / URL(base, ref) 的常用子集）。 */
    fun resolve(base: String, ref: String): String {
        val r = ref.trim()
        if (r.isEmpty()) return base
        // 已是绝对地址（带 scheme）
        if (SCHEME_RE.containsMatchIn(r)) return r
        val sIdx = base.indexOf("://")
        if (sIdx <= 0) return r
        val scheme = base.substring(0, sIdx)
        if (r.startsWith("//")) return "$scheme:$r"
        val afterScheme = base.substring(sIdx + 3)
        val authEnd = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) afterScheme.length else it }
        val authority = afterScheme.substring(0, authEnd)
        val rest = afterScheme.substring(authEnd)
        val basePath = rest.substringBefore('#').substringBefore('?')
        val baseQuery = rest.substringBefore('#').let { if (it.contains('?')) it.substringAfter('?') else null }
        val prefix = "$scheme://$authority"
        if (r.startsWith("#")) return prefix + basePath + (baseQuery?.let { "?$it" } ?: "") + r
        if (r.startsWith("?")) return prefix + basePath.ifEmpty { "/" } + r
        val refPathEnd = r.indexOfFirst { it == '?' || it == '#' }.let { if (it < 0) r.length else it }
        val refPath = r.substring(0, refPathEnd)
        val refTail = r.substring(refPathEnd)
        val merged = if (refPath.startsWith("/")) refPath
        else {
            val dir = if (basePath.isEmpty()) "/" else basePath.substringBeforeLast('/') + "/"
            dir + refPath
        }
        return prefix + removeDotSegments(merged) + refTail
    }

    private fun removeDotSegments(path: String): String {
        val segs = path.split('/')
        val out = ArrayList<String>()
        for ((i, s) in segs.withIndex()) {
            when (s) {
                "." -> if (i == segs.lastIndex) out.add("")
                ".." -> {
                    if (out.size > 1) out.removeAt(out.lastIndex)
                    if (i == segs.lastIndex) out.add("")
                }
                else -> out.add(s)
            }
        }
        val joined = out.joinToString("/")
        return if (joined.startsWith("/")) joined else "/$joined"
    }

    /** 去掉 ? 与 # 之后的部分。 */
    fun stripQuery(url: String): String = url.substringBefore('#').substringBefore('?')

    /** 路径部分（Uri.parse(u).path 同款）。 */
    fun pathOf(url: String): String {
        val idx = url.indexOf("://")
        val rest = if (idx >= 0) url.substring(idx + 3) else return stripQuery(url)
        val slash = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        if (slash < 0 || rest[slash] != '/') return ""
        return stripQuery(rest.substring(slash))
    }
}
