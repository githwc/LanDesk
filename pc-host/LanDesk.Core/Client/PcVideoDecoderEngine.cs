using System.Collections.Concurrent;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Runtime.InteropServices;
using LanDesk.Core.Codecs;
using LanDesk.Core.Protocol;
using Vortice.Direct3D11;
using Vortice.MediaFoundation;

namespace LanDesk.Core.Client;

/// <summary>
/// Ultra-Low-Latency Windows GPU Hardware Video Decoder Engine for PC-to-PC Remote Control:
/// - Supports Hardware DXVA/D3D11 HEVC (H.265), Hardware/Inbox H.264 (AVC), and JPEG 4:4:4
/// - Zero-Copy GPU NV12 output straight into D3D11VideoRenderer (0ms CPU readback on AMD/NVIDIA/Intel!)
/// - Seamless CPU NV12 &amp; automatic HEVC -> H.264 -> JPEG fallback if a PC lacks HEVC Video Extensions
/// - Decoupled decode thread with overflow IDR recovery (never stalls socket read or corrupts DPB!)
/// </summary>
public sealed class PcVideoDecoderEngine : IDisposable
{
    private const int MF_E_TRANSFORM_NEED_MORE_INPUT = unchecked((int)0xC00D6D72);
    private const int MF_E_TRANSFORM_STREAM_CHANGE = unchecked((int)0xC00D6D61);

    private static readonly Guid CLSID_CMSH264DecoderMFT = new("62CE7E72-4C71-4D20-B15D-452831A87D9D");
    private static readonly Guid CODECAPI_AVDecVideoAcceleration_H264 = new("F7DB8A2F-4F48-4EE8-AE31-8B6EBE558AE2");

    private readonly D3D11VideoRenderer _renderer;
    private readonly BlockingCollection<IncomingPcVideoFrame> _queue = new(24);
    private readonly object _codecLock = new();

    private Thread? _decodeThread;
    private volatile bool _running;
    private volatile bool _disposed;
    private volatile bool _waitingForKeyframe = true;
    private int _renderedInWindow;

    // Active MediaFoundation Decoder MFT state
    private IMFActivate? _activate;
    private IMFTransform? _mft;
    private IMFDXGIDeviceManager? _dxgiManager;
    private MfCodecCommon.ICodecAPI? _codecApi;
    private bool _providesSamples;
    private bool _d3dBound;
    private int _outBufSize;
    private IMFSample? _reusableOutSample;
    private IMFMediaBuffer? _reusableOutBuf;
    private int _codecW;
    private int _codecH;
    private int _surfaceH;
    private byte _codecId;
    private long _frameIdx;

    public string ActiveDecoderName { get; private set; } = "待机";
    public event Action<int, int, string>? ResolutionOrDecoderChanged;
    public event Action<byte, string>? CodecFallbackRequested;
    public event Action? RequestKeyframeNeeded;

    public PcVideoDecoderEngine(D3D11VideoRenderer renderer)
    {
        _renderer = renderer;
    }

    public int ConsumeRenderedFrameCount() => Interlocked.Exchange(ref _renderedInWindow, 0);

    public void Start()
    {
        if (_running || _disposed) return;
        _running = true;
        _decodeThread = new Thread(DecodeLoop)
        {
            Name = "LanDesk-PcClientDecoder",
            IsBackground = true,
            Priority = ThreadPriority.AboveNormal
        };
        _decodeThread.Start();
    }

    public void SubmitFrame(IncomingPcVideoFrame frame)
    {
        if (!_running || _disposed) return;

        if (frame.CodecId == ProtocolConstants.VideoCodecJpeg)
        {
            while (_queue.TryTake(out _)) { }
            _queue.TryAdd(frame);
            return;
        }

        if (_queue.Count >= 18)
        {
            bool isKf = (frame.Flags & ProtocolConstants.VideoFlagKeyframe) != 0;
            while (_queue.TryTake(out _)) { }
            if (!isKf)
            {
                _waitingForKeyframe = true;
                RequestKeyframeNeeded?.Invoke();
                return;
            }
        }
        _queue.TryAdd(frame);
    }

    private void DecodeLoop()
    {
        try
        {
            MfCodecCommon.EnsureMfStartup();
            while (_running && !_disposed)
            {
                if (!_queue.TryTake(out var frame, 40)) continue;

                if (frame.CodecId == ProtocolConstants.VideoCodecJpeg)
                {
                    DecodeJpeg(frame);
                }
                else if (frame.CodecId is ProtocolConstants.VideoCodecH264 or ProtocolConstants.VideoCodecHevc)
                {
                    DecodeHardwareVideo(frame);
                }
            }
        }
        catch { }
        finally
        {
            lock (_codecLock) ReleaseMftLocked();
        }
    }

    private void DecodeJpeg(IncomingPcVideoFrame frame)
    {
        lock (_codecLock)
        {
            if (_mft != null) ReleaseMftLocked();
        }
        try
        {
            using var ms = new MemoryStream(frame.Data, writable: false);
            using var bmp = new Bitmap(ms);
            int w = bmp.Width;
            int h = bmp.Height;
            var rect = new Rectangle(0, 0, w, h);
            var data = bmp.LockBits(rect, ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
            try
            {
                int stride = Math.Abs(data.Stride);
                var bytes = new byte[stride * h];
                Marshal.Copy(data.Scan0, bytes, 0, bytes.Length);
                if (_renderer.PresentBgra(bytes, stride, w, h))
                {
                    Interlocked.Increment(ref _renderedInWindow);
                    if (_codecId != ProtocolConstants.VideoCodecJpeg || _codecW != w || _codecH != h)
                    {
                        _codecId = ProtocolConstants.VideoCodecJpeg;
                        _codecW = w;
                        _codecH = h;
                        ActiveDecoderName = "JPEG 4:4:4";
                        ResolutionOrDecoderChanged?.Invoke(w, h, ActiveDecoderName);
                    }
                }
            }
            finally { bmp.UnlockBits(data); }
        }
        catch { }
    }

    private void DecodeHardwareVideo(IncomingPcVideoFrame frame)
    {
        bool isKf = (frame.Flags & ProtocolConstants.VideoFlagKeyframe) != 0;
        bool hasCfg = (frame.Flags & ProtocolConstants.VideoFlagConfig) != 0;

        lock (_codecLock)
        {
            if (_mft == null || _codecW != frame.Width || _codecH != frame.Height || _codecId != frame.CodecId)
            {
                if (!isKf && !hasCfg) return;
                if (!InitDecoderLocked(frame.Width, frame.Height, frame.CodecId, out string failReason))
                {
                    _waitingForKeyframe = true;
                    CodecFallbackRequested?.Invoke(frame.CodecId, failReason);
                    return;
                }
                _waitingForKeyframe = false;
            }

            if (_waitingForKeyframe)
            {
                if (!isKf) return;
                _waitingForKeyframe = false;
            }

            if (_mft == null) return;

            try
            {
                using var inSample = MediaFactory.MFCreateSample();
                using var inBuf = MediaFactory.MFCreateMemoryBuffer(frame.Data.Length);
                inBuf.Lock(out IntPtr pDst, out _, out _);
                try
                {
                    Marshal.Copy(frame.Data, 0, pDst, frame.Data.Length);
                    inBuf.CurrentLength = frame.Data.Length;
                }
                finally { inBuf.Unlock(); }

                inSample.AddBuffer(inBuf);
                inSample.SampleTime = _frameIdx * 83_333L;
                inSample.SampleDuration = 83_333L;
                _frameIdx++;

                try
                {
                    _mft.ProcessInput(0, inSample, 0);
                }
                catch
                {
                    // Drain any pending output first, then retry input once
                    DrainAllReadyOutputsLocked();
                    try
                    {
                        _mft.ProcessInput(0, inSample, 0);
                    }
                    catch
                    {
                        try { _mft.ProcessMessage(TMessageType.MessageCommandFlush, UIntPtr.Zero); } catch { }
                        _waitingForKeyframe = true;
                        RequestKeyframeNeeded?.Invoke();
                        return;
                    }
                }

                DrainAllReadyOutputsLocked();
            }
            catch (Exception ex)
            {
                ReleaseMftLocked();
                _waitingForKeyframe = true;
                CodecFallbackRequested?.Invoke(frame.CodecId, ex.Message);
            }
        }
    }

    private void DrainAllReadyOutputsLocked()
    {
        if (_mft == null) return;

        // Drain ALL simultaneously ready output samples and present the newest one (0 buffer hoarding!)
        IMFSample? newestSample = null;
        bool newestIsOwned = false;
        try
        {
            for (int guard = 0; guard < 12; guard++)
            {
                var outBuf = new OutputDataBuffer { StreamID = 0 };
                if (!_providesSamples)
                {
                    if (_reusableOutBuf != null) _reusableOutBuf.CurrentLength = 0;
                    outBuf.Sample = _reusableOutSample;
                }

                var hr = _mft.ProcessOutput(ProcessOutputFlags.None, 1, ref outBuf, out _);
                if (hr.Code == MF_E_TRANSFORM_STREAM_CHANGE)
                {
                    ConfigureNv12OutputTypeLocked();
                    continue;
                }
                if (hr.Code == MF_E_TRANSFORM_NEED_MORE_INPUT || hr.Failure)
                    break;

                if (outBuf.Sample != null)
                {
                    if (newestSample != null && newestIsOwned && !ReferenceEquals(newestSample, outBuf.Sample))
                    {
                        try { newestSample.Dispose(); } catch { }
                    }
                    newestSample = outBuf.Sample;
                    newestIsOwned = _providesSamples;
                }
            }

            if (newestSample != null)
            {
                PresentDecodedSampleLocked(newestSample);
            }
        }
        finally
        {
            if (newestSample != null && newestIsOwned)
            {
                try { newestSample.Dispose(); } catch { }
            }
        }
    }

    private void PresentDecodedSampleLocked(IMFSample sample)
    {
        if (sample.BufferCount == 0) return;
        using var buf = sample.GetBufferByIndex(0);

        // 1. ZERO-COPY GPU PATH: Check for IMFDXGIBuffer (DXVA/D3D11 hardware decoded NV12 texture in VRAM!)
        if (_d3dBound)
        {
            try
            {
                using var dxgiBuf = buf.QueryInterfaceOrNull<IMFDXGIBuffer>();
                if (dxgiBuf != null)
                {
                    IntPtr texPtr = dxgiBuf.GetResource(MfCodecCommon.IID_ID3D11Texture2D);
                    if (texPtr != IntPtr.Zero)
                    {
                        using var gpuTex = new ID3D11Texture2D(texPtr);
                        uint subIdx = (uint)dxgiBuf.SubresourceIndex;
                        if (_renderer.PresentGpuNv12(gpuTex, subIdx, _codecW, _codecH))
                        {
                            Interlocked.Increment(ref _renderedInWindow);
                            return;
                        }
                    }
                }
            }
            catch { }
        }

        // 2. CPU NV12 PATH (2D buffer or linear contiguous NV12 buffer) -> GPU HLSL NV12->BGRA upload!
        try
        {
            using var buf2d = buf.QueryInterfaceOrNull<IMF2DBuffer>();
            if (buf2d != null)
            {
                buf2d.Lock2D(out IntPtr scan0, out int pitch);
                try
                {
                    int stride = Math.Abs(pitch);
                    int planeH = _surfaceH >= _codecH ? _surfaceH : _codecH;
                    IntPtr uvPtr = IntPtr.Add(scan0, stride * planeH);
                    if (_renderer.PresentCpuNv12(scan0, stride, uvPtr, stride, _codecW, _codecH))
                        Interlocked.Increment(ref _renderedInWindow);
                    return;
                }
                finally { buf2d.Unlock2D(); }
            }
        }
        catch { }

        try
        {
            buf.Lock(out IntPtr pData, out _, out int curLen);
            try
            {
                int planeH = _surfaceH >= _codecH ? _surfaceH : _codecH;
                int needed = _codecW * planeH + _codecW * (_codecH / 2);
                if (curLen >= needed)
                {
                    IntPtr uvPtr = IntPtr.Add(pData, _codecW * planeH);
                    if (_renderer.PresentCpuNv12(pData, _codecW, uvPtr, _codecW, _codecW, _codecH))
                        Interlocked.Increment(ref _renderedInWindow);
                }
            }
            finally { buf.Unlock(); }
        }
        catch { }
    }

    private bool InitDecoderLocked(int width, int height, byte codecId, out string failReason)
    {
        ReleaseMftLocked();
        failReason = "";
        bool isHevc = codecId == ProtocolConstants.VideoCodecHevc;
        Guid subtype = isHevc ? MfCodecCommon.MFVideoFormat_HEVC : MfCodecCommon.MFVideoFormat_H264;

        var inTypeInfo = new RegisterTypeInfo
        {
            GuidMajorType = MediaTypeGuids.Video,
            GuidSubtype = subtype
        };

        // Enumerate ALL available decoders (Hardware + Sync + Async, sorted by preference)
        const uint flags = 0x01u /* SYNCMFT */ | 0x02u /* ASYNCMFT */ | 0x04u /* HARDWARE */ | 0x40u /* SORTANDFILTER */;
        var candidates = new List<(IMFActivate? act, string name, bool isBuiltinH264)>();

        try
        {
            MediaFactory.MFTEnumEx(
                TransformCategoryGuids.VideoDecoder,
                flags,
                inTypeInfo,
                null,
                out IntPtr activatesPtr,
                out uint count);

            if (count > 0 && activatesPtr != IntPtr.Zero)
            {
                try
                {
                    for (int i = 0; i < count; i++)
                    {
                        IntPtr pAct = Marshal.ReadIntPtr(activatesPtr, i * IntPtr.Size);
                        var act = new IMFActivate(pAct);
                        string name = "";
                        try { name = act.GetString(MfCodecCommon.MFT_FRIENDLY_NAME_Attribute) ?? ""; } catch { }
                        candidates.Add((act, string.IsNullOrWhiteSpace(name) ? (isHevc ? "HEVC Decoder" : "H.264 Decoder") : name, false));
                    }
                }
                finally { Marshal.FreeCoTaskMem(activatesPtr); }
            }
        }
        catch (Exception ex) { failReason = ex.Message; }

        if (!isHevc && candidates.Count == 0)
        {
            // Guaranteed Windows 10/11 Inbox Microsoft H.264 Decoder MFT (DXVA hardware-accelerated!)
            candidates.Add((null, "Microsoft H264 Video Decoder MFT", true));
        }

        if (candidates.Count == 0)
        {
            failReason = isHevc
                ? "本机未检测到 HEVC (H.265) 解码器，自动切换至 H.264"
                : "本机未找到 H.264 解码器";
            return false;
        }

        Exception? lastErr = null;
        foreach (var cand in candidates)
        {
            try
            {
                IMFTransform mft;
                if (cand.act != null)
                {
                    mft = cand.act.ActivateObject<IMFTransform>();
                }
                else
                {
                    Guid clsid = CLSID_CMSH264DecoderMFT;
                    Guid iid = MfCodecCommon.IID_IMFTransform;
                    int hr = MfCodecCommon.CoCreateInstance(ref clsid, IntPtr.Zero, 1 /* CLSCTX_INPROC_SERVER */, ref iid, out IntPtr pUnk);
                    if (hr < 0 || pUnk == IntPtr.Zero) throw new InvalidOperationException($"CoCreate H264 Decoder 0x{hr:X8}");
                    mft = new IMFTransform(pUnk);
                }

                if (TryConfigureDecoderMftLocked(mft, cand.name, width, height, codecId, subtype))
                {
                    _activate = cand.act;
                    // Dispose unused activates
                    foreach (var other in candidates)
                    {
                        if (other.act != null && !ReferenceEquals(other.act, cand.act))
                        {
                            try { other.act.Dispose(); } catch { }
                        }
                    }
                    return true;
                }
                try { mft.Dispose(); } catch { }
            }
            catch (Exception ex)
            {
                lastErr = ex;
                ReleaseMftLocked();
            }
        }

        foreach (var c in candidates)
        {
            if (c.act != null) { try { c.act.Dispose(); } catch { } }
        }
        failReason = lastErr?.Message ?? "解码器初始化失败";
        return false;
    }

    private bool TryConfigureDecoderMftLocked(IMFTransform mft, string friendlyName, int width, int height, byte codecId, Guid subtype)
    {
        _mft = mft;
        _codecW = width;
        _codecH = height;
        _codecId = codecId;
        _frameIdx = 0;

        try
        {
            using var attrs = _mft.Attributes;
            uint asyncVal = 0;
            try { asyncVal = attrs.GetUInt32(TransformAttributeKeys.TransformAsync); } catch { }
            if (asyncVal != 0)
            {
                attrs.Set(TransformAttributeKeys.TransformAsyncUnlock, 1u);
            }
            try { attrs.Set(MfCodecCommon.MF_LOW_LATENCY, 1u); } catch { }
            try { attrs.Set(CODECAPI_AVDecVideoAcceleration_H264, 1u); } catch { }
        }
        catch { }

        // Bind shared D3D11 Device Manager for ZERO-COPY DXVA hardware GPU decoding!
        _d3dBound = false;
        var dev = _renderer.Device;
        if (dev != null)
        {
            try
            {
                _dxgiManager = MediaFactory.MFCreateDXGIDeviceManager();
                _dxgiManager.ResetDevice(dev);
                _mft.ProcessMessage(TMessageType.MessageSetD3DManager, (UIntPtr)_dxgiManager.NativePointer.ToInt64());
                _d3dBound = true;
            }
            catch
            {
                _d3dBound = false;
                try { _dxgiManager?.Dispose(); } catch { }
                _dxgiManager = null;
            }
        }

        // Low-latency ICodecAPI hints
        try
        {
            Guid iid = MfCodecCommon.IID_ICodecAPI;
            if (Marshal.QueryInterface(_mft.NativePointer, ref iid, out IntPtr apiPtr) == 0 && apiPtr != IntPtr.Zero)
            {
                _codecApi = (MfCodecCommon.ICodecAPI)Marshal.GetObjectForIUnknown(apiPtr);
                Marshal.Release(apiPtr);
                MfCodecCommon.TrySetCodecBool(_codecApi, MfCodecCommon.CODECAPI_AVLowLatencyMode, true);
                MfCodecCommon.TrySetCodecUInt32(_codecApi, MfCodecCommon.CODECAPI_AVEncNumWorkerThreads, 0u);
            }
        }
        catch { }

        // Set Input Type (HEVC or H.264)
        using (var inType = MediaFactory.MFCreateMediaType())
        {
            inType.Set(MediaTypeAttributeKeys.MajorType, MediaTypeGuids.Video);
            inType.Set(MediaTypeAttributeKeys.Subtype, subtype);
            inType.Set(MediaTypeAttributeKeys.FrameSize, MfCodecCommon.PackUInt64((uint)width, (uint)height));
            inType.Set(MediaTypeAttributeKeys.InterlaceMode, 2u);
            _mft.SetInputType(0, inType, 0);
        }

        if (!ConfigureNv12OutputTypeLocked())
            return false;

        _mft.ProcessMessage(TMessageType.MessageNotifyBeginStreaming, UIntPtr.Zero);
        _mft.ProcessMessage(TMessageType.MessageNotifyStartOfStream, UIntPtr.Zero);

        string tag = codecId == ProtocolConstants.VideoCodecHevc ? "HEVC" : "H.264";
        ActiveDecoderName = $"{tag} ({friendlyName}{(_d3dBound ? " · GPU 零拷贝" : "")})";
        ResolutionOrDecoderChanged?.Invoke(width, height, ActiveDecoderName);
        return true;
    }

    private bool ConfigureNv12OutputTypeLocked()
    {
        if (_mft == null) return false;
        bool setOk = false;
        for (int i = 0; i < 32; i++)
        {
            IMFMediaType? avail = null;
            try
            {
                avail = _mft.GetOutputAvailableType(0, i);
                if (avail == null) break;
                if (avail.GetGUID(MediaTypeAttributeKeys.Subtype) == MfCodecCommon.MFVideoFormat_NV12)
                {
                    _mft.SetOutputType(0, avail, 0);
                    setOk = true;
                    break;
                }
            }
            catch { break; }
            finally { avail?.Dispose(); }
        }
        if (!setOk)
        {
            using var fallbackOut = MediaFactory.MFCreateMediaType();
            fallbackOut.Set(MediaTypeAttributeKeys.MajorType, MediaTypeGuids.Video);
            fallbackOut.Set(MediaTypeAttributeKeys.Subtype, MfCodecCommon.MFVideoFormat_NV12);
            fallbackOut.Set(MediaTypeAttributeKeys.FrameSize, MfCodecCommon.PackUInt64((uint)_codecW, (uint)_codecH));
            _mft.SetOutputType(0, fallbackOut, 0);
        }

        _surfaceH = _codecH;
        try
        {
            using var curOut = _mft.GetOutputCurrentType(0);
            ulong fs = curOut.GetUInt64(MediaTypeAttributeKeys.FrameSize);
            int nh = (int)(fs & 0xFFFFFFFF);
            if (nh >= _codecH) _surfaceH = nh;
        }
        catch { }

        var info = _mft.GetOutputStreamInfo(0);
        _providesSamples = (info.Flags & (int)(OutputStreamInfoFlags.OutputStreamProvidesSamples | OutputStreamInfoFlags.OutputStreamCanProvideSamples)) != 0;
        _outBufSize = Math.Max(info.Size, Math.Max(_codecW * _codecH * 3 / 2 + 4096, 2 * 1024 * 1024));

        try { _reusableOutBuf?.Dispose(); } catch { }
        try { _reusableOutSample?.Dispose(); } catch { }
        _reusableOutBuf = null;
        _reusableOutSample = null;
        if (!_providesSamples)
        {
            _reusableOutSample = MediaFactory.MFCreateSample();
            _reusableOutBuf = MediaFactory.MFCreateMemoryBuffer(_outBufSize);
            _reusableOutSample.AddBuffer(_reusableOutBuf);
        }
        return true;
    }

    private void ReleaseMftLocked()
    {
        if (_mft != null)
        {
            try { _mft.ProcessMessage(TMessageType.MessageCommandFlush, UIntPtr.Zero); } catch { }
            try { _mft.Dispose(); } catch { }
            _mft = null;
        }
        if (_codecApi != null)
        {
            try { Marshal.ReleaseComObject(_codecApi); } catch { }
            _codecApi = null;
        }
        try { _reusableOutBuf?.Dispose(); } catch { }
        try { _reusableOutSample?.Dispose(); } catch { }
        _reusableOutBuf = null;
        _reusableOutSample = null;
        try { _dxgiManager?.Dispose(); } catch { }
        _dxgiManager = null;
        try { _activate?.Dispose(); } catch { }
        _activate = null;
        _d3dBound = false;
        _codecW = _codecH = 0;
        _codecId = 0;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _running = false;
        try { _queue.CompleteAdding(); } catch { }
        try { _decodeThread?.Join(500); } catch { }
        lock (_codecLock) ReleaseMftLocked();
        try { _queue.Dispose(); } catch { }
    }
}
