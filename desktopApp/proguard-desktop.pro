# 0.4.3：桌面发布包 ProGuard 保守裁剪——只允许裁 androidx.compose.**（material 图标等没用到的类），
# 其他一律原样保留：vlcj / JNA（大量反射 + 原生回调）、ktor（ServiceLoader）、kotlinx.serialization、协程 Swing 调度器等。
-dontobfuscate
-dontoptimize
-keepattributes *
-keep class !androidx.compose.**, ** { *; }
-keep interface !androidx.compose.**, ** { *; }
-keep enum !androidx.compose.**, ** { *; }
-keepclasseswithmembernames class * { native <methods>; }
-dontwarn **
-dontnote **
-ignorewarnings
