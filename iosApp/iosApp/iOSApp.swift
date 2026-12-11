import SwiftUI
import AVFoundation
import Shared

@main
struct iOSApp: App {
    init() {
        // 3期：播放声音不受静音键影响（影视播放器惯例）；进后台由共享层暂停/停流，不申请后台音频
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
        try? AVAudioSession.sharedInstance().setActive(true)
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .ignoresSafeArea(.all)
                .preferredColorScheme(.dark)
                // 4期：电视「扫码连接」二维码 zxys://connect?...
                .onOpenURL { url in MainViewControllerKt.handleOpenUrl(url: url.absoluteString) }
        }
    }
}
