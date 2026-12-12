import Foundation
import UIKit
import Shared

/// 0.4.7：模拟器版面探针（只在启动参数带 -zxysLayoutProbe 时运行，CI 用；正常启动完全不碰）。
/// 流程：竖屏起播 → 记一次 → 转横屏 → 记 → 转回竖屏 → 记 → 再转横屏 → 记。
/// 每次把「MPV 画面视图在窗口里的 frame / 窗口大小 / 安全区 / GL 缓冲尺寸 / mpv 四边留黑」写进
/// Documents/probe-<阶段>.json，CI 轮询这些文件、同时截模拟器屏幕。
/// -zxysProbeNoFix：关掉 0.4.7 的密度修正，复现 0.4.6 的错位做对照。
enum LayoutProbe {
    static var enabled: Bool { ProcessInfo.processInfo.arguments.contains("-zxysLayoutProbe") }
    private static var started = false

    static func startIfRequested() {
        guard enabled, !started else { return }
        started = true
        let args = ProcessInfo.processInfo.arguments
        let noFix = args.contains("-zxysProbeNoFix")
        MainViewControllerKt.setLayoutProbeDensityFix(on: !noFix)
        var url = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
        if let i = args.firstIndex(of: "-zxysProbeUrl"), i + 1 < args.count { url = args[i + 1] }
        log("start noFix=\(noFix) url=\(url)")
        let steps: [(Double, () -> Void)] = [
            (3, { MainViewControllerKt.startLayoutProbePlayback(url: url) }),
            (16, { dump("1-portrait") }),
            (17, { rotate(.landscapeRight) }),
            (25, { dump("2-landscape") }),
            (26, { rotate(.portrait) }),
            (34, { dump("3-portrait") }),
            (35, { rotate(.landscapeRight) }),
            (43, { dump("4-landscape") }),
            (44, { write("done", ["done": true]) }),
        ]
        for (t, f) in steps {
            DispatchQueue.main.asyncAfter(deadline: .now() + t, execute: f)
        }
    }

    private static func log(_ s: String) { NSLog("ZXYS_PROBE %@", s) }

    private static var scene: UIWindowScene? {
        UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
    }

    private static func rotate(_ mask: UIInterfaceOrientationMask) {
        guard let scene else { log("no scene"); return }
        for w in scene.windows { w.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations() }
        scene.requestGeometryUpdate(.iOS(interfaceOrientations: mask)) { err in log("rotate error \(err)") }
    }

    private static func findGL(_ v: UIView, _ out: inout [MPVGLViewLite]) {
        if let g = v as? MPVGLViewLite { out.append(g) }
        for s in v.subviews { findGL(s, &out) }
    }

    private static func dump(_ phase: String) {
        guard let scene, let window = scene.windows.first(where: { $0.isKeyWindow }) ?? scene.windows.first else {
            write(phase, ["error": "no window"]); return
        }
        var gls: [MPVGLViewLite] = []
        findGL(window, &gls)
        let wb = window.bounds
        let ins = window.safeAreaInsets
        var r: [String: Any] = [
            "phase": phase,
            "densityFix": !ProcessInfo.processInfo.arguments.contains("-zxysProbeNoFix"),
            "orientation": scene.interfaceOrientation.isLandscape ? "landscape" : "portrait",
            "window": [wb.origin.x, wb.origin.y, wb.width, wb.height],
            "safeArea": [ins.top, ins.left, ins.bottom, ins.right],
            "screenScale": Double(UIScreen.main.scale),
            "device": UIDevice.current.name,
            "glCount": gls.count,
        ]
        if let gl = gls.first(where: { $0.window != nil }) {
            let f = gl.convert(gl.bounds, to: nil)
            r["glFrameInWindow"] = [f.origin.x, f.origin.y, f.width, f.height]
            // 可见部分（与窗口求交）
            let vis = f.intersection(wb)
            r["glVisible"] = [vis.origin.x, vis.origin.y, vis.width, vis.height]
            let snap = gl.probeSnapshot()
            r["gl"] = snap
            let tol: CGFloat = 1.0
            let frameOK = abs(f.origin.x) <= tol && abs(f.origin.y) <= tol && abs(f.width - wb.width) <= tol && abs(f.height - wb.height) <= tol
            let sc = CGFloat(snap["scale"] ?? 1)
            let dwOK = abs(CGFloat(snap["drawableW"] ?? 0) - f.width * sc) <= 3 && abs(CGFloat(snap["drawableH"] ?? 0) - f.height * sc) <= 3
            var centered = false
            if let ml = snap["osd-dimensions/ml"], let mr = snap["osd-dimensions/mr"],
               let mt = snap["osd-dimensions/mt"], let mb = snap["osd-dimensions/mb"] {
                centered = abs(ml - mr) <= 2 && abs(mt - mb) <= 2
            }
            r["frameEqualsWindow"] = frameOK
            r["drawableMatchesFrame"] = dwOK
            r["mpvCentered"] = centered
            r["PASS"] = frameOK && dwOK && centered
        } else {
            r["error"] = "no MPVGLViewLite in window"
            r["PASS"] = false
        }
        write(phase, r)
    }

    private static func write(_ phase: String, _ obj: [String: Any]) {
        guard let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else { return }
        let url = docs.appendingPathComponent("probe-\(phase).json")
        if let data = try? JSONSerialization.data(withJSONObject: obj, options: [.prettyPrinted, .sortedKeys]) {
            try? data.write(to: url)
            log("\(phase) \(String(data: data, encoding: .utf8) ?? "")")
        }
    }
}
