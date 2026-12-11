package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 0.4.3：normalizeTitle 去掉 `[^\p{L}\p{N}]` 正则（iOS Kotlin/Native 不支持）后，
 * 在 JVM 上逐个 BMP 字符对比原正则，保证安卓 / 桌面行为不变（代理对单独字符两边都去掉）。
 */
class NormalizeTitleJvmEquivTest {
    private val old = Regex("[^\\p{L}\\p{N}]")

    @Test
    fun sameAsOldRegexForEveryBmpChar() {
        val diffs = ArrayList<Int>()
        for (code in 0..0xFFFF) {
            val s = code.toChar().toString()
            if (s.replace(old, "").lowercase() != SearchFilter.normalizeTitle(s)) diffs += code
        }
        assertEquals(emptyList(), diffs.take(20).map { "U+" + it.toString(16) })
    }
}
