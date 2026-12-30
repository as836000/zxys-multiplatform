package com.linas.zxys.music

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 封面提取（纯函数，单测锁住）：插件 / 脚本给封面的键名五花八门，先按已知键名挨个找，
 * 键名全对不上时再在整份 raw JSON 里扫第一个像图片地址的字符串兜底。
 * 扫的时候认图片扩展名或图床特征（img / pic / cover 等字样），音频直链绝不当封面。
 */
object MusicCover {

    /** MusicFree 插件歌曲 / 榜单项的封面键（按常见程度排）。 */
    val MF_KEYS = listOf(
        "artwork", "cover", "coverImg", "coverUrl", "pic", "picUrl", "img", "imgUrl",
        "image", "image_base", "albumPic", "artworkUrl", "thumb", "thumbnail",
    )

    /** 洛雪脚本 search 单项的封面键（协议里是 img，个别脚本给 pic / cover）。 */
    val LX_KEYS = listOf("img", "pic", "cover", "artwork", "albumPic")

    private val IMAGE_EXTS = listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".avif")
    private val AUDIO_EXTS = listOf(
        ".mp3", ".flac", ".m4a", ".aac", ".ogg", ".opus", ".wav", ".ape", ".wma",
        ".m3u8", ".mp4", ".mkv", ".lrc", ".json", ".js",
    )
    private val IMAGE_HINTS = listOf(
        "img", "pic", "cover", "artwork", "image", "thumb", "album", "photo", "avatar", "poster",
    )
    // 这些键底下多半是播放 / 下载地址，扫描兜底时跳过，免得把音频直链当封面
    private val SKIP_KEYS = setOf(
        "url", "src", "uri", "audio", "media", "playurl", "play_url", "download", "link", "href", "stream",
    )

    /** 按已知键名找封面，找不到再扫整份 JSON。已知键的值可以是字符串、对象（取里面的 url）或数组（取第一个）。 */
    fun from(info: JsonObject?, keys: List<String>): String {
        if (info == null) return ""
        for (k in keys) {
            val v = valueString(info[k])
            if (v.isNotEmpty()) return v
        }
        return scan(info)
    }

    /** 协议相对地址补 https；其余原样（去空白）。 */
    fun normalize(raw: String): String {
        val s = raw.trim()
        return if (s.startsWith("//")) "https:$s" else s
    }

    private fun valueString(el: JsonElement?): String = when (el) {
        null -> ""
        is JsonPrimitive -> if (el.isString) normalize(el.content).takeIf { isUsableCoverUrl(it) } ?: "" else ""
        is JsonObject -> {
            // artwork: { url: … } 这类嵌套
            var out = ""
            for (k in listOf("url", "src", "href", "cover", "pic", "img")) {
                out = valueString(el[k])
                if (out.isNotEmpty()) break
            }
            out.ifEmpty { scan(el) }
        }
        is JsonArray -> el.firstNotNullOfOrNull { valueString(it).takeIf { s -> s.isNotEmpty() } } ?: ""
        else -> ""
    }

    /** 已知封面键的值只要是 http 地址且不是音频文件就收（很多封面地址没有扩展名）。 */
    private fun isUsableCoverUrl(s: String): Boolean {
        if (!(s.startsWith("http://") || s.startsWith("https://"))) return false
        val path = s.substringBefore('?').substringBefore('#').lowercase()
        return AUDIO_EXTS.none { path.endsWith(it) }
    }

    /** 像不像图片地址：http 开头、不是音频文件，且带图片扩展名或图床特征字样。 */
    fun looksLikeImageUrl(raw: String): Boolean {
        val s = normalize(raw)
        if (!isUsableCoverUrl(s)) return false
        val lower = s.lowercase()
        val path = lower.substringBefore('?').substringBefore('#')
        if (IMAGE_EXTS.any { path.endsWith(it) }) return true
        // 没扩展名的图床地址：主机或路径里带 img / pic / cover 等字样才认
        val hostAndPath = path.substringAfter("://")
        return IMAGE_HINTS.any { hostAndPath.contains(it) }
    }

    /** 在 raw JSON 里深度优先扫第一个像图片地址的字符串；键名带图片特征的先扫。 */
    fun scan(el: JsonElement?, depth: Int = 0): String {
        if (el == null || depth > 4) return ""
        return when (el) {
            is JsonPrimitive -> if (el.isString && looksLikeImageUrl(el.content)) normalize(el.content) else ""
            is JsonArray -> el.firstNotNullOfOrNull { scan(it, depth + 1).takeIf { s -> s.isNotEmpty() } } ?: ""
            is JsonObject -> {
                val entries = el.entries.filter { (k, _) -> k.lowercase() !in SKIP_KEYS }
                val hinted = entries.filter { (k, _) -> IMAGE_HINTS.any { k.lowercase().contains(it) } }
                val rest = entries.filter { it !in hinted }
                (hinted + rest).firstNotNullOfOrNull { (_, v) -> scan(v, depth + 1).takeIf { s -> s.isNotEmpty() } } ?: ""
            }
            else -> ""
        }
    }
}
