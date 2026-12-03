using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;
using Vortice;
using Vortice.Direct3D;
using Vortice.Direct3D11;
using Vortice.DXGI;

namespace LanDesk.Core.Capture;

public sealed class CapturedFrame
{
    public byte[]? BgraData { get; }
    public ID3D11Texture2D? GpuNv12Texture { get; }
    public ID3D11Device? D3DDevice { get; }
    public int Width { get; }
    public int Height { get; }
    public int DisplayId { get; }
    public bool FromDxgi { get; }

    public CapturedFrame(
        byte[]? bgraData,
        int width,
        int height,
        int displayId,
        bool fromDxgi,
        ID3D11Texture2D? gpuNv12Texture = null,
        ID3D11Device? d3dDevice = null)
    {
        BgraData = bgraData;
        GpuNv12Texture = gpuNv12Texture;
        D3DDevice = d3dDevice;
        Width = width;
        Height = height;
        DisplayId = displayId;
        FromDxgi = fromDxgi;
    }
}

/// <summary>
/// Ultra-low-latency Windows screen capture engine (Sunshine-inspired):
/// - Lock-free GetActiveDisplay() snapshot so mouse input NEVER waits for capture!
/// - DXGI Desktop Duplication + GPU-native cursor compositing via IDXGISurface1.GetDC (zero 33MB CPU copy!)
/// - D3D11 VideoProcessor hardware scaling + BGRA->NV12 conversion in VRAM (< 0.3ms!)
/// - Smart unchanged-frame detection (skips redundant encoding when pixels & cursor didn't change)
/// - Seamless GDI fallback for headless/isolated desktops
/// </summary>
public sealed class ScreenCaptureEngine : IDisposable
{
    private readonly object _sync = new();
    private List<DisplayInfoDto> _displays = new();
    private int _activeDisplayId;
    private volatile DisplayInfoDto _activeDisplaySnapshot = new()
    {
        Id = 0, Name = "主显示器", Left = 0, Top = 0, Width = 1920, Height = 1080, IsPrimary = true
    };

    // DXGI Desktop Duplication + D3D11 VideoProcessor GPU state
    private ID3D11Device? _d3dDevice;
    private ID3D11DeviceContext? _d3dContext;
    private ID3D11VideoDevice? _videoDevice;
    private ID3D11VideoContext? _videoContext;
    private IDXGIOutputDuplication? _duplication;

    private ID3D11Texture2D? _lastDesktopGpuTex;   // Clean VRAM copy (no cursor) for zero-copy virtual mouse & cursor redraws
    private ID3D11Texture2D? _gdiCursorTex;        // Normal DCC-compressed VRAM composite texture (NO 4K GdiCompatible stall!)
    private ID3D11Texture2D? _cursorPatchTex;      // Tiny 128x128 GdiCompatible scratch patch (64 KB vs 33 MB -> 512x faster!)
    private ID3D11Texture2D? _stagingTexture;      // CPU readback staging texture (only created if CPU encoder needs BGRA)
    private int _stagingW, _stagingH;

    // 3D-Shader GPU BGRA->NV12 + Cursor Alpha-Compositor (ZERO VCN contention, ZERO GetDC stall!)
    private GpuNv12Converter? _gpuNv12Converter;
    private readonly CursorShapeCapturer _gpuCursorCapturer = new();

    // 6-slot GPU NV12 texture ring (safe for 3-4 in-flight async GPU hardware frames + concurrent VideoProcessorBlt!)
    private ID3D11VideoProcessorEnumerator? _vpEnum;
    private ID3D11VideoProcessor? _vp;
    private ID3D11VideoProcessorInputView? _vpInView;
    private ID3D11VideoProcessorInputView? _vpInViewClean;
    private ID3D11Texture2D?[] _nv12Ring = new ID3D11Texture2D?[6];
    private ID3D11VideoProcessorOutputView?[] _nv12OutViews = new ID3D11VideoProcessorOutputView?[6];
    private int _nv12RingIdx;
    private int _vpOutW, _vpOutH;
    private bool _vpFailed;

    // GPU VideoProcessor for scaled BGRA readback (when JPEG/CPU encoder is active)
    private ID3D11Texture2D? _bgraScaledGpuTex;
    private ID3D11VideoProcessorOutputView? _bgraScaledOutView;
    private int _bgraVpW, _bgraVpH;

    private int _dxgiWidth;
    private int _dxgiHeight;
    private int _dxgiDisplayId = -1;
    private bool _hasValidDesktopGpuFrame;
    private ID3D11Texture2D? _lastShaderNv12Tex;
    private int _lastShaderNv12W, _lastShaderNv12H;
    private bool _lastShaderNv12HideCursor;
    private DateTime _nextDxgiRetryUtc = DateTime.MinValue;
    private int _dxgiFailureCount;
    private long _lastDesktopCheckTickMs;
    private bool _onSecureDesktop;

    public event Action<List<DisplayInfoDto>, int>? DisplaysChanged;
    public uint ActiveGpuVendorId { get; private set; }
    public string ActiveGpuName { get; private set; } = string.Empty;

    // Cursor change tracking + hotspot cache (avoids allocating GDI HBITMAPs 120x/sec!)
    private int _lastCursorX = int.MinValue;
    private int _lastCursorY = int.MinValue;
    private IntPtr _lastCursorHandle = IntPtr.Zero;
    private bool _lastCursorVisible;
    private IntPtr _cachedHotCursor = IntPtr.Zero;
    private int _cachedHotX;
    private int _cachedHotY;
    private uint _cursorAniStep;
    private bool _cursorKnownStatic;
    private long _cursorAniLastTickMs;

    // Reusable CPU fallback buffers
    private byte[]? _lastRawBgra;
    private int _lastRawW, _lastRawH;
    private byte[]? _scaledBuffer;
    private Bitmap? _gdiBitmap;
    private int _gdiW, _gdiH;

    public bool PreferDxgi { get; set; } = true;
    public volatile bool HideCursorInVideo;
    public volatile bool LastFrameHadDesktopOrCursorChange;
    public volatile bool LastFrameWasCachedReuse;
    public string ActiveCaptureBackend { get; private set; } = "Initializing";
    public string LastVpError { get; private set; } = "";
    public ID3D11Device? SharedD3DDevice => _d3dDevice;

    public ScreenCaptureEngine()
    {
        RefreshDisplays();
    }

    public List<DisplayInfoDto> RefreshDisplays()
    {
        List<DisplayInfoDto> snapshot;
        int activeId;
        bool changed;
        lock (_sync)
        {
            snapshot = RefreshDisplaysLocked(out changed);
            activeId = _activeDisplayId;
        }
        if (changed)
        {
            var copy = snapshot.Select(CloneDisplay).ToList();
            _ = Task.Run(() => { try { DisplaysChanged?.Invoke(copy, activeId); } catch { } });
        }
        return snapshot;
    }

    private List<DisplayInfoDto> RefreshDisplaysLocked(out bool changed)
    {
        var prevSnap = _activeDisplaySnapshot;
        int prevCount = _displays.Count;

        var list = EnumerateMonitorsWin32();
        if (list.Count == 0)
        {
            list.Add(new DisplayInfoDto
            {
                Id = 0,
                Name = "主显示器",
                Left = 0,
                Top = 0,
                Width = Math.Max(640, GetSystemMetrics(0)),
                Height = Math.Max(480, GetSystemMetrics(1)),
                IsPrimary = true
            });
        }
        _displays = list;
        if (_activeDisplayId < 0 || _activeDisplayId >= _displays.Count)
        {
            var primary = _displays.FirstOrDefault(d => d.IsPrimary);
            _activeDisplayId = primary?.Id ?? 0;
        }
        var cur = _displays.FirstOrDefault(d => d.Id == _activeDisplayId) ?? _displays[0];
        _activeDisplaySnapshot = CloneDisplay(cur);

        changed = prevCount != _displays.Count ||
                  prevSnap.Width != cur.Width ||
                  prevSnap.Height != cur.Height ||
                  prevSnap.Left != cur.Left ||
                  prevSnap.Top != cur.Top;

        return _displays.Select(CloneDisplay).ToList();
    }

    public List<DisplayInfoDto> GetDisplays()
    {
        lock (_sync)
        {
            return _displays.Select(CloneDisplay).ToList();
        }
    }

    /// <summary>
    /// 100% LOCK-FREE display snapshot so Win32 mouse injection NEVER stalls waiting for screen capture!
    /// </summary>
    public DisplayInfoDto GetActiveDisplay() => _activeDisplaySnapshot;

    public void SetActiveDisplay(int displayId)
    {
        lock (_sync)
        {
            var match = _displays.FirstOrDefault(d => d.Id == displayId);
            if (match != null && _activeDisplayId != displayId)
            {
                _activeDisplayId = displayId;
                _activeDisplaySnapshot = CloneDisplay(match);
                ReleaseDxgi();
                _lastRawBgra = null;
            }
        }
    }

    public (int width, int height) ComputeOutputSize(int srcW, int srcH, int maxWidth)
    {
        int w = srcW;
        int h = srcH;
        if (maxWidth > 0 && w > maxWidth)
        {
            double scale = (double)maxWidth / w;
            w = maxWidth;
            h = (int)Math.Round(h * scale);
        }
        w = Math.Max(320, w & ~1);
        h = Math.Max(240, h & ~1);
        return (w, h);
    }

    /// <summary>
    /// Ensures DXGI D3D11 device is initialized so a GPU hardware encoder can share the exact same device.
    /// </summary>
    public ID3D11Device? EnsureDxgiDeviceReady()
    {
        lock (_sync)
        {
            DesktopSwitchHelper.EnsureThreadOnInputDesktop(out var deskName, out _);
            if (!deskName.Equals("Default", StringComparison.OrdinalIgnoreCase))
                return _d3dDevice;

            var display = _activeDisplaySnapshot;
            if (PreferDxgi && (_duplication == null || _dxgiDisplayId != display.Id) && DateTime.UtcNow >= _nextDxgiRetryUtc)
            {
                if (!InitDxgiForDisplay(display))
                {
                    _nextDxgiRetryUtc = DateTime.UtcNow.AddSeconds(3);
                }
            }
            return _d3dDevice;
        }
    }

    /// <summary>
    /// Captures the active monitor.
    /// - When preferGpuNv12=true and DXGI + D3D11 VideoProcessor are available, returns a ZERO-COPY GPU NV12 texture!
    /// - When skipIfUnchanged=true and neither desktop pixels nor mouse cursor changed, returns null immediately.
    /// </summary>
    public CapturedFrame? CaptureFrame(
        int maxWidth,
        int dxgiTimeoutMs = 16,
        bool preferGpuNv12 = false,
        bool skipIfUnchanged = false)
    {
        lock (_sync)
        {
            var display = _activeDisplaySnapshot;

            // Periodically (or when on Winlogon/UAC secure desktop) follow the active Windows input desktop!
            // Allows pre-login Lock Screen capture & seamless return to DXGI 4K 120fps after unlocking!
            long nowTick = Environment.TickCount64;
            if (nowTick - _lastDesktopCheckTickMs >= (_onSecureDesktop ? 150 : 350))
            {
                _lastDesktopCheckTickMs = nowTick;
                if (DesktopSwitchHelper.EnsureThreadOnInputDesktop(out var deskName, out bool switched))
                {
                    bool secureNow = !deskName.Equals("Default", StringComparison.OrdinalIgnoreCase);
                    if (switched || secureNow != _onSecureDesktop)
                    {
                        _onSecureDesktop = secureNow;
                        ReleaseDxgi();
                        _nextDxgiRetryUtc = DateTime.MinValue;
                    }
                }
            }

            if (PreferDxgi && !_onSecureDesktop && DateTime.UtcNow >= _nextDxgiRetryUtc)
            {
                var dxgiFrame = TryCaptureDxgi(display, maxWidth, dxgiTimeoutMs, preferGpuNv12, skipIfUnchanged, out bool unchangedSkip);
                if (unchangedSkip) return null;
                if (dxgiFrame != null)
                {
                    ActiveCaptureBackend = dxgiFrame.GpuNv12Texture != null
                        ? "DXGI + D3D11 GPU Zero-Copy"
                        : "DXGI Desktop Duplication";
                    return dxgiFrame;
                }
            }

            // GDI Fallback (works on Windows Lock Screen / Winlogon / UAC / headless desktops!)
            if (TryCaptureGdi(display, out var gdiBuf, out int gw, out int gh) && gdiBuf != null)
            {
                ActiveCaptureBackend = _onSecureDesktop ? "Winlogon 锁屏安全捕获" : "GDI BitBlt (Fallback)";
                var (outW, outH) = ComputeOutputSize(gw, gh, maxWidth);
                if (outW == gw && outH == gh)
                {
                    return new CapturedFrame(gdiBuf, outW, outH, display.Id, fromDxgi: false);
                }
                var scaled = DownscaleBgra(gdiBuf, gw, gh, outW, outH);
                return new CapturedFrame(scaled, outW, outH, display.Id, fromDxgi: false);
            }

            return null;
        }
    }

    private CapturedFrame? TryCaptureDxgi(
        DisplayInfoDto display,
        int maxWidth,
        int timeoutMs,
        bool preferGpuNv12,
        bool skipIfUnchanged,
        out bool unchangedSkip)
    {
        unchangedSkip = false;
        try
        {
            if (_duplication == null || _dxgiDisplayId != display.Id)
            {
                if (!InitDxgiForDisplay(display))
                {
                    // Refresh monitor topology in case resolution/fullscreen-game changed mid-session!
                    var updated = RefreshDisplaysLocked(out bool dispChanged);
                    if (dispChanged)
                    {
                        int actId = _activeDisplayId;
                        _ = Task.Run(() => { try { DisplaysChanged?.Invoke(updated, actId); } catch { } });
                        // Immediate retry with freshly refreshed coordinates!
                        if (InitDxgiForDisplay(_activeDisplaySnapshot))
                        {
                            display = _activeDisplaySnapshot;
                            _dxgiFailureCount = 0;
                        }
                        else
                        {
                            int backoffMs = _dxgiFailureCount++ == 0 ? 300 : (_dxgiFailureCount <= 3 ? 750 : 1800);
                            _nextDxgiRetryUtc = DateTime.UtcNow.AddMilliseconds(backoffMs);
                            return null;
                        }
                    }
                    else
                    {
                        int backoffMs = _dxgiFailureCount++ == 0 ? 350 : (_dxgiFailureCount <= 3 ? 850 : 2000);
                        _nextDxgiRetryUtc = DateTime.UtcNow.AddMilliseconds(backoffMs);
                        return null;
                    }
                }
                else
                {
                    _dxgiFailureCount = 0;
                }
            }

            bool hideCursor = HideCursorInVideo;
            CURSORINFO curInfo = default;
            bool cursorChanged = !hideCursor && PollCursorChanged(out curInfo);
            bool desktopUpdated = false;

            var res = _duplication!.AcquireNextFrame((uint)Math.Max(skipIfUnchanged ? 1 : 0, timeoutMs), out var frameInfo, out var desktopResource);
            if (res == Vortice.DXGI.ResultCode.WaitTimeout)
            {
                if (!_hasValidDesktopGpuFrame)
                    return null; // Wait for first valid desktop frame (or let GDI capture initial frame)

                if (skipIfUnchanged && !cursorChanged)
                {
                    unchangedSkip = true;
                    return null;
                }
            }
            else if (res.Failure || desktopResource == null)
            {
                // DXGI_ERROR_ACCESS_LOST (resolution change, fullscreen game, UAC, monitor hotplug):
                // Immediately refresh display geometry so next capture matches new dimensions instead of getting stuck in GDI!
                ReleaseDxgi();
                var updated = RefreshDisplaysLocked(out bool dispChanged);
                if (dispChanged)
                {
                    int actId = _activeDisplayId;
                    _ = Task.Run(() => { try { DisplaysChanged?.Invoke(updated, actId); } catch { } });
                }
                int retryMs = _dxgiFailureCount++ == 0 ? 250 : (_dxgiFailureCount <= 3 ? 650 : 1500);
                _nextDxgiRetryUtc = DateTime.UtcNow.AddMilliseconds(retryMs);
                return null;
            }
            else
            {
                try
                {
                    if (frameInfo.AccumulatedFrames > 0 || frameInfo.LastPresentTime != 0)
                    {
                        using var desktopTex = desktopResource.QueryInterface<ID3D11Texture2D>();
                        _d3dContext!.CopyResource(_lastDesktopGpuTex!, desktopTex);
                        _hasValidDesktopGpuFrame = true;
                        desktopUpdated = true;
                    }
                    else if (!_hasValidDesktopGpuFrame)
                    {
                        return null;
                    }
                    else if (skipIfUnchanged && !cursorChanged)
                    {
                        unchangedSkip = true;
                        return null;
                    }
                }
                finally
                {
                    desktopResource.Dispose();
                    try { _duplication.ReleaseFrame(); } catch { }
                }
            }

            if (!_hasValidDesktopGpuFrame || _lastDesktopGpuTex == null || _gdiCursorTex == null)
                return null;

            LastFrameHadDesktopOrCursorChange = desktopUpdated || cursorChanged;
            LastFrameWasCachedReuse = false;

            var (outW, outH) = ComputeOutputSize(_dxgiWidth, _dxgiHeight, maxWidth);

            // 1. ULTRA-FAST 3D-SHADER ZERO-COPY GPU NV12 + GPU CURSOR COMPOSITE PATH!
            //    - Runs on 3D shader cores (~0.12ms), ZERO VCN contention with AMD AMF encoder!
            //    - Replaces IDXGISurface1.GetDC() (eliminates 20ms WDDM pipeline drain stall!)
            //    - ZERO-WASTE CACHE: when neither desktop pixels nor cursor changed, reuse the already-converted
            //      NV12 texture directly (0.00ms GPU shader cost, ZERO _context.Flush() WDDM queue stalls!)
            if (preferGpuNv12 && _gpuNv12Converter?.IsReady == true)
            {
                if (!desktopUpdated && !cursorChanged &&
                    _lastShaderNv12Tex != null &&
                    _lastShaderNv12W == outW &&
                    _lastShaderNv12H == outH &&
                    _lastShaderNv12HideCursor == hideCursor)
                {
                    LastFrameWasCachedReuse = true;
                    return new CapturedFrame(
                        bgraData: null,
                        width: outW,
                        height: outH,
                        displayId: display.Id,
                        fromDxgi: true,
                        gpuNv12Texture: _lastShaderNv12Tex,
                        d3dDevice: _d3dDevice);
                }

                bool drawCur = false;
                int curDrawX = 0, curDrawY = 0, curW = 0, curH = 0;
                if (!hideCursor && _gpuCursorCapturer.TryGetLiveCursorBgra(out var snap) && snap.Visible && snap.BgraPixels != null)
                {
                    _gpuNv12Converter.UploadCursorBgra(snap.BgraPixels, snap.Width, snap.Height, snap.Hash);
                    curDrawX = snap.ScreenX - display.Left - snap.HotX;
                    curDrawY = snap.ScreenY - display.Top - snap.HotY;
                    curW = snap.Width;
                    curH = snap.Height;
                    drawCur = true;
                }

                var shaderNv12 = _gpuNv12Converter.Convert(
                    _lastDesktopGpuTex,
                    _dxgiWidth, _dxgiHeight,
                    outW, outH,
                    drawCur, curDrawX, curDrawY, curW, curH);
                if (shaderNv12 != null)
                {
                    _lastShaderNv12Tex = shaderNv12;
                    _lastShaderNv12W = outW;
                    _lastShaderNv12H = outH;
                    _lastShaderNv12HideCursor = hideCursor;
                    return new CapturedFrame(
                        bgraData: null,
                        width: outW,
                        height: outH,
                        displayId: display.Id,
                        fromDxgi: true,
                        gpuNv12Texture: shaderNv12,
                        d3dDevice: _d3dDevice);
                }
            }

            // 2. Legacy VideoProcessor / CPU Readback path (for JPEG 4:4:4 or shader fallback)
            bool useCleanDirect = hideCursor || (curInfo.flags & CURSOR_SHOWING) == 0 || curInfo.hCursor == IntPtr.Zero;
            ID3D11Texture2D activeSourceTex;
            if (useCleanDirect)
            {
                activeSourceTex = _lastDesktopGpuTex;
            }
            else
            {
                _d3dContext!.CopyResource(_gdiCursorTex, _lastDesktopGpuTex);
                DrawCursorViaTinyPatch(_gdiCursorTex, curInfo, display.Left, display.Top);
                activeSourceTex = _gdiCursorTex;
            }

            // Fallback VideoProcessor GPU NV12 (only if 3D shader failed to compile)
            if (preferGpuNv12 && !_vpFailed && _videoDevice != null && _videoContext != null)
            {
                var nv12Tex = ConvertGpuBgraToNv12(useCleanDirect, outW, outH);
                if (nv12Tex != null)
                {
                    return new CapturedFrame(
                        bgraData: null,
                        width: outW,
                        height: outH,
                        displayId: display.Id,
                        fromDxgi: true,
                        gpuNv12Texture: nv12Tex,
                        d3dDevice: _d3dDevice);
                }
            }

            // 3. CPU BGRA READBACK PATH (for JPEG 4:4:4 or Software H.264 fallback)
            ID3D11Texture2D srcForReadback = activeSourceTex;
            int readW = _dxgiWidth;
            int readH = _dxgiHeight;
            if ((outW != _dxgiWidth || outH != _dxgiHeight) && !_vpFailed && _videoDevice != null && _videoContext != null)
            {
                var scaledGpu = ScaleGpuBgra(useCleanDirect, outW, outH);
                if (scaledGpu != null)
                {
                    srcForReadback = scaledGpu;
                    readW = outW;
                    readH = outH;
                }
            }

            var bgra = ReadbackTextureToCpu(srcForReadback, readW, readH);
            if (readW == outW && readH == outH)
                return new CapturedFrame(bgra, outW, outH, display.Id, fromDxgi: true);

            var cpuScaled = DownscaleBgra(bgra, readW, readH, outW, outH);
            return new CapturedFrame(cpuScaled, outW, outH, display.Id, fromDxgi: true);
        }
        catch
        {
            ReleaseDxgi();
            _nextDxgiRetryUtc = DateTime.UtcNow.AddSeconds(2);
            return null;
        }
    }

    private ID3D11Texture2D? ConvertGpuBgraToNv12(bool useCleanDirect, int outW, int outH)
    {
        try
        {
            if (_vp == null || _vpEnum == null || _vpInView == null || _vpInViewClean == null || _vpOutW != outW || _vpOutH != outH)
            {
                ReleaseVideoProcessorNv12();
                var vpDesc = new VideoProcessorContentDescription
                {
                    InputFrameFormat = VideoFrameFormat.Progressive,
                    InputFrameRate = new Rational(120, 1),
                    InputWidth = (uint)_dxgiWidth,
                    InputHeight = (uint)_dxgiHeight,
                    OutputFrameRate = new Rational(120, 1),
                    OutputWidth = (uint)outW,
                    OutputHeight = (uint)outH,
                    Usage = VideoUsage.PlaybackNormal
                };
                _videoDevice!.CreateVideoProcessorEnumerator(ref vpDesc, out _vpEnum).CheckError();
                _videoDevice.CreateVideoProcessor(_vpEnum, 0, out _vp).CheckError();

                var inDesc = new VideoProcessorInputViewDescription
                {
                    FourCC = 0,
                    ViewDimension = VideoProcessorInputViewDimension.Texture2D,
                    Texture2D = new Texture2DVideoProcessorInputView { MipSlice = 0, ArraySlice = 0 }
                };
                _videoDevice.CreateVideoProcessorInputView(_gdiCursorTex!, _vpEnum, inDesc, out _vpInView).CheckError();
                _videoDevice.CreateVideoProcessorInputView(_lastDesktopGpuTex!, _vpEnum, inDesc, out _vpInViewClean).CheckError();

                // 4-slot GPU NV12 texture ring so pipelined encoder & next capture never contend
                var nv12Desc = new Texture2DDescription
                {
                    Width = (uint)outW,
                    Height = (uint)outH,
                    MipLevels = 1,
                    ArraySize = 1,
                    Format = Format.NV12,
                    SampleDescription = new SampleDescription(1, 0),
                    Usage = ResourceUsage.Default,
                    BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource,
                    CPUAccessFlags = CpuAccessFlags.None,
                    MiscFlags = ResourceOptionFlags.None
                };
                var outViewDesc = new VideoProcessorOutputViewDescription
                {
                    ViewDimension = VideoProcessorOutputViewDimension.Texture2D,
                    Texture2D = new Texture2DVideoProcessorOutputView { MipSlice = 0 }
                };
                for (int i = 0; i < _nv12Ring.Length; i++)
                {
                    _nv12Ring[i] = _d3dDevice!.CreateTexture2D(nv12Desc);
                    _videoDevice.CreateVideoProcessorOutputView(_nv12Ring[i]!, _vpEnum, outViewDesc, out _nv12OutViews[i]).CheckError();
                }

                _videoContext!.VideoProcessorSetStreamColorSpace(_vp, 0, new VideoProcessorColorSpace
                {
                    Usage = 0,
                    RGB_Range = 0,       // Full RGB 0..255
                    YCbCr_Matrix = 1,    // BT.709
                    YCbCr_xvYCC = 0,
                    Nominal_Range = 2    // 0..255
                });
                _videoContext.VideoProcessorSetOutputColorSpace(_vp, new VideoProcessorColorSpace
                {
                    Usage = 0,
                    RGB_Range = 1,
                    YCbCr_Matrix = 1,    // BT.709
                    YCbCr_xvYCC = 0,
                    Nominal_Range = 1    // Studio 16..235
                });
                _videoContext.VideoProcessorSetStreamSourceRect(_vp, 0, true, new RawRect(0, 0, _dxgiWidth, _dxgiHeight));
                _videoContext.VideoProcessorSetStreamDestRect(_vp, 0, true, new RawRect(0, 0, outW, outH));
                _videoContext.VideoProcessorSetOutputTargetRect(_vp, true, new RawRect(0, 0, outW, outH));

                _vpOutW = outW;
                _vpOutH = outH;
            }

            int idx = _nv12RingIdx;
            _nv12RingIdx = (_nv12RingIdx + 1) % _nv12Ring.Length;

            var streams = new[]
            {
                new VideoProcessorStream
                {
                    Enable = true,
                    InputSurface = useCleanDirect ? _vpInViewClean! : _vpInView!
                }
            };
            _videoContext!.VideoProcessorBlt(_vp!, _nv12OutViews[idx]!, 0, 1, streams);
            return _nv12Ring[idx];
        }
        catch (Exception ex)
        {
            LastVpError = ex.ToString();
            ReleaseVideoProcessorNv12();
            _vpFailed = true;
            return null;
        }
    }

    private ID3D11Texture2D? ScaleGpuBgra(bool useCleanDirect, int outW, int outH)
    {
        try
        {
            if (_vp == null || _vpEnum == null || _vpInView == null || _vpInViewClean == null || _vpOutW != outW || _vpOutH != outH)
            {
                if (ConvertGpuBgraToNv12(useCleanDirect, outW, outH) == null) return null;
            }
            if (_bgraScaledGpuTex == null || _bgraVpW != outW || _bgraVpH != outH)
            {
                try { _bgraScaledOutView?.Dispose(); } catch { }
                try { _bgraScaledGpuTex?.Dispose(); } catch { }
                _bgraScaledGpuTex = _d3dDevice!.CreateTexture2D(new Texture2DDescription
                {
                    Width = (uint)outW,
                    Height = (uint)outH,
                    MipLevels = 1,
                    ArraySize = 1,
                    Format = Format.B8G8R8A8_UNorm,
                    SampleDescription = new SampleDescription(1, 0),
                    Usage = ResourceUsage.Default,
                    BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource,
                    CPUAccessFlags = CpuAccessFlags.None,
                    MiscFlags = ResourceOptionFlags.None
                });
                var outViewDesc = new VideoProcessorOutputViewDescription
                {
                    ViewDimension = VideoProcessorOutputViewDimension.Texture2D,
                    Texture2D = new Texture2DVideoProcessorOutputView { MipSlice = 0 }
                };
                _videoDevice!.CreateVideoProcessorOutputView(_bgraScaledGpuTex, _vpEnum!, outViewDesc, out _bgraScaledOutView).CheckError();
                _bgraVpW = outW;
                _bgraVpH = outH;
            }

            var streams = new[] { new VideoProcessorStream { Enable = true, InputSurface = useCleanDirect ? _vpInViewClean! : _vpInView! } };
            _videoContext!.VideoProcessorBlt(_vp!, _bgraScaledOutView!, 0, 1, streams);
            return _bgraScaledGpuTex;
        }
        catch
        {
            return null;
        }
    }

    private byte[] ReadbackTextureToCpu(ID3D11Texture2D gpuTex, int w, int h)
    {
        if (_stagingTexture == null || _stagingW != w || _stagingH != h)
        {
            try { _stagingTexture?.Dispose(); } catch { }
            _stagingTexture = _d3dDevice!.CreateTexture2D(new Texture2DDescription
            {
                Width = (uint)w,
                Height = (uint)h,
                MipLevels = 1,
                ArraySize = 1,
                Format = Format.B8G8R8A8_UNorm,
                SampleDescription = new SampleDescription(1, 0),
                Usage = ResourceUsage.Staging,
                BindFlags = BindFlags.None,
                CPUAccessFlags = CpuAccessFlags.Read,
                MiscFlags = ResourceOptionFlags.None
            });
            _stagingW = w;
            _stagingH = h;
        }

        _d3dContext!.CopyResource(_stagingTexture, gpuTex);
        var mapped = _d3dContext.Map(_stagingTexture, 0, MapMode.Read, Vortice.Direct3D11.MapFlags.None);
        try
        {
            int byteSize = w * h * 4;
            if (_lastRawBgra == null || _lastRawBgra.Length != byteSize)
                _lastRawBgra = new byte[byteSize];
            _lastRawW = w;
            _lastRawH = h;

            int dstRowBytes = w * 4;
            int srcPitch = (int)mapped.RowPitch;
            unsafe
            {
                byte* srcPtr = (byte*)mapped.DataPointer;
                fixed (byte* dstPtr = _lastRawBgra)
                {
                    if (srcPitch == dstRowBytes)
                    {
                        Buffer.MemoryCopy(srcPtr, dstPtr, byteSize, byteSize);
                    }
                    else
                    {
                        for (int y = 0; y < h; y++)
                            Buffer.MemoryCopy(srcPtr + (long)y * srcPitch, dstPtr + (long)y * dstRowBytes, dstRowBytes, dstRowBytes);
                    }
                }
            }
            return _lastRawBgra;
        }
        finally
        {
            _d3dContext.Unmap(_stagingTexture, 0);
        }
    }

    private bool PollCursorChanged(out CURSORINFO ci)
    {
        ci = new CURSORINFO { cbSize = Marshal.SizeOf<CURSORINFO>() };
        bool visible = GetCursorInfo(ref ci) && (ci.flags & CURSOR_SHOWING) != 0 && ci.hCursor != IntPtr.Zero;
        bool changed = visible != _lastCursorVisible ||
                       (visible && (ci.ptScreenPos.X != _lastCursorX || ci.ptScreenPos.Y != _lastCursorY || ci.hCursor != _lastCursorHandle));
        _lastCursorVisible = visible;
        if (visible)
        {
            _lastCursorX = ci.ptScreenPos.X;
            _lastCursorY = ci.ptScreenPos.Y;
            _lastCursorHandle = ci.hCursor;
        }
        return changed;
    }

    /// <summary>
    /// Composites the live Windows cursor using a tiny 128x128 GDI scratch patch (64 KB)
    /// instead of locking a 33 MB 4K GDI surface -> eliminates ~8-12ms WDDM GPU stall per frame!
    /// </summary>
    private void DrawCursorViaTinyPatch(ID3D11Texture2D compositeTex, CURSORINFO ci, int originX, int originY)
    {
        if (_cursorPatchTex == null || _d3dContext == null || (ci.flags & CURSOR_SHOWING) == 0 || ci.hCursor == IntPtr.Zero)
            return;

        if (ci.hCursor != _cachedHotCursor)
        {
            _cachedHotCursor = ci.hCursor;
            _cachedHotX = 0;
            _cachedHotY = 0;
            _cursorAniStep = 0;
            _cursorKnownStatic = false;
            _cursorAniLastTickMs = Environment.TickCount64;
            if (GetIconInfo(ci.hCursor, out var iconInfo))
            {
                _cachedHotX = iconInfo.xHotspot;
                _cachedHotY = iconInfo.yHotspot;
                if (iconInfo.hbmColor != IntPtr.Zero) DeleteObject(iconInfo.hbmColor);
                if (iconInfo.hbmMask != IntPtr.Zero) DeleteObject(iconInfo.hbmMask);
            }
        }
        else if (!_cursorKnownStatic)
        {
            long nowMs = Environment.TickCount64;
            if (nowMs - _cursorAniLastTickMs >= 95)
            {
                _cursorAniStep++;
                _cursorAniLastTickMs = nowMs;
            }
        }

        int drawX = ci.ptScreenPos.X - originX - _cachedHotX;
        int drawY = ci.ptScreenPos.Y - originY - _cachedHotY;

        // 128x128 patch clamped strictly inside monitor bounds
        const int patchSize = 128;
        int boxLeft = Math.Clamp(drawX - 8, 0, Math.Max(0, _dxgiWidth - 1));
        int boxTop = Math.Clamp(drawY - 8, 0, Math.Max(0, _dxgiHeight - 1));
        int boxRight = Math.Min(_dxgiWidth, boxLeft + patchSize);
        int boxBottom = Math.Min(_dxgiHeight, boxTop + patchSize);
        int boxW = boxRight - boxLeft;
        int boxH = boxBottom - boxTop;
        if (boxW <= 0 || boxH <= 0) return;

        try
        {
            var srcBox = new Vortice.Mathematics.Box(boxLeft, boxTop, 0, boxRight, boxBottom, 1);
            _d3dContext.CopySubresourceRegion(_cursorPatchTex, 0, 0, 0, 0, compositeTex, 0, srcBox);

            using var surface1 = _cursorPatchTex.QueryInterface<IDXGISurface1>();
            IntPtr hdc = surface1.GetDC(false);
            try
            {
                if (!DrawIconEx(hdc, drawX - boxLeft, drawY - boxTop, ci.hCursor, 0, 0, (int)_cursorAniStep, IntPtr.Zero, DI_NORMAL))
                {
                    if (_cursorAniStep == 1) _cursorKnownStatic = true;
                    _cursorAniStep = 0;
                    DrawIconEx(hdc, drawX - boxLeft, drawY - boxTop, ci.hCursor, 0, 0, 0, IntPtr.Zero, DI_NORMAL);
                }
            }
            finally
            {
                surface1.ReleaseDC(null);
            }

            var patchBack = new Vortice.Mathematics.Box(0, 0, 0, boxW, boxH, 1);
            _d3dContext.CopySubresourceRegion(compositeTex, 0, (uint)boxLeft, (uint)boxTop, 0, _cursorPatchTex, 0, patchBack);
        }
        catch { }
    }

    private bool InitDxgiForDisplay(DisplayInfoDto display)
    {
        ReleaseDxgi();
        try
        {
            using var factory = DXGI.CreateDXGIFactory1<IDXGIFactory1>();
            // Pass 0: exact virtual-desktop geometry match; Pass 1: fallback to active/first attached output
            // (eliminates permanent GDI fallback after fullscreen game / Match-Phone-Resolution mode changes!)
            for (int pass = 0; pass < 2; pass++)
            {
                int attachedCounter = 0;
                for (uint adapterIdx = 0; factory.EnumAdapters1(adapterIdx, out var adapter).Success; adapterIdx++)
                {
                    using (adapter)
                    {
                        for (uint outIdx = 0; adapter.EnumOutputs(outIdx, out var output).Success; outIdx++)
                        {
                            using (output)
                            {
                                var desc = output.Description;
                                if (!desc.AttachedToDesktop) continue;
                                var r = desc.DesktopCoordinates;
                                int w = r.Right - r.Left;
                                int h = r.Bottom - r.Top;
                                if (w <= 0 || h <= 0) continue;

                                bool exactMatch = r.Left == display.Left && r.Top == display.Top && w == display.Width && h == display.Height;
                                bool fallbackMatch = pass == 1 && (attachedCounter == display.Id || (display.IsPrimary && r.Left == 0 && r.Top == 0) || attachedCounter == 0);
                                attachedCounter++;
                                if (!exactMatch && !fallbackMatch) continue;

                                try
                                {
                                    var adDesc = adapter.Description1;
                                    ActiveGpuVendorId = adDesc.VendorId;
                                    ActiveGpuName = adDesc.Description?.Trim() ?? string.Empty;
                                }
                                catch { }

                                var levels = new[] { FeatureLevel.Level_11_1, FeatureLevel.Level_11_0, FeatureLevel.Level_10_1 };
                                var hr = D3D11.D3D11CreateDevice(
                                    adapter,
                                    DriverType.Unknown,
                                    DeviceCreationFlags.BgraSupport | DeviceCreationFlags.VideoSupport,
                                    levels,
                                    out _d3dDevice,
                                    out _,
                                    out _d3dContext);
                                if (hr.Failure || _d3dDevice == null || _d3dContext == null)
                                {
                                    ReleaseDxgi();
                                    return false;
                                }

                                // CRITICAL for Async MediaFoundation & 2-Thread Native AMF sharing this D3D11 device!
                                try
                                {
                                    using var mt = _d3dDevice.QueryInterface<ID3D11Multithread>();
                                    mt.SetMultithreadProtected(true);
                                }
                                catch { }

                                // Request highest real-time WDDM GPU scheduling priority (+7) so 120/144fps capture & AMF encode
                                // win GPU/VCN scheduling ahead of background apps (Wallpaper Engine, browser, overlays, etc.)!
                                try
                                {
                                    using var dxgiDev = _d3dDevice.QueryInterface<IDXGIDevice>();
                                    dxgiDev.GPUThreadPriority = 7;
                                }
                                catch { }

                                try
                                {
                                    _videoDevice = _d3dDevice.QueryInterface<ID3D11VideoDevice>();
                                    _videoContext = _d3dContext.QueryInterface<ID3D11VideoContext>();
                                    _vpFailed = false;
                                }
                                catch
                                {
                                    _vpFailed = true;
                                }

                                using var output1 = output.QueryInterface<IDXGIOutput1>();
                                _duplication = output1.DuplicateOutput(_d3dDevice);
                                _dxgiWidth = w;
                                _dxgiHeight = h;
                                _dxgiDisplayId = display.Id;
                                _hasValidDesktopGpuFrame = false;

                                if (fallbackMatch && (w != display.Width || h != display.Height || r.Left != display.Left || r.Top != display.Top))
                                {
                                    _activeDisplaySnapshot = new DisplayInfoDto
                                    {
                                        Id = display.Id,
                                        Name = display.Name,
                                        Left = r.Left,
                                        Top = r.Top,
                                        Width = w,
                                        Height = h,
                                        IsPrimary = display.IsPrimary
                                    };
                                }

                                _lastDesktopGpuTex = _d3dDevice.CreateTexture2D(new Texture2DDescription
                                {
                                    Width = (uint)w,
                                    Height = (uint)h,
                                    MipLevels = 1,
                                    ArraySize = 1,
                                    Format = Format.B8G8R8A8_UNorm,
                                    SampleDescription = new SampleDescription(1, 0),
                                    Usage = ResourceUsage.Default,
                                    // CRITICAL: AMD D3D11 VideoProcessorInputView requires RenderTarget | ShaderResource on BGRA textures!
                                    // Missing RenderTarget caused E_INVALIDARG (0x80070057) -> silent CPU readback fallback!
                                    BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource,
                                    CPUAccessFlags = CpuAccessFlags.None,
                                    MiscFlags = ResourceOptionFlags.None
                                });

                                _gdiCursorTex = _d3dDevice.CreateTexture2D(new Texture2DDescription
                                {
                                    Width = (uint)w,
                                    Height = (uint)h,
                                    MipLevels = 1,
                                    ArraySize = 1,
                                    Format = Format.B8G8R8A8_UNorm,
                                    SampleDescription = new SampleDescription(1, 0),
                                    Usage = ResourceUsage.Default,
                                    BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource,
                                    CPUAccessFlags = CpuAccessFlags.None,
                                    MiscFlags = ResourceOptionFlags.None // Keeps full AMD/NVIDIA DCC hardware compression!
                                });

                                _cursorPatchTex = _d3dDevice.CreateTexture2D(new Texture2DDescription
                                {
                                    Width = 128,
                                    Height = 128,
                                    MipLevels = 1,
                                    ArraySize = 1,
                                    Format = Format.B8G8R8A8_UNorm,
                                    SampleDescription = new SampleDescription(1, 0),
                                    Usage = ResourceUsage.Default,
                                    BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource,
                                    CPUAccessFlags = CpuAccessFlags.None,
                                    MiscFlags = ResourceOptionFlags.GdiCompatible
                                });

                                _gpuNv12Converter = new GpuNv12Converter(_d3dDevice, _d3dContext);
                                if (!_gpuNv12Converter.IsReady)
                                    LastVpError = $"GpuShader: {_gpuNv12Converter.LastError}";

                                return true;
                            }
                        }
                    }
                }
            }
        }
        catch
        {
            ReleaseDxgi();
        }
        return false;
    }

    private bool TryCaptureGdi(DisplayInfoDto display, out byte[]? bgra, out int width, out int height)
    {
        bgra = null;
        width = display.Width;
        height = display.Height;

        try
        {
            if (_gdiBitmap == null || _gdiW != width || _gdiH != height)
            {
                _gdiBitmap?.Dispose();
                _gdiBitmap = new Bitmap(width, height, PixelFormat.Format32bppArgb);
                _gdiW = width;
                _gdiH = height;
            }

            using (var g = Graphics.FromImage(_gdiBitmap))
            {
                IntPtr dstHdc = g.GetHdc();
                IntPtr srcHdc = GetDC(IntPtr.Zero);
                try
                {
                    BitBlt(dstHdc, 0, 0, width, height, srcHdc, display.Left, display.Top, SRCCOPY | CAPTUREBLT);
                    if (!HideCursorInVideo) DrawCursorOntoHdc(dstHdc, display.Left, display.Top);
                }
                finally
                {
                    ReleaseDC(IntPtr.Zero, srcHdc);
                    g.ReleaseHdc(dstHdc);
                }
            }

            var rect = new Rectangle(0, 0, width, height);
            var data = _gdiBitmap.LockBits(rect, ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
            try
            {
                int byteSize = width * height * 4;
                if (_lastRawBgra == null || _lastRawBgra.Length != byteSize)
                    _lastRawBgra = new byte[byteSize];
                _lastRawW = width;
                _lastRawH = height;

                int rowBytes = width * 4;
                unsafe
                {
                    byte* src = (byte*)data.Scan0;
                    fixed (byte* dst = _lastRawBgra)
                    {
                        if (data.Stride == rowBytes)
                        {
                            Buffer.MemoryCopy(src, dst, byteSize, byteSize);
                        }
                        else
                        {
                            for (int y = 0; y < height; y++)
                                Buffer.MemoryCopy(src + (long)y * data.Stride, dst + (long)y * rowBytes, rowBytes, rowBytes);
                        }
                    }
                }
                bgra = _lastRawBgra;
                return true;
            }
            finally
            {
                _gdiBitmap.UnlockBits(data);
            }
        }
        catch
        {
            return false;
        }
    }

    private static void DrawCursorOntoHdc(IntPtr hdc, int originX, int originY)
    {
        var ci = new CURSORINFO { cbSize = Marshal.SizeOf<CURSORINFO>() };
        if (!GetCursorInfo(ref ci) || (ci.flags & CURSOR_SHOWING) == 0 || ci.hCursor == IntPtr.Zero)
            return;

        int hotX = 0, hotY = 0;
        if (GetIconInfo(ci.hCursor, out var iconInfo))
        {
            hotX = iconInfo.xHotspot;
            hotY = iconInfo.yHotspot;
            if (iconInfo.hbmColor != IntPtr.Zero) DeleteObject(iconInfo.hbmColor);
            if (iconInfo.hbmMask != IntPtr.Zero) DeleteObject(iconInfo.hbmMask);
        }

        DrawIconEx(hdc, ci.ptScreenPos.X - originX - hotX, ci.ptScreenPos.Y - originY - hotY, ci.hCursor, 0, 0, 0, IntPtr.Zero, DI_NORMAL);
    }

    private byte[] DownscaleBgra(byte[] src, int srcW, int srcH, int dstW, int dstH)
    {
        int outSize = dstW * dstH * 4;
        if (_scaledBuffer == null || _scaledBuffer.Length != outSize)
            _scaledBuffer = new byte[outSize];

        var dst = _scaledBuffer;
        Parallel.For(0, dstH, y =>
        {
            unsafe
            {
                fixed (byte* pSrc = src)
                fixed (byte* pDst = dst)
                {
                    float fy = (y + 0.5f) * srcH / dstH - 0.5f;
                    int y0 = Math.Clamp((int)fy, 0, srcH - 1);
                    int y1 = Math.Min(y0 + 1, srcH - 1);
                    int wy = Math.Max(0, (int)((fy - y0) * 256f));
                    int iwy = 256 - wy;

                    byte* row0 = pSrc + (long)y0 * srcW * 4;
                    byte* row1 = pSrc + (long)y1 * srcW * 4;
                    byte* outRow = pDst + (long)y * dstW * 4;

                    float xRatio = (float)srcW / dstW;
                    for (int x = 0; x < dstW; x++)
                    {
                        float fx = (x + 0.5f) * xRatio - 0.5f;
                        int x0 = Math.Clamp((int)fx, 0, srcW - 1);
                        int x1 = Math.Min(x0 + 1, srcW - 1);
                        int wx = Math.Max(0, (int)((fx - x0) * 256f));
                        int iwx = 256 - wx;

                        byte* p00 = row0 + x0 * 4;
                        byte* p10 = row0 + x1 * 4;
                        byte* p01 = row1 + x0 * 4;
                        byte* p11 = row1 + x1 * 4;

                        byte* o = outRow + x * 4;
                        o[0] = (byte)((p00[0] * iwx * iwy + p10[0] * wx * iwy + p01[0] * iwx * wy + p11[0] * wx * wy) >> 16);
                        o[1] = (byte)((p00[1] * iwx * iwy + p10[1] * wx * iwy + p01[1] * iwx * wy + p11[1] * wx * wy) >> 16);
                        o[2] = (byte)((p00[2] * iwx * iwy + p10[2] * wx * iwy + p01[2] * iwx * wy + p11[2] * wx * wy) >> 16);
                        o[3] = 255;
                    }
                }
            }
        });
        return dst;
    }

    private void ReleaseVideoProcessorNv12()
    {
        for (int i = 0; i < _nv12Ring.Length; i++)
        {
            try { _nv12OutViews[i]?.Dispose(); } catch { }
            try { _nv12Ring[i]?.Dispose(); } catch { }
            _nv12OutViews[i] = null;
            _nv12Ring[i] = null;
        }
        try { _bgraScaledOutView?.Dispose(); } catch { }
        try { _bgraScaledGpuTex?.Dispose(); } catch { }
        try { _vpInViewClean?.Dispose(); } catch { }
        try { _vpInView?.Dispose(); } catch { }
        try { _vp?.Dispose(); } catch { }
        try { _vpEnum?.Dispose(); } catch { }
        _bgraScaledOutView = null;
        _bgraScaledGpuTex = null;
        _vpInViewClean = null;
        _vpInView = null;
        _vp = null;
        _vpEnum = null;
        _vpOutW = 0;
        _vpOutH = 0;
        _bgraVpW = 0;
        _bgraVpH = 0;
    }

    private void ReleaseDxgi()
    {
        _lastShaderNv12Tex = null;
        _lastShaderNv12W = 0;
        _lastShaderNv12H = 0;
        try { _gpuNv12Converter?.Dispose(); } catch { }
        _gpuNv12Converter = null;
        ReleaseVideoProcessorNv12();
        try { _stagingTexture?.Dispose(); } catch { }
        try { _cursorPatchTex?.Dispose(); } catch { }
        try { _gdiCursorTex?.Dispose(); } catch { }
        try { _lastDesktopGpuTex?.Dispose(); } catch { }
        try { _duplication?.Dispose(); } catch { }
        try { _videoContext?.Dispose(); } catch { }
        try { _videoDevice?.Dispose(); } catch { }
        try { _d3dContext?.Dispose(); } catch { }
        try { _d3dDevice?.Dispose(); } catch { }
        _stagingTexture = null;
        _cursorPatchTex = null;
        _gdiCursorTex = null;
        _lastDesktopGpuTex = null;
        _duplication = null;
        _videoContext = null;
        _videoDevice = null;
        _d3dContext = null;
        _d3dDevice = null;
        _dxgiDisplayId = -1;
        _stagingW = 0;
        _stagingH = 0;
        _hasValidDesktopGpuFrame = false;
    }

    public void Dispose()
    {
        lock (_sync)
        {
            ReleaseDxgi();
            _gpuCursorCapturer.Dispose();
            _gdiBitmap?.Dispose();
            _gdiBitmap = null;
        }
    }

    private static DisplayInfoDto CloneDisplay(DisplayInfoDto d) => new()
    {
        Id = d.Id, Name = d.Name, Left = d.Left, Top = d.Top, Width = d.Width, Height = d.Height, IsPrimary = d.IsPrimary
    };

    private static List<DisplayInfoDto> EnumerateMonitorsWin32()
    {
        var results = new List<DisplayInfoDto>();
        int idx = 0;
        EnumDisplayMonitors(IntPtr.Zero, IntPtr.Zero, (IntPtr hMon, IntPtr hdc, ref RECT lprc, IntPtr data) =>
        {
            var mi = new MONITORINFOEX { cbSize = Marshal.SizeOf<MONITORINFOEX>() };
            if (GetMonitorInfo(hMon, ref mi))
            {
                bool isPrimary = (mi.dwFlags & 1) != 0;
                int w = mi.rcMonitor.Right - mi.rcMonitor.Left;
                int h = mi.rcMonitor.Bottom - mi.rcMonitor.Top;
                results.Add(new DisplayInfoDto
                {
                    Id = idx,
                    Name = isPrimary ? $"显示器 {idx + 1} (主屏)" : $"显示器 {idx + 1}",
                    Left = mi.rcMonitor.Left,
                    Top = mi.rcMonitor.Top,
                    Width = w,
                    Height = h,
                    IsPrimary = isPrimary
                });
                idx++;
            }
            return true;
        }, IntPtr.Zero);
        return results;
    }

    private const int SRCCOPY = 0x00CC0020;
    private const int CAPTUREBLT = 0x40000000;
    private const int CURSOR_SHOWING = 0x00000001;
    private const int DI_NORMAL = 0x0003;

    private delegate bool MonitorEnumProc(IntPtr hMonitor, IntPtr hdcMonitor, ref RECT lprcMonitor, IntPtr dwData);

    [DllImport("user32.dll")] private static extern bool EnumDisplayMonitors(IntPtr hdc, IntPtr lprcClip, MonitorEnumProc lpfnEnum, IntPtr dwData);
    [DllImport("user32.dll", CharSet = CharSet.Auto)] private static extern bool GetMonitorInfo(IntPtr hMonitor, ref MONITORINFOEX lpmi);
    [DllImport("user32.dll")] private static extern int GetSystemMetrics(int nIndex);
    [DllImport("user32.dll")] private static extern IntPtr GetDC(IntPtr hWnd);
    [DllImport("user32.dll")] private static extern int ReleaseDC(IntPtr hWnd, IntPtr hDC);
    [DllImport("gdi32.dll")] private static extern bool BitBlt(IntPtr hdcDest, int xDest, int yDest, int width, int height, IntPtr hdcSrc, int xSrc, int ySrc, int rop);
    [DllImport("user32.dll")] private static extern bool GetCursorInfo(ref CURSORINFO pci);
    [DllImport("user32.dll")] private static extern bool GetIconInfo(IntPtr hIcon, out ICONINFO piconinfo);
    [DllImport("user32.dll")] private static extern bool DrawIconEx(IntPtr hdc, int xLeft, int yTop, IntPtr hIcon, int cxWidth, int cyHeight, int istepIfAniCur, IntPtr hbrFlickerFreeDraw, int diFlags);
    [DllImport("gdi32.dll")] private static extern bool DeleteObject(IntPtr hObject);

    [StructLayout(LayoutKind.Sequential)] private struct RECT { public int Left, Top, Right, Bottom; }
    [StructLayout(LayoutKind.Sequential)] private struct POINT { public int X, Y; }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Auto)]
    private struct MONITORINFOEX
    {
        public int cbSize;
        public RECT rcMonitor;
        public RECT rcWork;
        public uint dwFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string szDevice;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct CURSORINFO
    {
        public int cbSize;
        public int flags;
        public IntPtr hCursor;
        public POINT ptScreenPos;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ICONINFO
    {
        public bool fIcon;
        public int xHotspot;
        public int yHotspot;
        public IntPtr hbmMask;
        public IntPtr hbmColor;
    }
}
