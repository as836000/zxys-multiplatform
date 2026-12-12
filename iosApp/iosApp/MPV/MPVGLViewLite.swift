#if os(iOS)
import Darwin
import Libmpv
import OpenGLES
import UIKit

/// MPV 画面视图：OpenGL ES + EAGL + libmpv render API。
/// 写法照 mpv-ios 的 MPVGLView（去掉画中画分支）。libmpv 在 iOS 上没有
/// Metal 后端，所以用上游真正支持的 OpenGL ES 路径，硬解帧经
/// CVOpenGLESTextureCache 零拷贝进来（mpv 内部处理，这里只要把 EAGLContext
/// 置为当前）。更新通知不用 C 回调，改由外层 CADisplayLink 轮询
/// requestRedraw：drawIfNeeded 里本来就会调 mpv_render_context_update
/// 查有没有新帧，没帧时直接返回，开销很小。
final class MPVGLViewLite: UIView {
    override class var layerClass: AnyClass { CAEAGLLayer.self }

    private var eaglLayer: CAEAGLLayer { layer as! CAEAGLLayer }
    private let eaglContext: EAGLContext
    private let renderQueue = DispatchQueue(label: "mpv.gl.render", qos: .userInteractive)
    private var renderContext: OpaquePointer?
    private weak var core: MPVCoreLite?
    private var framebuffer: GLuint = 0
    private var colorRenderbuffer: GLuint = 0
    private var drawableWidth: GLint = 0
    private var drawableHeight: GLint = 0
    private var isDestroyed = false
    private var isRendering = false
    private var needsRedraw = true
    /// ZXYS 3期：进后台必须停 GL 绘制（iOS 后台调 OpenGL ES 会被系统直接杀进程）。
    private var renderingAllowed = true
    /// 0.4.5：主线程量好的目标像素尺寸（渲染线程不再自己读 bounds）。和实际 renderbuffer 尺寸不一致就重建，
    /// 重建前即使没有新帧也重画一次——以前转屏 / Compose 改了视图大小后 renderbuffer 有时还是旧尺寸，
    /// 被系统按新大小拉伸显示 →「适应」画面歪 / 变形。
    private var targetWidth: GLint = 0
    private var targetHeight: GLint = 0
    private var forceRender = false
    private var resizeRetries = 0
    private static var advancedControlOn: CInt = 1

    init?(core: MPVCoreLite) {
        guard let context = EAGLContext(api: .openGLES3) else { return nil }
        self.eaglContext = context
        self.core = core
        super.init(frame: .zero)
        eaglLayer.isOpaque = true
        eaglLayer.drawableProperties = [
            kEAGLDrawablePropertyRetainedBacking: false,
            kEAGLDrawablePropertyColorFormat: kEAGLColorFormatRGBA8,
        ]
        contentScaleFactor = UIScreen.main.scale
        eaglLayer.contentsScale = UIScreen.main.scale
        // renderbuffer 万一和视图大小对不上（还没来得及重建），按比例缩放显示而不是拉伸变形
        eaglLayer.contentsGravity = .resizeAspect
        backgroundColor = .black
    }

    required init?(coder: NSCoder) {
        fatalError("MPVGLViewLite must be created with init(core:)")
    }

    deinit { teardown() }

    /// 在 core.initialize() 成功后、第一次绘制前调用一次。
    func attachRenderContext() throws {
        guard let core else { throw MPVError(code: -3) }
        guard renderContext == nil else { return }
        var creationError: MPVError?
        renderQueue.sync { () -> Void in
            EAGLContext.setCurrent(eaglContext)
            creationError = self.createRenderContext(core: core)
        }
        if let creationError { throw creationError }
    }

    private func createRenderContext(core: MPVCoreLite) -> MPVError? {
        // iOS 的 OpenGL ES 入口直接从进程镜像导出（静态链 OpenGLES），
        // dlsym(RTLD_DEFAULT) 就能解析 mpv 要的函数地址——和 mpv-ios 的
        // C shim（cmpv_gles_get_proc_address）是同一招，这里不用再写 C 文件。
        // 闭包不捕获任何东西，所以能直接当 C 函数指针传给 mpv。
        let getProcAddress: @convention(c) (UnsafeMutableRawPointer?, UnsafePointer<CChar>?) -> UnsafeMutableRawPointer? = { _, name in
            guard let name else { return nil }
            return dlsym(UnsafeMutableRawPointer(bitPattern: -2), name)
        }
        var initParams = mpv_opengl_init_params(
            get_proc_address: getProcAddress,
            get_proc_address_ctx: nil
        )
        // MPV_RENDER_API_TYPE_OPENGL 是 C 字符串宏，导进 Swift 是 String，
        // 须用 withCString 包住整个建上下文调用（指针只在闭包内有效）。
        return MPV_RENDER_API_TYPE_OPENGL.withCString { apiTypeGL -> MPVError? in
            withUnsafeMutablePointer(to: &Self.advancedControlOn) { advancedControlPtr -> MPVError? in
                withUnsafeMutablePointer(to: &initParams) { initParamsPtr -> MPVError? in
                    var params: [mpv_render_param] = [
                        mpv_render_param(type: MPV_RENDER_PARAM_API_TYPE, data: UnsafeMutableRawPointer(mutating: apiTypeGL)),
                        mpv_render_param(type: MPV_RENDER_PARAM_OPENGL_INIT_PARAMS, data: UnsafeMutableRawPointer(initParamsPtr)),
                        mpv_render_param(type: MPV_RENDER_PARAM_ADVANCED_CONTROL, data: UnsafeMutableRawPointer(advancedControlPtr)),
                        mpv_render_param(type: MPV_RENDER_PARAM_INVALID, data: nil),
                    ]
                    var ctx: OpaquePointer?
                    let result = mpv_render_context_create(&ctx, core.handle, &params)
                    guard result >= 0, let ctx else {
                        return MPVError(code: result)
                    }
                    self.renderContext = ctx
                    return nil
                }
            }
        }
    }

    /// 销毁 render context 与 GL 对象。须在 core 销毁前调用，可重复调用。
    func teardown() {
        renderQueue.sync { () -> Void in
            guard !isDestroyed else { return }
            isDestroyed = true
            EAGLContext.setCurrent(eaglContext)
            if let ctx = renderContext {
                mpv_render_context_free(ctx)
                renderContext = nil
            }
            deleteFramebuffer()
            if EAGLContext.current() === eaglContext {
                EAGLContext.setCurrent(nil)
            }
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        captureTargetSize()
        renderQueue.async { [weak self] in
            self?.rebuildFramebufferIfNeeded()
            self?.needsRedraw = true
            self?.drawIfNeeded()
        }
    }

    override var bounds: CGRect {
        didSet { if oldValue.size != bounds.size { setNeedsLayout() } }
    }

    override var frame: CGRect {
        didSet { if oldValue.size != frame.size { setNeedsLayout() } }
    }

    /// 主线程：按当前 bounds 记下目标像素尺寸。
    private func captureTargetSize() {
        let scale = contentScaleFactor
        if eaglLayer.contentsScale != scale { eaglLayer.contentsScale = scale }
        let w = GLint((bounds.width * scale).rounded())
        let h = GLint((bounds.height * scale).rounded())
        renderQueue.async { [weak self] in
            guard let self else { return }
            if w != self.targetWidth || h != self.targetHeight {
                self.targetWidth = w
                self.targetHeight = h
                self.forceRender = true
                self.resizeRetries = 0
            }
        }
    }

    /// 0.4.7：模拟器版面探针读数（主线程调）：GL 缓冲实际像素尺寸 + mpv 画面在缓冲里的四边留黑（osd-dimensions）。
    func probeSnapshot() -> [String: Double] {
        var dw: GLint = 0
        var dh: GLint = 0
        renderQueue.sync { dw = drawableWidth; dh = drawableHeight }
        var r: [String: Double] = [
            "drawableW": Double(dw), "drawableH": Double(dh),
            "boundsW": Double(bounds.width), "boundsH": Double(bounds.height),
            "scale": Double(contentScaleFactor),
        ]
        if let core {
            for name in ["osd-dimensions/w", "osd-dimensions/h", "osd-dimensions/ml", "osd-dimensions/mr",
                         "osd-dimensions/mt", "osd-dimensions/mb", "video-params/w", "video-params/h", "video-params/aspect"] {
                if let v = core.getDoubleProperty(name) { r[name] = v }
            }
        }
        return r
    }

    /// 前后台切换时调：false 后不再碰 GL，true 后补画一帧。
    func setRenderingAllowed(_ allowed: Bool) {
        renderQueue.sync { () -> Void in
            renderingAllowed = allowed
            if allowed { needsRedraw = true }
        }
        if allowed {
            renderQueue.async { [weak self] in
                self?.rebuildFramebufferIfNeeded()
                self?.needsRedraw = true
                self?.drawIfNeeded()
            }
        }
    }

    /// 外层轮询用：标记有新帧可能，交给 drawIfNeeded 自己查。
    func requestRedraw() {
        renderQueue.async { [weak self] in
            guard let self else { return }
            // 图层还没换到新尺寸时建出来的 renderbuffer 会是旧尺寸——每帧核对，不一致就再建
            if self.targetWidth > 0 && self.resizeRetries < 30 &&
                (abs(self.targetWidth - self.drawableWidth) > 2 || abs(self.targetHeight - self.drawableHeight) > 2) {
                self.resizeRetries += 1
                self.rebuildFramebufferIfNeeded()
            }
            self.needsRedraw = true
            self.drawIfNeeded()
        }
    }

    private func rebuildFramebufferIfNeeded() {
        guard !isDestroyed, renderingAllowed else { return }
        EAGLContext.setCurrent(eaglContext)
        let newWidth = targetWidth
        let newHeight = targetHeight
        guard newWidth > 0, newHeight > 0 else { return }
        guard newWidth != drawableWidth || newHeight != drawableHeight || framebuffer == 0 else { return }
        deleteFramebuffer()
        glGenRenderbuffers(1, &colorRenderbuffer)
        glBindRenderbuffer(GLenum(GL_RENDERBUFFER), colorRenderbuffer)
        eaglContext.renderbufferStorage(Int(GL_RENDERBUFFER), from: eaglLayer)
        glGenFramebuffers(1, &framebuffer)
        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), framebuffer)
        glFramebufferRenderbuffer(GLenum(GL_FRAMEBUFFER), GLenum(GL_COLOR_ATTACHMENT0), GLenum(GL_RENDERBUFFER), colorRenderbuffer)
        glGetRenderbufferParameteriv(GLenum(GL_RENDERBUFFER), GLenum(GL_RENDERBUFFER_WIDTH), &drawableWidth)
        glGetRenderbufferParameteriv(GLenum(GL_RENDERBUFFER), GLenum(GL_RENDERBUFFER_HEIGHT), &drawableHeight)
        let status = glCheckFramebufferStatus(GLenum(GL_FRAMEBUFFER))
        if status != GLenum(GL_FRAMEBUFFER_COMPLETE) {
            assertionFailure("MPVGLViewLite: incomplete framebuffer, status \(status)")
        }
        forceRender = true
    }

    private func deleteFramebuffer() {
        if framebuffer != 0 {
            glDeleteFramebuffers(1, &framebuffer)
            framebuffer = 0
        }
        if colorRenderbuffer != 0 {
            glDeleteRenderbuffers(1, &colorRenderbuffer)
            colorRenderbuffer = 0
        }
    }

    /// 把 mpv 当前帧画进自己的 FBO 再上屏。只在 renderQueue 上调用。
    private func drawIfNeeded() {
        dispatchPrecondition(condition: .onQueue(renderQueue))
        guard !isDestroyed, !isRendering, renderingAllowed else { return }
        guard let ctx = renderContext else { return }
        guard needsRedraw else { return }
        guard framebuffer != 0 else { return }
        isRendering = true
        defer { isRendering = false }
        EAGLContext.setCurrent(eaglContext)
        // ADVANCED_CONTROL 下每次绘制前必须先调 update 查有没有新帧。
        let flags = mpv_render_context_update(ctx)
        // 尺寸变了（转屏 / 进出全屏）：没有新帧也按新尺寸重画当前帧（暂停时画面也要跟着摆正）
        guard flags & UInt64(MPV_RENDER_UPDATE_FRAME.rawValue) != 0 || forceRender else { return }
        needsRedraw = false
        forceRender = false
        glBindFramebuffer(GLenum(GL_FRAMEBUFFER), framebuffer)
        glViewport(0, 0, drawableWidth, drawableHeight)
        var fbo = mpv_opengl_fbo(
            fbo: Int32(framebuffer),
            w: Int32(drawableWidth),
            h: Int32(drawableHeight),
            internal_format: Int32(GL_RGBA8)
        )
        // 实测：flip_y 用 0 画面是倒的，改成 1 才正过来。
        var flipY: CInt = 1
        var skip: CInt = 0
        // 指针必须用 withUnsafeMutablePointer 包住整个 render 调用，
        // 不能直接从数组字面量里取 inout 地址（Xcode 16 会拒绝）。
        let result = withUnsafeMutablePointer(to: &fbo) { fboPtr in
            withUnsafeMutablePointer(to: &flipY) { flipYPtr in
                withUnsafeMutablePointer(to: &skip) { skipPtr in
                    var renderParams: [mpv_render_param] = [
                        mpv_render_param(type: MPV_RENDER_PARAM_OPENGL_FBO, data: UnsafeMutableRawPointer(fboPtr)),
                        mpv_render_param(type: MPV_RENDER_PARAM_FLIP_Y, data: UnsafeMutableRawPointer(flipYPtr)),
                        mpv_render_param(type: MPV_RENDER_PARAM_SKIP_RENDERING, data: UnsafeMutableRawPointer(skipPtr)),
                        mpv_render_param(type: MPV_RENDER_PARAM_INVALID, data: nil),
                    ]
                    return mpv_render_context_render(ctx, &renderParams)
                }
            }
        }
        if result < 0 { return }
        glBindRenderbuffer(GLenum(GL_RENDERBUFFER), colorRenderbuffer)
        eaglContext.presentRenderbuffer(Int(GL_RENDERBUFFER))
        mpv_render_context_report_swap(ctx)
    }
}

#endif
