import Foundation
import Libmpv

// ZXYS 3期：照搬旧 iOS 项目（ios-tv-player App/MPV/MPVCoreLite.swift），只加了：
// 运行时属性 setProperty / getFlagProperty、MPV_EVENT_PLAYBACK_RESTART、日志级别降到 warn。

/// libmpv 错误，包一层 mpv 自己的错误文案。
struct MPVError: Error, CustomStringConvertible {
    let code: Int32
    var message: String { String(cString: mpv_error_string(code)) }
    var description: String { "mpv 错误 \(code): \(message)" }
}

/// 精简版 mpv 事件：直播页只关心加载成功、播完/播错、日志行。
/// logMessage 的 Bool 表示是不是错误/致命级别（用来在失败时展示）。
enum MPVLiteEvent {
    case fileLoaded
    /// 首帧已配置（video reconfig）：画面真的出来了。fileLoaded 只说
    /// 播放列表读完了，加密 HLS 卡在取 key 时它照样先到——出没出画面
    /// 得盯这个，不能只看 phase。
    case videoReconfig
    /// 起播 / 拖动后重新开始出帧。
    case playbackRestart
    case endFileError(reason: Int32)
    case endFileOther(reason: Int32)
    case shutdown
    case logMessage(String, Bool)
}

/// 最小 libmpv 封装：创建、配选项、初始化、发命令、后台事件循环、销毁。
/// 写法照 mpv-ios 的 MPVCore（create → setOption → initialize → command → destroy）。
final class MPVCoreLite {
    var handle: OpaquePointer?
    var onEvent: ((MPVLiteEvent) -> Void)?
    /// 事件循环的退出信号：销毁前必须等循环退出，否则循环正拿着
    /// handle 读事件时销毁就是 use-after-free，切台闪退就是这么来的。
    private let loopGroup = DispatchGroup()

    func create() throws {
        setlocale(LC_NUMERIC, "C") // mpv 要求，和 mpv-ios 一样
        guard handle == nil else { return }
        guard let h = mpv_create() else {
            throw MPVError(code: -1)
        }
        handle = h
        // 只要警告以上（错误文案给播放页报错用）；all=v 太吵，手机上白耗 CPU
        mpv_request_log_messages(h, "warn")
    }

    func setOption(_ name: String, _ value: String) {
        guard let h = handle else { return }
        mpv_set_option_string(h, name, value)
    }

    func initialize() throws {
        guard let h = handle else { throw MPVError(code: -2) }
        let result = mpv_initialize(h)
        guard result >= 0 else { throw MPVError(code: result) }
        startEventLoop()
    }

    @discardableResult
    func command(_ args: [String]) -> Int32 {
        guard let h = handle else { return MPV_ERROR_UNINITIALIZED.rawValue }
        var cArgs: [UnsafeMutablePointer<CChar>?] = args.map { strdup($0) }
        cArgs.append(nil)
        defer { cArgs.forEach { if let p = $0 { free(p) } } }
        return cArgs.withUnsafeMutableBufferPointer { buf in
            buf.baseAddress!.withMemoryRebound(to: UnsafePointer<CChar>?.self, capacity: buf.count) { rebound in
                mpv_command(h, rebound)
            }
        }
    }

    /// 异步发命令：只把命令排进 MPV 核心线程就返回，不等它执行完。
    /// loadfile 必须走这条——同步版会在慢源 + 大缓存时等 demuxer 灌满
    /// 缓存才回包，主线程直接卡死（返回键都点不了，只能杀进程）。
    /// 异步版的成败由 fileLoaded / endFile 事件说了算，回包事件
    /// （MPV_EVENT_COMMAND_REPLY）事件循环里默认丢弃，不用处理。
    /// 调用本身仍在主线程发，和销毁串行，不会往已销毁的 core 里发命令。
    @discardableResult
    func commandAsync(_ args: [String]) -> Int32 {
        guard let h = handle else { return MPV_ERROR_UNINITIALIZED.rawValue }
        var cArgs: [UnsafeMutablePointer<CChar>?] = args.map { strdup($0) }
        cArgs.append(nil)
        defer { cArgs.forEach { if let p = $0 { free(p) } } }
        return cArgs.withUnsafeMutableBufferPointer { buf in
            buf.baseAddress!.withMemoryRebound(to: UnsafePointer<CChar>?.self, capacity: buf.count) { rebound in
                mpv_command_async(h, 0, rebound)
            }
        }
    }

    /// 读一个 double 属性（time-pos、duration 这类）：拿不到回 nil。
    /// 进度条轮询用它，主线程调。
    func getDoubleProperty(_ name: String) -> Double? {
        guard let h = handle else { return nil }
        var value: Double = 0
        let result = name.withCString { cName in
            mpv_get_property(h, cName, MPV_FORMAT_DOUBLE, &value)
        }
        guard result >= 0 else { return nil }
        return value
    }

    /// 运行时改属性（mpv_set_property_string）：speed、pause、panscan、user-agent、start…
    @discardableResult
    func setProperty(_ name: String, _ value: String) -> Int32 {
        guard let h = handle else { return MPV_ERROR_UNINITIALIZED.rawValue }
        return mpv_set_property_string(h, name, value)
    }

    /// 读 flag 属性（paused-for-cache、seeking、core-idle）：拿不到回 false。
    func getFlagProperty(_ name: String) -> Bool {
        guard let h = handle else { return false }
        var value: Int32 = 0
        let result = name.withCString { cName in
            mpv_get_property(h, cName, MPV_FORMAT_FLAG, &value)
        }
        return result >= 0 && value != 0
    }

    /// 跳到指定秒数（绝对位置）；前后跳用 seekBy。
    /// 2027-01-01：拖进度按关键帧跳（absolute+keyframes）。原来精确定位 + 软解（hwdec=no）要从关键帧
    /// 一帧帧解到落点，拖一下转好几秒；按关键帧快很多，落点可能早几秒（用户同意）。
    /// 走 commandAsync：同步 seek 在主线程等核心线程，慢源时会卡界面。
    func seekTo(_ seconds: Double) {
        _ = commandAsync(["seek", String(seconds), "absolute+keyframes"])
    }

    /// 相对跳转：正数往后、负数往前（秒）。mpv 默认相对跳本来就按关键帧；同样改异步。
    func seekBy(_ seconds: Double) {
        _ = commandAsync(["seek", String(seconds)])
    }

    func destroy() {
        guard let h = handle else { return }
        handle = nil
        stopLock.lock(); stopping = true; stopLock.unlock()
        mpv_wakeup(h)
        // 等事件循环退出再销毁：循环可能正拿着 handle 读事件，
        // 直接销毁会 use-after-free。等在后台线程，不卡主线程。
        // 2027-01-01：原来放 Task.detached 里 group.wait()——阻塞 Swift 协作线程池（iPhone 上只有核数那么几条），
        // 慢源断流时 terminate_destroy 要等很久；事件循环也一直占一条。换集/换内核几次池子就满了，
        // 事件送不回主线程 → 一直转圈只能杀进程。改 GCD 全局队列（不占协作池，会自己加线程）。
        let group = loopGroup
        DispatchQueue.global(qos: .utility).async {
            group.wait()
            mpv_terminate_destroy(h)
        }
    }

    private let stopLock = NSLock()
    private var stopping = false
    private var isStopping: Bool { stopLock.lock(); defer { stopLock.unlock() }; return stopping }

    private func startEventLoop() {
        guard let h = handle else { return }
        loopGroup.enter()
        // 这里必须强引用 self：循环退出时才 leave，弱引用可能让
        // core 提前释放、leave 永远等不到、销毁也就永远不执行。
        // 2027-01-01：专用线程跑 mpv_wait_event(-1)，不再占 Swift 协作线程池（见 destroy）。
        let t = Thread { [self] in self.runEventLoop(h) }
        t.name = "zxys.mpv.events"
        t.qualityOfService = .userInitiated
        t.start()
    }

    private func runEventLoop(_ h: OpaquePointer) {
        defer { loopGroup.leave() }
        while !isStopping {
            guard let eventPtr = mpv_wait_event(h, -1.0) else { continue }
            let event = eventPtr.pointee
            if isStopping { break }
            if event.event_id == MPV_EVENT_NONE { continue }
            var lite: MPVLiteEvent?
            switch event.event_id {
            case MPV_EVENT_FILE_LOADED:
                lite = .fileLoaded
            case MPV_EVENT_VIDEO_RECONFIG:
                lite = .videoReconfig
            case MPV_EVENT_PLAYBACK_RESTART:
                lite = .playbackRestart
            case MPV_EVENT_END_FILE:
                if let dataPtr = event.data {
                    let endFile = dataPtr.assumingMemoryBound(to: mpv_event_end_file.self).pointee
                    let reason = Int32(endFile.reason.rawValue)
                    // mpv 枚举：EOF=0, STOP=1, QUIT=2, ERROR=3, REDIRECT=4
                    lite = (reason == 3) ? .endFileError(reason: reason) : .endFileOther(reason: reason)
                }
            case MPV_EVENT_SHUTDOWN:
                lite = .shutdown
            case MPV_EVENT_LOG_MESSAGE:
                if let dataPtr = event.data {
                    let msg = dataPtr.assumingMemoryBound(to: mpv_event_log_message.self).pointee
                    let isError = msg.log_level.rawValue <= MPV_LOG_LEVEL_ERROR.rawValue
                    lite = .logMessage(String(cString: msg.text), isError)
                }
            default:
                break
            }
            if let lite {
                // 事件数据已拷成 Swift 值（字符串等），异步丢主线程即可，顺序不变
                DispatchQueue.main.async { [weak self] in
                    self?.onEvent?(lite)
                }
            }
            if event.event_id == MPV_EVENT_SHUTDOWN { break }
        }
    }
}
