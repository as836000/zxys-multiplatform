package com.linas.zxys.engine

import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 0.4.35 魔盒 VerifyError 静态核对（JVM 单测，读字节码，不跑播放器）：
 * 1. 盒子内核自己的类（Exo2* / Box*）常量池里不引用 DefaultBandwidthMeter / DefaultTrackSelector /
 *    AdaptiveTrackSelection / TrackSelectionParameters / DefaultMediaSourceFactory / DefaultDataSource(Factory) /
 *    DefaultHttpDataSource / DataSchemeDataSource，也不直接碰 Guava；SimpleExoPlayer.Builder 只用 7 参全参构造。
 * 2. ExoPlayer2 jar 里：7 参构造与 build() 的字节码不碰上述类；2 参构造（0.4.34 用的）会经 3 参构造调
 *    DefaultBandwidthMeter.getSingletonInstance（根因留证）；盒子路径外只有各 Builder/工厂/下载/元数据类引用它们。
 * 3. 盒子路径上所有 ExoPlayer2 类引用的 Guava 成员都在 Exo2GuavaProbe 清单里（新版本 jar 多出一项就失败）；
 *    清单每一项在真 Guava 里都能被反射找到（描述符没写错）。
 * 0.4.36：ExoPlayer2 换成打包期重定位 Guava 的本地 jar（shared/build.gradle.kts exo2ShadeJar）。
 * 4. 那个 jar 里所有类（ExoPlayer2 + 重定位 Guava + failureaccess）常量池里一处 com/google/common、com.google.common、
 *    com/google/thirdparty 都没有；ExoPlayer2 引用的是 com/linas/zxys/shaded/guava/…，且这些类都在同一个 jar 里。
 */
class Exo2BoxPathTest {
    private val exo = "com/google/android/exoplayer2/"

    private val forbidden = listOf(
        "upstream/DefaultBandwidthMeter", "trackselection/DefaultTrackSelector", "trackselection/AdaptiveTrackSelection",
        "trackselection/TrackSelectionParameters", "source/DefaultMediaSourceFactory", "upstream/DefaultDataSourceFactory",
        "upstream/DefaultDataSource", "upstream/DefaultHttpDataSource", "upstream/DataSchemeDataSource"
    ).map { exo + it }

    /** 盒子起播路径不执行的 ExoPlayer2 类（与 Exo2GuavaProbe 头注释一致）。 */
    private val notOnBoxPath = listOf(
        "upstream/DefaultBandwidthMeter*", "trackselection/DefaultTrackSelector*", "trackselection/AdaptiveTrackSelection*",
        "trackselection/TrackSelectionParameters*", "upstream/DefaultHttpDataSource*", "upstream/DataSchemeDataSource*",
        "upstream/cache/*", "drm/DefaultDrmSessionManager$*", "drm/DefaultDrmSessionManager", "drm/HttpMediaDrmCallback*",
        "drm/FrameworkMediaDrm*", "MetadataRetriever*", "mediacodec/AsynchronousMediaCodecAdapter*",
        "source/hls/MediaParserHlsMediaChunkExtractor*", "analytics/DefaultPlaybackSessionManager*", "source/ads/*", "offline/*"
    )

    private fun excluded(cls: String): Boolean {
        val r = cls.removePrefix(exo)
        return notOnBoxPath.any { if (it.endsWith("*")) r.startsWith(it.dropLast(1)) else r == it }
    }

    // ---------- 极简 class 文件解析 ----------
    class Ref(val owner: String, val name: String, val desc: String) {
        override fun toString() = "$owner.$name:$desc"
    }

    class ClassInfo(
        val classes: Set<String>,
        val refs: List<Ref>,
        val cp: Array<Any?>,
        val methods: Map<String, ByteArray>, // name+desc → code
        val utf8: List<String> = emptyList()
    ) {
        /** 0.4.36：ExoPlayer2 引用的（重定位后的）Guava，换回原包名写法，好和 Exo2GuavaProbe 清单对照。 */
        fun guava(): Set<String> {
            val sh = Exo2GuavaProbe.SHADED
            val back = { x: String -> x.replace(sh, Exo2GuavaProbe.ORIGINAL) }
            return (classes.filter { it.startsWith(sh) }.map(back) +
                refs.filter { it.owner.startsWith(sh) }.map { back(it.toString()) }).toSet()
        }
        /** 没重定位的 Guava 痕迹（类名、描述符、字符串常量里都算）。 */
        fun unshaded(): List<String> = utf8.filter {
            it.contains("com/google/common/") || it.contains("com.google.common.") ||
                it.contains("com/google/thirdparty/") || it.contains("com.google.thirdparty.")
        }
    }

    private fun parse(bytes: ByteArray): ClassInfo {
        val inp = DataInputStream(bytes.inputStream())
        inp.readInt(); inp.readUnsignedShort(); inp.readUnsignedShort()
        val n = inp.readUnsignedShort()
        val cp = arrayOfNulls<Any>(n)
        val utf8 = ArrayList<String>()
        val raw = arrayOfNulls<IntArray>(n)
        var k = 1
        while (k < n) {
            when (val tag = inp.readUnsignedByte()) {
                1 -> { val u = inp.readUTF(); cp[k] = u; utf8.add(u) }
                3, 4 -> inp.readInt()
                5, 6 -> { inp.readLong(); k++ }
                7 -> raw[k] = intArrayOf(7, inp.readUnsignedShort())
                8 -> inp.readUnsignedShort()
                9, 10, 11 -> raw[k] = intArrayOf(tag, inp.readUnsignedShort(), inp.readUnsignedShort())
                12 -> raw[k] = intArrayOf(12, inp.readUnsignedShort(), inp.readUnsignedShort())
                15 -> { inp.readUnsignedByte(); inp.readUnsignedShort() }
                16, 19, 20 -> inp.readUnsignedShort()
                17, 18 -> inp.readInt()
                else -> error("tag $tag")
            }
            k++
        }
        val classes = HashSet<String>()
        val refs = ArrayList<Ref>()
        val resolved = arrayOfNulls<Any>(n)
        for (i in 1 until n) {
            val r = raw[i] ?: continue
            if (r[0] == 7) { val c = cp[r[1]] as String; classes.add(c); resolved[i] = c }
        }
        for (i in 1 until n) {
            val r = raw[i] ?: continue
            if (r[0] in 9..11) {
                val owner = cp[raw[r[1]]!![1]] as String
                val nt = raw[r[2]]!!
                val ref = Ref(owner, cp[nt[1]] as String, cp[nt[2]] as String)
                refs.add(ref); resolved[i] = ref
            }
        }
        inp.readUnsignedShort(); inp.readUnsignedShort(); inp.readUnsignedShort()
        repeat(inp.readUnsignedShort()) { inp.readUnsignedShort() }
        repeat(inp.readUnsignedShort()) { // fields
            inp.readUnsignedShort(); inp.readUnsignedShort(); inp.readUnsignedShort()
            repeat(inp.readUnsignedShort()) { inp.readUnsignedShort(); inp.skipBytes(inp.readInt()) }
        }
        val methods = HashMap<String, ByteArray>()
        repeat(inp.readUnsignedShort()) {
            inp.readUnsignedShort()
            val name = cp[inp.readUnsignedShort()] as String
            val desc = cp[inp.readUnsignedShort()] as String
            repeat(inp.readUnsignedShort()) {
                val an = cp[inp.readUnsignedShort()] as String
                val len = inp.readInt()
                val body = ByteArray(len).also { inp.readFully(it) }
                if (an == "Code") {
                    val d = DataInputStream(body.inputStream())
                    d.readUnsignedShort(); d.readUnsignedShort()
                    val codeLen = d.readInt()
                    methods[name + desc] = ByteArray(codeLen).also { d.readFully(it) }
                }
            }
        }
        return ClassInfo(classes, refs, resolved, methods, utf8)
    }

    /** 一个方法字节码里引用到的常量池项（类 / 成员），按 JVM 指令长度表走。 */
    private fun codeRefs(info: ClassInfo, code: ByteArray): List<String> {
        val out = ArrayList<String>()
        var pc = 0
        fun u2(i: Int) = ((code[i].toInt() and 0xff) shl 8) or (code[i + 1].toInt() and 0xff)
        fun s4(i: Int) = ((code[i].toInt() and 0xff) shl 24) or ((code[i + 1].toInt() and 0xff) shl 16) or
            ((code[i + 2].toInt() and 0xff) shl 8) or (code[i + 3].toInt() and 0xff)
        fun add(idx: Int) { info.cp[idx]?.let { out.add(it.toString()) } }
        while (pc < code.size) {
            val op = code[pc].toInt() and 0xff
            pc += when (op) {
                in 0xb2..0xb8, 0xbb, 0xbd, 0xc0, 0xc1 -> { add(u2(pc + 1)); 3 }
                0xb9, 0xba -> { add(u2(pc + 1)); 5 }
                0xc5 -> { add(u2(pc + 1)); 4 }
                0x10, 0x12, 0x15, 0x16, 0x17, 0x18, 0x19, 0x36, 0x37, 0x38, 0x39, 0x3a, 0xa9, 0xbc -> 2
                0x11, 0x13, 0x14, 0x84, in 0x99..0xa8, 0xc6, 0xc7 -> 3
                0xc8, 0xc9 -> 5
                0xc4 -> if ((code[pc + 1].toInt() and 0xff) == 0x84) 6 else 4
                0xaa -> {
                    var p = pc + 1; while (p % 4 != 0) p++
                    val lo = s4(p + 4); val hi = s4(p + 8)
                    (p + 12 + (hi - lo + 1) * 4) - pc
                }
                0xab -> {
                    var p = pc + 1; while (p % 4 != 0) p++
                    val np = s4(p + 4)
                    (p + 8 + np * 8) - pc
                }
                else -> 1
            }
        }
        return out
    }

    private fun bytesOf(cls: String): ByteArray {
        val s = javaClass.classLoader!!.getResourceAsStream("$cls.class") ?: error("找不到 $cls")
        return s.use { it.readBytes() }
    }

    private fun jarOf(anyClassInIt: Class<*>): File = File(anyClassInIt.protectionDomain.codeSource.location.toURI())

    private fun exoClasses(): Map<String, () -> ByteArray> {
        val out = LinkedHashMap<String, () -> ByteArray>()
        val anchors = listOf(
            com.google.android.exoplayer2.SimpleExoPlayer::class.java,
            com.google.android.exoplayer2.util.Util::class.java,
            com.google.android.exoplayer2.extractor.DefaultExtractorsFactory::class.java,
            com.google.android.exoplayer2.source.hls.HlsMediaSource::class.java
        )
        for (f in anchors.map { jarOf(it) }.distinct()) {
            if (f.isDirectory) {
                f.walkTopDown().filter { it.name.endsWith(".class") }.forEach { cf ->
                    val name = cf.relativeTo(f).path.replace(File.separatorChar, '/').removeSuffix(".class")
                    if (name.startsWith(exo)) out[name] = { cf.readBytes() }
                }
            } else {
                ZipFile(f).use { z ->
                    z.entries().asSequence().filter { it.name.endsWith(".class") && it.name.startsWith(exo) }.forEach { e ->
                        val bytes = z.getInputStream(e).use { it.readBytes() }
                        out[e.name.removeSuffix(".class")] = { bytes }
                    }
                }
            }
        }
        return out
    }

    /** 0.4.36：重定位 jar 里的全部类（不限 ExoPlayer2）。 */
    private fun shadedJarClasses(): Map<String, ByteArray> {
        val f = jarOf(com.google.android.exoplayer2.SimpleExoPlayer::class.java)
        assertTrue(f.isFile && f.name.contains("shaded"), "ExoPlayer2 应来自重定位 jar，实际：$f")
        val out = LinkedHashMap<String, ByteArray>()
        ZipFile(f).use { z ->
            z.entries().asSequence().filter { it.name.endsWith(".class") }.forEach { e ->
                out[e.name.removeSuffix(".class")] = z.getInputStream(e).use { it.readBytes() }
            }
        }
        return out
    }

    // ---------- 0.4.36 重定位 ----------
    @Test
    fun shadedJarHasNoUnrelocatedGuavaAnywhere() {
        val all = shadedJarClasses()
        val exoCount = all.keys.count { it.startsWith(exo) }
        val shadedGuava = all.keys.count { it.startsWith(Exo2GuavaProbe.SHADED) }
        assertTrue(exoCount > 500, "重定位 jar 里只有 $exoCount 个 ExoPlayer2 类")
        assertTrue(shadedGuava > 1000, "重定位 jar 里只有 $shadedGuava 个 Guava 类")
        assertFalse(all.keys.any { it.startsWith("com/google/common/") || it.startsWith("com/google/thirdparty/") }, "jar 里还有原包名 Guava 类")
        val bad = LinkedHashMap<String, List<String>>()
        for ((cls, bytes) in all) {
            val u = parse(bytes).unshaded()
            if (u.isNotEmpty()) bad[cls] = u.take(3)
        }
        assertTrue(bad.isEmpty(), "这些类还引用原包名 Guava：${bad.entries.take(10)}")
        // 正面证据：ExoPlayer2 确实引用重定位后的 ImmutableList，且被引用的重定位类都在 jar 里
        val refsShaded = HashSet<String>()
        for ((cls, bytes) in all) if (cls.startsWith(exo)) {
            val info = parse(bytes)
            info.classes.filter { it.startsWith(Exo2GuavaProbe.SHADED) }.forEach { refsShaded.add(it) }
            info.refs.filter { it.owner.startsWith(Exo2GuavaProbe.SHADED) }.forEach { refsShaded.add(it.owner) }
        }
        assertTrue(Exo2GuavaProbe.SHADED + "collect/ImmutableList" in refsShaded, "ExoPlayer2 没引用重定位后的 ImmutableList")
        assertTrue(Exo2GuavaProbe.SHADED + "base/Splitter" in refsShaded, "ExoPlayer2 没引用重定位后的 Splitter（魔盒缺的 splitToList 所在类）")
        val notInJar = refsShaded.map { it.trimStart('[').removePrefix("L").removeSuffix(";") }.filter { it !in all }
        assertTrue(notInJar.isEmpty(), "ExoPlayer2 引用的重定位类不在 jar 里：$notInJar")
        // failureaccess 一起重定位（重定位后的 AbstractFuture 继承它）
        assertTrue(Exo2GuavaProbe.SHADED + "util/concurrent/internal/InternalFutureFailureAccess" in all)
    }

    @Test
    fun relocatedNamesMatchBuildScriptAndResolveAtRuntime() {
        // 运行时：重定位后的类由 app 加载器自己加载（单测里就是 jar 本身），与原包名 Guava 是两个类
        val shaded = Class.forName(Exo2GuavaProbe.SHADED.replace('/', '.') + "collect.ImmutableList", false, javaClass.classLoader)
        val original = Class.forName("com.google.common.collect.ImmutableList", false, javaClass.classLoader)
        assertTrue(shaded !== original)
        assertEquals(jarOf(com.google.android.exoplayer2.SimpleExoPlayer::class.java), jarOf(shaded))
        // Media3 仍用原包名 Guava（不在重定位 jar 里）
        assertTrue(jarOf(original) != jarOf(shaded))
        assertTrue(Exo2GuavaProbe.present(Exo2GuavaProbe.relocated("com/google/common/base/Splitter.splitToList:(Ljava/lang/CharSequence;)Ljava/util/List;"), javaClass.classLoader))
        // 构建脚本里的前缀与探针一致
        val script = File("build.gradle.kts").takeIf { it.isFile } ?: File("shared/build.gradle.kts")
        if (script.isFile) {
            val text = script.readText()
            assertTrue(text.contains("const val TO = \"${Exo2GuavaProbe.SHADED}\""), "build.gradle.kts 的 Exo2Shade.TO 与 Exo2GuavaProbe.SHADED 不一致")
        }
    }

    @Test
    fun missingEntriesAreDescribedInFull() {
        val e = Exo2GuavaProbe.relocated("com/google/common/base/Splitter.splitToList:(Ljava/lang/CharSequence;)Ljava/util/List;")
        assertEquals("com.linas.zxys.shaded.guava.base.Splitter.splitToList(java.lang.CharSequence) → java.util.List", Exo2GuavaProbe.describe(e))
        assertEquals("com.google.common.base.Charsets.UTF_8 : java.nio.charset.Charset", Exo2GuavaProbe.describe("com/google/common/base/Charsets.UTF_8:Ljava/nio/charset/Charset;"))
        assertEquals("com.google.common.collect.ImmutableList\$Builder", Exo2GuavaProbe.describe("com/google/common/collect/ImmutableList\$Builder"))
        assertEquals("com.google.common.collect.ImmutableList.of(java.lang.Object, java.lang.Object) → com.google.common.collect.ImmutableList",
            Exo2GuavaProbe.describe("com/google/common/collect/ImmutableList.of:(Ljava/lang/Object;Ljava/lang/Object;)Lcom/google/common/collect/ImmutableList;"))
        // 0.4.35 的截断写法不再出现：整条签名都在
        assertTrue(Exo2GuavaProbe.describe(e).contains("Splitter.splitToList"))
    }

    @Test
    fun boxLibVlcLocalHlsGoesAvformatFirst() {
        assertEquals(listOf(":demux=avformat,any"), VlcBoxHls.options("file:///data/data/com.linas.tvplayer.next/cache/iqiyi_88d097dc.m3u8", on = true))
        assertEquals(listOf(":demux=avformat,any"), VlcBoxHls.options("FILE:///x/adfree_1.M3U8", on = true))
        // 非盒子（手机 / 其它电视）不加
        assertEquals(emptyList(), VlcBoxHls.options("file:///data/data/com.linas.tvplayer.next/cache/iqiyi_88d097dc.m3u8", on = false))
        // 网络 m3u8 / 本地 mp4 不加
        assertEquals(emptyList(), VlcBoxHls.options("https://cdn.example.com/index.m3u8", on = true))
        assertEquals(emptyList(), VlcBoxHls.options("file:///sdcard/a.mp4", on = true))
        assertEquals(emptyList(), VlcBoxHls.options("http://127.0.0.1:9978/proxy?do=lib&t=1&f=a.m3u8", on = true))
    }

    // ---------- 1. 我们自己的类 ----------
    @Test
    fun boxEngineClassesNeverReferenceGuavaHeavyDefaults() {
        val dir = jarOf(Exo2PlayerEngine::class.java)
        val ours = if (dir.isDirectory) File(dir, "com/linas/zxys/engine").listFiles()!!
            .filter { it.name.endsWith(".class") && (it.name.startsWith("Exo2") || it.name.startsWith("Box")) }
            .map { it.name.removeSuffix(".class") to it.readBytes() }
        else listOf("Exo2PlayerEngine", "BoxTrackSelector", "BoxFixedBandwidthMeter", "BoxDataSourceFactory", "BoxRoutingDataSource", "BoxNoMediaSourceFactory")
            .map { it to bytesOf("com/linas/zxys/engine/$it") }
        assertTrue(ours.any { it.first == "Exo2PlayerEngine" } && ours.any { it.first == "BoxTrackSelector" }, "没找到盒子内核的类：${ours.map { it.first }}")
        var builderCtors = 0
        for ((name, bytes) in ours) {
            if (name == "Exo2GuavaProbe") continue // 它只拿字符串反射核对
            val info = parse(bytes)
            val all = info.classes + info.refs.map { it.owner }
            for (f in forbidden) assertFalse(all.any { it == f || it.startsWith("$f$") }, "$name 引用了 $f")
            assertTrue(info.guava().isEmpty(), "$name 直接引用了 Guava：${info.guava()}")
            for (r in info.refs) if (r.owner == exo + "SimpleExoPlayer\$Builder" && r.name == "<init>") {
                builderCtors++
                assertEquals(
                    "(Landroid/content/Context;Lcom/google/android/exoplayer2/RenderersFactory;" +
                        "Lcom/google/android/exoplayer2/trackselection/TrackSelector;Lcom/google/android/exoplayer2/source/MediaSourceFactory;" +
                        "Lcom/google/android/exoplayer2/LoadControl;Lcom/google/android/exoplayer2/upstream/BandwidthMeter;" +
                        "Lcom/google/android/exoplayer2/analytics/AnalyticsCollector;)V",
                    r.desc, "$name 用了非全参 SimpleExoPlayer.Builder 构造"
                )
            }
        }
        assertTrue(builderCtors >= 1, "Exo2PlayerEngine 没用 7 参 SimpleExoPlayer.Builder")
    }

    // ---------- 2. ExoPlayer2 jar 的构造链 ----------
    @Test
    fun fullArgBuilderCtorAndBuildDoNotTouchDefaultBandwidthMeter() {
        val info = parse(bytesOf(exo + "SimpleExoPlayer\$Builder"))
        val full = info.methods.entries.single { it.key.startsWith("<init>(Landroid/content/Context;Lcom/google/android/exoplayer2/RenderersFactory;Lcom/google/android/exoplayer2/trackselection/TrackSelector;") }
        val fullRefs = codeRefs(info, full.value)
        assertTrue(fullRefs.isNotEmpty())
        for (f in forbidden) assertFalse(fullRefs.any { it.startsWith(f) }, "7 参构造碰了 $f：$fullRefs")
        val build = codeRefs(info, info.methods.getValue("build()Lcom/google/android/exoplayer2/SimpleExoPlayer;"))
        for (f in forbidden) assertFalse(build.any { it.startsWith(f) }, "build() 碰了 $f")
        // 根因留证：2 参构造 → 3 参构造，3 参构造里直接调 DefaultBandwidthMeter.getSingletonInstance
        val two = codeRefs(info, info.methods.getValue("<init>(Landroid/content/Context;Lcom/google/android/exoplayer2/RenderersFactory;)V"))
        assertTrue(two.any { it.contains("SimpleExoPlayer\$Builder.<init>:(Landroid/content/Context;Lcom/google/android/exoplayer2/RenderersFactory;Lcom/google/android/exoplayer2/extractor/ExtractorsFactory;)V") })
        val three = codeRefs(info, info.methods.getValue("<init>(Landroid/content/Context;Lcom/google/android/exoplayer2/RenderersFactory;Lcom/google/android/exoplayer2/extractor/ExtractorsFactory;)V"))
        assertTrue(three.any { it.startsWith(exo + "upstream/DefaultBandwidthMeter.getSingletonInstance") }, "3 参构造应调 DefaultBandwidthMeter.getSingletonInstance：$three")
        assertTrue(three.any { it.startsWith(exo + "trackselection/DefaultTrackSelector") })
        assertTrue(three.any { it.startsWith(exo + "source/DefaultMediaSourceFactory") })
    }

    @Test
    fun onlyBuildersAndUnusedHelpersReferenceTheForbiddenClasses() {
        val allowed = setOf(
            "SimpleExoPlayer\$Builder", "ExoPlayer\$Builder", "ExoPlayerFactory", "MetadataRetriever",
            "offline/DownloadHelper", "trackselection/TrackSelectionUtil", "drm/DefaultDrmSessionManagerProvider",
            "upstream/DefaultDataSourceFactory", "source/DefaultMediaSourceFactory"
        ).map { exo + it }.toSet()
        val bad = ArrayList<String>()
        for ((cls, bytes) in exoClasses()) {
            if (excluded(cls) || cls in allowed || forbidden.any { cls == it || cls.startsWith("$it$") }) continue
            val info = parse(bytes())
            val all = info.classes + info.refs.map { it.owner }
            forbidden.filter { f -> all.any { it == f || it.startsWith("$f$") } }.forEach { bad.add("$cls → $it") }
        }
        assertTrue(bad.isEmpty(), "盒子路径上的类引用了被绕开的类：$bad")
        // DefaultDrmSessionManagerProvider 只在带 DRM 的条目才建 DefaultHttpDataSource（我们的条目都没 DRM）
        val drm = parse(bytesOf(exo + "drm/DefaultDrmSessionManagerProvider"))
        val get = codeRefs(drm, drm.methods.getValue("get(Lcom/google/android/exoplayer2/MediaItem;)Lcom/google/android/exoplayer2/drm/DrmSessionManager;"))
        assertFalse(get.any { it.startsWith(exo + "upstream/DefaultHttpDataSource") }, "get() 不应直接建 DefaultHttpDataSource：$get")
    }

    // ---------- 3. Guava 清单 ----------
    @Test
    fun probeListCoversEveryGuavaReferenceOnTheBoxPath() {
        val core = Exo2GuavaProbe.CORE.toSet()
        val all = core + Exo2GuavaProbe.MERGE + Exo2GuavaProbe.RARE
        val missing = LinkedHashMap<String, String>()
        var scanned = 0
        for ((cls, bytes) in exoClasses()) {
            if (excluded(cls)) continue
            scanned++
            val r = cls.removePrefix(exo)
            val tierCore = !r.startsWith("source/MergingMediaSource") &&
                listOf("text/ttml/", "text/ssa/", "text/tx3g/", "metadata/", "extractor/jpeg/", "extractor/FlacMetadataReader").none { r.startsWith(it) }
            for (g in parse(bytes()).guava()) {
                if (g !in all) missing[g] = cls
                else if (tierCore && g !in core) missing[g] = "$cls（起播必经类，应进 CORE）"
            }
        }
        assertTrue(scanned > 500, "只扫到 $scanned 个 ExoPlayer2 类，jar 没找全")
        assertTrue(missing.isEmpty(), "Exo2GuavaProbe 清单漏了：$missing")
        // 关键几项必须在核对清单里（魔盒已知缺的那两项不在盒子路径上）
        assertTrue("com/google/common/collect/ImmutableList.of:()Lcom/google/common/collect/ImmutableList;" in core)
        assertFalse(all.any { it.contains("ImmutableListMultimap") || it.contains("buildOrThrow") })
        assertFalse(all.any { it.startsWith("com/google/common/collect/ImmutableList.of:(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;") })
    }

    @Test
    fun probeFindsEveryListedMemberInRealGuava() {
        val r = Exo2GuavaProbe.check(javaClass.classLoader)
        assertTrue(r.coreMissing.isEmpty(), "CORE 描述符写错或 Guava 真没有：${r.coreMissing}")
        assertTrue(r.mergeMissing.isEmpty(), "${r.mergeMissing}")
        assertTrue(r.rareMissing.isEmpty(), "${r.rareMissing}")
        // 反例：不存在的方法 / 类 / 返回类型不对 都判缺
        assertFalse(Exo2GuavaProbe.present("com/google/common/collect/ImmutableMap\$Builder.noSuch:()V", javaClass.classLoader))
        assertFalse(Exo2GuavaProbe.present("com/google/common/collect/NoSuchThing", javaClass.classLoader))
        assertFalse(Exo2GuavaProbe.present("com/google/common/collect/ImmutableList.of:()Ljava/util/List;", javaClass.classLoader))
        // 继承来的方法（List.get / AbstractCollection.isEmpty）照 JVM 解析规则算有
        assertTrue(Exo2GuavaProbe.present("com/google/common/collect/ImmutableList.get:(I)Ljava/lang/Object;", javaClass.classLoader))
        assertTrue(Exo2GuavaProbe.present("com/google/common/base/Charsets.UTF_8:Ljava/nio/charset/Charset;", javaClass.classLoader))
    }

    @Test
    fun descriptorParsing() {
        val (p, r) = Exo2GuavaProbe.parseMethodDesc("(I[JLjava/lang/Object;[[Ljava/lang/String;Z)Lcom/google/common/collect/ImmutableList;")
        assertEquals(listOf("int", "[J", "java.lang.Object", "[[Ljava.lang.String;", "boolean"), p)
        assertEquals("com.google.common.collect.ImmutableList", r)
        assertEquals("void", Exo2GuavaProbe.parseMethodDesc("()V").second)
    }

    // ---------- 选轨 / 数据源路由（纯计算） ----------
    @Test
    fun fixedVideoPickTakesBiggestHandledWithinScreen() {
        val f = listOf(listOf(Triple(1280, 720, 2_000_000), Triple(1920, 1080, 4_000_000), Triple(3840, 2160, 15_000_000)))
        assertEquals(listOf(0, 1), BoxTrackSelector.pickVideoIndex(f, listOf(listOf(true, true, true)), 1920, 1088)!!.toList())
        // 1080 档解码器说播不了 → 取 720
        assertEquals(listOf(0, 0), BoxTrackSelector.pickVideoIndex(f, listOf(listOf(true, false, true)), 1920, 1088)!!.toList())
        // 只有超屏幕的能播 → 取能播的最小一档
        assertEquals(listOf(0, 2), BoxTrackSelector.pickVideoIndex(f, listOf(listOf(false, false, true)), 1920, 1088)!!.toList())
        // 都播不了 → 不选
        assertEquals(null, BoxTrackSelector.pickVideoIndex(f, listOf(listOf(false, false, false)), 1920, 1088))
        // 尺寸未知（本地媒体列表单档）照选
        assertNotNull(BoxTrackSelector.pickVideoIndex(listOf(listOf(Triple(-1, -1, -1))), listOf(listOf(true)), 1920, 1088))
        assertEquals(7, com.google.android.exoplayer2.RendererCapabilities.FORMAT_SUPPORT_MASK)
        assertEquals(4, com.google.android.exoplayer2.RendererCapabilities.FORMAT_HANDLED)
        assertTrue(BoxTrackSelector.handled(4 or 16)); assertFalse(BoxTrackSelector.handled(3))
    }

    @Test
    fun dataSourceRouting() {
        assertEquals(BoxRoutingDataSource.Route.FILE, BoxRoutingDataSource.routeOf("file"))
        assertEquals(BoxRoutingDataSource.Route.FILE, BoxRoutingDataSource.routeOf(null))
        assertEquals(BoxRoutingDataSource.Route.HTTP, BoxRoutingDataSource.routeOf("HTTPS"))
        assertEquals(BoxRoutingDataSource.Route.HTTP, BoxRoutingDataSource.routeOf("http"))
        assertEquals(BoxRoutingDataSource.Route.CONTENT, BoxRoutingDataSource.routeOf("content"))
        assertEquals(BoxRoutingDataSource.Route.UNSUPPORTED, BoxRoutingDataSource.routeOf("rtmp"))
    }
}
