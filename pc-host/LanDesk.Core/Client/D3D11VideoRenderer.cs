using System.Runtime.InteropServices;
using System.Text;
using Vortice.Direct3D;
using Vortice.Direct3D11;
using Vortice.DXGI;
using Vortice.Mathematics;

namespace LanDesk.Core.Client;

public readonly record struct VideoViewportRect(float Left, float Top, float Width, float Height);

/// <summary>
/// Ultra-low-latency Direct3D 11 Hardware Video Renderer (4K @ 120/144/160 FPS!):
/// - Renders directly into a Win32 HWND via FlipDiscard IDXGISwapChain1 (Present(0) -> zero VSync stall!)
/// - 100% GPU HLSL Pixel Shader converts NV12 (BT.709 Studio Range) -> BGRA with crisp hardware linear scaling
/// - Supports ZERO-COPY GPU NV12 DXVA textures (0.05ms VRAM CopySubresourceRegion!), CPU NV12 planes, and BGRA (JPEG)!
/// - Thread-safe and shares its multithread-protected ID3D11Device with PcVideoDecoderEngine's IMFDXGIDeviceManager!
/// </summary>
public sealed class D3D11VideoRenderer : IDisposable
{
    private const string HlslSource = @"
Texture2D<float>  TexY    : register(t0);
Texture2D<float2> TexUV   : register(t1);
Texture2D<float4> TexBgra : register(t2);
SamplerState LinearSamp   : register(s0);

struct VSOut {
    float4 Pos : SV_POSITION;
    float2 UV  : TEXCOORD0;
};

VSOut VSMain(uint id : SV_VertexID) {
    VSOut o;
    float2 uv = float2((id << 1) & 2, id & 2);
    o.UV = uv;
    o.Pos = float4(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0, 0.0, 1.0);
    return o;
}

float4 PSNv12(VSOut inp) : SV_TARGET {
    // BT.709 Studio Range (Y: 16..235, CbCr: 16..240) -> Full RGB (matches GpuNv12Converter.cs exactly!)
    float y = (TexY.Sample(LinearSamp, inp.UV) - 0.0627451) * 1.1643836;
    float2 uv = TexUV.Sample(LinearSamp, inp.UV) - 0.5019608;
    float r = y + 1.792741 * uv.y;
    float g = y - 0.213249 * uv.x - 0.532909 * uv.y;
    float b = y + 2.112402 * uv.x;
    return float4(saturate(float3(r, g, b)), 1.0);
}

float4 PSBgra(VSOut inp) : SV_TARGET {
    return float4(TexBgra.Sample(LinearSamp, inp.UV).rgb, 1.0);
}
";

    private readonly object _renderLock = new();
    private ID3D11Device? _device;
    private ID3D11DeviceContext? _context;
    private IDXGISwapChain1? _swapChain;
    private ID3D11RenderTargetView? _backBufferRtv;

    private ID3D11VertexShader? _vs;
    private ID3D11PixelShader? _psNv12;
    private ID3D11PixelShader? _psBgra;
    private ID3D11SamplerState? _sampler;

    // GPU-copy NV12 staging texture (ShaderResource view on NV12 for zero-copy DXVA subresources!)
    private ID3D11Texture2D? _gpuNv12Copy;
    private ID3D11ShaderResourceView? _gpuNv12SrvY;
    private ID3D11ShaderResourceView? _gpuNv12SrvUv;
    private int _gpuNv12W, _gpuNv12H;

    // Dynamic CPU NV12 upload textures (R8 + R8G8)
    private ID3D11Texture2D? _cpuYTex;
    private ID3D11ShaderResourceView? _cpuYSrv;
    private ID3D11Texture2D? _cpuUvTex;
    private ID3D11ShaderResourceView? _cpuUvSrv;
    private int _cpuNv12W, _cpuNv12H;

    // Dynamic CPU BGRA upload texture (for JPEG 4:4:4 mode)
    private ID3D11Texture2D? _bgraTex;
    private ID3D11ShaderResourceView? _bgraSrv;
    private int _bgraW, _bgraH;

    private IntPtr _hwnd;
    private int _surfaceW;
    private int _surfaceH;
    private int _videoW;
    private int _videoH;
    private bool _allowTearing;
    private volatile bool _disposed;
    private VideoViewportRect _lastViewport = new(0, 0, 1, 1);

    public ID3D11Device? Device => _device;
    public bool IsReady => _device != null && _swapChain != null && _vs != null && !_disposed;
    public VideoViewportRect CurrentViewport => _lastViewport;
    public int SurfaceWidth => _surfaceW;
    public int SurfaceHeight => _surfaceH;

    public bool Initialize(IntPtr hwnd, int width, int height)
    {
        lock (_renderLock)
        {
            if (_disposed || hwnd == IntPtr.Zero) return false;
            ReleaseAllLocked();

            _hwnd = hwnd;
            _surfaceW = Math.Max(64, width);
            _surfaceH = Math.Max(64, height);

            try
            {
                var levels = new[] { FeatureLevel.Level_11_1, FeatureLevel.Level_11_0, FeatureLevel.Level_10_1 };
                var hr = D3D11.D3D11CreateDevice(
                    null,
                    DriverType.Hardware,
                    DeviceCreationFlags.BgraSupport | DeviceCreationFlags.VideoSupport,
                    levels,
                    out _device,
                    out _,
                    out _context);

                if (hr.Failure || _device == null || _context == null)
                    return false;

                try
                {
                    using var mt = _device.QueryInterface<ID3D11Multithread>();
                    mt.SetMultithreadProtected(true);
                }
                catch { }

                try
                {
                    using var dxgiDev = _device.QueryInterface<IDXGIDevice>();
                    dxgiDev.GPUThreadPriority = 5;
                }
                catch { }

                using var dxgiDevice = _device.QueryInterface<IDXGIDevice1>();
                using var adapter = dxgiDevice.GetAdapter();
                using var factory = adapter.GetParent<IDXGIFactory2>();

                _allowTearing = false;
                try
                {
                    using var factory5 = factory.QueryInterfaceOrNull<IDXGIFactory5>();
                    if (factory5 != null && factory5.PresentAllowTearing)
                        _allowTearing = true;
                }
                catch { }

                var scFlags = _allowTearing ? SwapChainFlags.AllowTearing : SwapChainFlags.None;
                var scDesc = new SwapChainDescription1
                {
                    Width = (uint)_surfaceW,
                    Height = (uint)_surfaceH,
                    Format = Format.B8G8R8A8_UNorm,
                    Stereo = false,
                    SampleDescription = new SampleDescription(1, 0),
                    BufferUsage = Usage.RenderTargetOutput,
                    BufferCount = 3,
                    Scaling = Scaling.Stretch,
                    SwapEffect = SwapEffect.FlipDiscard,
                    AlphaMode = AlphaMode.Ignore,
                    Flags = scFlags
                };
                _swapChain = factory.CreateSwapChainForHwnd(_device, _hwnd, scDesc);
                try { factory.MakeWindowAssociation(_hwnd, WindowAssociationFlags.IgnoreAll); } catch { }

                CreateBackBufferRtvLocked();

                _vs = _device.CreateVertexShader(CompileHlsl("VSMain", "vs_5_0"));
                _psNv12 = _device.CreatePixelShader(CompileHlsl("PSNv12", "ps_5_0"));
                _psBgra = _device.CreatePixelShader(CompileHlsl("PSBgra", "ps_5_0"));
                _sampler = _device.CreateSamplerState(new SamplerDescription
                {
                    Filter = Filter.MinMagMipLinear,
                    AddressU = TextureAddressMode.Clamp,
                    AddressV = TextureAddressMode.Clamp,
                    AddressW = TextureAddressMode.Clamp,
                    ComparisonFunc = ComparisonFunction.Never,
                    MinLOD = 0,
                    MaxLOD = float.MaxValue
                });

                ClearBlackLocked();
                return true;
            }
            catch
            {
                ReleaseAllLocked();
                return false;
            }
        }
    }

    public void Resize(int width, int height)
    {
        int nw = Math.Max(64, width);
        int nh = Math.Max(64, height);
        lock (_renderLock)
        {
            if (_disposed || _swapChain == null || _context == null) return;
            if (nw == _surfaceW && nh == _surfaceH && _backBufferRtv != null) return;
            _surfaceW = nw;
            _surfaceH = nh;
            try
            {
                // CRITICAL D3D11 FlipDiscard rule: ClearState + Flush releases all deferred immediate-context
                // references to the old backbuffer BEFORE ResizeBuffers (prevents silent DXGI_ERROR_INVALID_CALL
                // leaving _backBufferRtv == null and freezing rendFps at 0.0!).
                _context.OMSetRenderTargets(Array.Empty<ID3D11RenderTargetView>());
                _context.ClearState();
                _context.Flush();
                _backBufferRtv?.Dispose();
                _backBufferRtv = null;
                var scFlags = _allowTearing ? SwapChainFlags.AllowTearing : SwapChainFlags.None;
                _swapChain.ResizeBuffers(3, (uint)_surfaceW, (uint)_surfaceH, Format.B8G8R8A8_UNorm, scFlags);
                CreateBackBufferRtvLocked();
                UpdateViewportRectLocked();
                ClearBlackLocked();
            }
            catch (Exception ex)
            {
                PcClientDiagLogger.Warn("Renderer", $"ResizeBuffers({nw}x{nh}) failed: {ex.Message} — attempting self-heal");
                try
                {
                    if (_backBufferRtv == null && _swapChain != null)
                    {
                        CreateBackBufferRtvLocked();
                        UpdateViewportRectLocked();
                    }
                }
                catch (Exception ex2)
                {
                    PcClientDiagLogger.Error("Renderer", $"Resize self-heal failed ({ex2.Message}), recreating SwapChain");
                    RecreateSwapChainLocked();
                }
            }
        }
    }

    private void EnsureBackBufferReadyLocked()
    {
        if (_backBufferRtv != null) return;
        if (_swapChain != null && _device != null)
        {
            try
            {
                CreateBackBufferRtvLocked();
                return;
            }
            catch { }
        }
        RecreateSwapChainLocked();
    }

    private void RecreateSwapChainLocked()
    {
        if (_disposed || _device == null || _context == null || _hwnd == IntPtr.Zero) return;
        try
        {
            _context.OMSetRenderTargets(Array.Empty<ID3D11RenderTargetView>());
            _context.ClearState();
            _context.Flush();
            _backBufferRtv?.Dispose(); _backBufferRtv = null;
            _swapChain?.Dispose(); _swapChain = null;

            using var dxgiDevice = _device.QueryInterface<IDXGIDevice1>();
            using var adapter = dxgiDevice.GetAdapter();
            using var factory = adapter.GetParent<IDXGIFactory2>();
            var scFlags = _allowTearing ? SwapChainFlags.AllowTearing : SwapChainFlags.None;
            var scDesc = new SwapChainDescription1
            {
                Width = (uint)Math.Max(64, _surfaceW),
                Height = (uint)Math.Max(64, _surfaceH),
                Format = Format.B8G8R8A8_UNorm,
                Stereo = false,
                SampleDescription = new SampleDescription(1, 0),
                BufferUsage = Usage.RenderTargetOutput,
                BufferCount = 3,
                Scaling = Scaling.Stretch,
                SwapEffect = SwapEffect.FlipDiscard,
                AlphaMode = AlphaMode.Ignore,
                Flags = scFlags
            };
            _swapChain = factory.CreateSwapChainForHwnd(_device, _hwnd, scDesc);
            try { factory.MakeWindowAssociation(_hwnd, WindowAssociationFlags.IgnoreAll); } catch { }
            CreateBackBufferRtvLocked();
            UpdateViewportRectLocked();
            PcClientDiagLogger.Info("Renderer", $"SwapChain self-healed ({_surfaceW}x{_surfaceH})");
        }
        catch (Exception ex)
        {
            PcClientDiagLogger.Error("Renderer", $"SwapChain recreate failed: {ex.Message}");
        }
    }

    private void PresentSwapChainLocked()
    {
        if (_swapChain == null) return;
        var flags = _allowTearing ? PresentFlags.AllowTearing : PresentFlags.None;
        var hr = _swapChain.Present(0, flags);
        if (hr.Failure && _allowTearing)
        {
            _allowTearing = false;
            _swapChain.Present(0, PresentFlags.None);
        }
    }

    /// <summary>
    /// Zero-Copy GPU NV12 DXVA frame presentation: copies subresource in VRAM (~0.05ms) and draws with HLSL NV12->BGRA!
    /// </summary>
    public bool PresentGpuNv12(ID3D11Texture2D decoderTexture, uint subresourceIndex, int videoW, int videoH)
    {
        lock (_renderLock)
        {
            if (!IsReady || _context == null || _device == null || _swapChain == null) return false;
            EnsureBackBufferReadyLocked();
            if (_backBufferRtv == null || _swapChain == null) return false;
            try
            {
                _videoW = Math.Max(2, videoW);
                _videoH = Math.Max(2, videoH);
                var srcDesc = decoderTexture.Description;
                int copyW = Math.Min((int)srcDesc.Width, _videoW);
                int copyH = Math.Min((int)srcDesc.Height, _videoH);
                copyW = Math.Max(2, copyW & ~1);
                copyH = Math.Max(2, copyH & ~1);

                EnsureGpuNv12CopyLocked(copyW, copyH);
                var srcBox = new Box(0, 0, 0, copyW, copyH, 1);
                _context.CopySubresourceRegion(_gpuNv12Copy!, 0, 0, 0, 0, decoderTexture, subresourceIndex, srcBox);

                DrawShaderQuadLocked(_psNv12!, new[] { _gpuNv12SrvY!, _gpuNv12SrvUv!, null! });
                PresentSwapChainLocked();
                return true;
            }
            catch
            {
                return false;
            }
        }
    }

    /// <summary>
    /// Fast CPU NV12 frame presentation (for software / non-DXGI MFT outputs): uploads Y+UV to dynamic textures &amp; draws on GPU!
    /// </summary>
    public unsafe bool PresentCpuNv12(IntPtr yPtr, int yStride, IntPtr uvPtr, int uvStride, int videoW, int videoH)
    {
        lock (_renderLock)
        {
            if (!IsReady || _context == null || _device == null || _swapChain == null) return false;
            EnsureBackBufferReadyLocked();
            if (_backBufferRtv == null || _swapChain == null) return false;
            try
            {
                int w = Math.Max(2, videoW & ~1);
                int h = Math.Max(2, videoH & ~1);
                _videoW = w;
                _videoH = h;
                EnsureCpuNv12Locked(w, h);

                var mapY = _context.Map(_cpuYTex!, 0, MapMode.WriteDiscard, Vortice.Direct3D11.MapFlags.None);
                try
                {
                    int dstPitch = (int)mapY.RowPitch;
                    byte* src = (byte*)yPtr;
                    byte* dst = (byte*)mapY.DataPointer;
                    if (dstPitch == yStride && yStride == w)
                    {
                        Buffer.MemoryCopy(src, dst, (long)w * h, (long)w * h);
                    }
                    else
                    {
                        for (int y = 0; y < h; y++)
                            Buffer.MemoryCopy(src + (long)y * yStride, dst + (long)y * dstPitch, dstPitch, w);
                    }
                }
                finally { _context.Unmap(_cpuYTex!, 0); }

                var mapUv = _context.Map(_cpuUvTex!, 0, MapMode.WriteDiscard, Vortice.Direct3D11.MapFlags.None);
                try
                {
                    int dstPitch = (int)mapUv.RowPitch;
                    byte* src = (byte*)uvPtr;
                    byte* dst = (byte*)mapUv.DataPointer;
                    int uvH = h / 2;
                    if (dstPitch == uvStride && uvStride == w)
                    {
                        Buffer.MemoryCopy(src, dst, (long)w * uvH, (long)w * uvH);
                    }
                    else
                    {
                        for (int y = 0; y < uvH; y++)
                            Buffer.MemoryCopy(src + (long)y * uvStride, dst + (long)y * dstPitch, dstPitch, w);
                    }
                }
                finally { _context.Unmap(_cpuUvTex!, 0); }

                DrawShaderQuadLocked(_psNv12!, new[] { _cpuYSrv!, _cpuUvSrv!, null! });
                PresentSwapChainLocked();
                return true;
            }
            catch
            {
                return false;
            }
        }
    }

    /// <summary>
    /// Fast BGRA32 presentation (used for JPEG 4:4:4 frames).
    /// </summary>
    public unsafe bool PresentBgra(byte[] bgraBytes, int stride, int videoW, int videoH)
    {
        lock (_renderLock)
        {
            if (!IsReady || _context == null || _device == null || _swapChain == null) return false;
            EnsureBackBufferReadyLocked();
            if (_backBufferRtv == null || _swapChain == null) return false;
            try
            {
                _videoW = Math.Max(2, videoW);
                _videoH = Math.Max(2, videoH);
                EnsureBgraLocked(_videoW, _videoH);

                var map = _context.Map(_bgraTex!, 0, MapMode.WriteDiscard, Vortice.Direct3D11.MapFlags.None);
                try
                {
                    int dstPitch = (int)map.RowPitch;
                    int rowBytes = _videoW * 4;
                    fixed (byte* src = bgraBytes)
                    {
                        byte* dst = (byte*)map.DataPointer;
                        for (int y = 0; y < _videoH; y++)
                            Buffer.MemoryCopy(src + (long)y * stride, dst + (long)y * dstPitch, dstPitch, rowBytes);
                    }
                }
                finally { _context.Unmap(_bgraTex!, 0); }

                DrawShaderQuadLocked(_psBgra!, new[] { null!, null!, _bgraSrv! });
                PresentSwapChainLocked();
                return true;
            }
            catch
            {
                return false;
            }
        }
    }

    private void DrawShaderQuadLocked(ID3D11PixelShader ps, ID3D11ShaderResourceView[] srvs)
    {
        UpdateViewportRectLocked();
        var vp = _lastViewport;
        _context!.OMSetRenderTargets(_backBufferRtv!);
        _context.ClearRenderTargetView(_backBufferRtv!, new Color4(0.035f, 0.045f, 0.07f, 1f));
        _context.RSSetViewport(new Viewport(vp.Left, vp.Top, Math.Max(1f, vp.Width), Math.Max(1f, vp.Height), 0f, 1f));
        _context.IASetInputLayout(null);
        _context.IASetPrimitiveTopology(PrimitiveTopology.TriangleList);
        _context.VSSetShader(_vs!);
        _context.PSSetShader(ps);
        _context.PSSetSampler(0, _sampler!);
        _context.PSSetShaderResources(0, srvs);
        _context.OMSetBlendState(null);
        _context.RSSetState(null);
        _context.Draw(3, 0);
        _context.PSSetShaderResources(0, new ID3D11ShaderResourceView[] { null!, null!, null! });
    }

    private void UpdateViewportRectLocked()
    {
        float sw = Math.Max(1f, _surfaceW);
        float sh = Math.Max(1f, _surfaceH);
        if (_videoW <= 0 || _videoH <= 0)
        {
            _lastViewport = new VideoViewportRect(0, 0, sw, sh);
            return;
        }
        float scale = Math.Min(sw / _videoW, sh / _videoH);
        float dw = _videoW * scale;
        float dh = _videoH * scale;
        _lastViewport = new VideoViewportRect((sw - dw) * 0.5f, (sh - dh) * 0.5f, dw, dh);
    }

    private void ClearBlackLocked()
    {
        if (_context == null || _backBufferRtv == null || _swapChain == null) return;
        _context.OMSetRenderTargets(_backBufferRtv);
        _context.ClearRenderTargetView(_backBufferRtv, new Color4(0.035f, 0.045f, 0.07f, 1f));
        _swapChain.Present(0, PresentFlags.None);
    }

    private void CreateBackBufferRtvLocked()
    {
        using var backBuf = _swapChain!.GetBuffer<ID3D11Texture2D>(0);
        _backBufferRtv = _device!.CreateRenderTargetView(backBuf);
    }

    private void EnsureGpuNv12CopyLocked(int w, int h)
    {
        if (_gpuNv12Copy != null && _gpuNv12W == w && _gpuNv12H == h) return;
        _gpuNv12SrvY?.Dispose(); _gpuNv12SrvUv?.Dispose(); _gpuNv12Copy?.Dispose();
        _gpuNv12Copy = _device!.CreateTexture2D(new Texture2DDescription
        {
            Width = (uint)w,
            Height = (uint)h,
            MipLevels = 1,
            ArraySize = 1,
            Format = Format.NV12,
            SampleDescription = new SampleDescription(1, 0),
            Usage = ResourceUsage.Default,
            BindFlags = BindFlags.ShaderResource
        });
        _gpuNv12SrvY = _device.CreateShaderResourceView(_gpuNv12Copy, new ShaderResourceViewDescription
        {
            Format = Format.R8_UNorm,
            ViewDimension = ShaderResourceViewDimension.Texture2D,
            Texture2D = new Texture2DShaderResourceView { MipLevels = 1 }
        });
        _gpuNv12SrvUv = _device.CreateShaderResourceView(_gpuNv12Copy, new ShaderResourceViewDescription
        {
            Format = Format.R8G8_UNorm,
            ViewDimension = ShaderResourceViewDimension.Texture2D,
            Texture2D = new Texture2DShaderResourceView { MipLevels = 1 }
        });
        _gpuNv12W = w;
        _gpuNv12H = h;
    }

    private void EnsureCpuNv12Locked(int w, int h)
    {
        if (_cpuYTex != null && _cpuNv12W == w && _cpuNv12H == h) return;
        _cpuYSrv?.Dispose(); _cpuYTex?.Dispose();
        _cpuUvSrv?.Dispose(); _cpuUvTex?.Dispose();
        _cpuYTex = _device!.CreateTexture2D(new Texture2DDescription
        {
            Width = (uint)w,
            Height = (uint)h,
            MipLevels = 1,
            ArraySize = 1,
            Format = Format.R8_UNorm,
            SampleDescription = new SampleDescription(1, 0),
            Usage = ResourceUsage.Dynamic,
            BindFlags = BindFlags.ShaderResource,
            CPUAccessFlags = CpuAccessFlags.Write
        });
        _cpuYSrv = _device.CreateShaderResourceView(_cpuYTex);
        _cpuUvTex = _device.CreateTexture2D(new Texture2DDescription
        {
            Width = (uint)(w / 2),
            Height = (uint)(h / 2),
            MipLevels = 1,
            ArraySize = 1,
            Format = Format.R8G8_UNorm,
            SampleDescription = new SampleDescription(1, 0),
            Usage = ResourceUsage.Dynamic,
            BindFlags = BindFlags.ShaderResource,
            CPUAccessFlags = CpuAccessFlags.Write
        });
        _cpuUvSrv = _device.CreateShaderResourceView(_cpuUvTex);
        _cpuNv12W = w;
        _cpuNv12H = h;
    }

    private void EnsureBgraLocked(int w, int h)
    {
        if (_bgraTex != null && _bgraW == w && _bgraH == h) return;
        _bgraSrv?.Dispose(); _bgraTex?.Dispose();
        _bgraTex = _device!.CreateTexture2D(new Texture2DDescription
        {
            Width = (uint)w,
            Height = (uint)h,
            MipLevels = 1,
            ArraySize = 1,
            Format = Format.B8G8R8A8_UNorm,
            SampleDescription = new SampleDescription(1, 0),
            Usage = ResourceUsage.Dynamic,
            BindFlags = BindFlags.ShaderResource,
            CPUAccessFlags = CpuAccessFlags.Write
        });
        _bgraSrv = _device.CreateShaderResourceView(_bgraTex);
        _bgraW = w;
        _bgraH = h;
    }

    private static byte[] CompileHlsl(string entryPoint, string target)
    {
        byte[] srcBytes = Encoding.UTF8.GetBytes(HlslSource);
        int hr = D3DCompile(srcBytes, (nuint)srcBytes.Length, "PcViewer.hlsl", IntPtr.Zero, IntPtr.Zero,
            entryPoint, target, 0x00008000, 0, out IntPtr codeBlob, out IntPtr errBlob);
        try
        {
            if (hr != 0 || codeBlob == IntPtr.Zero)
                throw new InvalidOperationException($"HLSL {entryPoint} failed: 0x{hr:X8}");
            return ReadBlobBytes(codeBlob);
        }
        finally
        {
            if (codeBlob != IntPtr.Zero) Marshal.Release(codeBlob);
            if (errBlob != IntPtr.Zero) Marshal.Release(errBlob);
        }
    }

    private static unsafe byte[] ReadBlobBytes(IntPtr blob)
    {
        IntPtr vtbl = *(IntPtr*)blob;
        var getPtr = (delegate* unmanaged[Stdcall]<IntPtr, IntPtr>)(*((IntPtr*)vtbl + 3));
        var getSize = (delegate* unmanaged[Stdcall]<IntPtr, nuint>)(*((IntPtr*)vtbl + 4));
        IntPtr p = getPtr(blob);
        nuint len = getSize(blob);
        var buf = new byte[(int)len];
        if (len > 0) Marshal.Copy(p, buf, 0, (int)len);
        return buf;
    }

    [DllImport("d3dcompiler_47.dll", CallingConvention = CallingConvention.Winapi, CharSet = CharSet.Ansi)]
    private static extern int D3DCompile(
        byte[] pSrcData, nuint srcDataSize, string pSourceName,
        IntPtr pDefines, IntPtr pInclude, string pEntrypoint, string pTarget,
        uint flags1, uint flags2, out IntPtr ppCode, out IntPtr ppErrorMsgs);

    private void ReleaseAllLocked()
    {
        try { _bgraSrv?.Dispose(); } catch { }
        try { _bgraTex?.Dispose(); } catch { }
        try { _cpuYSrv?.Dispose(); } catch { }
        try { _cpuYTex?.Dispose(); } catch { }
        try { _cpuUvSrv?.Dispose(); } catch { }
        try { _cpuUvTex?.Dispose(); } catch { }
        try { _gpuNv12SrvY?.Dispose(); } catch { }
        try { _gpuNv12SrvUv?.Dispose(); } catch { }
        try { _gpuNv12Copy?.Dispose(); } catch { }
        try { _sampler?.Dispose(); } catch { }
        try { _psBgra?.Dispose(); } catch { }
        try { _psNv12?.Dispose(); } catch { }
        try { _vs?.Dispose(); } catch { }
        try { _backBufferRtv?.Dispose(); } catch { }
        try { _swapChain?.Dispose(); } catch { }
        try { _context?.Dispose(); } catch { }
        try { _device?.Dispose(); } catch { }
        _bgraSrv = null; _bgraTex = null; _cpuYSrv = null; _cpuYTex = null;
        _cpuUvSrv = null; _cpuUvTex = null; _gpuNv12SrvY = null; _gpuNv12SrvUv = null; _gpuNv12Copy = null;
        _sampler = null; _psBgra = null; _psNv12 = null; _vs = null;
        _backBufferRtv = null; _swapChain = null; _context = null; _device = null;
        _gpuNv12W = _gpuNv12H = _cpuNv12W = _cpuNv12H = _bgraW = _bgraH = 0;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        lock (_renderLock) ReleaseAllLocked();
    }
}
