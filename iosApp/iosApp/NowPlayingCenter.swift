import AVFoundation
import Foundation
import MediaPlayer
import Shared
import UIKit

/// 音乐锁屏信息 + 远程命令 + 音频会话切换（照旧版 App/AudioPlayer.swift 的做法）。
/// Kotlin 共享层经 MainViewController 注入本单例：PlayerController 推 NowPlayingInfo，
/// 锁屏/耳机命令经 IosNowPlayingListener 回到 PlayerController。影视/直播不写锁屏信息。
final class NowPlayingCenter: NSObject, IosNowPlaying {
    static let shared = NowPlayingCenter()

    private var listener: IosNowPlayingListener?
    private var commandsInstalled = false
    /// 当前封面地址与已下载好的封面（同地址不重复下；换歌取消上一张的下载，回来先核对地址防串图）。
    private var coverUrl = ""
    private var artwork: MPMediaItemArtwork?
    private var artworkTask: URLSessionDataTask?

    private override init() {
        super.init()
    }

    func attachListener(listener: IosNowPlayingListener?) {
        self.listener = listener
        installCommands()
    }

    /// 起播切会话：音乐 .playback/.default（后台音频），影视 .playback/.moviePlayback；都重新 setActive，
    /// 被电话/其他 App 打断后下一次起播能自己恢复。分类/模式没变就不重复 setCategory，免得打断正在播的。
    func activateSession(music: Bool) {
        let session = AVAudioSession.sharedInstance()
        let mode: AVAudioSession.Mode = music ? .default : .moviePlayback
        do {
            if session.category != .playback || session.mode != mode {
                try session.setCategory(.playback, mode: mode)
            }
            try session.setActive(true)
        } catch {
            // 会话配不上也继续播，播放器自己会尽力出声（照旧版 AudioPlayer）。
        }
    }

    func update(title: String, artist: String, album: String, coverUrl: String,
                positionSec: Double, durationSec: Double, playing: Bool, rate: Double,
                hasNext: Bool, hasPrevious: Bool) {
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: title,
            MPMediaItemPropertyArtist: artist,
            MPNowPlayingInfoPropertyPlaybackRate: playing ? rate : 0.0,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: max(positionSec, 0),
        ]
        if !album.isEmpty {
            info[MPMediaItemPropertyAlbumTitle] = album
        }
        if durationSec > 0 {
            info[MPMediaItemPropertyPlaybackDuration] = durationSec
        }
        if coverUrl == self.coverUrl, let artwork {
            info[MPMediaItemPropertyArtwork] = artwork
        }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info

        let center = MPRemoteCommandCenter.shared()
        center.playCommand.isEnabled = true
        center.pauseCommand.isEnabled = true
        center.togglePlayPauseCommand.isEnabled = true
        center.changePlaybackPositionCommand.isEnabled = true
        center.nextTrackCommand.isEnabled = hasNext
        center.previousTrackCommand.isEnabled = hasPrevious

        loadArtworkIfNeeded(coverUrl: coverUrl)
    }

    func clear() {
        artworkTask?.cancel()
        artworkTask = nil
        coverUrl = ""
        artwork = nil
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        let center = MPRemoteCommandCenter.shared()
        center.playCommand.isEnabled = false
        center.pauseCommand.isEnabled = false
        center.togglePlayPauseCommand.isEnabled = false
        center.changePlaybackPositionCommand.isEnabled = false
        center.nextTrackCommand.isEnabled = false
        center.previousTrackCommand.isEnabled = false
    }

    /// 封面异步下载：先把文字信息上锁屏，图到了再补；同地址只下一次。
    private func loadArtworkIfNeeded(coverUrl: String) {
        if coverUrl == self.coverUrl {
            return
        }
        artworkTask?.cancel()
        artworkTask = nil
        artwork = nil
        self.coverUrl = coverUrl
        guard let url = URL(string: coverUrl), url.scheme == "http" || url.scheme == "https" else {
            return
        }
        let task = URLSession.shared.dataTask(with: url) { [weak self] data, _, _ in
            guard let data, let image = UIImage(data: data) else { return }
            DispatchQueue.main.async {
                guard let self, self.coverUrl == coverUrl else { return }
                let art = MPMediaItemArtwork(boundsSize: image.size) { _ in image }
                self.artwork = art
                var updated = MPNowPlayingInfoCenter.default().nowPlayingInfo ?? [:]
                updated[MPMediaItemPropertyArtwork] = art
                MPNowPlayingInfoCenter.default().nowPlayingInfo = updated
            }
        }
        artworkTask = task
        task.resume()
    }

    private func installCommands() {
        if commandsInstalled {
            return
        }
        commandsInstalled = true
        let center = MPRemoteCommandCenter.shared()
        // 不支持的快进/快退钮关掉，锁屏只留播放/暂停/上下首/拖进度
        center.skipForwardCommand.isEnabled = false
        center.skipBackwardCommand.isEnabled = false
        center.playCommand.addTarget { [weak self] _ in
            self?.dispatch("play") ?? .commandFailed
        }
        center.pauseCommand.addTarget { [weak self] _ in
            self?.dispatch("pause") ?? .commandFailed
        }
        center.togglePlayPauseCommand.addTarget { [weak self] _ in
            self?.dispatch("toggle") ?? .commandFailed
        }
        center.nextTrackCommand.addTarget { [weak self] _ in
            self?.dispatch("next") ?? .commandFailed
        }
        center.previousTrackCommand.addTarget { [weak self] _ in
            self?.dispatch("previous") ?? .commandFailed
        }
        center.changePlaybackPositionCommand.addTarget { [weak self] event in
            guard let self, let seek = event as? MPChangePlaybackPositionCommandEvent else {
                return .commandFailed
            }
            return self.dispatch("seek", value: seek.positionTime)
        }
    }

    private func dispatch(_ kind: String, value: Double = 0) -> MPRemoteCommandHandlerStatus {
        // 远程命令在主线程回调（MPRemoteCommandCenter 惯例），直接进 Kotlin 控制器
        listener?.onCommand(kind: kind, value: value) == true ? .success : .commandFailed
    }
}
