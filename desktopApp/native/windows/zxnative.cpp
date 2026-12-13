// 壳 0.4.9：Windows 系统原生播放（Media Foundation 的 IMFMediaEngine，帧服务模式）。
// 解码 / 音频输出都由系统做；画面每帧 TransferVideoFrame 到 D3D11 纹理 → 拷到 CPU（BGRA）交给 Compose 画，
// 跟 vlcj 那条路一样不盖在界面上面（控制层、面板照常显示）。请求头 / 去广告由 Java 侧本机代理处理，这里只收地址。
// C 接口见 zxnative.h 注释（与 macOS 版 zxnative.m 相同）。
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <mfapi.h>
#include <mferror.h>
#include <d3d11.h>
#include <d3d10.h>
#include <dxgi.h>
#include <initguid.h>
#include <mfmediaengine.h>
#include <atomic>
#include <mutex>
#include <string>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <cstdio>

#define ZX_API extern "C" __declspec(dllexport)

static std::once_flag g_mfOnce;
static HRESULT g_mfHr = E_FAIL;

static void ensureCom() {
    static thread_local bool done = false;
    if (done) return;
    done = true;
    CoInitializeEx(nullptr, COINIT_MULTITHREADED); // 已是 STA 时返回 RPC_E_CHANGED_MODE，照用（MF 对象是自由线程的）
}

template <class T> static void safeRelease(T*& p) { if (p) { p->Release(); p = nullptr; } }

struct Player;

class Notify : public IMFMediaEngineNotify {
    std::atomic<long> ref{1};
    std::mutex mu;
    Player* p;
public:
    explicit Notify(Player* pl) : p(pl) {}
    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == __uuidof(IUnknown) || riid == __uuidof(IMFMediaEngineNotify)) {
            *ppv = static_cast<IMFMediaEngineNotify*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return (ULONG)++ref; }
    STDMETHODIMP_(ULONG) Release() override { long r = --ref; if (r == 0) delete this; return (ULONG)r; }
    STDMETHODIMP EventNotify(DWORD ev, DWORD_PTR p1, DWORD p2) override;
    void detach() { std::lock_guard<std::mutex> g(mu); p = nullptr; }
};

struct Player {
    std::mutex mu;
    IMFMediaEngine* engine = nullptr;
    Notify* notify = nullptr;
    ID3D11Device* dev = nullptr;
    ID3D11DeviceContext* ctx = nullptr;
    IMFDXGIDeviceManager* dxgi = nullptr;
    UINT token = 0;
    ID3D11Texture2D* tex = nullptr;
    ID3D11Texture2D* staging = nullptr;
    UINT tw = 0, th = 0;
    // 0 打开中 1 播放 2 暂停 3 结束 4 出错
    std::atomic<int> state{0};
    std::atomic<int> buffering{1};
    std::atomic<int> firstFrame{0};
    std::atomic<int> frames{0};
    std::atomic<int> needSeek{0};
    std::atomic<int> metadata{0};
    int64_t startMs = 0;
    bool audioOnly = false;
    char err[512] = {0};
    char info[256] = {0};
    std::mutex errMu;
    void setErr(const char* s) { std::lock_guard<std::mutex> g(errMu); snprintf(err, sizeof(err), "%s", s); }
};

STDMETHODIMP Notify::EventNotify(DWORD ev, DWORD_PTR p1, DWORD p2) {
    std::lock_guard<std::mutex> g(mu);
    if (!p) return S_OK;
    switch (ev) {
        case MF_MEDIA_ENGINE_EVENT_LOADEDMETADATA:
            p->metadata = 1;
            if (p->startMs > 0) p->needSeek = 1;
            break;
        case MF_MEDIA_ENGINE_EVENT_CANPLAY:
        case MF_MEDIA_ENGINE_EVENT_CANPLAYTHROUGH:
            p->buffering = 0;
            break;
        case MF_MEDIA_ENGINE_EVENT_PLAYING:
            p->state = 1; p->buffering = 0;
            if (p->audioOnly) p->firstFrame = 1;
            break;
        case MF_MEDIA_ENGINE_EVENT_WAITING:
        case MF_MEDIA_ENGINE_EVENT_STALLED:
            p->buffering = 1;
            break;
        case MF_MEDIA_ENGINE_EVENT_PAUSE:
            p->state = 2;
            break;
        case MF_MEDIA_ENGINE_EVENT_ENDED:
            p->state = 3;
            break;
        case MF_MEDIA_ENGINE_EVENT_ERROR: {
            char b[200];
            snprintf(b, sizeof(b), "Media Foundation 错误 %u（hr=0x%08lX）", (unsigned)p1, (unsigned long)p2);
            p->setErr(b);
            p->state = 4;
            break;
        }
        default: break;
    }
    return S_OK;
}

static bool makeDevice(Player* p, char* why, size_t whyLen) {
    D3D_FEATURE_LEVEL levels[] = { D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0, D3D_FEATURE_LEVEL_10_1, D3D_FEATURE_LEVEL_10_0, D3D_FEATURE_LEVEL_9_3 };
    struct Try { D3D_DRIVER_TYPE t; UINT flags; const char* name; } tries[] = {
        { D3D_DRIVER_TYPE_HARDWARE, D3D11_CREATE_DEVICE_VIDEO_SUPPORT | D3D11_CREATE_DEVICE_BGRA_SUPPORT, "hw+video" },
        { D3D_DRIVER_TYPE_HARDWARE, D3D11_CREATE_DEVICE_BGRA_SUPPORT, "hw" },
        { D3D_DRIVER_TYPE_WARP, D3D11_CREATE_DEVICE_BGRA_SUPPORT, "warp" },
    };
    HRESULT last = E_FAIL;
    for (auto& t : tries) {
        D3D_FEATURE_LEVEL got;
        HRESULT hr = D3D11CreateDevice(nullptr, t.t, nullptr, t.flags, levels, 5, D3D11_SDK_VERSION, &p->dev, &got, &p->ctx);
        if (hr == E_INVALIDARG) // 老系统不认 11_1
            hr = D3D11CreateDevice(nullptr, t.t, nullptr, t.flags, levels + 1, 4, D3D11_SDK_VERSION, &p->dev, &got, &p->ctx);
        if (SUCCEEDED(hr)) {
            snprintf(p->info, sizeof(p->info), "d3d=%s fl=0x%X", t.name, (unsigned)got);
            ID3D10Multithread* mt = nullptr;
            if (SUCCEEDED(p->dev->QueryInterface(__uuidof(ID3D10Multithread), (void**)&mt)) && mt) { mt->SetMultithreadProtected(TRUE); mt->Release(); }
            return true;
        }
        last = hr;
    }
    snprintf(why, whyLen, "建不了 D3D11 设备（hr=0x%08lX）", (unsigned long)last);
    return false;
}

static void freePlayer(Player* p) {
    if (!p) return;
    if (p->notify) { p->notify->detach(); }
    if (p->engine) { p->engine->Shutdown(); }
    safeRelease(p->engine);
    if (p->notify) { p->notify->Release(); p->notify = nullptr; }
    safeRelease(p->staging);
    safeRelease(p->tex);
    safeRelease(p->dxgi);
    safeRelease(p->ctx);
    safeRelease(p->dev);
    delete p;
}

static thread_local char g_openErr[512];

// 打开并开始播放。url 是 UTF-8；失败返回 null（zx_last_error 读原因）。
ZX_API void* zx_open(const char* urlUtf8, const char* /*headers*/, int64_t startMs, int audioOnly) {
    ensureCom();
    std::call_once(g_mfOnce, [] { g_mfHr = MFStartup(MF_VERSION, MFSTARTUP_FULL); });
    if (FAILED(g_mfHr)) { snprintf(g_openErr, sizeof(g_openErr), "Media Foundation 不可用（MFStartup hr=0x%08lX，可能是 N 版 Windows 没装媒体功能包）", (unsigned long)g_mfHr); return nullptr; }
    Player* p = new Player();
    p->startMs = startMs;
    p->audioOnly = audioOnly != 0;
    HRESULT hr = S_OK;
    IMFAttributes* attrs = nullptr;
    IMFMediaEngineClassFactory* factory = nullptr;
    char why[256] = {0};
    if (!makeDevice(p, why, sizeof(why))) { snprintf(g_openErr, sizeof(g_openErr), "%s", why); freePlayer(p); return nullptr; }
    hr = MFCreateDXGIDeviceManager(&p->token, &p->dxgi);
    if (SUCCEEDED(hr)) hr = p->dxgi->ResetDevice(p->dev, p->token);
    if (FAILED(hr)) { snprintf(g_openErr, sizeof(g_openErr), "DXGI 设备管理器失败 hr=0x%08lX", (unsigned long)hr); freePlayer(p); return nullptr; }
    p->notify = new Notify(p);
    hr = MFCreateAttributes(&attrs, 3);
    if (SUCCEEDED(hr)) hr = attrs->SetUnknown(MF_MEDIA_ENGINE_DXGI_MANAGER, p->dxgi);
    if (SUCCEEDED(hr)) hr = attrs->SetUnknown(MF_MEDIA_ENGINE_CALLBACK, static_cast<IMFMediaEngineNotify*>(p->notify));
    if (SUCCEEDED(hr)) hr = attrs->SetUINT32(MF_MEDIA_ENGINE_VIDEO_OUTPUT_FORMAT, DXGI_FORMAT_B8G8R8A8_UNORM);
    if (SUCCEEDED(hr)) hr = CoCreateInstance(CLSID_MFMediaEngineClassFactory, nullptr, CLSCTX_INPROC_SERVER, __uuidof(IMFMediaEngineClassFactory), (void**)&factory);
    if (SUCCEEDED(hr)) hr = factory->CreateInstance(MF_MEDIA_ENGINE_REAL_TIME_MODE, attrs, &p->engine);
    safeRelease(factory);
    safeRelease(attrs);
    if (FAILED(hr) || !p->engine) { snprintf(g_openErr, sizeof(g_openErr), "建不了 Media Engine hr=0x%08lX", (unsigned long)hr); freePlayer(p); return nullptr; }
    int n = MultiByteToWideChar(CP_UTF8, 0, urlUtf8, -1, nullptr, 0);
    std::wstring w(n > 0 ? n : 1, L'\0');
    if (n > 0) MultiByteToWideChar(CP_UTF8, 0, urlUtf8, -1, &w[0], n);
    BSTR b = SysAllocString(w.c_str());
    hr = p->engine->SetSource(b);
    SysFreeString(b);
    if (SUCCEEDED(hr)) hr = p->engine->Play();
    if (FAILED(hr)) { snprintf(g_openErr, sizeof(g_openErr), "打不开地址 hr=0x%08lX", (unsigned long)hr); freePlayer(p); return nullptr; }
    return p;
}

ZX_API int zx_last_error(char* buf, int len) {
    if (!buf || len <= 0) return 0;
    snprintf(buf, (size_t)len, "%s", g_openErr);
    return (int)strlen(buf);
}

ZX_API int zx_error(void* h, char* buf, int len) {
    Player* p = (Player*)h;
    if (!p || !buf || len <= 0) return 0;
    std::lock_guard<std::mutex> g(p->errMu);
    snprintf(buf, (size_t)len, "%s", p->err);
    return (int)strlen(buf);
}

ZX_API int zx_info(void* h, char* buf, int len) {
    Player* p = (Player*)h;
    if (!p || !buf || len <= 0) return 0;
    snprintf(buf, (size_t)len, "mf %s", p->info);
    return (int)strlen(buf);
}

// out[0]=状态 out[1]=缓冲中 out[2]=出过首帧 out[3]=进度ms out[4]=时长ms(-1 直播/未知) out[5]=视频宽 out[6]=视频高 out[7]=帧数
ZX_API void zx_status(void* h, int64_t* out) {
    Player* p = (Player*)h;
    if (!p || !out) return;
    ensureCom();
    std::lock_guard<std::mutex> g(p->mu);
    if (!p->engine) return;
    if (p->needSeek.exchange(0)) p->engine->SetCurrentTime((double)p->startMs / 1000.0);
    double pos = p->engine->GetCurrentTime();
    double dur = p->engine->GetDuration();
    DWORD vw = 0, vh = 0;
    p->engine->GetNativeVideoSize(&vw, &vh);
    out[0] = p->state.load();
    out[1] = p->buffering.load();
    out[2] = p->firstFrame.load();
    out[3] = std::isfinite(pos) ? (int64_t)(pos * 1000.0) : 0;
    out[4] = (std::isfinite(dur) && dur > 0) ? (int64_t)(dur * 1000.0) : -1;
    out[5] = vw; out[6] = vh;
    out[7] = p->frames.load();
}

// 取新帧：有新帧就按 BGRA 写进 dst（行宽 w*4），wh 回写宽高，返回 1；没有新帧 0；dst 不够大 -1（wh 给出需要的宽高）。
// 4K 片源缩到 1920x1080 以内（与 vlcj 路径相同）。
ZX_API int zx_frame(void* h, unsigned char* dst, int cap, int* wh) {
    Player* p = (Player*)h;
    if (!p || !dst || !wh) return 0;
    ensureCom();
    std::lock_guard<std::mutex> g(p->mu);
    if (!p->engine || p->audioOnly) return 0;
    LONGLONG pts = 0;
    if (p->engine->OnVideoStreamTick(&pts) != S_OK) return 0;
    DWORD vw = 0, vh = 0;
    if (FAILED(p->engine->GetNativeVideoSize(&vw, &vh)) || vw == 0 || vh == 0) return 0;
    UINT ow = vw, oh = vh;
    if (ow > 1920 || oh > 1080) {
        double k = std::min(1920.0 / ow, 1080.0 / oh);
        ow = ((UINT)(ow * k) / 2) * 2; oh = ((UINT)(oh * k) / 2) * 2;
    }
    if (ow < 2 || oh < 2) return 0;
    if ((int64_t)ow * oh * 4 > (int64_t)cap) { wh[0] = (int)ow; wh[1] = (int)oh; return -1; }
    if (!p->tex || p->tw != ow || p->th != oh) {
        safeRelease(p->tex); safeRelease(p->staging);
        D3D11_TEXTURE2D_DESC d = {};
        d.Width = ow; d.Height = oh; d.MipLevels = 1; d.ArraySize = 1; d.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        d.SampleDesc.Count = 1; d.Usage = D3D11_USAGE_DEFAULT; d.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
        if (FAILED(p->dev->CreateTexture2D(&d, nullptr, &p->tex))) return 0;
        d.Usage = D3D11_USAGE_STAGING; d.BindFlags = 0; d.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
        if (FAILED(p->dev->CreateTexture2D(&d, nullptr, &p->staging))) { safeRelease(p->tex); return 0; }
        p->tw = ow; p->th = oh;
    }
    MFVideoNormalizedRect src = { 0.f, 0.f, 1.f, 1.f };
    RECT dr = { 0, 0, (LONG)ow, (LONG)oh };
    MFARGB black = { 0, 0, 0, 255 };
    if (FAILED(p->engine->TransferVideoFrame(p->tex, &src, &dr, &black))) return 0;
    p->ctx->CopyResource(p->staging, p->tex);
    D3D11_MAPPED_SUBRESOURCE m = {};
    if (FAILED(p->ctx->Map(p->staging, 0, D3D11_MAP_READ, 0, &m))) return 0;
    const unsigned char* s = (const unsigned char*)m.pData;
    for (UINT y = 0; y < oh; y++) memcpy(dst + (size_t)y * ow * 4, s + (size_t)y * m.RowPitch, (size_t)ow * 4);
    p->ctx->Unmap(p->staging, 0);
    wh[0] = (int)ow; wh[1] = (int)oh;
    p->frames++;
    p->firstFrame = 1;
    return 1;
}

ZX_API void zx_play(void* h) { Player* p = (Player*)h; if (!p) return; ensureCom(); std::lock_guard<std::mutex> g(p->mu); if (p->engine) p->engine->Play(); }
ZX_API void zx_pause(void* h) { Player* p = (Player*)h; if (!p) return; ensureCom(); std::lock_guard<std::mutex> g(p->mu); if (p->engine) p->engine->Pause(); }
ZX_API void zx_seek(void* h, int64_t ms) { Player* p = (Player*)h; if (!p) return; ensureCom(); std::lock_guard<std::mutex> g(p->mu); if (p->engine) p->engine->SetCurrentTime((double)ms / 1000.0); }
ZX_API void zx_rate(void* h, double r) { Player* p = (Player*)h; if (!p) return; ensureCom(); std::lock_guard<std::mutex> g(p->mu); if (p->engine) { p->engine->SetDefaultPlaybackRate(r); p->engine->SetPlaybackRate(r); } }
ZX_API void zx_volume(void* h, double v) { Player* p = (Player*)h; if (!p) return; ensureCom(); std::lock_guard<std::mutex> g(p->mu); if (p->engine) p->engine->SetVolume(v); }
ZX_API void zx_close(void* h) {
    Player* p = (Player*)h;
    if (!p) return;
    ensureCom();
    { std::lock_guard<std::mutex> g(p->mu); }
    freePlayer(p);
}
// 0.4.11：已缓冲到的位置（ms，取包含当前进度的那一段的结尾）；不知道返回 -1。
ZX_API int64_t zx_buffered(void* h) {
    Player* p = (Player*)h;
    if (!p) return -1;
    ensureCom();
    std::lock_guard<std::mutex> g(p->mu);
    if (!p->engine) return -1;
    IMFMediaTimeRange* r = nullptr;
    if (FAILED(p->engine->GetBuffered(&r)) || !r) return -1;
    double pos = p->engine->GetCurrentTime();
    double best = -1;
    DWORD n = r->GetLength();
    for (DWORD i = 0; i < n; i++) {
        double s = 0, e = 0;
        if (FAILED(r->GetStart(i, &s)) || FAILED(r->GetEnd(i, &e))) continue;
        if (s <= pos + 0.5 && e >= pos && e > best) best = e;
    }
    r->Release();
    return (best >= 0 && std::isfinite(best)) ? (int64_t)(best * 1000.0) : -1;
}
ZX_API int zx_version() { return 2; }
