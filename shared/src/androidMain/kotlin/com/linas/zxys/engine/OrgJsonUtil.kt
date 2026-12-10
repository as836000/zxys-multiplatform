package com.linas.zxys.engine

import org.json.JSONArray

/**
 * 12.51：playerContent 回包的 url 可能是 JSONArray（[名字, 地址] 成对）：取第一对的地址；扁平字符串数组取第一条非空串；
 * 字符串原样。别用 optString（会把数组糊成 "[名字, 地址]"）。来源 android data/SpiderEngineApi.kt extractPlayUrl（org.json 版，
 * jar/py 引擎回包仍是 org.json）。
 */
fun extractPlayUrl(value: Any?): String {
    if (value is JSONArray) {
        for (i in 0 until value.length()) {
            val pair = value.optJSONArray(i) ?: continue
            val addr = pair.optString(1).trim()
            if (addr.isNotEmpty()) return addr
        }
        for (i in 0 until value.length()) {
            val item = value.opt(i)
            if (item is String && item.trim().isNotEmpty()) return item.trim()
        }
        return ""
    }
    return (value as? String)?.trim().orEmpty()
}
