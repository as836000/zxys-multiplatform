import Foundation
import UIKit
import Libmpv
import Shared

/// ZXYS 3期：Kotlin 共享层的 iOS 播放内核（NativeVideoPlayer）= MPVKit。
/// Kotlin 的 MpvPlayerEngine 负责去广告、看门狗、兜底链；这里只管 mpv：建核、配选项、载入、读属性、画面。
/// 选项照旧 iOS 项目 MPVFileView / MPVLiveView（实机验证过：vo=libmpv + OpenGL ES、hwdec=no、大缓存、放行本地 m3u8）。
final class MPVPlayerFactory: NSObject, NativeVideoPlayerFactory {
    func create(live: Bool) -> NativeVideoPlayer? {
        MPVNativePlayer(live: live)
    }
}

/// CADisplayLink 会强引用 target；中间隔一层弱引用，播放器才能正常释放。
private final class DisplayLinkProxy: NSObject {
    weak var owner: MPVNativePlayer?
    init(_ owner: MPVNativePlayer) { self.owner = owner }
    @objc func tick() { owner?.tick() }
}

final class MPVNativePlayer: NSObject, NativeVideoPlayer {
    static let browserUA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

    private let live: Bool
    /// 交给 Compose（UIKitView）的容器；GL 视图建好后铺满在里面。
    private let container: UIView
    private var core: MPVCoreLite?
    private var glView: MPVGLViewLite?
    private var displayLink: CADisplayLink?
    private var listener: NativeVideoListener?
    private var observers: [NSObjectProtocol] = []
    private var destroyed = false
    /// 纯音频（音乐，Kotlin 按 PlayRequest.audioOnly 下发）：进后台只停 GL/displayLink，不 pause 音频。
    private var audioOnly = false
    private var gotPicture = false
    private var lastError = ""
    private var initError = ""

    init(live: Bool) {
        self.live = live
        self.container = UIView(frame: .zero)
        super.init()
        container.backgroundColor = .black
        container.isUserInteractionEnabled = false
        container.clipsToBounds = true
    }

    // MARK: - 建核（第一次要画面 / 载入时才建；设置页只读名字不会建）

    @discardableResult
    private func ensureCore() -> Bool {
        if destroyed { return false }
        if core != nil { return true }
        if !initError.isEmpty { return false }
        // 后台切歌/换内核时在后台建核（纯音频）：vo=null 且不建 GL 视图——后台碰 OpenGL ES 会被系统杀进程，
        // 音乐也不需要画面。回前台后本实例仍只播音乐（音乐页界面盖住画面层），不需要补建 GL。
        let noVideo = audioOnly && UIApplication.shared.applicationState == .background
        let c = MPVCoreLite()
        do {
            try c.create()
            c.setOption("vo", noVideo ? "null" : "libmpv")
            if !noVideo { c.setOption("opengl-es", "yes") }
            // 旧项目实机：hwdec=auto 在部分片源绿屏/黑屏，软解最稳
            c.setOption("hwdec", "no")
            // 0.4.1：照旧 iOS MPVLiveView/MPVFileView——demuxer=lavf 是关键：mpv 原生 HLS 解析会卡在咪咕这类列表上一直打不开，
            // 走 ffmpeg 的解析（和 SenPlayer 同一套路）。
            c.setOption("demuxer", "lavf")
            c.setOption("idle", "yes")
            c.setOption("keep-open", "no")
            c.setOption("cache", "yes")
            // 点播 300 秒缓存（网一抖就不卡）；直播 60 秒，怕离直播点太远
            c.setOption("cache-secs", live ? "10" : "300")
            c.setOption("demuxer-max-bytes", "524288000")
            c.setOption("demuxer-readahead-secs", live ? "5" : "60")
            if live { c.setOption("cache-pause-initial", "no"); c.setOption("cache-pause-wait", "1") }
            // 去广告后播的是本地 m3u8（分片还在网上）：放行 http 等协议
            c.setOption("demuxer-lavf-o", "protocol_whitelist=[file,http,https,tcp,tls,crypto,data,httpproxy]")
            c.setOption("network-timeout", "30")
            c.setOption("user-agent", Self.browserUA)
            c.setOption("keepaspect", "yes")
            c.setOption("sub-font-size", "45")
            c.setOption("sub-color", "#fbc420")
            c.setOption("sub-border-color", "#000000")
            c.setOption("sub-border-size", "2.5")
            try c.initialize()
        } catch {
            initError = "MPV 初始化失败：\(error)"
            c.destroy()
            return false
        }
        if noVideo {
            c.onEvent = { [weak self] event in
                self?.handle(event)
            }
            core = c
            installLifecycleObservers()
            return true
        }
        guard let gl = MPVGLViewLite(core: c) else {
            initError = "设备不支持 OpenGL ES 3"
            c.destroy()
            return false
        }
        gl.frame = container.bounds
        gl.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        gl.isUserInteractionEnabled = false
        container.addSubview(gl)
        do {
            try gl.attachRenderContext()
        } catch {
            initError = "MPV 渲染初始化失败：\(error)"
            gl.removeFromSuperview()
            gl.teardown()
            c.destroy()
            return false
        }
        c.onEvent = { [weak self] event in
            self?.handle(event)
        }
        core = c
        glView = gl
        let link = CADisplayLink(target: DisplayLinkProxy(self), selector: #selector(DisplayLinkProxy.tick))
        link.add(to: .main, forMode: .common)
        displayLink = link
        installLifecycleObservers()
        if UIApplication.shared.applicationState == .background {
            displayLink?.isPaused = true
            glView?.setRenderingAllowed(false)
        }
        return true
    }

    private func installLifecycleObservers() {
        // 进后台：停绘制（后台碰 GL 会被系统杀）。影视共享层同时存断点并停流，这里再 pause 一道；
        // 音乐（audioOnly）只停 GL/displayLink，音频继续播。
        let nc = NotificationCenter.default
        observers.append(nc.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            guard let self else { return }
            self.displayLink?.isPaused = true
            self.glView?.setRenderingAllowed(false)
            if !self.audioOnly {
                _ = self.core?.setProperty("pause", "yes")
            }
        })
        observers.append(nc.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main) { [weak self] _ in
            guard let self else { return }
            self.glView?.setRenderingAllowed(true)
            self.displayLink?.isPaused = false
        })
    }

    fileprivate func tick() {
        glView?.requestRedraw()
    }

    private func emit(_ kind: String, _ detail: String = "") {
        listener?.onEvent(kind: kind, detail: detail)
    }

    private func handle(_ event: MPVLiteEvent) {
        if destroyed { return }
        switch event {
        case .fileLoaded:
            emit("loaded")
            // 纯音频没有画面事件可等：文件读到就算起播（vo=null 后台建核时更只有这一路信号），
            // 否则共享层一直当没首帧，播完判定/锁屏状态都对不上
            if audioOnly && !gotPicture {
                gotPicture = true
                emit("playing")
            }
        case .videoReconfig, .playbackRestart:
            if !gotPicture {
                gotPicture = true
                emit("playing")
            } else {
                emit("restart")
            }
        case .endFileError:
            emit("error", lastError.isEmpty ? "MPV 打不开这个地址" : "MPV：\(lastError)")
        case .endFileOther(let reason):
            // mpv：EOF=0 才算播完；STOP=1（换片/停止）、QUIT=2、REDIRECT=4 不报
            if reason == 0 { emit("ended") }
        case .shutdown:
            break
        case .logMessage(let text, let isError):
            if isError {
                let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
                if !t.isEmpty { lastError = String(t.prefix(160)) }
            }
        }
    }

    // MARK: - NativeVideoPlayer

    func view() -> UIView {
        ensureCore()
        return container
    }

    func attach(listener: NativeVideoListener?) {
        self.listener = listener
    }

    func load(url: String, userAgent: String, referrer: String, headerFields: String, startSec: Double, speed: Double) {
        guard ensureCore(), let c = core else {
            emit("error", initError.isEmpty ? "MPV 不可用" : initError)
            return
        }
        gotPicture = false
        lastError = ""
        c.setProperty("user-agent", userAgent.isEmpty ? Self.browserUA : userAgent)
        c.setProperty("referrer", referrer)
        // 请求头：先清空再逐条 append（append 不按逗号拆，值里有逗号也安全）
        c.setProperty("http-header-fields", "")
        for line in headerFields.split(separator: "\n") {
            let field = String(line).trimmingCharacters(in: .whitespaces)
            if !field.isEmpty { c.command(["change-list", "http-header-fields", "append", field]) }
        }
        c.setProperty("start", startSec > 0 ? String(format: "%.3f", startSec) : "none")
        c.setProperty("speed", String(format: "%.2f", speed > 0 ? speed : 1.0))
        // 纯音频不选视频轨（封面图轨也不解码，后台 GL 已停、帧没处去）；影视恢复自动选轨
        c.setProperty("vid", audioOnly ? "no" : "auto")
        c.setProperty("pause", "no")
        // loadfile 必须异步（旧项目实证：同步版在慢源 + 大缓存时卡死主线程）
        c.commandAsync(["loadfile", url, "replace"])
    }

    func pauseVideo(paused: Bool) {
        core?.setProperty("pause", paused ? "yes" : "no")
    }

    func setAudioOnly(audioOnly: Bool) {
        self.audioOnly = audioOnly
    }

    func seekTo(sec: Double) {
        core?.seekTo(sec)
    }

    func seekBy(sec: Double) {
        core?.seekBy(sec)
    }

    func changeSpeed(speed: Double) {
        core?.setProperty("speed", String(format: "%.2f", speed > 0 ? speed : 1.0))
    }

    func putProperty(name: String, value: String) {
        core?.setProperty(name, value)
    }

    func readDouble(name: String) -> Double {
        core?.getDoubleProperty(name) ?? Double.nan
    }

    func readFlag(name: String) -> Bool {
        core?.getFlagProperty(name) ?? false
    }

    func stopVideo() {
        gotPicture = false
        core?.command(["stop"])
    }

    func destroyPlayer() {
        if destroyed { return }
        destroyed = true
        listener = nil
        displayLink?.invalidate()
        displayLink = nil
        observers.forEach { NotificationCenter.default.removeObserver($0) }
        observers.removeAll()
        if let gl = glView {
            gl.teardown()
            gl.removeFromSuperview()
        }
        glView = nil
        core?.onEvent = nil
        core?.destroy()
        core = nil
    }

    deinit {
        displayLink?.invalidate()
    }
}
