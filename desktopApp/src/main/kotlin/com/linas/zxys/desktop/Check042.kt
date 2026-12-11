package com.linas.zxys.desktop

import com.linas.zxys.data.AggResult
import com.linas.zxys.data.Flavor
import com.linas.zxys.data.ImportStore
import com.linas.zxys.data.PlatformProfile
import com.linas.zxys.data.SearchFilter
import com.linas.zxys.data.Stores
import com.linas.zxys.data.VodClient
import com.linas.zxys.data.VodRepository
import com.linas.zxys.data.forThisPlatform
import com.linas.zxys.data.noVodSourceHint
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.system.exitProcess

/**
 * 0.4.2 诊断（真网络，按 iOS 的苹果风格数据层）：gradle :desktopApp:check042 [-PcheckFlavor=Apple]
 * 空装机 → 导入采集接口 → 首页（全部第 1 页）→ 分类 → 点海报聚合搜索片名（精准命中）→ 详情（苹果只留直链线路）→ 选集；
 * 另跑一遍「只导 fty.json」看零点播源提示。
 */
fun main(args: Array<String>) {
    PlatformProfile.flavor = Flavor.valueOf(args.getOrNull(0) ?: "Apple")
    var fails = 0
    fun log(s: String) = println(s)
    runBlocking {
        for (api in listOf("https://cj.lziapi.com/api.php/provide/vod/", "https://api.ffzyapi.com/api.php/provide/vod/", "https://www.huyaapi.com/api.php/provide/vod/at/xml/")) {
            val dir = "/tmp/zxys-check042-${PlatformProfile.flavor}-${api.hashCode()}".toPath()
            FileSystem.SYSTEM.deleteRecursively(dir)
            val stores = Stores(dir)
            val repo = VodRepository(stores)
            val r = ImportStore.importSourceText(stores, api)
            log("== ${PlatformProfile.flavor} 导入 $api → ${if (r.ok) "OK" else "FAIL"}：${r.message}")
            val src = repo.browsableSources().firstOrNull { repo.isRunnable(it) }
            if (src == null) { log("  没有可用源"); fails++; continue }
            val types = repo.types(src)
            log("  分类 ${types.size}：${types.take(8).joinToString { it.second }}")
            val home = repo.browse(src, "", 1)
            log("  首页：${home.fold({ "${it.size} 条，前 3：" + it.take(3).joinToString { i -> i.name } }, { "失败 " + VodClient.describeFailure(it) })}")
            val t = types.firstOrNull()
            if (t != null) {
                val cat = repo.browse(src, t.first, 1)
                log("  分类「${t.second}」：${cat.fold({ "${it.size} 条，前 3：" + it.take(3).joinToString { i -> i.name } }, { "失败 " + VodClient.describeFailure(it) })}")
                if (cat.getOrNull().isNullOrEmpty()) fails++
            }
            val poster = home.getOrNull()?.firstOrNull { it.name.isNotBlank() }
            if (poster == null) { fails++; continue }
            val targets = SearchFilter.searchTargets(stores.loadVodSources().forThisPlatform().filter { it.enabled }, stores.loadAggSearch(), stores.loadLastVod().first)
                .filter { repo.isRunnable(it) }
            var agg: List<AggResult> = emptyList()
            var errs: List<String> = emptyList()
            repo.searchAll(poster.name, targets) { a, e -> agg = a; errs = e }
            val exact = SearchFilter.exactMatches(agg, poster.name)
            log("  点海报「${poster.name}」→ 聚合搜索 ${agg.size} 部，精准 ${exact.size}，错误 ${errs.joinToString()}")
            val hit = exact.firstOrNull()?.second ?: agg.firstOrNull()?.items?.firstOrNull()
            if (hit == null) { fails++; continue }
            val hs = SearchFilter.findSourceFor(hit, stores.loadVodSources().forThisPlatform())
            val d = hs?.let { repo.detail(it, hit.id) }
            val line = d?.getOrNull()?.lines?.firstOrNull()
            val ep = line?.episodes?.firstOrNull()
            log("  详情：${d?.fold({ "${it.lines.size} 线路 [${it.lines.joinToString { l -> l.name + "·" + l.episodes.size + "集" }}]" }, { "失败 " + VodClient.describeFailure(it) }) ?: "找不到源"}")
            log("  选集：${ep?.name} → ${ep?.url}")
            if (ep == null) fails++
        }
        // 只导 fty.json
        val dir = "/tmp/zxys-check042-fty".toPath()
        FileSystem.SYSTEM.deleteRecursively(dir)
        val stores = Stores(dir)
        val r = ImportStore.importSourceText(stores, "https://qist.wyfc.qzz.io/fty.json")
        log("== 只导 fty.json → ${r.message}")
        val repo = VodRepository(stores)
        if (repo.browsableSources().none { repo.isRunnable(it) }) {
            log("  零点播源提示：" + noVodSourceHint(stores.loadVodSources(), stores.loadImportHistory().isNotEmpty(), ImportStore.engineSkippedCount(stores)))
        }
    }
    log("CHECK042 fails=$fails")
    exitProcess(0)
}
