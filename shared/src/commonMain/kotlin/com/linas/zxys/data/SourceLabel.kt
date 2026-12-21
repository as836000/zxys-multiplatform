package com.linas.zxys.data

// 0.4.30：线路条标签去掉前面的域名段。只剥分隔符左边像 hostname/URL 的一段；
// 普通源名不动；纯域名/纯源名原样返回；剥完右边为空回退左段，不留空白。
fun stripSourceDomainPrefix(label: String): String {
    val bullet = '\u2022'
    val middleDot = '\u00B7'
    var sepIdx = -1
    for (i in label.indices) {
        val ch = label[i]
        if (ch == bullet || ch == middleDot) { sepIdx = i; break }
    }
    if (sepIdx == -1) return label
    val left = label.substring(0, sepIdx).trim()
    val right = label.substring(sepIdx + 1).trim()
    if (right.isEmpty()) return left.ifEmpty { label }
    if (!isDomainLikePrefix(left)) return label
    return right
}

private fun isDomainLikePrefix(left: String): Boolean {
    if (left.isEmpty()) return false
    for (ch in left) { if (ch.isWhitespace()) return false }
    val host = left.substringAfter("://", left).substringBefore('/')
    if (host.isEmpty() || !host.contains('.')) return false
    for (ch in host) {
        val ok = (ch.code in 48..57) || (ch.code in 65..90) || (ch.code in 97..122) || ch == '.' || ch == '-' || ch == ':'
        if (!ok) return false
    }
    return true
}
