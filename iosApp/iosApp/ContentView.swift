import SwiftUI
import UIKit
import Shared

/// 把 Kotlin 的 ComposeUIViewController 包成 SwiftUI 视图
struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        // 3期：把 MPV 播放器工厂交给共享层（Kotlin MpvPlayerEngine 通过它建 mpv）；
        // 音乐后台播放的锁屏实现一并注入（NowPlayingCenter 单例）
        MainViewControllerKt.MainViewController(factory: MPVPlayerFactory(), nowPlaying: NowPlayingCenter.shared)
    }
    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

struct ContentView: View {
    var body: some View {
        ComposeView()
            .background(Color(red: 0x0A / 255, green: 0x0B / 255, blue: 0x0F / 255))
            // 0.4.6：整屏铺满（以前只忽略键盘 → Compose 被关在安全区里，横屏播放刘海那侧空一条黑、画面不居中）。
            // 安全区改由 Compose 处理：非播放页按 WindowInsets.safeDrawing 留边，播放页画面全屏居中、控制层避开刘海。
            .ignoresSafeArea()
            // 0.4.7：CI 模拟器版面探针（仅 -zxysLayoutProbe 启动参数下）
            .onAppear { LayoutProbe.startIfRequested() }
    }
}
