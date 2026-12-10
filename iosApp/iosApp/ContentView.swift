import SwiftUI
import UIKit
import Shared

/// 把 Kotlin 的 ComposeUIViewController 包成 SwiftUI 视图
struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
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
