using System.Collections.Concurrent;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Runtime.InteropServices;
using LanDesk.Core.Capture;
using LanDesk.Core.Protocol;
using Vortice.Direct3D;
using Vortice.Direct3D11;
using Vortice.DXGI;
using Vortice.MediaFoundation;

namespace LanDesk.Core.Codecs;

public sealed record EncodedVideoPacket(
    byte[] Data,
    int Width,
    int Height,
    byte CodecId,
    byte Flags);

public interface IVideoEncoder : IDisposable
{
    byte CodecId { get; }
    string CodecName { get; }
    bool PrefersGpuNv12 { get; }
    int Width { get; }
    int Height { get; }
    void RequestKeyframe();
    void UpdateDynamicBitrate(int bitrateKbps) { }
    EncodedVideoPacket? Encode(byte[] bgraData, int width, int height, long timestamp100Ns);
    EncodedVideoPacket? EncodeFrame(CapturedFrame frame, long timestamp100Ns)
    {
        if (frame.BgraData == null) return null;
        return Encode(frame.BgraData, frame.Width, frame.Height, timestamp100Ns);
    }
    EncodedVideoPacket? TryFlushPendingOutput() => null;
}

/// <summary>
/// Implemented by true 2-thread async zero-copy hardware GPU encoders (AMD Native AMF, NVIDIA NVENC MFT,
/// Intel QSV MFT, Windows 11 DX12 Video Encoder MFT) so RemoteHostServer can decouple DXGI capture/submit
/// from bitstream drain across ALL GPU vendors!
/// </summary>
public interface IAsyncPipelinedVideoEncoder : IVideoEncoder
{
    ID3D11Device? BoundD3DDevice { get; }
    bool SupportsAsyncPipeline { get; }
    int InFlightCount => 0;
    bool SubmitFrameOnly(CapturedFrame frame, long timestamp100Ns, CancellationToken ct);
    EncodedVideoPacket? WaitForNextEncodedPacket(CancellationToken ct);
}

internal static class MfCodecCommon
{
    public static readonly Guid MFVideoFormat_H264 = new("34363248-0000-0010-8000-00AA00389B71");
    public static readonly Guid MFVideoFormat_HEVC = new("43564548-0000-0010-8000-00AA00389B71");
    public static readonly Guid MFVideoFormat_NV12 = new("3231564E-0000-0010-8000-00AA00389B71");
    public static readonly Guid IID_IMFTransform = new("BF94C121-5B05-4E6F-8000-BA598961414D");
    public static readonly Guid IID_ICodecAPI = new("901DB4C7-31CE-41A2-85DC-8FA0BF41B8DA");
    public static readonly Guid IID_ID3D11Texture2D = new("6F15AAF2-D208-4E89-9AB4-489535D34F9C");

    public static readonly Guid MFT_FRIENDLY_NAME_Attribute = new("314FFBAE-5B41-4C95-9C19-4E7D586FACE3");
    public static readonly Guid MF_LOW_LATENCY = new("9C27891A-ED7A-40E1-88E8-B22727A024EE");

    public static readonly Guid CODECAPI_AVLowLatencyMode = new("9C27891A-ED7A-40E1-88E8-B22727A024EE");
    public static readonly Guid CODECAPI_AVEncCommonRateControlMode = new("1C0608E9-370C-4710-8A58-CB6181C42423");
    public static readonly Guid CODECAPI_AVEncCommonMeanBitrate = new("F7222374-2144-4815-B550-A37F8E12EE52");
    public static readonly Guid CODECAPI_AVEncCommonMaxBitrate = new("9651EAE4-39B9-4EBF-85EF-D7F444EC7465");
    public static readonly Guid CODECAPI_AVEncMPVGOPSize = new("95F31B26-95A4-41AA-9303-246A7FC6EEF1");
    public static readonly Guid CODECAPI_AVEncVideoForceKeyFrame = new("398C1B98-8353-475A-9EF2-8F265D260345");
    public static readonly Guid CODECAPI_AVEncMPVDefaultBPictureCount = new("8D390AAC-DC5C-4200-B57F-814D04BABAB2");
    public static readonly Guid CODECAPI_AVEncCommonQualityVsSpeed = new("98332DF8-03CD-476B-89FA-3F9E442DEC9F");
    public static readonly Guid CODECAPI_AVEncCommonQuality = new("FCBF57A3-7EA5-4B0C-9644-69B40C39C391");
    public static readonly Guid CODECAPI_AVEncNumWorkerThreads = new("B0C8BF60-16F7-4951-A3B9-7B8A5B0B9A05");
    public static readonly Guid CODECAPI_AVEncVideoMaxNumRefFrame = new("964829ED-94F9-43B4-B74D-EF40944B69A0");

    private static bool _mfInitialized;
    private static readonly object _mfLock = new();

    public static void EnsureMfStartup()
    {
        lock (_mfLock)
        {
            if (!_mfInitialized)
            {
                int hr = NativeMFStartup(0x00020070u, 0);
                if (hr < 0) throw new InvalidOperationException($"MFStartup failed: 0x{hr:X8}");
                _mfInitialized = true;
            }
        }
    }

    public static ulong PackUInt64(uint hi, uint lo) => ((ulong)hi << 32) | lo;

    public static void TrySetCodecBool(ICodecAPI? api, Guid prop, bool value)
    {
        if (api == null) return;
        try
        {
            var v = new PROPVARIANT { vt = 11 /* VT_BOOL */, shortVal = value ? (short)-1 : (short)0 };
            api.SetValue(ref prop, ref v);
        }
        catch { }
    }

    public static void TrySetCodecUInt32(ICodecAPI? api, Guid prop, uint value)
    {
        if (api == null) return;
        try
        {
            var v = new PROPVARIANT { vt = 19 /* VT_UI4 */, uintVal = value };
            api.SetValue(ref prop, ref v);
        }
        catch { }
    }

    public static void InspectAnnexB(byte[] data, bool isHevc, out bool hasConfig, out bool hasIdr, out byte[]? configBytes)
    {
        hasConfig = false;
        hasIdr = false;
        configBytes = null;

        var starts = new List<(int start, int nalType)>();
        int len = data.Length;
        int i = 0;
        while (i < len - 3)
        {
            if (data[i] == 0 && data[i + 1] == 0)
            {
                if (data[i + 2] == 1 && i + 3 < len)
                {
                    int nt = isHevc ? ((data[i + 3] >> 1) & 0x3F) : (data[i + 3] & 0x1F);
                    starts.Add((i, nt));
                    i += 3;
                    continue;
                }
                if (data[i + 2] == 0 && i + 4 < len && data[i + 3] == 1)
                {
                    int nt = isHevc ? ((data[i + 4] >> 1) & 0x3F) : (data[i + 4] & 0x1F);
                    starts.Add((i, nt));
                    i += 4;
                    continue;
                }
            }
            i++;
        }

        using var cfgMs = new MemoryStream();
        for (int idx = 0; idx < starts.Count; idx++)
        {
            int nalStart = starts[idx].start;
            int nalEnd = idx + 1 < starts.Count ? starts[idx + 1].start : len;
            int nt = starts[idx].nalType;
            if (isHevc)
            {
                // HEVC: VPS=32, SPS=33, PPS=34; IDR_W_RADL=19, IDR_N_LP=20, CRA=21
                if (nt is 32 or 33 or 34)
                {
                    hasConfig = true;
                    cfgMs.Write(data, nalStart, nalEnd - nalStart);
                }
                else if (nt is 19 or 20 or 21)
                {
                    hasIdr = true;
                }
            }
            else
            {
                // H.264: SPS=7, PPS=8, IDR=5
                if (nt is 7 or 8)
                {
                    hasConfig = true;
                    cfgMs.Write(data, nalStart, nalEnd - nalStart);
                }
                else if (nt == 5)
                {
                    hasIdr = true;
                }
            }
        }
        if (cfgMs.Length > 0) configBytes = cfgMs.ToArray();
    }

    public static void ConvertBgraToNv12(byte[] bgra, byte[] nv12, int width, int height)
    {
        int yPlaneSize = width * height;
        Parallel.For(0, height / 2, yPair =>
        {
            int y0 = yPair * 2;
            int y1 = y0 + 1;
            unsafe
            {
                fixed (byte* pBgra = bgra)
                fixed (byte* pNv12 = nv12)
                {
                    byte* srcRow0 = pBgra + (long)y0 * width * 4;
                    byte* srcRow1 = pBgra + (long)y1 * width * 4;
                    byte* dstY0 = pNv12 + (long)y0 * width;
                    byte* dstY1 = pNv12 + (long)y1 * width;
                    byte* dstUV = pNv12 + yPlaneSize + (long)yPair * width;

                    for (int x = 0; x < width; x += 2)
                    {
                        byte* p00 = srcRow0 + x * 4;
                        byte* p01 = p00 + 4;
                        byte* p10 = srcRow1 + x * 4;
                        byte* p11 = p10 + 4;

                        dstY0[x] = (byte)(((66 * p00[2] + 129 * p00[1] + 25 * p00[0] + 128) >> 8) + 16);
                        dstY0[x + 1] = (byte)(((66 * p01[2] + 129 * p01[1] + 25 * p01[0] + 128) >> 8) + 16);
                        dstY1[x] = (byte)(((66 * p10[2] + 129 * p10[1] + 25 * p10[0] + 128) >> 8) + 16);
                        dstY1[x + 1] = (byte)(((66 * p11[2] + 129 * p11[1] + 25 * p11[0] + 128) >> 8) + 16);

                        int avgR = (p00[2] + p01[2] + p10[2] + p11[2] + 2) >> 2;
                        int avgG = (p00[1] + p01[1] + p10[1] + p11[1] + 2) >> 2;
                        int avgB = (p00[0] + p01[0] + p10[0] + p11[0] + 2) >> 2;

                        int u = ((-38 * avgR - 74 * avgG + 112 * avgB + 128) >> 8) + 128;
                        int v = ((112 * avgR - 94 * avgG - 18 * avgB + 128) >> 8) + 128;

                        dstUV[x] = (byte)Math.Clamp(u, 16, 240);
                        dstUV[x + 1] = (byte)Math.Clamp(v, 16, 240);
                    }
                }
            }
        });
    }

    [DllImport("mfplat.dll", EntryPoint = "MFStartup")]
    private static extern int NativeMFStartup(uint version, uint dwFlags);

    [DllImport("ole32.dll")]
    public static extern int CoCreateInstance(ref Guid rclsid, IntPtr pUnkOuter, uint dwClsContext, ref Guid riid, out IntPtr ppv);

    [StructLayout(LayoutKind.Explicit, Size = 24)]
    public struct PROPVARIANT
    {
        [FieldOffset(0)] public ushort vt;
        [FieldOffset(8)] public short shortVal;
        [FieldOffset(8)] public uint uintVal;
    }

    [ComImport]
    [Guid("901db4c7-31ce-41a2-85dc-8fa0bf41b8da")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    public interface ICodecAPI
    {
        [PreserveSig] int IsSupported(ref Guid api);
        [PreserveSig] int IsModifiable(ref Guid api);
        [PreserveSig] int GetParameterRange(ref Guid api, out PROPVARIANT valueMin, out PROPVARIANT valueMax, out PROPVARIANT steppingDelta);
        [PreserveSig] int GetParameterValues(ref Guid api, out IntPtr values, out uint valuesCount);
        [PreserveSig] int GetDefaultValue(ref Guid api, out PROPVARIANT value);
        [PreserveSig] int GetValue(ref Guid api, out PROPVARIANT value);
        [PreserveSig] int SetValue(ref Guid api, ref PROPVARIANT value);
    }
}

/// <summary>
/// True GPU Hardware Media Foundation Encoder (AMD AMF / NVIDIA NVENC / Intel QSV / DX12 MFT).
/// Supports zero-copy D3D11 NV12 GPU textures AND both H.264 & HEVC (H.265) with ultra-low latency
/// (1-4ms per frame on RX 7900 XTX instead of 50-150ms CPU encoding!).
/// </summary>
public sealed class HardwareMfVideoEncoder : IAsyncPipelinedVideoEncoder
{
    private readonly bool _useHevc;
    private readonly ID3D11Device? _externalD3D;
    private readonly uint _preferredVendorId;
    private ID3D11Device? _ownedD3D;
    private IMFDXGIDeviceManager? _dxgiManager;
    private IMFActivate? _activate;
    private IMFTransform? _mft;
    private IMFMediaEventGenerator? _eventGen;
    private MfCodecCommon.ICodecAPI? _codecApi;

    private Thread? _eventThread;
    private readonly AutoResetEvent _needInputSignal = new(false);
    private readonly AutoResetEvent _haveOutputSignal = new(false);
    private int _needInputCount;
    private int _haveOutputCount;
    private int _inFlightFrames;
    private volatile bool _eventPumpAlive;
    private bool _isAsync;
    private bool _d3dBound;
    private bool _providesSamples;
    private int _outputBufferSize;
    private string _friendlyName = "GPU Hardware";

    private int _width;
    private int _height;
    private int _fps;
    private int _bitrateKbps;
    private long _frameIndex;
    private long _frameDuration100Ns;
    private volatile bool _forceKeyframe = true;
    private byte[]? _nv12Buffer;
    private byte[]? _cachedConfig;
    private IMFSample? _reusableOutSample;
    private IMFMediaBuffer? _reusableOutBuf;

    public double LastWaitNeedInputMs { get; private set; }
    public double LastWaitHaveOutputMs { get; private set; }
    public double LastProcessInputMs { get; private set; }
    public double LastProcessOutputMs { get; private set; }
    public bool ProvidesSamples => _providesSamples;
    public int OutputBufferSize => _outputBufferSize;

    public byte CodecId => _useHevc ? ProtocolConstants.VideoCodecHevc : ProtocolConstants.VideoCodecH264;
    public string CodecName => $"{(_useHevc ? "HEVC" : "H.264")} ({_friendlyName} GPU{(_d3dBound ? " Zero-Copy" : "")})";
    public bool PrefersGpuNv12 => _d3dBound;
    public bool SupportsAsyncPipeline => _isAsync;
    public ID3D11Device? BoundD3DDevice => _externalD3D;
    public int Width => _width;
    public int Height => _height;

    private readonly int _forceCandidateIndex;

    public HardwareMfVideoEncoder(int width, int height, int fps, int bitrateKbps, bool useHevc = false, ID3D11Device? sharedD3D = null, int forceCandidateIndex = -1, uint preferredVendorId = 0)
    {
        MfCodecCommon.EnsureMfStartup();
        _useHevc = useHevc;
        _externalD3D = sharedD3D;
        _forceCandidateIndex = forceCandidateIndex;
        _preferredVendorId = preferredVendorId;
        Initialize(width, height, fps, bitrateKbps);
    }

    private void Initialize(int width, int height, int fps, int bitrateKbps)
    {
        ReleaseResources();
        _width = Math.Max(320, width & ~1);
        _height = Math.Max(240, height & ~1);
        _fps = Math.Clamp(fps, 10, 144);
        _bitrateKbps = Math.Clamp(bitrateKbps, 500, 500_000);
        _frameDuration100Ns = 10_000_000L / _fps;
        _frameIndex = 0;
        _cachedConfig = null;
        _forceKeyframe = true;

        var outTypeInfo = new RegisterTypeInfo
        {
            GuidMajorType = MediaTypeGuids.Video,
            GuidSubtype = _useHevc ? MfCodecCommon.MFVideoFormat_HEVC : MfCodecCommon.MFVideoFormat_H264
        };

        // MFT_ENUM_FLAG_HARDWARE(0x04) | MFT_ENUM_FLAG_SORTANDFILTER(0x40) | MFT_ENUM_FLAG_ASYNCMFT(0x02)
        const uint flags = 0x04u | 0x40u | 0x02u;
        MediaFactory.MFTEnumEx(
            TransformCategoryGuids.VideoEncoder,
            flags,
            null,
            outTypeInfo,
            out IntPtr activatesPtr,
            out uint count);

        if (count == 0 || activatesPtr == IntPtr.Zero)
            throw new InvalidOperationException($"未找到硬件 {(_useHevc ? "HEVC" : "H.264")} 编码器 MFT (count={count})");

        var candidates = new List<(IMFActivate act, string name, int score)>();
        try
        {
            for (int i = 0; i < count; i++)
            {
                IntPtr pAct = Marshal.ReadIntPtr(activatesPtr, i * IntPtr.Size);
                var act = new IMFActivate(pAct);
                string name = "";
                try { name = act.GetString(MfCodecCommon.MFT_FRIENDLY_NAME_Attribute) ?? ""; } catch { }

                // Match hardware encoder MFT strictly to the active display's GPU vendor (eliminates dual-GPU
                // Ryzen+NVIDIA / Intel+NVIDIA iGPU hijack!) and promote Win11 DX12 HW Encoder for modern R550+ NVIDIA drivers!
                bool isNvidia = name.Contains("NVIDIA", StringComparison.OrdinalIgnoreCase) || name.Contains("NVENC", StringComparison.OrdinalIgnoreCase);
                bool isAmd = name.Contains("AMD", StringComparison.OrdinalIgnoreCase);
                bool isIntel = name.Contains("Intel", StringComparison.OrdinalIgnoreCase) || name.Contains("Quick Sync", StringComparison.OrdinalIgnoreCase);
                bool isDx12 = name.Contains("DX12", StringComparison.OrdinalIgnoreCase) || name.Contains("D3D12", StringComparison.OrdinalIgnoreCase);
                bool isSwMs = name.Equals("H264 Encoder MFT", StringComparison.OrdinalIgnoreCase) ||
                              name.Contains("Microsoft H264", StringComparison.OrdinalIgnoreCase);

                int score = 15;
                if (isSwMs)
                {
                    score = 1; // software fallback only
                }
                else if (_preferredVendorId == 0x10DE) // Active display is NVIDIA
                {
                    if (isNvidia) score = 200;
                    else if (isDx12) score = 150;
                    else if (isIntel || isAmd) score = 20; // avoid secondary CPU iGPU!
                }
                else if (_preferredVendorId == 0x8086) // Active display is Intel
                {
                    if (isIntel) score = 200;
                    else if (isDx12) score = 150;
                    else if (isNvidia || isAmd) score = 40;
                }
                else if (_preferredVendorId == 0x1002) // Active display is AMD
                {
                    if (isAmd) score = 200;
                    else if (isDx12) score = 150;
                    else if (isNvidia || isIntel) score = 40;
                }
                else
                {
                    if (isNvidia || isAmd) score = 120;
                    else if (isIntel) score = 110;
                    else if (isDx12) score = 90;
                }

                candidates.Add((act, name, score));
            }
        }
        finally
        {
            Marshal.FreeCoTaskMem(activatesPtr);
        }

        Exception? lastError = null;
        var ordered = _forceCandidateIndex >= 0 && _forceCandidateIndex < candidates.Count
            ? new List<(IMFActivate act, string name, int score)> { candidates[_forceCandidateIndex] }
            : candidates.OrderByDescending(c => c.score).ToList();

        foreach (var cand in ordered)
        {
            if (_forceCandidateIndex < 0 && cand.score <= 1) continue;
            try
            {
                if (TryActivateAndConfigure(cand.act, cand.name))
                {
                    _activate = cand.act;
                    _friendlyName = string.IsNullOrWhiteSpace(cand.name) ? "GPU MFT" : cand.name;
                    // Dispose unused activates
                    foreach (var other in candidates)
                    {
                        if (!ReferenceEquals(other.act, cand.act))
                        {
                            try { other.act.Dispose(); } catch { }
                        }
                    }
                    return;
                }
            }
            catch (Exception ex)
            {
                lastError = ex;
                ReleasePartialMft();
            }
        }

        foreach (var c in candidates)
        {
            try { c.act.Dispose(); } catch { }
        }
        throw new InvalidOperationException($"所有硬件 {(_useHevc ? "HEVC" : "H.264")} GPU 编码器初始化失败: {lastError?.Message}", lastError);
    }

    private bool TryActivateAndConfigure(IMFActivate act, string name)
    {
        _mft = act.ActivateObject<IMFTransform>();

        // Unlock Async MFT if required (all AMD/NVENC/QSV hardware MFTs are async)
        try
        {
            using var attrs = _mft.Attributes;
            uint asyncVal = 0;
            try { asyncVal = attrs.GetUInt32(TransformAttributeKeys.TransformAsync); } catch { }
            if (asyncVal != 0)
            {
                attrs.Set(TransformAttributeKeys.TransformAsyncUnlock, 1u);
                _isAsync = true;
            }
            try { attrs.Set(MfCodecCommon.MF_LOW_LATENCY, 1u); } catch { }
        }
        catch { }

        // Bind D3D11 Device Manager for zero-copy VRAM encoding!
        _d3dBound = false;
        try
        {
            ID3D11Device? dev = _externalD3D;
            if (dev == null)
            {
                var levels = new[] { FeatureLevel.Level_11_1, FeatureLevel.Level_11_0 };
                if (D3D11.D3D11CreateDevice(null, DriverType.Hardware, DeviceCreationFlags.BgraSupport | DeviceCreationFlags.VideoSupport, levels, out _ownedD3D, out _, out var ctx).Success && _ownedD3D != null)
                {
                    ctx?.Dispose();
                    try { using var mt = _ownedD3D.QueryInterface<ID3D11Multithread>(); mt.SetMultithreadProtected(true); } catch { }
                    dev = _ownedD3D;
                }
            }

            if (dev != null)
            {
                _dxgiManager = MediaFactory.MFCreateDXGIDeviceManager();
                _dxgiManager.ResetDevice(dev);
                _mft.ProcessMessage(TMessageType.MessageSetD3DManager, (UIntPtr)_dxgiManager.NativePointer.ToInt64());
                _d3dBound = true;
            }
        }
        catch
        {
            _d3dBound = false;
        }

        // Query ICodecAPI for ultra-low-latency tuning
        try
        {
            Guid iid = MfCodecCommon.IID_ICodecAPI;
            if (Marshal.QueryInterface(_mft.NativePointer, ref iid, out IntPtr apiPtr) == 0 && apiPtr != IntPtr.Zero)
            {
                _codecApi = (MfCodecCommon.ICodecAPI)Marshal.GetObjectForIUnknown(apiPtr);
                Marshal.Release(apiPtr);
            }
        }
        catch { }

        uint safeBitrateBps = (uint)Math.Min((long)_bitrateKbps * 1000L, 500_000_000L);
        MfCodecCommon.TrySetCodecBool(_codecApi, MfCodecCommon.CODECAPI_AVLowLatencyMode, true);
        // Peak-Constrained VBR (mode 1) + Quality target: low 1-2 Mbps on static desktop, instant boost up to cap in motion!
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonRateControlMode, 1u); // PeakConstrainedVBR
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonQuality, 76u);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonMeanBitrate, (uint)Math.Max(500_000L, (long)safeBitrateBps * 7 / 10));
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonMaxBitrate, safeBitrateBps);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncMPVDefaultBPictureCount, 0u);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncMPVGOPSize, (uint)(_fps * 30));
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncVideoMaxNumRefFrame, 1u);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonQualityVsSpeed, 0u); // 0 = fastest real-time GPU preset (4x faster on AMD AMF 4K!)

        // Configure Output Type FIRST
        bool outOk = false;
        uint[] bitrateCandidates = new[]
        {
            safeBitrateBps,
            Math.Min(safeBitrateBps, 200_000_000u),
            Math.Min(safeBitrateBps, 100_000_000u),
            Math.Min(safeBitrateBps, 50_000_000u)
        }.Distinct().ToArray();

        foreach (uint tryBr in bitrateCandidates)
        {
            try
            {
                using var outType = MediaFactory.MFCreateMediaType();
                outType.Set(MediaTypeAttributeKeys.MajorType, MediaTypeGuids.Video);
                outType.Set(MediaTypeAttributeKeys.Subtype, _useHevc ? MfCodecCommon.MFVideoFormat_HEVC : MfCodecCommon.MFVideoFormat_H264);
                outType.Set(MediaTypeAttributeKeys.AvgBitrate, tryBr);
                outType.Set(MediaTypeAttributeKeys.InterlaceMode, 2u);
                outType.Set(MediaTypeAttributeKeys.FrameSize, MfCodecCommon.PackUInt64((uint)_width, (uint)_height));
                outType.Set(MediaTypeAttributeKeys.FrameRate, MfCodecCommon.PackUInt64((uint)_fps, 1u));
                outType.Set(MediaTypeAttributeKeys.PixelAspectRatio, MfCodecCommon.PackUInt64(1u, 1u));
                if (!_useHevc)
                {
                    outType.Set(MediaTypeAttributeKeys.Mpeg2Profile, (_width >= 2560 || _bitrateKbps > 30_000) ? 100u : 77u);
                }
                _mft.SetOutputType(0, outType, 0);
                safeBitrateBps = tryBr;
                outOk = true;
                break;
            }
            catch { }
        }
        if (!outOk) return false;

        // Configure Input Type: NV12
        using (var inType = MediaFactory.MFCreateMediaType())
        {
            inType.Set(MediaTypeAttributeKeys.MajorType, MediaTypeGuids.Video);
            inType.Set(MediaTypeAttributeKeys.Subtype, MfCodecCommon.MFVideoFormat_NV12);
            inType.Set(MediaTypeAttributeKeys.InterlaceMode, 2u);
            inType.Set(MediaTypeAttributeKeys.FrameSize, MfCodecCommon.PackUInt64((uint)_width, (uint)_height));
            inType.Set(MediaTypeAttributeKeys.FrameRate, MfCodecCommon.PackUInt64((uint)_fps, 1u));
            inType.Set(MediaTypeAttributeKeys.PixelAspectRatio, MfCodecCommon.PackUInt64(1u, 1u));
            _mft.SetInputType(0, inType, 0);
        }

        // Re-apply low-latency knobs after media types (NOTE: do NOT set QualityVsSpeed=0 after SetOutputType on AMD AMF -> slows 4K by 2.5x!)
        MfCodecCommon.TrySetCodecBool(_codecApi, MfCodecCommon.CODECAPI_AVLowLatencyMode, true);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonMeanBitrate, safeBitrateBps);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncMPVDefaultBPictureCount, 0u);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncMPVGOPSize, (uint)(_fps * 30));

        var outInfo = _mft.GetOutputStreamInfo(0);
        _providesSamples = (outInfo.Flags & (int)(OutputStreamInfoFlags.OutputStreamProvidesSamples | OutputStreamInfoFlags.OutputStreamCanProvideSamples)) != 0;
        _outputBufferSize = Math.Max(outInfo.Size, 4 * 1024 * 1024);
        if (!_providesSamples)
        {
            _reusableOutSample = MediaFactory.MFCreateSample();
            _reusableOutBuf = MediaFactory.MFCreateMemoryBuffer(_outputBufferSize);
            _reusableOutSample.AddBuffer(_reusableOutBuf);
        }

        if (_isAsync)
        {
            _eventGen = _mft.QueryInterface<IMFMediaEventGenerator>();
            _eventPumpAlive = true;
            _eventThread = new Thread(AsyncEventPumpLoop)
            {
                Name = $"LanDesk-MFEvent-{name}",
                IsBackground = true,
                Priority = ThreadPriority.AboveNormal
            };
            _eventThread.Start();
        }

        _mft.ProcessMessage(TMessageType.MessageNotifyBeginStreaming, UIntPtr.Zero);
        _mft.ProcessMessage(TMessageType.MessageNotifyStartOfStream, UIntPtr.Zero);
        return true;
    }

    private void AsyncEventPumpLoop()
    {
        try
        {
            while (_eventPumpAlive && _eventGen != null)
            {
                using var ev = _eventGen.GetEvent(0);
                var et = ev.EventType;
                if (et == MediaEventTypes.TransformNeedInput)
                {
                    Interlocked.Increment(ref _needInputCount);
                    _needInputSignal.Set();
                }
                else if (et == MediaEventTypes.TransformHaveOutput)
                {
                    Interlocked.Increment(ref _haveOutputCount);
                    _haveOutputSignal.Set();
                }
                else if (et == MediaEventTypes.Error)
                {
                    break;
                }
            }
        }
        catch { }
    }

    private bool WaitNeedInput(int timeoutMs)
    {
        var sw = System.Diagnostics.Stopwatch.StartNew();
        while (true)
        {
            int cur = Volatile.Read(ref _needInputCount);
            if (cur > 0 && Interlocked.CompareExchange(ref _needInputCount, cur - 1, cur) == cur)
                return true;
            int rem = timeoutMs - (int)sw.ElapsedMilliseconds;
            if (rem <= 0) return false;
            _needInputSignal.WaitOne(rem);
        }
    }

    private bool WaitHaveOutput(int timeoutMs)
    {
        var sw = System.Diagnostics.Stopwatch.StartNew();
        while (true)
        {
            int cur = Volatile.Read(ref _haveOutputCount);
            if (cur > 0 && Interlocked.CompareExchange(ref _haveOutputCount, cur - 1, cur) == cur)
                return true;
            int rem = timeoutMs - (int)sw.ElapsedMilliseconds;
            if (rem <= 0) return false;
            _haveOutputSignal.WaitOne(rem);
        }
    }

    public void RequestKeyframe() => _forceKeyframe = true;

    public void UpdateDynamicBitrate(int newBitrateKbps)
    {
        if (_codecApi == null || _mft == null) return;
        int clamped = Math.Clamp(newBitrateKbps, 1_500, 500_000);
        if (Math.Abs(clamped - _bitrateKbps) < Math.Max(500, _bitrateKbps / 20)) return;
        _bitrateKbps = clamped;
        uint peakBps = (uint)Math.Min((long)clamped * 1000L, 500_000_000L);
        uint meanBps = (uint)Math.Max(500_000L, (long)peakBps * 80L / 100L);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonMeanBitrate, meanBps);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonMaxBitrate, peakBps);
    }

    public bool SubmitFrameOnly(CapturedFrame frame, long timestamp100Ns, CancellationToken ct)
    {
        if (!_isAsync || _mft == null || ct.IsCancellationRequested) return false;
        int maxInFlight = _fps >= 90 ? 4 : (_fps > 45 ? 2 : 1);
        if (Volatile.Read(ref _inFlightFrames) >= maxInFlight)
        {
            if (!WaitNeedInput(12)) return false;
        }
        else if (!WaitNeedInput(25))
        {
            return false;
        }

        if (_forceKeyframe)
        {
            _forceKeyframe = false;
            MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncVideoForceKeyFrame, 1u);
        }

        try
        {
            using var inSample = MediaFactory.MFCreateSample();
            IMFMediaBuffer inBuffer;
            if (frame.GpuNv12Texture != null && _d3dBound)
            {
                inBuffer = MediaFactory.MFCreateDXGISurfaceBuffer(MfCodecCommon.IID_ID3D11Texture2D, frame.GpuNv12Texture, 0, false);
                using var buf2d = inBuffer.QueryInterface<IMF2DBuffer>();
                inBuffer.CurrentLength = buf2d.ContiguousLength;
            }
            else if (frame.BgraData != null)
            {
                int nv12Size = _width * _height * 3 / 2;
                if (_nv12Buffer == null || _nv12Buffer.Length != nv12Size)
                    _nv12Buffer = new byte[nv12Size];
                MfCodecCommon.ConvertBgraToNv12(frame.BgraData, _nv12Buffer, _width, _height);
                inBuffer = MediaFactory.MFCreateMemoryBuffer(nv12Size);
                inBuffer.Lock(out IntPtr dstPtr, out _, out _);
                try { Marshal.Copy(_nv12Buffer, 0, dstPtr, nv12Size); }
                finally { inBuffer.Unlock(); }
                inBuffer.CurrentLength = nv12Size;
            }
            else
            {
                return false;
            }

            using (inBuffer)
            {
                inSample.AddBuffer(inBuffer);
                inSample.SampleTime = _frameIndex * _frameDuration100Ns;
                inSample.SampleDuration = _frameDuration100Ns;
                _frameIndex++;
                _mft.ProcessInput(0, inSample, 0);
                Interlocked.Increment(ref _inFlightFrames);
                return true;
            }
        }
        catch
        {
            return false;
        }
    }

    public EncodedVideoPacket? WaitForNextEncodedPacket(CancellationToken ct)
    {
        if (!_isAsync || _mft == null || ct.IsCancellationRequested) return null;
        if (!WaitHaveOutput(10)) return null;
        var pkt = TryDrainOutputSample();
        if (pkt != null && Interlocked.Decrement(ref _inFlightFrames) < 0)
            Interlocked.Exchange(ref _inFlightFrames, 0);
        return pkt;
    }

    public EncodedVideoPacket? EncodeFrame(CapturedFrame frame, long timestamp100Ns)
    {
        if (frame.GpuNv12Texture != null && _d3dBound)
        {
            return EncodeInternal(frame.GpuNv12Texture, null, frame.Width, frame.Height);
        }
        if (frame.BgraData != null)
        {
            return EncodeInternal(null, frame.BgraData, frame.Width, frame.Height);
        }
        return null;
    }

    public EncodedVideoPacket? Encode(byte[] bgraData, int width, int height, long timestamp100Ns)
    {
        return EncodeInternal(null, bgraData, width, height);
    }

    private EncodedVideoPacket? EncodeInternal(ID3D11Texture2D? gpuNv12, byte[]? cpuBgra, int width, int height)
    {
        width &= ~1;
        height &= ~1;
        if (width != _width || height != _height)
        {
            Initialize(width, height, _fps, _bitrateKbps);
        }
        if (_mft == null) return null;

        if (_isAsync)
        {
            var t0 = System.Diagnostics.Stopwatch.GetTimestamp();
            if (!WaitNeedInput(250))
            {
                var earlyOut = TryDrainOutputSample();
                if (earlyOut != null)
                {
                    if (Interlocked.Decrement(ref _inFlightFrames) < 0) Interlocked.Exchange(ref _inFlightFrames, 0);
                    return earlyOut;
                }
                if (!WaitNeedInput(150)) return null;
            }
            LastWaitNeedInputMs = (System.Diagnostics.Stopwatch.GetTimestamp() - t0) * 1000.0 / System.Diagnostics.Stopwatch.Frequency;
        }

        if (_forceKeyframe)
        {
            _forceKeyframe = false;
            MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncVideoForceKeyFrame, 1u);
        }

        using (var inSample = MediaFactory.MFCreateSample())
        {
            IMFMediaBuffer inBuffer;
            if (gpuNv12 != null && _d3dBound)
            {
                // ZERO-COPY GPU VRAM SURFACE BUFFER!
                inBuffer = MediaFactory.MFCreateDXGISurfaceBuffer(MfCodecCommon.IID_ID3D11Texture2D, gpuNv12, 0, false);
                using var buf2d = inBuffer.QueryInterface<IMF2DBuffer>();
                inBuffer.CurrentLength = buf2d.ContiguousLength;
            }
            else if (cpuBgra != null)
            {
                int nv12Size = _width * _height * 3 / 2;
                if (_nv12Buffer == null || _nv12Buffer.Length != nv12Size)
                    _nv12Buffer = new byte[nv12Size];
                MfCodecCommon.ConvertBgraToNv12(cpuBgra, _nv12Buffer, _width, _height);

                inBuffer = MediaFactory.MFCreateMemoryBuffer(nv12Size);
                inBuffer.Lock(out IntPtr dstPtr, out _, out _);
                try { Marshal.Copy(_nv12Buffer, 0, dstPtr, nv12Size); }
                finally { inBuffer.Unlock(); }
                inBuffer.CurrentLength = nv12Size;
            }
            else
            {
                return null;
            }

            using (inBuffer)
            {
                inSample.AddBuffer(inBuffer);
                inSample.SampleTime = _frameIndex * _frameDuration100Ns;
                inSample.SampleDuration = _frameDuration100Ns;
                _frameIndex++;
                var tIn = System.Diagnostics.Stopwatch.GetTimestamp();
                _mft.ProcessInput(0, inSample, 0);
                LastProcessInputMs = (System.Diagnostics.Stopwatch.GetTimestamp() - tIn) * 1000.0 / System.Diagnostics.Stopwatch.Frequency;
                Interlocked.Increment(ref _inFlightFrames);
            }
        }

        if (_isAsync)
        {
            var t1 = System.Diagnostics.Stopwatch.GetTimestamp();
            int maxInFlight = _fps >= 90 ? 3 : (_fps > 45 ? 2 : 1);
            // Non-blocking drain check when below pipeline depth (eliminates 1ms idle sleep stalls!)
            if (Volatile.Read(ref _inFlightFrames) < maxInFlight)
            {
                int curOut = Volatile.Read(ref _haveOutputCount);
                if (curOut <= 0 || Interlocked.CompareExchange(ref _haveOutputCount, curOut - 1, curOut) != curOut)
                    return null;
            }
            else
            {
                if (!WaitHaveOutput(100))
                    return null;
            }
            LastWaitHaveOutputMs = (System.Diagnostics.Stopwatch.GetTimestamp() - t1) * 1000.0 / System.Diagnostics.Stopwatch.Frequency;
            var pkt = TryDrainOutputSample();
            if (pkt != null && Interlocked.Decrement(ref _inFlightFrames) < 0)
                Interlocked.Exchange(ref _inFlightFrames, 0);
            return pkt;
        }

        var syncPkt = TryDrainOutputSample();
        if (syncPkt != null && Interlocked.Decrement(ref _inFlightFrames) < 0)
            Interlocked.Exchange(ref _inFlightFrames, 0);
        return syncPkt;
    }

    public EncodedVideoPacket? TryFlushPendingOutput()
    {
        if (!_isAsync || Volatile.Read(ref _inFlightFrames) <= 0) return null;
        if (!WaitHaveOutput(2)) return null;
        var pkt = TryDrainOutputSample();
        if (pkt != null && Interlocked.Decrement(ref _inFlightFrames) < 0)
            Interlocked.Exchange(ref _inFlightFrames, 0);
        return pkt;
    }

    private EncodedVideoPacket? TryDrainOutputSample()
    {
        if (_mft == null) return null;
        var tOut = System.Diagnostics.Stopwatch.GetTimestamp();
        byte[]? nalBytes = null;
        try
        {
            var outputBuffer = new OutputDataBuffer { StreamID = 0 };
            if (!_providesSamples)
            {
                if (_reusableOutBuf != null) _reusableOutBuf.CurrentLength = 0;
                outputBuffer.Sample = _reusableOutSample;
            }

            var hr = _mft.ProcessOutput(ProcessOutputFlags.None, 1, ref outputBuffer, out _);
            if (hr.Failure) return null;

            var produced = outputBuffer.Sample;
            if (produced != null)
            {
                try
                {
                    using var contBuf = produced.ConvertToContiguousBuffer();
                    contBuf.Lock(out IntPtr pData, out _, out int curLen);
                    try
                    {
                        if (curLen > 0)
                        {
                            nalBytes = new byte[curLen];
                            Marshal.Copy(pData, nalBytes, 0, curLen);
                        }
                    }
                    finally { contBuf.Unlock(); }
                }
                finally
                {
                    if (_providesSamples) produced.Dispose();
                }
            }
        }
        finally
        {
            LastProcessOutputMs = (System.Diagnostics.Stopwatch.GetTimestamp() - tOut) * 1000.0 / System.Diagnostics.Stopwatch.Frequency;
        }

        if (nalBytes == null || nalBytes.Length == 0) return null;
        MfCodecCommon.InspectAnnexB(nalBytes, _useHevc, out bool hasCfg, out bool hasIdr, out byte[]? extractedCfg);

        if (extractedCfg != null && extractedCfg.Length > 0)
            _cachedConfig = extractedCfg;

        byte flags = 0;
        if (hasIdr) flags |= ProtocolConstants.VideoFlagKeyframe;
        if (hasCfg) flags |= ProtocolConstants.VideoFlagConfig;

        if (hasIdr && !hasCfg && _cachedConfig != null)
        {
            var combined = new byte[_cachedConfig.Length + nalBytes.Length];
            Buffer.BlockCopy(_cachedConfig, 0, combined, 0, _cachedConfig.Length);
            Buffer.BlockCopy(nalBytes, 0, combined, _cachedConfig.Length, nalBytes.Length);
            nalBytes = combined;
            flags |= ProtocolConstants.VideoFlagConfig;
        }

        return new EncodedVideoPacket(nalBytes, _width, _height, CodecId, flags);
    }

    private void ReleasePartialMft()
    {
        _eventPumpAlive = false;
        _needInputSignal.Set();
        _haveOutputSignal.Set();
        try { _mft?.ProcessMessage(TMessageType.MessageNotifyEndOfStream, UIntPtr.Zero); } catch { }
        try { _mft?.ProcessMessage(TMessageType.MessageCommandFlush, UIntPtr.Zero); } catch { }
        try { _eventGen?.Dispose(); } catch { }
        _eventGen = null;
        try { _eventThread?.Join(150); } catch { }
        _eventThread = null;
        Interlocked.Exchange(ref _needInputCount, 0);
        Interlocked.Exchange(ref _haveOutputCount, 0);
        Interlocked.Exchange(ref _inFlightFrames, 0);
        _needInputSignal.Reset();
        _haveOutputSignal.Reset();

        try { _reusableOutBuf?.Dispose(); } catch { }
        try { _reusableOutSample?.Dispose(); } catch { }
        _reusableOutBuf = null;
        _reusableOutSample = null;
        try { if (_codecApi != null) { Marshal.ReleaseComObject(_codecApi); _codecApi = null; } } catch { }
        try { _mft?.Dispose(); } catch { }
        _mft = null;
        try { _dxgiManager?.Dispose(); } catch { }
        _dxgiManager = null;
        try { _ownedD3D?.Dispose(); } catch { }
        _ownedD3D = null;
    }

    private void ReleaseResources()
    {
        ReleasePartialMft();
        try { _activate?.ShutdownObject(); } catch { }
        try { _activate?.Dispose(); } catch { }
        _activate = null;
    }

    public void Dispose()
    {
        ReleaseResources();
        _needInputSignal.Dispose();
        _haveOutputSignal.Dispose();
    }
}

/// <summary>
/// Built-in Windows Software Media Foundation low-latency H.264 encoder fallback (CMSH264EncoderMFT).
/// </summary>
public sealed class MediaFoundationH264Encoder : IVideoEncoder
{
    private static readonly Guid CLSID_CMSH264EncoderMFT = new("6CA50344-051A-4DED-9779-A43305165E35");

    private IMFTransform? _mft;
    private MfCodecCommon.ICodecAPI? _codecApi;
    private int _width;
    private int _height;
    private int _fps;
    private int _bitrateKbps;
    private long _frameIndex;
    private long _frameDuration100Ns;
    private volatile bool _forceKeyframe = true;
    private byte[]? _nv12Buffer;
    private byte[]? _cachedSpsPps;
    private bool _providesSamples;
    private int _outputBufferSize;

    public byte CodecId => ProtocolConstants.VideoCodecH264;
    public string CodecName => "H.264 (CPU Software Fallback)";
    public bool PrefersGpuNv12 => false;
    public int Width => _width;
    public int Height => _height;

    public MediaFoundationH264Encoder(int width, int height, int fps = 30, int bitrateKbps = 4500)
    {
        MfCodecCommon.EnsureMfStartup();
        Initialize(width, height, fps, bitrateKbps);
    }

    private void Initialize(int width, int height, int fps, int bitrateKbps)
    {
        ReleaseMft();
        _width = Math.Max(320, width & ~1);
        _height = Math.Max(240, height & ~1);
        _fps = Math.Clamp(fps, 10, 144);
        _bitrateKbps = Math.Clamp(bitrateKbps, 500, 500_000);
        _frameDuration100Ns = 10_000_000L / _fps;
        _frameIndex = 0;
        _cachedSpsPps = null;
        _forceKeyframe = true;

        Guid clsid = CLSID_CMSH264EncoderMFT;
        Guid iid = MfCodecCommon.IID_IMFTransform;
        int hr = MfCodecCommon.CoCreateInstance(ref clsid, IntPtr.Zero, 1, ref iid, out IntPtr mftPtr);
        if (hr < 0 || mftPtr == IntPtr.Zero)
            throw new InvalidOperationException($"CoCreateInstance(CMSH264EncoderMFT) failed: 0x{hr:X8}");

        _mft = new IMFTransform(mftPtr);

        try
        {
            Guid codecApiId = MfCodecCommon.IID_ICodecAPI;
            if (Marshal.QueryInterface(mftPtr, ref codecApiId, out IntPtr codecApiPtr) == 0 && codecApiPtr != IntPtr.Zero)
            {
                _codecApi = (MfCodecCommon.ICodecAPI)Marshal.GetObjectForIUnknown(codecApiPtr);
                Marshal.Release(codecApiPtr);
            }
        }
        catch { }

        uint safeBitrateBps = (uint)Math.Min((long)_bitrateKbps * 1000L, 500_000_000L);
        MfCodecCommon.TrySetCodecBool(_codecApi, MfCodecCommon.CODECAPI_AVLowLatencyMode, true);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonRateControlMode, 0u);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonMeanBitrate, safeBitrateBps);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncMPVDefaultBPictureCount, 0u);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncMPVGOPSize, (uint)(_fps * 30));
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonQualityVsSpeed, 20u);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncNumWorkerThreads, (uint)Math.Clamp(Environment.ProcessorCount, 2, 16));

        bool outputConfigured = false;
        Exception? lastOutEx = null;
        uint[] profiles = (_width >= 2560 || _bitrateKbps > 40_000) ? new uint[] { 100u, 77u, 66u } : new uint[] { 66u, 77u, 100u };
        uint[] bitrateCandidates = new[]
        {
            safeBitrateBps,
            Math.Min(safeBitrateBps, 240_000_000u),
            Math.Min(safeBitrateBps, 120_000_000u),
            Math.Min(safeBitrateBps, 60_000_000u)
        }.Distinct().ToArray();

        foreach (uint tryBitrate in bitrateCandidates)
        {
            foreach (uint profile in profiles)
            {
                try
                {
                    using var outType = MediaFactory.MFCreateMediaType();
                    outType.Set(MediaTypeAttributeKeys.MajorType, MediaTypeGuids.Video);
                    outType.Set(MediaTypeAttributeKeys.Subtype, MfCodecCommon.MFVideoFormat_H264);
                    outType.Set(MediaTypeAttributeKeys.AvgBitrate, tryBitrate);
                    outType.Set(MediaTypeAttributeKeys.InterlaceMode, 2u);
                    outType.Set(MediaTypeAttributeKeys.FrameSize, MfCodecCommon.PackUInt64((uint)_width, (uint)_height));
                    outType.Set(MediaTypeAttributeKeys.FrameRate, MfCodecCommon.PackUInt64((uint)_fps, 1u));
                    outType.Set(MediaTypeAttributeKeys.PixelAspectRatio, MfCodecCommon.PackUInt64(1u, 1u));
                    outType.Set(MediaTypeAttributeKeys.Mpeg2Profile, profile);
                    _mft.SetOutputType(0, outType, 0);
                    safeBitrateBps = tryBitrate;
                    outputConfigured = true;
                    break;
                }
                catch (Exception ex) { lastOutEx = ex; }
            }
            if (outputConfigured) break;
        }
        if (!outputConfigured)
            throw new InvalidOperationException($"Failed to set H.264 output type: {lastOutEx?.Message}", lastOutEx);

        using (var inType = MediaFactory.MFCreateMediaType())
        {
            inType.Set(MediaTypeAttributeKeys.MajorType, MediaTypeGuids.Video);
            inType.Set(MediaTypeAttributeKeys.Subtype, MfCodecCommon.MFVideoFormat_NV12);
            inType.Set(MediaTypeAttributeKeys.InterlaceMode, 2u);
            inType.Set(MediaTypeAttributeKeys.FrameSize, MfCodecCommon.PackUInt64((uint)_width, (uint)_height));
            inType.Set(MediaTypeAttributeKeys.FrameRate, MfCodecCommon.PackUInt64((uint)_fps, 1u));
            inType.Set(MediaTypeAttributeKeys.PixelAspectRatio, MfCodecCommon.PackUInt64(1u, 1u));
            _mft.SetInputType(0, inType, 0);
        }

        MfCodecCommon.TrySetCodecBool(_codecApi, MfCodecCommon.CODECAPI_AVLowLatencyMode, true);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncCommonMeanBitrate, safeBitrateBps);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncMPVDefaultBPictureCount, 0u);
        MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncMPVGOPSize, (uint)(_fps * 30));

        var outInfo = _mft.GetOutputStreamInfo(0);
        _providesSamples = (outInfo.Flags & (int)(OutputStreamInfoFlags.OutputStreamProvidesSamples | OutputStreamInfoFlags.OutputStreamCanProvideSamples)) != 0;
        _outputBufferSize = Math.Max(outInfo.Size, 4 * 1024 * 1024);

        _mft.ProcessMessage(TMessageType.MessageNotifyBeginStreaming, UIntPtr.Zero);
        _mft.ProcessMessage(TMessageType.MessageNotifyStartOfStream, UIntPtr.Zero);
    }

    public void RequestKeyframe() => _forceKeyframe = true;

    public EncodedVideoPacket? Encode(byte[] bgraData, int width, int height, long timestamp100Ns)
    {
        width &= ~1;
        height &= ~1;
        if (width != _width || height != _height)
            Initialize(width, height, _fps, _bitrateKbps);
        if (_mft == null) return null;

        if (_forceKeyframe)
        {
            _forceKeyframe = false;
            MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncVideoForceKeyFrame, 1u);
        }

        int nv12Size = _width * _height * 3 / 2;
        if (_nv12Buffer == null || _nv12Buffer.Length != nv12Size)
            _nv12Buffer = new byte[nv12Size];
        MfCodecCommon.ConvertBgraToNv12(bgraData, _nv12Buffer, _width, _height);

        using (var inSample = MediaFactory.MFCreateSample())
        using (var inBuffer = MediaFactory.MFCreateMemoryBuffer(nv12Size))
        {
            inBuffer.Lock(out IntPtr dstPtr, out _, out _);
            try { Marshal.Copy(_nv12Buffer, 0, dstPtr, nv12Size); }
            finally { inBuffer.Unlock(); }
            inBuffer.CurrentLength = nv12Size;
            inSample.AddBuffer(inBuffer);
            inSample.SampleTime = _frameIndex * _frameDuration100Ns;
            inSample.SampleDuration = _frameDuration100Ns;
            _frameIndex++;
            _mft.ProcessInput(0, inSample, 0);
        }

        using var outMs = new MemoryStream();
        while (true)
        {
            IMFSample? allocSample = null;
            IMFMediaBuffer? allocBuf = null;
            try
            {
                var outputBuffer = new OutputDataBuffer { StreamID = 0 };
                if (!_providesSamples)
                {
                    allocSample = MediaFactory.MFCreateSample();
                    allocBuf = MediaFactory.MFCreateMemoryBuffer(_outputBufferSize);
                    allocSample.AddBuffer(allocBuf);
                    outputBuffer.Sample = allocSample;
                }
                var hr = _mft.ProcessOutput(ProcessOutputFlags.None, 1, ref outputBuffer, out _);
                if (hr.Failure) break;

                var produced = outputBuffer.Sample;
                if (produced != null)
                {
                    try
                    {
                        using var contBuf = produced.ConvertToContiguousBuffer();
                        contBuf.Lock(out IntPtr pData, out _, out int curLen);
                        try
                        {
                            if (curLen > 0)
                            {
                                var chunk = new byte[curLen];
                                Marshal.Copy(pData, chunk, 0, curLen);
                                outMs.Write(chunk, 0, curLen);
                            }
                        }
                        finally { contBuf.Unlock(); }
                    }
                    finally { if (_providesSamples) produced.Dispose(); }
                }
            }
            finally
            {
                allocBuf?.Dispose();
                allocSample?.Dispose();
            }
        }

        if (outMs.Length == 0) return null;
        byte[] nalBytes = outMs.ToArray();
        MfCodecCommon.InspectAnnexB(nalBytes, false, out bool hasSpsPps, out bool hasIdr, out byte[]? extractedSpsPps);

        if (extractedSpsPps != null && extractedSpsPps.Length > 0)
            _cachedSpsPps = extractedSpsPps;

        byte flags = 0;
        if (hasIdr) flags |= ProtocolConstants.VideoFlagKeyframe;
        if (hasSpsPps) flags |= ProtocolConstants.VideoFlagConfig;

        if (hasIdr && !hasSpsPps && _cachedSpsPps != null)
        {
            var combined = new byte[_cachedSpsPps.Length + nalBytes.Length];
            Buffer.BlockCopy(_cachedSpsPps, 0, combined, 0, _cachedSpsPps.Length);
            Buffer.BlockCopy(nalBytes, 0, combined, _cachedSpsPps.Length, nalBytes.Length);
            nalBytes = combined;
            flags |= ProtocolConstants.VideoFlagConfig;
        }

        return new EncodedVideoPacket(nalBytes, _width, _height, ProtocolConstants.VideoCodecH264, flags);
    }

    private void ReleaseMft()
    {
        try { if (_codecApi != null) { Marshal.ReleaseComObject(_codecApi); _codecApi = null; } } catch { }
        try { _mft?.Dispose(); } catch { }
        _mft = null;
    }

    public void Dispose() => ReleaseMft();
}

/// <summary>
/// Universal fallback & 4:4:4 crisp text JPEG encoder with fast sampled-hash unchanged-frame skipping.
/// </summary>
public sealed class JpegVideoEncoder : IVideoEncoder
{
    private readonly ImageCodecInfo _jpegCodec;
    private readonly int _quality;
    private Bitmap? _bitmap;
    private int _width;
    private int _height;
    private ulong _lastFrameHash;
    private DateTime _lastEmitUtc = DateTime.MinValue;
    private volatile bool _forceKeyframe = true;

    public byte CodecId => ProtocolConstants.VideoCodecJpeg;
    public string CodecName => _quality >= 92 ? $"JPEG 4:4:4 (Q={_quality})" : $"JPEG (Q={_quality})";
    public bool PrefersGpuNv12 => false;
    public int Width => _width;
    public int Height => _height;

    public JpegVideoEncoder(int quality = 72)
    {
        _quality = Math.Clamp(quality, 25, 96);
        _jpegCodec = ImageCodecInfo.GetImageEncoders().First(c => c.FormatID == ImageFormat.Jpeg.Guid);
    }

    public void RequestKeyframe() => _forceKeyframe = true;

    public EncodedVideoPacket? Encode(byte[] bgraData, int width, int height, long timestamp100Ns)
    {
        ulong hash = ComputeFastHash(bgraData);
        bool force = _forceKeyframe || _width != width || _height != height || (DateTime.UtcNow - _lastEmitUtc).TotalMilliseconds >= 1000;
        if (!force && hash == _lastFrameHash) return null;

        _forceKeyframe = false;
        _lastFrameHash = hash;
        _lastEmitUtc = DateTime.UtcNow;

        if (_bitmap == null || _width != width || _height != height)
        {
            _bitmap?.Dispose();
            _bitmap = new Bitmap(width, height, PixelFormat.Format32bppRgb);
            _width = width;
            _height = height;
        }

        var rect = new Rectangle(0, 0, width, height);
        var bd = _bitmap.LockBits(rect, ImageLockMode.WriteOnly, PixelFormat.Format32bppRgb);
        try
        {
            int rowBytes = width * 4;
            unsafe
            {
                fixed (byte* src = bgraData)
                {
                    byte* dst = (byte*)bd.Scan0;
                    if (bd.Stride == rowBytes)
                        Buffer.MemoryCopy(src, dst, (long)rowBytes * height, (long)rowBytes * height);
                    else
                        for (int y = 0; y < height; y++)
                            Buffer.MemoryCopy(src + (long)y * rowBytes, dst + (long)y * bd.Stride, rowBytes, rowBytes);
                }
            }
        }
        finally { _bitmap.UnlockBits(bd); }

        using var ms = new MemoryStream(64 * 1024);
        using var ep = new EncoderParameters(1);
        ep.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, (long)_quality);
        _bitmap.Save(ms, _jpegCodec, ep);

        return new EncodedVideoPacket(ms.ToArray(), width, height, ProtocolConstants.VideoCodecJpeg, ProtocolConstants.VideoFlagKeyframe);
    }

    private static ulong ComputeFastHash(byte[] data)
    {
        ulong h = 14695981039346656037UL;
        int step = Math.Max(64, data.Length / 4096);
        for (int i = 0; i < data.Length; i += step)
        {
            h ^= data[i];
            h *= 1099511628211UL;
        }
        return h;
    }

    public void Dispose()
    {
        _bitmap?.Dispose();
        _bitmap = null;
    }
}
