package com.linas.zxys.data

/**
 * 0.4.11：HDR / 真彩 / 段落磁盘缓存 / 预缓存 / 下集预载 / 进度条 的共享逻辑（纯函数，可单测）。
 * 平台层（安卓 ExoPlayerEngine、桌面 HeaderProxy、iOS AvPlayerEngine）读这里的开关和算法。
 * 总原则（用户 2026-12-13 18:44「优先考虑播放丝滑」）：缓存 / 预取都不在播放线程、缓冲不够时不抢带宽；
 * HDR 掉帧自动回 SDR。
 */
/**
 * 0.4.25 保守 ABR（降档果断、升档冷却）：安卓 ExoPlayer 的初始带宽估算与自适应选轨参数放这里集中，
 * 平台层读取（ExoPlayerEngine），纯数值可单测——数值改了先改这里、同步改测试预期。
 * 背景：0.4.19 把初始估算从 2.5M 抬到 5M 起播就冲高档，慢源送速跟不上立刻冻住转圈；
 * 现在初始估算回 2.5M、低档起步，攒够缓冲且实测带宽够再升档，带宽回落先降档保流畅。
 */
object AbrPolicy {
    /** 初始带宽估算（bps）：起播先按这个选档，实测样本进来后由带宽计修正。原 5_000_000 太激进。 */
    const val INITIAL_BITRATE_ESTIMATE_BPS: Long = 2_500_000L
    /** 升档门槛：已缓冲 ≥ 此毫秒才允许升到更高档（冷却）。Media3 默认 10_000。 */
    const val MIN_DURATION_FOR_QUALITY_INCREASE_MS: Int = 30_000
    /** 降档门槛：已缓冲 ≤ 此毫秒即可降档保流畅（门槛越低越果断）。Media3 默认 25_000。 */
    const val MAX_DURATION_FOR_QUALITY_DECREASE_MS: Int = 10_000
    /** 升档时至少保留的低档缓冲（Media3 要求 ≥ 升档门槛）。 */
    const val MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS: Int = 30_000
    /** 只把估算带宽的此比例当可用（留余量给估算误差）。Media3 默认 0.7。 */
    const val BANDWIDTH_FRACTION: Float = 0.6f
}

object DisplayCaps {
    /** 屏幕（含电视经 HDMI 报上来的）支持 HDR 输出（HDR10 / HLG / 杜比视界任一）。平台启动 / 进播放页时写。 */
    var hdr: Boolean = false
    /** 支持的 HDR 种类（"HDR10" / "HLG" / "DV" / "HDR10+"），诊断用。 */
    var hdrTypes: Set<String> = emptySet()
    /** 屏幕支持广色域（P3 / BT.2020）。 */
    var wideColor: Boolean = false
    /** 屏幕物理分辨率（像素数）；HDR 档允许到这么大（SDR 照旧 ≤1080p）。0 = 不知道 → 按 1080p。 */
    var maxPixels: Long = 0L
    /** 本次运行里 HDR 播放掉帧太多 → 之后优先 SDR 档（丝滑优先）。 */
    var hdrBlockedByDrops: Boolean = false
    /** 硬件 HEVC 解码可用（安卓启动时按 MediaCodecList 写；老盒子/转译机无硬解时平台直取只拿 H.264 档，免软解崩/卡）。 */
    var hevcHw: Boolean = true

    val preferHdr: Boolean get() = hdr && !hdrBlockedByDrops
    val hdrPixelCap: Long get() = maxOf(CAP_1080P, maxPixels.coerceAtMost(CAP_4K))

    const val CAP_1080P = 1920L * 1088L
    const val CAP_4K = 4096L * 2176L
}

/** HDR / 10 bit 识别（HLS 主列表属性、CODECS 串、解码格式）。 */
object HdrInfo {
    /** 主列表 #EXT-X-STREAM-INF 行是不是 HDR 档：VIDEO-RANGE=PQ/HLG，或杜比视界 CODECS。 */
    fun isHdrStreamInf(line: String): Boolean {
        val range = Regex("VIDEO-RANGE=([A-Z0-9]+)").find(line)?.groupValues?.get(1)?.uppercase()
        if (range == "PQ" || range == "HLG") return true
        val codecs = Regex("CODECS=\"([^\"]*)\"").find(line)?.groupValues?.get(1) ?: return false
        return isHdrCodecs(codecs)
    }

    /** CODECS 里有杜比视界（dvh1 / dvhe / dva1 / dvav）。HEVC Main10 本身不一定是 HDR，只算 10 bit。 */
    fun isHdrCodecs(codecs: String?): Boolean {
        val c = codecs?.lowercase() ?: return false
        return c.split(',').any { it.trim().let { t -> t.startsWith("dvh1") || t.startsWith("dvhe") || t.startsWith("dva1") || t.startsWith("dvav") } }
    }

    /** CODECS 是 10 bit（HEVC Main10 hvc1.2 / hev1.2、AV1 10 bit、杜比视界）。 */
    fun isTenBitCodecs(codecs: String?): Boolean {
        val c = codecs?.lowercase() ?: return false
        return isHdrCodecs(c) || c.split(',').any {
            val t = it.trim()
            t.startsWith("hvc1.2") || t.startsWith("hev1.2") || Regex("^av01\\.\\d+\\.\\d+[mh]\\.10").containsMatchIn(t)
        }
    }

    /**
     * 选档打分（主列表选档 [AdFilter.pickVariant] 与安卓 ExoPlayer 轨道复核共用）。
     * - 屏幕支持 HDR：HDR 档优先，允许到屏幕分辨率（最多 4K）；
     * - 屏幕不支持 HDR：SDR 档优先（HDR 只在没有 SDR 时才选，免得系统硬转色调又糊又暗）；
     * - SDR 照旧 ≤1080p（>1080p 打负分，fix15 —— 只有超 1080p 一档时返回负分，调用方原样交播放器）。
     */
    fun score(width: Long, height: Long, bandwidth: Long, hdr: Boolean, preferHdr: Boolean = DisplayCaps.preferHdr, hdrCap: Long = DisplayCaps.hdrPixelCap): Long {
        val res = width * height
        val cap = if (hdr && preferHdr) hdrCap else DisplayCaps.CAP_1080P
        if (res > cap) return -1_000_000_000_000_000L + res * 1000L + bandwidth / 1000L
        val tier = when {
            hdr && preferHdr -> 2L
            !hdr -> 1L
            else -> 0L
        }
        return tier * 10_000_000_000_000L + res * 1000L + bandwidth / 1000L
    }
}

/**
 * 段落磁盘缓存的键：完整地址（含 query，签名不同就是不同内容，不乱合并）；
 * 带 Cookie / Authorization 的请求再拼上这两个头的短哈希，不同账号 / 会话的内容不串。UA / Referer 不进键
 *（同一地址换 UA 内容不变，进键只会白白多存一份）。
 */
object CacheKeys {
    private val AUTH = setOf("cookie", "authorization")

    fun of(url: String, headers: Map<String, String> = emptyMap()): String {
        val u = url.substringBefore('#').trim()
        val auth = headers.entries.filter { it.key.lowercase() in AUTH && it.value.isNotBlank() }
            .sortedBy { it.key.lowercase() }
            .joinToString("\n") { it.key.lowercase() + ":" + it.value.trim() }
        return if (auth.isEmpty()) u else u + "|a=" + javaStringHashHex(auth)
    }

    /** 能不能进磁盘缓存：只缓存 http(s) 点播的分片 / 文件；列表（m3u8 / mpd）、本地文件、直播不缓存。 */
    fun cacheable(url: String, live: Boolean): Boolean {
        if (live) return false
        val l = url.trim().lowercase()
        if (!l.startsWith("http://") && !l.startsWith("https://")) return false
        val path = l.substringBefore('?').substringBefore('#')
        return !(path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".mpd") || path.endsWith(".key"))
    }

    /** 缓存上限：可用空间的 10%，夹在 [64MB, 1GB]（低内存盒子 256MB）；可用空间 < 500MB 不开缓存（返回 0）。 */
    fun capBytes(freeBytes: Long, lowRam: Boolean): Long {
        if (freeBytes in 0 until 500L * MB) return 0L
        val hi = if (lowRam) 256L * MB else 1024L * MB
        return (freeBytes / 10).coerceIn(64L * MB, hi)
    }

    private const val MB = 1024L * 1024L
}

/** 进度条读数：拖动 / 快进后先显示目标位置，等内核真的跳过去（或超时）再信内核读数——不来回跳。 */
class SeekHold(private val toleranceMs: Long = 1_500L, private val timeoutMs: Long = 6_000L) {
    var targetMs: Long = -1L
        private set
    private var atMs: Long = 0L

    fun begin(target: Long, now: Long) { targetMs = target.coerceAtLeast(0L); atMs = now }
    fun clear() { targetMs = -1L }
    val active: Boolean get() = targetMs >= 0L

    /** 当前该显示的进度；内核读数到了目标附近或超时就放开。 */
    fun display(enginePos: Long, now: Long): Long {
        if (targetMs < 0L) return enginePos
        if (kotlin.math.abs(enginePos - targetMs) <= toleranceMs || now - atMs > timeoutMs) {
            targetMs = -1L
            return enginePos
        }
        return targetMs
    }

    /** 连按快进时从「上一次的目标」累加，不从还没跳过去的旧读数算（以前连按 3 下只跳 1 下）。 */
    fun base(enginePos: Long): Long = if (targetMs >= 0L) targetMs else enginePos
}

object ProgressMath {
    /** 目标位置夹到 [0, 时长-1 秒]（时长未知不夹上限）。 */
    fun clampSeek(target: Long, durationMs: Long): Long {
        val t = target.coerceAtLeast(0L)
        return if (durationMs > 0) t.coerceAtMost((durationMs - 1000L).coerceAtLeast(0L)) else t
    }

    /** 缓冲轨比例：内核给不出（<0）时 = 进度本身（不再画假的 +8%）。 */
    fun bufferedFraction(positionMs: Long, bufferedMs: Long, durationMs: Long): Float {
        if (durationMs <= 0) return 0f
        val p = positionMs.toFloat() / durationMs
        if (bufferedMs < 0) return p.coerceIn(0f, 1f)
        return (maxOf(bufferedMs, positionMs).toFloat() / durationMs).coerceIn(0f, 1f)
    }

    /** 0.4.11：选时长——内核读数 > 0 用内核的；内核还没给（VLC / 系统播放器刚起播）用去广告列表算出的总时长。 */
    fun duration(engineMs: Long, playlistMs: Long): Long = if (engineMs > 0) engineMs else playlistMs.coerceAtLeast(0L)
}

/** 下集预载：什么时候预载、预载哪一集。 */
object NextEpisode {
    /** 片尾前 3 分钟或播到 85%（取早的那个，短片至少播了 30 秒）开始预载下一集。 */
    fun shouldPreload(positionMs: Long, durationMs: Long): Boolean {
        if (durationMs <= 60_000L || positionMs < 30_000L) return false
        return positionMs >= minOf(durationMs - 180_000L, durationMs * 85 / 100).coerceAtLeast(30_000L)
    }

    /** 下一集下标；没有返回 -1。 */
    fun nextIndex(size: Int, current: Int): Int = if (current + 1 in 0 until size) current + 1 else -1
}

/** 预取请求（下集预载 / 详情页选集预热）。 */
data class PrefetchRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val ua: String = "",
    val referer: String = "",
    val adFilter: Boolean = true,
    /** 预取开头多少秒的分片进磁盘缓存（0 = 只拉列表 / 去广告预处理）。 */
    val headSeconds: Int = 30,
)

/** 平台注入的预取实现（安卓：列表 + 去广告预处理 + 开头分片进 SimpleCache；桌面：进代理磁盘缓存；iOS：列表 + 去广告预处理 + AVURLAsset 预热）。 */
object MediaPrefetch {
    var impl: ((PrefetchRequest) -> Unit)? = null
    /** 清段落缓存（设置里没有现成位置，暂无界面入口；保留给以后 / 诊断）。返回清掉的字节数。 */
    var clear: (() -> Long)? = null
    /** 段落缓存当前占用（字节），诊断用。 */
    var usedBytes: (() -> Long)? = null

    fun prefetch(r: PrefetchRequest) {
        try { impl?.invoke(r) } catch (_: Throwable) { }
    }
}
