package com.linas.zxys.desktop

import com.linas.zxys.data.Flavor
import com.linas.zxys.data.ImportStore
import com.linas.zxys.data.LiveRepository
import com.linas.zxys.data.PlatformProfile
import com.linas.zxys.data.Stores
import com.linas.zxys.data.VodClient
import com.linas.zxys.data.VodRepository
import com.linas.zxys.data.forThisPlatform
import com.linas.zxys.engine.VlcjPlayerEngine
import com.linas.zxys.engine.VlcjProfile
import com.linas.zxys.engine.VlcjRuntime
import com.linas.zxys.platform.PlayRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.system.exitProcess

/**
 * 0.4.1 诊断（真网络）：gradle :desktopApp:check041 -PcheckFlavor=Apple|Windows [-PvlcDir=…] [-PcheckPlay=true]
 * 按端风格导入：用户配置 fty.json、单条 CMS 地址（JSON / XML / 带 ?ac=list）、直播订阅；
 * 再对每个采集源 分类 → 浏览 → 搜索 → 详情 → 取第一集，(可选) 用 vlcj 真播 12 秒看有没有画面；直播挑几台真播。
 */
fun main(args: Array<String>) {
    PlatformProfile.flavor = Flavor.valueOf(args.getOrNull(0) ?: "Windows")
    val play = args.getOrNull(1) == "true"
    val dir = "/tmp/zxys-check041-${PlatformProfile.flavor}".toPath()
    FileSystem.SYSTEM.deleteRecursively(dir)
    val stores = Stores(dir)
    val repo = VodRepository(stores)
    val report = StringBuilder()
    fun log(s: String) { println(s); report.appendLine(s) }
    var fails = 0
    runBlocking {
        log("== 风格 ${PlatformProfile.flavor}，UA=${PlatformProfile.userAgent.take(60)}…")
        val inputs = listOf(
            "https://qist.wyfc.qzz.io/fty.json",
            "https://cj.lziapi.com/api.php/provide/vod/?ac=list",
            "非凡,https://api.ffzyapi.com/api.php/provide/vod/\n暴风 https://bfzyapi.com/api.php/provide/vod/",
            "https://www.huyaapi.com/api.php/provide/vod/at/xml/",
            "https://hhzyapi.com/api.php/provide/vod/at/json/",
            "http://193.123.86.190:14888/TV/iptv.php"
        )
        for (t in inputs) {
            val r = ImportStore.importSourceText(stores, t)
            log("导入 ${t.lines().first().take(60)} → ${if (r.ok) "OK" else "FAIL"}：${r.message}")
        }
        val srcs = repo.browsableSources()
        log("可用点播源 ${srcs.size} 个（全部存了 ${stores.loadVodSources().size}，本端可见 ${stores.loadVodSources().forThisPlatform().size}）")
        var firstPlay: Pair<String, String>? = null
        for (s in srcs) {
            val types = repo.types(s)
            val b = repo.browse(s, "", 1)
            val items = b.getOrNull().orEmpty()
            val tb = types.firstOrNull()?.let { repo.browse(s, it.first, 1).getOrNull()?.size }
            val sr = repo.searchOne(s, "斗罗大陆")
            val first = items.firstOrNull() ?: sr.getOrNull()?.firstOrNull()
            val d = first?.let { repo.detail(s, it.id) }
            val line = d?.getOrNull()?.lines?.firstOrNull()
            val ep = line?.episodes?.firstOrNull()
            val ok = b.isSuccess && items.isNotEmpty() && ep != null
            if (!ok) fails++
            log("源「${s.name}」${if (s.isXmlCms) "XML" else "JSON"}：分类 ${types.size}，首页 ${b.fold({ "${it.size} 条" }, { "失败 " + VodClient.describeFailure(it) })}，" +
                "分类页 ${tb ?: "-"}，搜索 ${sr.fold({ "${it.size} 条" }, { "失败 " + VodClient.describeFailure(it) })}，" +
                "详情 ${d?.fold({ "${it.lines.size} 线路 [${it.lines.joinToString { l -> l.name }}]" }, { "失败 " + VodClient.describeFailure(it) }) ?: "-"}，第一集 ${ep?.url?.take(80) ?: "无"}")
            if (firstPlay == null && ep != null) firstPlay = s.name to ep.url
        }
        val live = LiveRepository(stores).loadAll()
        log("直播：${live.channels.size} 台；失败 ${live.failed}；error=${live.error}")
        if (live.channels.isEmpty()) fails++
        if (play) {
            if (!VlcjRuntime.discover()) { log("没有 libvlc：${VlcjRuntime.lastError}"); fails++ }
            else {
                val targets = mutableListOf<Triple<String, String, Boolean>>()
                firstPlay?.let { targets += Triple("点播 " + it.first, it.second, false) }
                live.channels.filter { it.name.contains("CCTV") }.take(3).forEach { targets += Triple("直播 " + it.name, it.url, true) }
                live.channels.filter { it.url.contains("ottiptv") }.take(1).forEach { targets += Triple("直播 " + it.name, it.url, true) }
                for ((name, url, isLive) in targets) {
                    val res = withContext(Dispatchers.Main) {
                        val eng = VlcjPlayerEngine(if (isLive) VlcjProfile.LIVE else VlcjProfile.VOD)
                        eng.play(PlayRequest(url = url, vod = !isLive, adFilter = !isLive))
                        var okp = false
                        for (i in 0 until 40) { delay(500); if (eng.frames.frameCount > 10 && eng.frames.image != null) { okp = true; break } }
                        val info = "state=${eng.state.value} frames=${eng.frames.frameCount} pos=${eng.positionMs}"
                        eng.release()
                        okp to info
                    }
                    log("播放 $name（${url.take(70)}）→ ${if (res.first) "出画面" else "没出画面"} ${res.second}")
                }
            }
        }
    }
    log(if (fails == 0) "CHECK OK" else "CHECK 有 $fails 项失败")
    FileSystem.SYSTEM.write("/tmp/zxys-check041-${PlatformProfile.flavor}.txt".toPath()) { writeUtf8(report.toString()) }
    Thread.sleep(300)
    exitProcess(0)
}
