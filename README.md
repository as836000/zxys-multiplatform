# ZXYS 统一版（Kotlin Compose Multiplatform）· 第一期骨架

- `shared/` 共享代码：commonMain（主题「夜幕琥珀」、导航、首页海报墙假数据、详情/播放占位、平台接口）+ androidMain / iosMain / desktopMain（expect/actual 占位）
- `androidApp/` 手机 + Android TV（LEANBACK_LAUNCHER），包名暂用 `com.linas.tvplayer.next`
- `desktopApp/` Windows / macOS（Compose Desktop）
- `iosApp/` XcodeGen `project.yml` + SwiftUI 宿主，bundle `com.linas.tvplayer.next`

版本：Kotlin 2.1.21 · Compose Multiplatform 1.7.3 · AGP 8.5.2 · Gradle 8.9 · compileSdk 34 · minSdk 23

## 本地编译
- 安卓：`./gradlew :androidApp:assembleDebug` → `androidApp/build/outputs/apk/debug/androidApp-debug.apk`
- 桌面运行：`./gradlew :desktopApp:run`；Windows 绿色版：`:desktopApp:createDistributable`；macOS：`:desktopApp:packageDmg`
- iOS（需 macOS + Xcode）：`cd iosApp && xcodegen generate && open iosApp.xcodeproj`

## CI（.github/workflows，全部仅手动触发 workflow_dispatch）
- `android-apk`：debug apk
- `desktop`：Windows zip（createDistributable，带 JRE）+ macOS Intel dmg；可选只跑一个平台
- `ios`：xcodegen + 无签名 ipa，打包成 zip
