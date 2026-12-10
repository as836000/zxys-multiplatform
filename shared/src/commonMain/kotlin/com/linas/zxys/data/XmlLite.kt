package com.linas.zxys.data

/**
 * 极简 XML 拉取解析（替代安卓 XmlPullParser，commonMain 没有 XML 库）。
 * 只覆盖 CMS xml.php 与 EPG e.xml 用到的子集：元素、属性、文本、CDATA、注释、<?…?>、<!DOCTYPE>、
 * 预定义实体与数字实体。标签名去掉命名空间前缀（等同旧版 isNamespaceAware=true 后按本地名匹配）。
 * 结构性错误（标签没闭合、文档截断）抛 [XmlParseException]，调用方按旧版规则当 Parse 失败。
 */
class XmlParseException(msg: String) : Exception(msg)

interface XmlHandler {
    fun start(name: String, attrs: Map<String, String>)
    fun text(text: String)
    fun end(name: String)
}

object XmlLite {
    fun parse(xml: String, h: XmlHandler) {
        var i = 0
        val n = xml.length
        val stack = ArrayList<String>()
        var sawRoot = false
        while (i < n) {
            val lt = xml.indexOf('<', i)
            if (lt < 0) {
                val tail = xml.substring(i)
                if (tail.isNotBlank() && stack.isNotEmpty()) h.text(decodeEntities(tail))
                break
            }
            if (lt > i) {
                val t = xml.substring(i, lt)
                if (stack.isNotEmpty()) h.text(decodeEntities(t))
            }
            when {
                xml.startsWith("<!--", lt) -> {
                    val e = xml.indexOf("-->", lt + 4)
                    if (e < 0) throw XmlParseException("注释没闭合")
                    i = e + 3
                }
                xml.startsWith("<![CDATA[", lt) -> {
                    val e = xml.indexOf("]]>", lt + 9)
                    if (e < 0) throw XmlParseException("CDATA 没闭合")
                    if (stack.isNotEmpty()) h.text(xml.substring(lt + 9, e))
                    i = e + 3
                }
                xml.startsWith("<?", lt) -> {
                    val e = xml.indexOf("?>", lt + 2)
                    if (e < 0) throw XmlParseException("处理指令没闭合")
                    i = e + 2
                }
                xml.startsWith("<!", lt) -> {
                    // DOCTYPE（可能带 [内部子集]）
                    var depth = 0
                    var j = lt + 2
                    while (j < n) {
                        val c = xml[j]
                        if (c == '[') depth++
                        else if (c == ']') depth--
                        else if (c == '>' && depth <= 0) break
                        j++
                    }
                    if (j >= n) throw XmlParseException("DOCTYPE 没闭合")
                    i = j + 1
                }
                xml.startsWith("</", lt) -> {
                    val e = xml.indexOf('>', lt + 2)
                    if (e < 0) throw XmlParseException("结束标签没闭合")
                    val name = localName(xml.substring(lt + 2, e).trim())
                    val top = stack.removeLastOrNull() ?: throw XmlParseException("多余的结束标签 $name")
                    if (top != name) throw XmlParseException("标签不配对：$top / $name")
                    h.end(name)
                    i = e + 1
                }
                else -> {
                    val e = findTagEnd(xml, lt + 1)
                    if (e < 0) throw XmlParseException("开始标签没闭合")
                    var body = xml.substring(lt + 1, e)
                    val selfClose = body.endsWith("/")
                    if (selfClose) body = body.dropLast(1)
                    val nameEnd = body.indexOfFirst { it.isWhitespace() }.let { if (it < 0) body.length else it }
                    val rawName = body.substring(0, nameEnd)
                    if (rawName.isEmpty()) throw XmlParseException("空标签名")
                    val name = localName(rawName)
                    if (stack.isEmpty() && sawRoot) throw XmlParseException("多个根元素")
                    sawRoot = true
                    h.start(name, parseAttrs(body.substring(nameEnd)))
                    if (selfClose) h.end(name) else stack.add(name)
                    i = e + 1
                }
            }
        }
        if (stack.isNotEmpty()) throw XmlParseException("文档截断：${stack.last()} 没闭合")
        if (!sawRoot) throw XmlParseException("没有根元素")
    }

    private fun findTagEnd(s: String, from: Int): Int {
        var q: Char? = null
        var j = from
        while (j < s.length) {
            val c = s[j]
            if (q != null) {
                if (c == q) q = null
            } else if (c == '"' || c == '\'') q = c
            else if (c == '>') return j
            j++
        }
        return -1
    }

    private fun localName(raw: String): String = raw.substringAfter(':')

    private val ATTR_RE = Regex("([^\\s=]+)\\s*=\\s*(\"([^\"]*)\"|'([^']*)')")

    private fun parseAttrs(s: String): Map<String, String> {
        if (s.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (m in ATTR_RE.findAll(s)) {
            val k = m.groupValues[1]
            val v = if (m.groups[3] != null) m.groupValues[3] else m.groupValues[4]
            out[k] = decodeEntities(v)
        }
        return out
    }

    fun decodeEntities(s: String): String {
        if (!s.contains('&')) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '&') {
                val semi = s.indexOf(';', i + 1)
                if (semi > i && semi - i <= 10) {
                    val ent = s.substring(i + 1, semi)
                    val rep: String? = when {
                        ent == "amp" -> "&"
                        ent == "lt" -> "<"
                        ent == "gt" -> ">"
                        ent == "quot" -> "\""
                        ent == "apos" -> "'"
                        ent.startsWith("#x") || ent.startsWith("#X") -> ent.substring(2).toIntOrNull(16)?.let { codePointToString(it) }
                        ent.startsWith("#") -> ent.substring(1).toIntOrNull()?.let { codePointToString(it) }
                        else -> null
                    }
                    if (rep != null) {
                        sb.append(rep)
                        i = semi + 1
                        continue
                    }
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    private fun codePointToString(cp: Int): String? {
        if (cp < 0 || cp > 0x10FFFF) return null
        return if (cp < 0x10000) cp.toChar().toString()
        else {
            val v = cp - 0x10000
            charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
        }
    }
}
