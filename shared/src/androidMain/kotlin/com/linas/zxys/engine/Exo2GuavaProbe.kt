package com.linas.zxys.engine

/**
 * 0.4.35：盒子内核 ExoPlayer2 2.13.3 起播路径上躲不开的 Guava 调用，启动时逐个反射核对。
 *
 * 背景：天猫魔盒 YunOS 的 /system/framework/libyunosfw.jar 带一份旧/裁剪过的 Guava，放在启动类路径上，
 * 父加载器优先 → 盖住 APK 自带的 Guava。实测它连 ImmutableList.of 五参都没有（0.4.34 DefaultBandwidthMeter
 * Verifier rejected），所以「Guava 16 以前就有」不能当保险，只能逐个核对本机到底有没有。
 *
 * 清单来源：扫 exoplayer-core/common/extractor/hls 2.13.3 全部类的常量池里对 com/google/common 的引用，
 * 去掉盒子起播路径不执行的类（Exo2BoxPathTest.NOT_ON_BOX_PATH：DefaultBandwidthMeter、DefaultTrackSelector、
 * AdaptiveTrackSelection、TrackSelectionParameters、DefaultHttpDataSource、DataSchemeDataSource、cache、DRM 会话、
 * MetadataRetriever、异步解码适配器、MediaParser、广告、下载），按用到它的类分三档。单测会重扫 jar，清单漏一项就失败。
 * 格式：类 = "com/google/common/x/Y"；方法/字段 = "所属类.名字:JVM 描述符"。
 *
 * 0.4.36：魔盒（ROM Android 6.1.0-RS-20200706）0.4.35 实测仍缺 1 项（Splitter.splitToList，Guava 15 才有）→ 改根治：
 * 打包期把 ExoPlayer2 与一份 Guava 一起重定位到 [SHADED]（shared/build.gradle.kts exo2ShadeJar），ExoPlayer2 字节码里
 * 已经没有 com/google/common 引用，系统旧 Guava 碰不到它。清单仍按原包名写（便于对照 jar 扫描），[check] 核对的是
 * 重定位后的名字（[relocated]）——系统里不会有这个包，自检实际核对的是 APK 里这份是否完整（R8 有没有裁掉）。
 */
internal object Exo2GuavaProbe {
    /** 原包名前缀（清单写法）。 */
    const val ORIGINAL = "com/google/common/"
    /** 重定位后的包名前缀（与 shared/build.gradle.kts 的 Exo2Shade.TO 一致，单测核对）。 */
    const val SHADED = "com/linas/zxys/shaded/guava/"

    /** 清单项 → 重定位后的名字（类名与描述符里的类型一起换）。 */
    fun relocated(entry: String): String = entry.replace(ORIGINAL, SHADED)

    /**
     * 闪退日志用的完整可读写法（不截断）：
     * "com/linas/zxys/shaded/guava/base/Splitter.splitToList:(Ljava/lang/CharSequence;)Ljava/util/List;"
     * → "com.linas.zxys.shaded.guava.base.Splitter.splitToList(java.lang.CharSequence) → java.util.List"
     */
    fun describe(entry: String): String = try {
        val dot = entry.indexOf('.')
        if (dot < 0) entry.replace('/', '.') else {
            val owner = entry.substring(0, dot).replace('/', '.')
            val name = entry.substring(dot + 1).substringBefore(':')
            val desc = entry.substringAfter(':')
            if (desc.startsWith("(")) {
                val (params, ret) = parseMethodDesc(desc)
                "$owner.$name(${params.joinToString(", ")}) → $ret"
            } else "$owner.$name : ${typeName(desc, 0).first}"
        }
    } catch (_: Throwable) { entry }

    /** 起播必经（播放器内核、分析收集器、HLS、mp4/mkv/ts 解析、DRM 空提供者等）：缺一项就不启用盒子内核。 */
    val CORE: List<String> = listOf(
        "com/google/common/base/Charsets",
        "com/google/common/base/Charsets.UTF_8:Ljava/nio/charset/Charset;",
        "com/google/common/base/Function",
        "com/google/common/base/Function.apply:(Ljava/lang/Object;)Ljava/lang/Object;",
        "com/google/common/base/Objects",
        "com/google/common/base/Objects.equal:(Ljava/lang/Object;Ljava/lang/Object;)Z",
        "com/google/common/base/Objects.hashCode:([Ljava/lang/Object;)I",
        "com/google/common/base/Splitter",
        "com/google/common/base/Splitter.on:(C)Lcom/google/common/base/Splitter;",
        "com/google/common/base/Splitter.splitToList:(Ljava/lang/CharSequence;)Ljava/util/List;",
        "com/google/common/base/Supplier",
        "com/google/common/base/Supplier.get:()Ljava/lang/Object;",
        "com/google/common/collect/ImmutableList",
        "com/google/common/collect/ImmutableList\$Builder",
        "com/google/common/collect/ImmutableList\$Builder.<init>:()V",
        "com/google/common/collect/ImmutableList\$Builder.add:(Ljava/lang/Object;)Lcom/google/common/collect/ImmutableList\$Builder;",
        "com/google/common/collect/ImmutableList\$Builder.build:()Lcom/google/common/collect/ImmutableList;",
        "com/google/common/collect/ImmutableList.builder:()Lcom/google/common/collect/ImmutableList\$Builder;",
        "com/google/common/collect/ImmutableList.contains:(Ljava/lang/Object;)Z",
        "com/google/common/collect/ImmutableList.copyOf:(Ljava/util/Collection;)Lcom/google/common/collect/ImmutableList;",
        "com/google/common/collect/ImmutableList.get:(I)Ljava/lang/Object;",
        "com/google/common/collect/ImmutableList.isEmpty:()Z",
        "com/google/common/collect/ImmutableList.of:()Lcom/google/common/collect/ImmutableList;",
        "com/google/common/collect/ImmutableList.of:(Ljava/lang/Object;)Lcom/google/common/collect/ImmutableList;",
        "com/google/common/collect/ImmutableList.of:(Ljava/lang/Object;Ljava/lang/Object;)Lcom/google/common/collect/ImmutableList;",
        "com/google/common/collect/ImmutableList.size:()I",
        "com/google/common/collect/ImmutableMap",
        "com/google/common/collect/ImmutableMap\$Builder",
        "com/google/common/collect/ImmutableMap\$Builder.build:()Lcom/google/common/collect/ImmutableMap;",
        "com/google/common/collect/ImmutableMap\$Builder.put:(Ljava/lang/Object;Ljava/lang/Object;)Lcom/google/common/collect/ImmutableMap\$Builder;",
        "com/google/common/collect/ImmutableMap.builder:()Lcom/google/common/collect/ImmutableMap\$Builder;",
        "com/google/common/collect/ImmutableMap.copyOf:(Ljava/util/Map;)Lcom/google/common/collect/ImmutableMap;",
        "com/google/common/collect/ImmutableMap.get:(Ljava/lang/Object;)Ljava/lang/Object;",
        "com/google/common/collect/ImmutableMap.of:()Lcom/google/common/collect/ImmutableMap;",
        "com/google/common/collect/Iterables",
        "com/google/common/collect/Iterables.getLast:(Ljava/lang/Iterable;)Ljava/lang/Object;",
        "com/google/common/primitives/Ints",
        "com/google/common/primitives/Ints.indexOf:([II)I",
        "com/google/common/primitives/Ints.toArray:(Ljava/util/Collection;)[I",
        "com/google/common/primitives/Longs",
        "com/google/common/primitives/Longs.max:([J)J",
    )
    /** 只有外挂字幕要用（MergingMediaSource）：缺了只跳过外挂字幕。 */
    val MERGE: List<String> = listOf(
        "com/google/common/collect/Multimap",
        "com/google/common/collect/Multimap.entries:()Ljava/util/Collection;",
        "com/google/common/collect/Multimap.get:(Ljava/lang/Object;)Ljava/util/Collection;",
        "com/google/common/collect/Multimap.put:(Ljava/lang/Object;Ljava/lang/Object;)Z",
        "com/google/common/collect/Multimap.remove:(Ljava/lang/Object;Ljava/lang/Object;)Z",
        "com/google/common/collect/MultimapBuilder",
        "com/google/common/collect/MultimapBuilder\$ListMultimapBuilder",
        "com/google/common/collect/MultimapBuilder\$ListMultimapBuilder.build:()Lcom/google/common/collect/ListMultimap;",
        "com/google/common/collect/MultimapBuilder\$MultimapBuilderWithKeys",
        "com/google/common/collect/MultimapBuilder\$MultimapBuilderWithKeys.arrayListValues:()Lcom/google/common/collect/MultimapBuilder\$ListMultimapBuilder;",
        "com/google/common/collect/MultimapBuilder.hashKeys:()Lcom/google/common/collect/MultimapBuilder\$MultimapBuilderWithKeys;",
    )
    /** 少见格式（ttml/ssa/tx3g 字幕、元数据、jpeg 动图、flac 元数据）：缺了只记一笔，不影响启用。 */
    val RARE: List<String> = listOf(
        "com/google/common/base/Charsets.ISO_8859_1:Ljava/nio/charset/Charset;",
        "com/google/common/base/Charsets.US_ASCII:Ljava/nio/charset/Charset;",
        "com/google/common/base/Charsets.UTF_16:Ljava/nio/charset/Charset;",
        "com/google/common/collect/ComparisonChain",
        "com/google/common/collect/ComparisonChain.compare:(II)Lcom/google/common/collect/ComparisonChain;",
        "com/google/common/collect/ComparisonChain.compare:(JJ)Lcom/google/common/collect/ComparisonChain;",
        "com/google/common/collect/ComparisonChain.result:()I",
        "com/google/common/collect/ComparisonChain.start:()Lcom/google/common/collect/ComparisonChain;",
        "com/google/common/collect/ImmutableSet",
        "com/google/common/collect/ImmutableSet.copyOf:([Ljava/lang/Object;)Lcom/google/common/collect/ImmutableSet;",
        "com/google/common/collect/ImmutableSet.of:(Ljava/lang/Object;Ljava/lang/Object;)Lcom/google/common/collect/ImmutableSet;",
        "com/google/common/collect/ImmutableSet.of:(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Lcom/google/common/collect/ImmutableSet;",
        "com/google/common/collect/Iterables.getFirst:(Ljava/lang/Iterable;Ljava/lang/Object;)Ljava/lang/Object;",
        "com/google/common/collect/Sets",
        "com/google/common/collect/Sets\$SetView",
        "com/google/common/collect/Sets.intersection:(Ljava/util/Set;Ljava/util/Set;)Lcom/google/common/collect/Sets\$SetView;",
        "com/google/common/primitives/Floats",
        "com/google/common/primitives/Floats.hashCode:(F)I",
        "com/google/common/primitives/Ints.checkedCast:(J)I",
        "com/google/common/primitives/Longs.hashCode:(J)I",
    )

    class Result(val coreMissing: List<String>, val mergeMissing: List<String>, val rareMissing: List<String>)

    /** 外挂字幕能不能挂（启动自检结果；没自检过默认能）。 */
    @Volatile var mergeOk: Boolean = true

    /** 核对重定位后的清单（0.4.36 起 ExoPlayer2 只引用重定位后的名字）。缺项按重定位后的名字返回。 */
    fun check(loader: ClassLoader?): Result =
        Result(
            missing(CORE.map(::relocated), loader),
            missing(MERGE.map(::relocated), loader),
            missing(RARE.map(::relocated), loader)
        )

    fun missing(entries: List<String>, loader: ClassLoader?): List<String> = entries.filter { !present(it, loader) }

    /** 一项在不在（按 JVM 解析规则：类、超类链、接口里找同名同描述符的方法/字段）。不初始化类。 */
    fun present(entry: String, loader: ClassLoader?): Boolean = try {
        val dot = entry.indexOf('.')
        if (dot < 0) {
            Class.forName(entry.replace('/', '.'), false, loader); true
        } else {
            val owner = Class.forName(entry.substring(0, dot).replace('/', '.'), false, loader)
            val nameDesc = entry.substring(dot + 1)
            val name = nameDesc.substringBefore(':')
            val desc = nameDesc.substringAfter(':')
            if (desc.startsWith("(")) hasMethod(owner, name, desc) else hasField(owner, name, typeName(desc, 0).first)
        }
    } catch (_: Throwable) { false }

    private fun hierarchy(c: Class<*>): List<Class<*>> {
        val out = ArrayList<Class<*>>()
        val todo = ArrayDeque<Class<*>>()
        todo.add(c)
        while (todo.isNotEmpty()) {
            val k = todo.removeFirst()
            if (k in out) continue
            out.add(k)
            k.superclass?.let { todo.add(it) }
            k.interfaces.forEach { todo.add(it) }
        }
        return out
    }

    private fun hasMethod(owner: Class<*>, name: String, desc: String): Boolean {
        val (params, ret) = parseMethodDesc(desc)
        for (k in hierarchy(owner)) {
            if (name == "<init>") {
                if (k !== owner) return false
                if (k.declaredConstructors.any { ctor -> ctor.parameterTypes.map { it.name } == params }) return true
                return false
            }
            // JVM 解析规则：超接口里的 static / private 方法不参与（如 Java 9 的 List.of()）
            val viaInterface = k !== owner && k.isInterface
            if (k.declaredMethods.any { m ->
                    m.name == name && m.returnType.name == ret && m.parameterTypes.map { it.name } == params &&
                        !(viaInterface && (java.lang.reflect.Modifier.isStatic(m.modifiers) || java.lang.reflect.Modifier.isPrivate(m.modifiers)))
                }) return true
        }
        return false
    }

    private fun hasField(owner: Class<*>, name: String, type: String): Boolean =
        hierarchy(owner).any { k -> k.declaredFields.any { it.name == name && it.type.name == type } }

    /** "(ILjava/lang/Object;[J)V" → (["int","java.lang.Object","[J"], "void")，名字同 Class.getName()。 */
    internal fun parseMethodDesc(desc: String): Pair<List<String>, String> {
        val params = ArrayList<String>()
        var i = 1
        while (desc[i] != ')') {
            val (t, next) = typeName(desc, i)
            params.add(t); i = next
        }
        return params to typeName(desc, i + 1).first
    }

    internal fun typeName(desc: String, start: Int): Pair<String, Int> {
        var i = start
        var dims = 0
        while (desc[i] == '[') { dims++; i++ }
        val c = desc[i]
        if (c == 'L') {
            val end = desc.indexOf(';', i)
            val cls = desc.substring(i + 1, end).replace('/', '.')
            val name = if (dims == 0) cls else "[".repeat(dims) + "L" + cls + ";"
            return name to end + 1
        }
        val prim = when (c) {
            'I' -> "int"; 'J' -> "long"; 'Z' -> "boolean"; 'B' -> "byte"; 'C' -> "char"
            'S' -> "short"; 'F' -> "float"; 'D' -> "double"; 'V' -> "void"
            else -> throw IllegalArgumentException(desc)
        }
        val name = if (dims == 0) prim else "[".repeat(dims) + c
        return name to i + 1
    }
}
