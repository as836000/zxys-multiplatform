import SwiftUI
import AVFoundation
import Shared

@main
struct iOSApp: App {
    init() {
        // 3期：播放声音不受静音键影响（影视播放器惯例）；默认影视会话，进后台由共享层停流。
        // 音乐起播时经 NowPlayingCenter.activateSession 切 .playback/.default 并重新 setActive（后台音频只豁免音乐）。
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
