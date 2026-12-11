# 0.4.3：R8 只做「保守裁剪」——不混淆、不优化，只删 Compose（主要是 material-icons-extended）里没用到的类。
# 理由：jar 爬虫（DexClassLoader 加载 csp_*）通过反射 / 直接链接调用宿主里的任意类（com.github.catvod 接口、okhttp3、
# gson、bouncycastle、jsoup、smbj、sardine …），Chaquopy 的 py 源经 JNI/反射访问 Java，libVLC 走 JNI 回调，
# kotlinx.serialization 生成的 serializer 靠反射查找——这些一律原样保留（类和全部成员）。
# 唯一允许被裁的是 androidx.compose.**：jar / py / JNI 都不会碰它，且它是包体大头（material 图标 1.1 万个类）。
-dontobfuscate
-dontoptimize
-keepattributes *

# 除 androidx.compose.** 以外的所有类：类、字段、方法全部保留
-keep class !androidx.compose.**, ** { *; }
-keep interface !androidx.compose.**, ** { *; }
-keep enum !androidx.compose.**, ** { *; }

# 原来就点名的（与旧版 fix16 proguard-rules.pro 一致，上面已覆盖，写明以防以后收紧规则时漏掉）
-keep class com.github.catvod.** { *; }
-keep class com.chaquo.python.** { *; }
-keep class org.videolan.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class com.google.gson.** { *; }
-keep class kotlinx.serialization.** { *; }
-keepclassmembers class ** { *** Companion; kotlinx.serialization.KSerializer serializer(...); }
-keepclasseswithmembernames class * { native <methods>; }

# 宿主不带的可选依赖（jar 自己会带或用不到）：只告警不报错
-dontwarn **
