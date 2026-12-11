package com.linas.zxys.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 0.4.2：iOS 真机同款数据层（Kotlin/Native + Ktor Darwin + NSString 解码）真网络冒烟，只在 CI 的 iOS 模拟器上跑：
 * 采集站 首页 → 分类（子类）→ 搜片名 → 详情 → 第一集直链。
 * gradle :shared:iosSimulatorArm64Test --tests "com.linas.zxys.data.IosNetSmokeTest"
 */
class IosNetSmokeTest {
    @Test
    fun lziapiChainOnDarwin() = runTest {
        withContext(Dispatchers.Default) {
            PlatformProfile.flavor = Flavor.Apple
            val api = "https://cj.lziapi.com/api.php/provide/vod/"
            val types = VodClient.fetchTypes(api, false)
            println("IOSNET 分类 ${types.size}：${types.take(6)}")
            assertTrue(types.isNotEmpty(), "分类为空")
            val home = VodClient.browse(api, "量子", "", 1, "s1", false)
            println("IOSNET 首页 " + home.fold({ "${it.size} 条 ${it.take(3).map { i -> i.name }}" }, { "失败 " + VodClient.describeFailure(it) }))
            val items = home.getOrThrow()
            assertTrue(items.isNotEmpty())
            val cat = VodClient.browse(api, "量子", types.first().first, 1, "s1", false)
            println("IOSNET 分类「${types.first().second}」" + cat.fold({ "${it.size} 条" }, { "失败 " + VodClient.describeFailure(it) }))
            val name = items.first().name
            val sr = VodClient.search(api, "量子", name, "s1", false)
            println("IOSNET 搜「$name」" + sr.fold({ "${it.size} 条，精准 ${SearchFilter.exactMatches(SearchFilter.aggregate(it), name).size}" }, { "失败 " + VodClient.describeFailure(it) }))
            assertTrue(sr.getOrThrow().isNotEmpty(), "搜索为空")
            val d = VodClient.detail(api, items.first().id, false)
            val ep = d.getOrNull()?.lines?.firstOrNull()?.episodes?.firstOrNull()
            println("IOSNET 详情 " + d.fold({ "${it.lines.map { l -> l.name + "·" + l.episodes.size }}" }, { "失败 " + VodClient.describeFailure(it) }) + " 第一集 ${ep?.url}")
            assertTrue(ep != null && ep.url.startsWith("http"))
        }
    }
}
