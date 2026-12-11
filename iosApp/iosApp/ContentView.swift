import SwiftUI
import UIKit
import Shared

/// 把 Kotlin 的 ComposeUIViewController 包成 SwiftUI 视图
struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        // 3期：把 MPV 播放器工厂交给共享层（Kotlin MpvPlayerEngine 通过它建 mpv）
        MainViewControllerKt.MainViewController(factory: MPVPlayerFactory())
    }
    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

struct ContentView: View {
    var body: some View {
        ComposeView()
            .background(Color(red: 0x0A / 255, green: 0x0B / 255, blue: 0x0F / 255))
            .ignoresSafeArea(.keyboard)
    }
}
