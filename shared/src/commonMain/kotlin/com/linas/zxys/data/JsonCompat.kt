package com.linas.zxys.data

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * org.json → kotlinx.serialization 的兼容层（2a 迁移用）。
 *
 * 旧版安卓全用 org.json：宽松解析（注释、尾逗号、未加引号的串都认），opt* 取不到返默认值。
 * 这里提供同名 opt* 扩展，搬过来的逻辑尽量逐行对照。
 *
 * 与 org.json 的唯一已知差异：JSON null 字段 optString 返回默认值（org.json 返回 "null" 字符串，
 * 例如 "vod_pic": null 会变成 "null" 的海报地址——这是旧版的 bug，这里不再复刻）。
 */
@OptIn(ExperimentalSerializationApi::class)
val CompatJson: Json = Json {
    isLenient = true
    ignoreUnknownKeys = true
    allowTrailingComma = true
    allowComments = true
    explicitNulls = false
}

/** 宽松解析：先原样解析；失败时去掉 # 行注释（TVBox 配置偶见）再试；仍失败返回 null。 */
fun parseJsonOrNull(text: String): JsonElement? {
    val t = text.trim().removePrefix("\uFEFF")
    if (t.isEmpty()) return null
    try {
        return CompatJson.parseToJsonElement(t)
    } catch (_: Exception) {
    }
    // org.json 的 JSONTokener 认 # 注释；kotlinx 不认。只删“行首 #”，不碰字符串里的 #。
    val noHash = t.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
    if (noHash != t) {
        try {
            return CompatJson.parseToJsonElement(noHash)
        } catch (_: Exception) {
        }
    }
    // org.json 的 JSONObject(String) 只读第一个值、忽略尾巴：截到第一个顶层括号配对处再试。
    val cut = cutFirstValue(t) ?: return null
    if (cut.length == t.length) return null
    return try {
        CompatJson.parseToJsonElement(cut)
    } catch (_: Exception) {
        null
    }
}

/** 第一个顶层 {…} / […] 的范围（尊重字符串与转义）。 */
private fun cutFirstValue(t: String): String? {
    val open = t.firstOrNull() ?: return null
    if (open != '{' && open != '[') return null
    var depth = 0
    var inStr = false
    var esc = false
    for ((i, c) in t.withIndex()) {
        if (inStr) {
            if (esc) esc = false
            else if (c == '\\') esc = true
            else if (c == '"') inStr = false
            continue
        }
        when (c) {
            '"' -> inStr = true
            '{', '[' -> depth++
            '}', ']' -> {
                depth--
                if (depth == 0) return t.substring(0, i + 1)
            }
        }
    }
    return null
}

fun parseJsonObjectOrNull(text: String): JsonObject? = parseJsonOrNull(text) as? JsonObject
fun parseJsonArrayOrNull(text: String): JsonArray? = parseJsonOrNull(text) as? JsonArray

// ---- org.json 风格的 opt* ----

/** 同 org.json optString：字符串原样，数字/布尔转文本，对象/数组转紧凑 JSON；缺字段或 null → def。 */
fun JsonObject.optString(key: String, def: String = ""): String = elementToString(this[key], def)

fun JsonObject.has(key: String): Boolean = containsKey(key)

fun JsonObject.optInt(key: String, def: Int = 0): Int {
    val p = this[key] as? JsonPrimitive ?: return def
    if (p is JsonNull) return def
    return p.longOrNull?.toInt() ?: p.doubleOrNull?.toInt() ?: p.content.trim().toIntOrNull() ?: def
}

fun JsonObject.optLong(key: String, def: Long = 0L): Long {
    val p = this[key] as? JsonPrimitive ?: return def
    if (p is JsonNull) return def
    return p.longOrNull ?: p.doubleOrNull?.toLong() ?: p.content.trim().toLongOrNull() ?: def
}

fun JsonObject.optDouble(key: String, def: Double = Double.NaN): Double {
    val p = this[key] as? JsonPrimitive ?: return def
    if (p is JsonNull) return def
    return p.doubleOrNull ?: p.content.trim().toDoubleOrNull() ?: def
}

fun JsonObject.optBoolean(key: String, def: Boolean = false): Boolean {
    val p = this[key] as? JsonPrimitive ?: return def
    if (p is JsonNull) return def
    return p.booleanOrNull ?: when (p.content.trim().lowercase()) {
        "true" -> true
        "false" -> false
        else -> def
    }
}

fun JsonObject.optJSONObject(key: String): JsonObject? = this[key] as? JsonObject
fun JsonObject.optJSONArray(key: String): JsonArray? = this[key] as? JsonArray

fun JsonArray.optJSONObject(i: Int): JsonObject? = getOrNull(i) as? JsonObject
fun JsonArray.optJSONArray(i: Int): JsonArray? = getOrNull(i) as? JsonArray
fun JsonArray.optString(i: Int, def: String = ""): String = elementToString(getOrNull(i), def)
fun JsonArray.optBoolean(i: Int, def: Boolean = false): Boolean {
    val p = getOrNull(i) as? JsonPrimitive ?: return def
    if (p is JsonNull) return def
    return p.booleanOrNull ?: def
}
fun JsonArray.optLong(i: Int, def: Long = 0L): Long {
    val p = getOrNull(i) as? JsonPrimitive ?: return def
    if (p is JsonNull) return def
    return p.longOrNull ?: p.doubleOrNull?.toLong() ?: def
}

/** 字符串数组（非空白项），旧版 (0 until arr.length()).mapNotNull { optString(it).takeIf(isNotBlank) } 同款。 */
fun JsonArray?.stringList(): List<String> =
    this?.mapNotNull { elementToString(it, "").takeIf { s -> s.isNotBlank() } } ?: emptyList()

/** 审查第 43 条同款：数组里混进非对象元素时跳过它。来源 Models.kt mapJson。 */
fun <T> JsonArray.mapJson(f: (JsonObject) -> T): List<T> = mapNotNull { (it as? JsonObject)?.let(f) }

/** 对象的原始值是不是字符串（org.json opt(k) is String 的对照）。 */
fun JsonObject.isStringValue(key: String): Boolean = (this[key] as? JsonPrimitive)?.isString == true

private fun elementToString(e: JsonElement?, def: String): String = when (e) {
    null, JsonNull -> def
    is JsonPrimitive -> e.content
    else -> e.toString()
}

fun stringArray(items: List<String>): JsonArray = JsonArray(items.map { JsonPrimitive(it) })

/**
 * 按安卓 org.json 的 toString 规则序列化（紧凑、键按插入顺序、字符串里 " \ / 加反斜杠、控制字符 \uXXXX、
 * 整数值的小数写成整数）。用途：jar/py 源的 ext 若是对象，旧版存的是 org.json 文本（"tvfan\/Cloud-drive.txt"），
 * 去重键是 api|ext——新版必须产出同一串，否则覆盖安装后重导配置会出重复源。
 */
fun JsonElement.toOrgJsonString(): String = StringBuilder().also { appendOrgJson(this, it) }.toString()

private fun appendOrgJson(e: JsonElement, sb: StringBuilder) {
    when (e) {
        is JsonNull -> sb.append("null")
        is JsonObject -> {
            sb.append('{')
            var first = true
            for ((k, v) in e) {
                if (!first) sb.append(',')
                first = false
                appendOrgString(k, sb)
                sb.append(':')
                appendOrgJson(v, sb)
            }
            sb.append('}')
        }
        is JsonArray -> {
            sb.append('[')
            e.forEachIndexed { i, v -> if (i > 0) sb.append(','); appendOrgJson(v, sb) }
            sb.append(']')
        }
        is JsonPrimitive -> when {
            e.isString -> appendOrgString(e.content, sb)
            else -> sb.append(orgNumber(e.content))
        }
    }
}

private fun orgNumber(c: String): String {
    if (c == "true" || c == "false" || c == "null") return c
    if (c.none { it == '.' || it == 'e' || it == 'E' }) return c
    val d = c.toDoubleOrNull() ?: return c
    if (d.isNaN() || d.isInfinite()) return c
    val l = d.toLong()
    return if (d == l.toDouble() && kotlin.math.abs(d) < 9.0E15) l.toString() else d.toString()
}

private fun appendOrgString(s: String, sb: StringBuilder) {
    sb.append('"')
    for (c in s) {
        when (c) {
            '"', '\\', '/' -> sb.append('\\').append(c)
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\u000C' -> sb.append("\\f")
            else -> if (c.code <= 0x1F) {
                sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            } else sb.append(c)
        }
    }
    sb.append('"')
}
