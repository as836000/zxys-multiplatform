package com.github.catvod.utils

/**
 * 12.9：宿主提供的 TVBox jar 爬虫 URL 工具。
 * jar（DexClassLoader 加载）链接时需要这个类存在，包名类名必须一字不差。
 * 方法签名按 Dex 的 method 表：resolve(String, String) -> String（静态调用，
 * method 表里没有 <init>，所以用 object + @JvmStatic）。
 * 语义就是相对地址按基准拼绝对（TVBox 同款，见 JarEngine.resolveExt）。
 */
object UriUtil {
    @JvmStatic
    // 审查第 18 条：参数可空（jar 传 null 时不再 NPE）。
    fun resolve(base: String?, rel: String?): String {
        if (base == null) return rel.orEmpty()
        if (rel.isNullOrBlank()) return base
        return try {
            java.net.URL(java.net.URL(base), rel).toString()
        } catch (_: Exception) {
            try {
                java.net.URI(base).resolve(rel).toString()
            } catch (_: Exception) {
                rel
            }
        }
    }
}
