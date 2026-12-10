package com.github.catvod.crawler

import android.app.Activity
import android.content.Context
import com.github.catvod.net.Net
import okhttp3.Dns

/**
 * 12.2：宿主提供的 TVBox jar 爬虫基类。
 * jar（DexClassLoader 加载）链接时需要这个类存在，包名类名必须一字不差。
 * 方法签名按 ~/tmp/dex-out.txt 里 dex 引用到的 Spider 方法表（JVM 擦除后逐项对得上）：
 * init / homeContent / homeVideoContent / categoryContent / detailContent /
 * searchContent x2 / playerContent / action / destroy。
 * 默认实现全部返回空结果、绝不抛——Guard 壳类只重写 action，真实逻辑在解密后的 dex 里；
 * 若盒子实测 homeContent 返回空，说明解密 dex 未生效（见 jar-engine-plan Task 8 逃生口）。
 *
 * 12.9 补全（Dex 的 method/field 表逐项核对过，OK 的 jar 真正引用了这些）：
 * - net 字段：Dex 里有 Spider.net 的字段引用（JS 引擎拿它联网）；构造时就给一个 Net 实例，
 *   jar 读到的一定不是 null。
 * - init(Context) 单参重载：XBPQ.init(Context) 调 super.init(context)，没有它会 NoSuchMethodError。
 * - initApi(SpiderApi)：宿主建出爬虫后调它接线（XBPQ.initApi 里把 api 存进自己的 I 字段、
 *   再调 getPort()）；JarEngine.getSpiderInstance 里接。
 * - getActivity()：Dex 的 Init.getActivity 同款反射实现（ActivityThread.mActivities 找未暂停的），
 *   jar 里不少弹框/跳转用它；拿不到返回 null。
 * - safeDns()：**静态**——jar 的 merge.k.b / merge/FM/m/c 直接 `Spider.safeDns()` 静态调，
 *   merge.C0.h.b 还用反射 `Spider.class.getMethod("safeDns").invoke(null)`（receiver 传 null，
 *   只能是静态）；12.9 写成实例方法，12.10 起放在 companion object 里加 @JvmStatic。
 *   字节码扫描核过：全 Dex 只有 invoke-static 引用，没有 invoke-virtual。
 */
open class Spider {
    /**
     * jar 的 JS 引擎拿这个字段联网；构造时就初始化，绝不为 null。
     * 必须 @JvmField：jar 的代码是按 JVM 字段直接读的（getfield），
     * Kotlin 默认把 backing field 编成 private，jar 读不到会报 IllegalAccessError。
     */
    @JvmField
    var net: Net = Net()

    private var api: SpiderApi? = null

    // 审查第 18 条：宿主 API 的参数一律可空——jar 是 Java 写的，传 null 时 Kotlin 非空参数的
    // 入参检查会直接抛 NPE（可能在主线程）。可空与否不改 JVM 签名，jar 的链接不受影响。
    open fun init(context: Context?, ext: String?) {}

    open fun init(context: Context?) {
        init(context, "")
    }

    open fun initApi(api: SpiderApi?) {
        this.api = api
    }

    open fun getActivity(): Activity? {
        return try {
            val cls = Class.forName("android.app.ActivityThread")
            val thread = cls.getMethod("currentActivityThread").invoke(null)
            val field = cls.getDeclaredField("mActivities").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val activities = field.get(thread) as? Map<*, *> ?: return null
            for (record in activities.values) {
                // 审查第 40 条：null 记录直接跳过（之前 record!!）。
                if (record == null) continue
                val recordCls = record.javaClass
                val paused = recordCls.getDeclaredField("paused").apply { isAccessible = true }
                    .getBoolean(record)
                if (!paused) {
                    val actField = recordCls.getDeclaredField("activity").apply { isAccessible = true }
                    return actField.get(record) as? Activity
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * jar 静态调的 DNS（见类注释 12.10）：必须是真正的 static 方法。
     * 注意：companion object 里的方法默认仍是实例方法，不加 @JvmStatic，
     * 生成的只是 Companion 上的实例方法，Spider 类上没有 static 方法，
     * jar 一调就报 IncompatibleClassChangeError（12.9 的闪退就是这么来的）。
     */
    companion object {
        @JvmStatic
        fun safeDns(): Dns = Dns.SYSTEM
    }

    open fun homeContent(filter: Boolean): String = ""

    open fun homeVideoContent(): String = ""

    open fun categoryContent(
        tid: String?,
        pg: String?,
        filter: Boolean,
        extend: HashMap<String, String>?
    ): String = ""

    open fun detailContent(ids: List<String>?): String = ""

    open fun searchContent(key: String?, quick: Boolean): String = ""

    open fun searchContent(key: String?, quick: Boolean, tid: String?): String = ""

    open fun playerContent(flag: String?, id: String?, vipFlags: List<String>?): String = ""

    open fun action(action: String?): String = ""

    /**
     * fix11：FongMi 同款本地代理入口（/proxy?siteKey=… 时宿主调）。
     * 返回 {code:Int, mime:String, body:InputStream|ByteArray|String, headers:Map?}；默认 null = 不处理。
     */
    open fun proxyLocal(params: Map<String, String>?): Array<Any?>? = null

    open fun destroy() {}
}
