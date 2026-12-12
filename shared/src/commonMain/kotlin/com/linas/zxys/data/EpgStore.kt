package com.linas.zxys.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.toInstant
import kotlin.concurrent.Volatile

/** EPG 节目（Task 22）：起止毫秒 + 标题。 */
data class EpgProg(val startMs: Long, val endMs: Long, val title: String)

/**
 * 直播节目单（Task 22）：live.fanmingming.com/e.xml。来源 android data/EpgStore.kt。
 * 进程内缓存 6 小时；Mutex 保证并发只下载解析一次；拉不到有旧缓存先用旧的。
 * XmlPullParser → [XmlLite]；SimpleDateFormat → 手写解析（"yyyyMMddHHmmss Z"，无时区按 +0800）。
 */
object EpgStore {
    private const val EPG_URL = "https://live.fanmingming.com/e.xml"
    private const val CACHE_TTL_MS = 6 * 3600_000L
    @Volatile
    private var cached: Map<String, List<EpgProg>>? = null
    @Volatile
    private var cachedAt = 0L
    private val loadMutex = Mutex()
    @Volatile
    private var cachedUrl = ""

    /**
     * 0.4.5（Windows，照旧 WPF LiveView.EpgUrl）：台单头里的 x-tvg-url / url-tvg（按订阅顺序第一个 http 地址），
     * 有就用它，没有用默认 fanmingming。安卓 / 苹果旧版不认台单 EPG，仍用默认。由 [LiveRepository.loadAll] 设置。
     */
    @Volatile
    var playlistTvgUrl = ""

    fun currentUrl(): String =
        if (PlatformProfile.flavor == Flavor.Windows && playlistTvgUrl.startsWith("http", true)) playlistTvgUrl else EPG_URL

    /** 归一化台名：去空白和 - _，转大写，去“高清/标清/HD”后缀（审查第 14 条，两侧同一规则）。 */
    fun normalize(name: String): String =
        name.replace(Regex("[\\s\\-_]+"), "")
            .uppercase()
            .removeSuffix("高清").removeSuffix("标清")
            .removeSuffix("HD")
            .trim()

    suspend fun load(): Map<String, List<EpgProg>> {
        val url = currentUrl()
        freshCache(url)?.let { return it }
        return loadMutex.withLock {
            freshCache(url)?.let { return@withLock it }
            val map = try {
                val bytes = Http.fetchBytesResult(url, maxBytes = 20 * 1024 * 1024).getOrNull() // 0.2.1：节目单最多 20MB（模拟器内存）
                if (bytes == null) emptyMap() else withContext(Dispatchers.Default) { parse(bytes.decodeToString()) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyMap()
            }
            if (map.isNotEmpty()) {
                cached = map
                cachedAt = nowMs()
                cachedUrl = url
                map
            } else cached ?: emptyMap()
        }
    }

    private fun freshCache(url: String): Map<String, List<EpgProg>>? {
        val c = cached ?: return null
        if (cachedUrl != url) return null
        return if (nowMs() - cachedAt < CACHE_TTL_MS) c else null
    }

    /** 某台的节目（按归一化台名查）。 */
    fun progsFor(map: Map<String, List<EpgProg>>, channelName: String): List<EpgProg> = map[normalize(channelName)] ?: emptyList()

    /** 正在播 + 下一个（parse 时已按开始时间排序）。 */
    fun nowAndNext(progs: List<EpgProg>, now: Long = nowMs()): Pair<EpgProg?, EpgProg?> {
        val nowProg = progs.lastOrNull { it.startMs <= now && now < it.endMs }
        val nextProg = progs.firstOrNull { it.startMs > now }
        return nowProg to nextProg
    }

    /** XMLTV → 归一化台名 → 节目（同 channel 的所有 display-name 都登记成别名；一个 programme 只取第一个 title）。 */
    fun parse(xml: String): Map<String, List<EpgProg>> {
        val names = mutableMapOf<String, MutableList<String>>()
        val out = mutableMapOf<String, MutableList<EpgProg>>()
        try {
            var curId: String? = null
            var curProgChannel: String? = null
            var curStart = 0L
            var curEnd = 0L
            var inTitle = false
            var titleTaken = false
            val text = StringBuilder()
            XmlLite.parse(xml, object : XmlHandler {
                override fun start(name: String, attrs: Map<String, String>) {
                    text.clear()
                    when (name) {
                        "channel" -> curId = attrs["id"]
                        "programme" -> {
                            curProgChannel = attrs["channel"]
                            curStart = parseTime(attrs["start"])
                            curEnd = parseTime(attrs["stop"])
                            titleTaken = false
                        }
                        "title" -> inTitle = true
                    }
                }

                override fun text(text0: String) {
                    text.append(text0)
                }

                override fun end(name: String) {
                    when (name) {
                        "display-name" -> {
                            val id = curId
                            val dn = text.toString().trim()
                            if (id != null && dn.isNotEmpty()) names.getOrPut(id) { mutableListOf() } += dn
                        }
                        "title" -> {
                            val ch = curProgChannel
                            // 缺 stop 或 stop<=start 的条目丢掉。
                            if (inTitle && !titleTaken && ch != null && curStart > 0 && curEnd > curStart) {
                                titleTaken = true
                                val prog = EpgProg(curStart, curEnd, text.toString().trim())
                                val keys = (names[ch] ?: listOf(ch)).map { normalize(it) }.distinct()
                                for (k in keys) out.getOrPut(k) { mutableListOf() } += prog
                            }
                            inTitle = false
                        }
                        "channel" -> curId = null
                        "programme" -> {
                            curProgChannel = null; curStart = 0L; curEnd = 0L; titleTaken = false
                        }
                    }
                    text.clear()
                }
            })
        } catch (_: Exception) {
            return emptyMap()
        }
        return out.mapValues { (_, list) -> list.sortedBy { it.startMs } }
    }

    private val ZONED = Regex("^(\\d{14})\\s+([+-])(\\d{2})(\\d{2})")

    /** "20261210120000 +0800" → 毫秒；没带时区的取前 14 位按 +0800；解析不了 0。 */
    internal fun parseTime(s: String?): Long {
        if (s.isNullOrBlank()) return 0L
        val t = s.trim()
        ZONED.find(t)?.let { m ->
            val sign = if (m.groupValues[2] == "-") -1 else 1
            val off = UtcOffset(hours = sign * m.groupValues[3].toInt(), minutes = sign * m.groupValues[4].toInt())
            return toMs(m.groupValues[1], off)
        }
        return if (t.length >= 14 && t.substring(0, 14).all { it.isDigit() }) toMs(t.substring(0, 14), UtcOffset(hours = 8)) else 0L
    }

    private fun toMs(d: String, off: UtcOffset): Long = try {
        LocalDateTime(
            d.substring(0, 4).toInt(), d.substring(4, 6).toInt(), d.substring(6, 8).toInt(),
            d.substring(8, 10).toInt(), d.substring(10, 12).toInt(), d.substring(12, 14).toInt()
        ).toInstant(off).toEpochMilliseconds()
    } catch (_: Exception) {
        0L
    }
}
