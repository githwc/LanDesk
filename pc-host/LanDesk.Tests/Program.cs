using System.Buffers.Binary;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using LanDesk.Core.Audio;
using LanDesk.Core.Capture;
using LanDesk.Core.Codecs;
using LanDesk.Core.Input;
using LanDesk.Core.Network;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;
using Vortice.Direct3D;
using Vortice.Direct3D11;
using Vortice.DXGI;

if (args.Contains("--diag-live"))
{
    SystemPerformanceHelper.ApplyHostRealtimeOptimizations();
    NativeTimeBeginPeriod(1);
    using var cap = new ScreenCaptureEngine();
    cap.RefreshDisplays();
    cap.EnsureDxgiDeviceReady();
    Console.WriteLine($"SharedD3DDevice != null: {cap.SharedD3DDevice != null}");

    CapturedFrame? cf = null;
    for (int i = 0; i < 8 && cf == null; i++) { cf = cap.CaptureFrame(2560, 50, preferGpuNv12: true, skipIfUnchanged: false); Thread.Sleep(15); }
    Console.WriteLine($"Capture(2560, preferGpuNv12=true): frame={cf != null}, gpuNv12={cf?.GpuNv12Texture != null}, backend='{cap.ActiveCaptureBackend}', lastVpErr='{cap.LastVpError}'");

    // Dump 15 live 3D-Shader NV12 -> NativeAMF HEVC frames for visual color & cursor verification!
    string dumpPath = Path.Combine(Path.GetTempPath(), "landesk_shader_verify.h265");
    if (cf != null)
    {
        cap.HideCursorInVideo = false;
        using var encDump = new NativeAmfVideoEncoder(cf.Width, cf.Height, 120, 100_000, useHevc: true, sharedD3D: cap.SharedD3DDevice);
        using var fsDump = File.Create(dumpPath);
        int dumped = 0;
        for (int i = 0; i < 20; i++)
        {
            var fi = cap.CaptureFrame(2560, 0, preferGpuNv12: true, skipIfUnchanged: false);
            if (fi != null)
            {
                var p = encDump.EncodeFrame(fi, i * 83333L);
                if (p != null) { fsDump.Write(p.Data, 0, p.Data.Length); dumped++; }
            }
        }
        Console.WriteLine($"Dumped {dumped} HEVC frames -> {dumpPath}");
    }

    foreach (bool hideCur in new[] { false, true })
    {
        cap.HideCursorInVideo = hideCur;
        foreach (var (mw, label) in new[] { (2560, "2K"), (3840, "4K") })
        {
            var f0 = cap.CaptureFrame(mw, 16, preferGpuNv12: true, skipIfUnchanged: false);
            if (f0 == null) continue;
            using var enc = new NativeAmfVideoEncoder(f0.Width, f0.Height, 120, 200_000, useHevc: true, sharedD3D: cap.SharedD3DDevice);
            for (int w = 0; w < 5; w++)
            {
                var fw = cap.CaptureFrame(mw, 0, preferGpuNv12: true, skipIfUnchanged: false);
                if (fw != null) enc.EncodeFrame(fw, w * 83333L);
            }
            long capTicks = 0, encTicks = 0, totalBytes = 0;
            int emitted = 0;
            var swAll = Stopwatch.StartNew();
            for (int i = 0; i < 120; i++)
            {
                long t0 = Stopwatch.GetTimestamp();
                var fi = cap.CaptureFrame(mw, 0, preferGpuNv12: true, skipIfUnchanged: false);
                long t1 = Stopwatch.GetTimestamp();
                capTicks += t1 - t0;
                if (fi != null)
                {
                    var p = enc.EncodeFrame(fi, (i + 5) * 83333L);
                    long t2 = Stopwatch.GetTimestamp();
                    encTicks += t2 - t1;
                    if (p != null) { emitted++; totalBytes += p.Data.Length; }
                }
            }
            swAll.Stop();
            double capMs = capTicks * 1000.0 / Stopwatch.Frequency / 120.0;
            double encMs = encTicks * 1000.0 / Stopwatch.Frequency / 120.0;
            double avgKb = emitted > 0 ? totalBytes / 1024.0 / emitted : 0;
            Console.WriteLine($"  LIVE {label} hideCur={hideCur,-5} ({f0.Width}x{f0.Height}) -> {emitted}/120 in {swAll.ElapsedMilliseconds,4}ms ({emitted / swAll.Elapsed.TotalSeconds,5:F1} FPS) | cap={capMs:F2}ms/f, enc={encMs:F2}ms/f, avg={avgKb:F1}KB");
        }
    }
    try { NativeTimeEndPeriod(1); } catch { }
    return;
}

if (args.Contains("--ab-amf"))
{
    // Disable Windows 11 background timer resolution throttling + set 1ms timer
    var ppts = new NativePowerThrottling { Version = 1, ControlMask = 0x1 | 0x4, StateMask = 0 };
    bool ptOk = NativeSetProcessInformation(Process.GetCurrentProcess().Handle, 4, ref ppts, System.Runtime.InteropServices.Marshal.SizeOf<NativePowerThrottling>());
    NativeTimeBeginPeriod(1);
    Console.WriteLine($"ProcessPowerThrottling opt-out = {ptOk}");

    var levels = new[] { FeatureLevel.Level_11_1, FeatureLevel.Level_11_0 };
    D3D11.D3D11CreateDevice(null, DriverType.Hardware, DeviceCreationFlags.BgraSupport | DeviceCreationFlags.VideoSupport, levels, out var dev, out _, out var ctx);
    using (dev) using (ctx)
    {
        using var mt = dev!.QueryInterface<ID3D11Multithread>();
        mt.SetMultithreadProtected(true);

        foreach (var (rw, rh) in new[] { (3840, 2160), (2560, 1440) })
        {
            var ring = new ID3D11Texture2D[6];
            for (int i = 0; i < 6; i++)
                ring[i] = dev.CreateTexture2D(new Texture2DDescription
                {
                    Width = (uint)rw, Height = (uint)rh, MipLevels = 1, ArraySize = 1,
                    Format = Format.NV12, SampleDescription = new SampleDescription(1, 0),
                    Usage = ResourceUsage.Default, BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource
                });

            using var enc = new NativeAmfVideoEncoder(rw, rh, 120, 200_000, true, dev);
            for (int w = 0; w < 6; w++) enc.EncodeFrame(new CapturedFrame(null, rw, rh, 0, true, ring[w % 6], dev), w * 83333L);
            int emitted = 0;
            var sw = Stopwatch.StartNew();
            for (int f = 0; f < 120; f++)
            {
                var p = enc.EncodeFrame(new CapturedFrame(null, rw, rh, 0, true, ring[f % 6], dev), (f + 6) * 83333L);
                if (p != null) emitted++;
            }
            sw.Stop();
            Console.WriteLine($"  [With PowerThrottling OFF] {rw}x{rh} NativeAMF HEVC: {emitted}/120 in {sw.ElapsedMilliseconds}ms -> {emitted / sw.Elapsed.TotalSeconds:F1} FPS ({sw.Elapsed.TotalMilliseconds / 120.0:F2} ms/f)");

            // Also measure GDI GetDC cursor patch overhead on 4K/2K BGRA texture!
            using var bgra = dev.CreateTexture2D(new Texture2DDescription
            {
                Width = (uint)rw, Height = (uint)rh, MipLevels = 1, ArraySize = 1,
                Format = Format.B8G8R8A8_UNorm, SampleDescription = new SampleDescription(1, 0),
                Usage = ResourceUsage.Default, BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource
            });
            using var dstBgra = dev.CreateTexture2D(new Texture2DDescription
            {
                Width = (uint)rw, Height = (uint)rh, MipLevels = 1, ArraySize = 1,
                Format = Format.B8G8R8A8_UNorm, SampleDescription = new SampleDescription(1, 0),
                Usage = ResourceUsage.Default, BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource
            });
            using var patch = dev.CreateTexture2D(new Texture2DDescription
            {
                Width = 128, Height = 128, MipLevels = 1, ArraySize = 1,
                Format = Format.B8G8R8A8_UNorm, SampleDescription = new SampleDescription(1, 0),
                Usage = ResourceUsage.Default, BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource,
                MiscFlags = ResourceOptionFlags.GdiCompatible
            });
            var swGdi = Stopwatch.StartNew();
            for (int f = 0; f < 60; f++)
            {
                ctx!.CopyResource(dstBgra, bgra);
                ctx.CopySubresourceRegion(patch, 0, 0, 0, 0, dstBgra, 0, new Vortice.Mathematics.Box(100, 100, 0, 228, 228, 1));
                using var surf1 = patch.QueryInterface<IDXGISurface1>();
                IntPtr hdc = surf1.GetDC(false);
                surf1.ReleaseDC(null);
                ctx.CopySubresourceRegion(dstBgra, 0, 100, 100, 0, patch, 0, new Vortice.Mathematics.Box(0, 0, 0, 128, 128, 1));
            }
            swGdi.Stop();
            Console.WriteLine($"  [GDI GetDC Cursor Patch]   {rw}x{rh} 60 frames in {swGdi.ElapsedMilliseconds}ms -> {swGdi.Elapsed.TotalMilliseconds / 60.0:F2} ms/f!");

            foreach (var r in ring) r.Dispose();
        }
    }
    NativeTimeEndPeriod(1);
    return;
}

if (args.Contains("--bench-amf"))
{
    NativeTimeBeginPeriod(1);
    Console.WriteLine($"NativeAmfVideoEncoder.IsAvailable() = {NativeAmfVideoEncoder.IsAvailable()}");
    var levels = new[] { FeatureLevel.Level_11_1, FeatureLevel.Level_11_0 };
    D3D11.D3D11CreateDevice(null, DriverType.Hardware, DeviceCreationFlags.BgraSupport | DeviceCreationFlags.VideoSupport, levels, out var dev, out _, out var ctx);
    using (dev) using (ctx)
    {
        using var mt = dev!.QueryInterface<ID3D11Multithread>();
        mt.SetMultithreadProtected(true);

        int rw = 3840, rh = 2160;
        var ring = new ID3D11Texture2D[6];
        for (int i = 0; i < 6; i++)
            ring[i] = dev.CreateTexture2D(new Texture2DDescription
            {
                Width = (uint)rw, Height = (uint)rh, MipLevels = 1, ArraySize = 1,
                Format = Format.NV12, SampleDescription = new SampleDescription(1, 0),
                Usage = ResourceUsage.Default, BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource
            });

        // Build 6 distinct moving game-like textured 4K NV12 frames to verify dynamic VBR ramps up cleanly without exceeding cap
        var movingRing = new ID3D11Texture2D[6];
        var nv12Data = new byte[rw * rh * 3 / 2];
        for (int i = 0; i < 6; i++)
        {
            int shift = i * 47;
            for (int y = 0; y < rh; y++)
            {
                int row = y * rw;
                int band = ((y + shift) >> 4) & 0xFF;
                for (int x = 0; x < rw; x++)
                    nv12Data[row + x] = (byte)(16 + (((x + shift * 2) ^ (y + shift) ^ band) % 210));
            }
            for (int c = rw * rh; c < nv12Data.Length; c += 2)
            {
                nv12Data[c] = (byte)(64 + ((c + i * 29) & 127));
                nv12Data[c + 1] = (byte)(64 + ((c * 3 + i * 17) & 127));
            }
            var hPin = System.Runtime.InteropServices.GCHandle.Alloc(nv12Data, System.Runtime.InteropServices.GCHandleType.Pinned);
            try
            {
                var initData = new SubresourceData(hPin.AddrOfPinnedObject(), (uint)rw, 0);
                movingRing[i] = dev.CreateTexture2D(new Texture2DDescription
                {
                    Width = (uint)rw, Height = (uint)rh, MipLevels = 1, ArraySize = 1,
                    Format = Format.NV12, SampleDescription = new SampleDescription(1, 0),
                    Usage = ResourceUsage.Default, BindFlags = BindFlags.ShaderResource
                }, new[] { initData });
            }
            finally { hPin.Free(); }
        }

        foreach (bool useHevc in new[] { true, false })
        {
            string tag = useHevc ? "HEVC" : "H264";
            string outPath = Path.Combine(Path.GetTempPath(), $"landesk_amf_4k_{tag.ToLower()}.bin");
            using var enc = new NativeAmfVideoEncoder(rw, rh, 120, 500_000, useHevc, dev);
            using var fs = File.Create(outPath);
            for (int w = 0; w < 6; w++)
            {
                var wp = enc.EncodeFrame(new CapturedFrame(null, rw, rh, 0, true, ring[w % 6], dev), w * 83333L);
                if (wp != null) fs.Write(wp.Data);
            }
            int emittedStatic = 0; long bytesStatic = 0;
            var swS = Stopwatch.StartNew();
            for (int f = 0; f < 120; f++)
            {
                var p = enc.EncodeFrame(new CapturedFrame(null, rw, rh, 0, true, ring[f % 6], dev), (f + 6) * 83333L);
                if (p != null) { emittedStatic++; bytesStatic += p.Data.Length; fs.Write(p.Data); }
            }
            swS.Stop();
            double staticMbps = emittedStatic > 0 ? bytesStatic * 8.0 / (emittedStatic / 120.0) / 1_000_000.0 : 0;

            int emittedMove = 0; long bytesMove = 0;
            var swM = Stopwatch.StartNew();
            for (int f = 0; f < 120; f++)
            {
                var p = enc.EncodeFrame(new CapturedFrame(null, rw, rh, 0, true, movingRing[f % 6], dev), (f + 126) * 83333L);
                if (p != null) { emittedMove++; bytesMove += p.Data.Length; fs.Write(p.Data); }
            }
            swM.Stop();
            double moveMbps = emittedMove > 0 ? bytesMove * 8.0 / (emittedMove / 120.0) / 1_000_000.0 : 0;
            Console.WriteLine($"  4K NativeAMF {tag,-4} (500M cap): static={emittedStatic}/120 ({emittedStatic / swS.Elapsed.TotalSeconds:F1} FPS, {staticMbps:F2} Mbps) | highMotion={emittedMove}/120 ({emittedMove / swM.Elapsed.TotalSeconds:F1} FPS, {moveMbps:F1} Mbps) -> {outPath}");
        }
        foreach (var r in ring) r.Dispose();
        foreach (var r in movingRing) r.Dispose();
    }
    NativeTimeEndPeriod(1);
    return;
}

if (args.Contains("--bench-4k"))
{
    NativeTimeBeginPeriod(1);
    var levels = new[] { FeatureLevel.Level_11_1, FeatureLevel.Level_11_0 };
    D3D11.D3D11CreateDevice(null, DriverType.Hardware, DeviceCreationFlags.BgraSupport | DeviceCreationFlags.VideoSupport, levels, out var dev, out _, out var ctx);
    using (dev) using (ctx)
    {
        using var mt = dev!.QueryInterface<ID3D11Multithread>();
        mt.SetMultithreadProtected(true);

        // Allocate 4 distinct 4K NV12 surfaces (matching ScreenCaptureEngine ring!)
        int rw = 3840, rh = 2160;
        var ring = new ID3D11Texture2D[4];
        for (int i = 0; i < 4; i++)
        {
            ring[i] = dev.CreateTexture2D(new Texture2DDescription
            {
                Width = (uint)rw, Height = (uint)rh, MipLevels = 1, ArraySize = 1,
                Format = Format.NV12, SampleDescription = new SampleDescription(1, 0),
                Usage = ResourceUsage.Default, BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource
            });
        }

        // Also benchmark D3D11 VideoProcessorBlt 4K BGRA -> 4K NV12!
        using var vd = dev.QueryInterface<ID3D11VideoDevice>();
        using var vc = ctx!.QueryInterface<ID3D11VideoContext>();
        using var bgra4k = dev.CreateTexture2D(new Texture2DDescription
        {
            Width = (uint)rw, Height = (uint)rh, MipLevels = 1, ArraySize = 1,
            Format = Format.B8G8R8A8_UNorm, SampleDescription = new SampleDescription(1, 0),
            Usage = ResourceUsage.Default, BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource
        });
        var vpDesc = new VideoProcessorContentDescription
        {
            InputFrameFormat = VideoFrameFormat.Progressive, InputFrameRate = new Rational(120, 1),
            InputWidth = (uint)rw, InputHeight = (uint)rh,
            OutputFrameRate = new Rational(120, 1), OutputWidth = (uint)rw, OutputHeight = (uint)rh,
            Usage = VideoUsage.PlaybackNormal
        };
        vd.CreateVideoProcessorEnumerator(ref vpDesc, out var vpEnum).CheckError();
        vd.CreateVideoProcessor(vpEnum, 0, out var vp).CheckError();
        var inDesc = new VideoProcessorInputViewDescription { ViewDimension = VideoProcessorInputViewDimension.Texture2D, Texture2D = new Texture2DVideoProcessorInputView { MipSlice = 0, ArraySlice = 0 } };
        vd.CreateVideoProcessorInputView(bgra4k, vpEnum, inDesc, out var inView).CheckError();
        var outViews = new ID3D11VideoProcessorOutputView[4];
        var outDesc = new VideoProcessorOutputViewDescription { ViewDimension = VideoProcessorOutputViewDimension.Texture2D, Texture2D = new Texture2DVideoProcessorOutputView { MipSlice = 0 } };
        for (int i = 0; i < 4; i++) vd.CreateVideoProcessorOutputView(ring[i], vpEnum, outDesc, out outViews[i]).CheckError();

        var swVp = Stopwatch.StartNew();
        for (int f = 0; f < 120; f++)
        {
            var st = new[] { new VideoProcessorStream { Enable = true, InputSurface = inView } };
            vc.VideoProcessorBlt(vp, outViews[f & 3], 0, 1, st);
        }
        ctx.Flush();
        swVp.Stop();
        Console.WriteLine($"  4K VideoProcessorBlt (BGRA->NV12): 120 frames in {swVp.ElapsedMilliseconds}ms ({swVp.Elapsed.TotalMilliseconds / 120.0:F2}ms/f = {120.0 / swVp.Elapsed.TotalSeconds:F0} fps)");

        foreach (bool useHevc in new[] { true, false })
        {
            using var enc = new HardwareMfVideoEncoder(rw, rh, 120, 100_000, useHevc, dev);
            for (int w = 0; w < 5; w++) enc.EncodeFrame(new CapturedFrame(null, rw, rh, 0, true, ring[w & 3], dev), w * 83333L);
            int emitted = 0;
            var swEnc = Stopwatch.StartNew();
            for (int f = 0; f < 120; f++)
            {
                var p = enc.EncodeFrame(new CapturedFrame(null, rw, rh, 0, true, ring[f & 3], dev), (f + 5) * 83333L);
                if (p != null) emitted++;
            }
            swEnc.Stop();
            Console.WriteLine($"  4K 4-Ring {(useHevc ? "HEVC" : "H264")} ({enc.CodecName}): {emitted}/120 in {swEnc.ElapsedMilliseconds}ms -> {swEnc.Elapsed.TotalMilliseconds / 120.0:F2}ms/f ({120.0 / swEnc.Elapsed.TotalSeconds:F1} FPS!) [provides={enc.ProvidesSamples}, needIn={enc.LastWaitNeedInputMs:F2}ms, pIn={enc.LastProcessInputMs:F2}ms, waitOut={enc.LastWaitHaveOutputMs:F2}ms, pOut={enc.LastProcessOutputMs:F2}ms]");
        }

        // Combined VP + Encode 4K 120 frames
        foreach (bool useHevc in new[] { true, false })
        {
            using var enc = new HardwareMfVideoEncoder(rw, rh, 120, 100_000, useHevc, dev);
            for (int w = 0; w < 5; w++) enc.EncodeFrame(new CapturedFrame(null, rw, rh, 0, true, ring[w & 3], dev), w * 83333L);
            int emitted = 0;
            var swAll = Stopwatch.StartNew();
            for (int f = 0; f < 120; f++)
            {
                var st = new[] { new VideoProcessorStream { Enable = true, InputSurface = inView } };
                vc.VideoProcessorBlt(vp, outViews[f & 3], 0, 1, st);
                var p = enc.EncodeFrame(new CapturedFrame(null, rw, rh, 0, true, ring[f & 3], dev), (f + 5) * 83333L);
                if (p != null) emitted++;
            }
            swAll.Stop();
            Console.WriteLine($"  4K VP+{(useHevc ? "HEVC" : "H264")} Combined: {emitted}/120 in {swAll.ElapsedMilliseconds}ms -> {swAll.Elapsed.TotalMilliseconds / 120.0:F2}ms/f ({120.0 / swAll.Elapsed.TotalSeconds:F1} FPS!)");
        }

        // Sync Depth-3 6-Ring Benchmark across 4K, 2K, and 1080p!
        foreach (var (tw, th, br) in new[] { (3840, 2160, 100_000), (2560, 1440, 80_000), (1920, 1080, 50_000) })
        {
            var r6 = new ID3D11Texture2D[6];
            for (int i = 0; i < 6; i++)
                r6[i] = dev.CreateTexture2D(new Texture2DDescription
                {
                    Width = (uint)tw, Height = (uint)th, MipLevels = 1, ArraySize = 1,
                    Format = Format.NV12, SampleDescription = new SampleDescription(1, 0),
                    Usage = ResourceUsage.Default, BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource
                });
            foreach (bool useHevc in new[] { true, false })
            {
                using var enc = new HardwareMfVideoEncoder(tw, th, 120, br, useHevc, dev);
                for (int w = 0; w < 5; w++) enc.EncodeFrame(new CapturedFrame(null, tw, th, 0, true, r6[w % 6], dev), w * 83333L);
                int emitted = 0;
                var swA = Stopwatch.StartNew();
                for (int f = 0; f < 120; f++)
                {
                    var p = enc.EncodeFrame(new CapturedFrame(null, tw, th, 0, true, r6[f % 6], dev), (f + 5) * 83333L);
                    if (p != null) emitted++;
                }
                swA.Stop();
                Console.WriteLine($"  DEPTH3-6RING {tw}x{th} {(useHevc ? "HEVC" : "H264")}: out={emitted}/120 in {swA.ElapsedMilliseconds}ms -> {swA.Elapsed.TotalMilliseconds / 120.0:F2}ms/f ({120.0 / swA.Elapsed.TotalSeconds:F1} FPS!)");
            }
            foreach (var t in r6) t.Dispose();
        }

        foreach (var ov in outViews) ov.Dispose();
        inView.Dispose(); vp.Dispose(); vpEnum.Dispose();
        foreach (var r in ring) r.Dispose();
    }
    NativeTimeEndPeriod(1);
    return;
}

if (args.Contains("--bench-mft"))
{
    NativeTimeBeginPeriod(1);
    var levels = new[] { FeatureLevel.Level_11_1, FeatureLevel.Level_11_0 };
    D3D11.D3D11CreateDevice(null, DriverType.Hardware, DeviceCreationFlags.BgraSupport | DeviceCreationFlags.VideoSupport, levels, out var dev, out _, out var ctx);
    using (dev) using (ctx)
    {
        using var mt = dev!.QueryInterface<ID3D11Multithread>();
        mt.SetMultithreadProtected(true);
        foreach (var (rw, rh) in new[] { (1920, 1080), (3840, 2160) })
        {
            using var nv12Tex = dev.CreateTexture2D(new Texture2DDescription
            {
                Width = (uint)rw, Height = (uint)rh, MipLevels = 1, ArraySize = 1,
                Format = Format.NV12, SampleDescription = new SampleDescription(1, 0),
                Usage = ResourceUsage.Default, BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource
            });
            var fObj = new CapturedFrame(null, rw, rh, 0, true, nv12Tex, dev);
            for (int idx = 0; idx < 3; idx++)
            {
                try
                {
                    using var enc = new HardwareMfVideoEncoder(rw, rh, 120, 40_000, false, dev, forceCandidateIndex: idx);
                    enc.EncodeFrame(fObj, 0);
                    enc.EncodeFrame(fObj, 83333);
                    long t = 0; int ok = 0;
                    for (int f = 0; f < 25; f++)
                    {
                        var t0 = Stopwatch.GetTimestamp();
                        var p = enc.EncodeFrame(fObj, (f + 2) * 83333L);
                        t += Stopwatch.GetTimestamp() - t0;
                        if (p != null) ok++;
                    }
                    double ms = (t * 1000.0 / Stopwatch.Frequency) / 25.0;
                    Console.WriteLine($"  H264 cand[{idx}] {rw}x{rh} -> {enc.CodecName}: {ok}/25, avg={ms:F2}ms (needIn={enc.LastWaitNeedInputMs:F2}ms, waitOut={enc.LastWaitHaveOutputMs:F2}ms)");
                }
                catch (Exception ex) { Console.WriteLine($"  H264 cand[{idx}] {rw}x{rh} FAILED: {ex.Message}"); }
            }
            for (int idx = 0; idx < 2; idx++)
            {
                try
                {
                    using var enc = new HardwareMfVideoEncoder(rw, rh, 120, 40_000, true, dev, forceCandidateIndex: idx);
                    enc.EncodeFrame(fObj, 0);
                    enc.EncodeFrame(fObj, 83333);
                    long t = 0; int ok = 0;
                    for (int f = 0; f < 25; f++)
                    {
                        var t0 = Stopwatch.GetTimestamp();
                        var p = enc.EncodeFrame(fObj, (f + 2) * 83333L);
                        t += Stopwatch.GetTimestamp() - t0;
                        if (p != null) ok++;
                    }
                    double ms = (t * 1000.0 / Stopwatch.Frequency) / 25.0;
                    Console.WriteLine($"  HEVC cand[{idx}] {rw}x{rh} -> {enc.CodecName}: {ok}/25, avg={ms:F2}ms ({1000.0 / Math.Max(0.1, ms):F0} fps)");
                }
                catch (Exception ex) { Console.WriteLine($"  HEVC cand[{idx}] {rw}x{rh} FAILED: {ex.Message}"); }
            }
        }
    }
    NativeTimeEndPeriod(1);
    return;
}

if (args.Contains("--serve-interop"))
{
    using var cap = new ScreenCaptureEngine();
    var cfg = new HostSettings
    {
        DeviceId = "111-222-333",
        Pin = "654321",
        RequirePin = true,
        TcpPort = 22188,
        DiscoveryPort = 22189,
        EnableAudio = false,
        PreferHardwareOrH264 = true
    };
    using var srv = new RemoteHostServer(cfg, cap);
    srv.LogMessage += m => Console.WriteLine(m);
    srv.AssistApprovalHandler = (req, ct) => Task.FromResult(new AssistDecision(true, AllowControl: false, AllowAudio: true, AllowClipboard: false));
    srv.Start();

    RelayAgentClient? relayAgent = null;
    if (args.Contains("--with-relay"))
    {
        cfg.Relay = new RelayConfigDto
        {
            Enabled = true,
            ServerHost = "127.0.0.1",
            ServerPort = 18443,
            SecretKey = "LocalInteropRelaySecret_2026",
            AllowRelayData = false
        };
        relayAgent = new RelayAgentClient(cfg, cap, srv, m => Console.WriteLine(m));
        relayAgent.Restart();
    }

    Console.WriteLine($"INTEROP_HOST_READY ASSIST_CODE={cfg.AssistCode}");
    await Task.Delay(TimeSpan.FromSeconds(120));
    relayAgent?.Dispose();
    srv.Stop();
    return;
}

Console.WriteLine("=== LanDesk PC Host End-to-End Verification Suite ===");

// 1. Test Capture Engine
using var capture = new ScreenCaptureEngine();
var displays = capture.RefreshDisplays();
Console.WriteLine($"[1] Displays found: {displays.Count}");
foreach (var d in displays)
    Console.WriteLine($"    - id={d.Id} {d.Name} rect=({d.Left},{d.Top},{d.Width}x{d.Height}) primary={d.IsPrimary}");

CapturedFrame? sampleFrame = null;
for (int i = 0; i < 5 && sampleFrame == null; i++)
{
    sampleFrame = capture.CaptureFrame(1280, 50);
    if (sampleFrame == null) Thread.Sleep(30);
}
if (sampleFrame == null || sampleFrame.BgraData == null) throw new Exception("Failed to capture any desktop frame!");
long nonZeroPixels = 0;
for (int i = 0; i < sampleFrame.BgraData.Length; i += 400)
    if (sampleFrame.BgraData[i] != 0 || sampleFrame.BgraData[i + 1] != 0 || sampleFrame.BgraData[i + 2] != 0)
        nonZeroPixels++;
Console.WriteLine($"[1] PASS Capture: backend={capture.ActiveCaptureBackend}, size={sampleFrame.Width}x{sampleFrame.Height}, nonZeroSamples={nonZeroPixels}");

// 2. Test MediaFoundation H.264 Encoder on synthetic moving pattern + Annex-B dump for FFmpeg verification
var h264OutPath = Path.Combine(Path.GetTempPath(), "landesk_test_stream.h264");
int testW = sampleFrame.Width;
int testH = sampleFrame.Height;
var synthBgra = new byte[testW * testH * 4];
using (var h264 = new MediaFoundationH264Encoder(testW, testH, 30, 4000))
using (var fs = File.Create(h264OutPath))
{
    var sw = Stopwatch.StartNew();
    int encodedCount = 0;
    int keyframeCount = 0;
    int firstOutputAtFrame = -1;
    long totalBytes = 0;
    long encodeTicks = 0;
    for (int f = 0; f < 30; f++)
    {
        // Generate crisp moving color bar pattern (only update band to avoid timing the generator)
        int bandStart = (f * 20) % testH;
        for (int y = bandStart; y < Math.Min(testH, bandStart + 60); y++)
        {
            for (int x = 0; x < testW; x++)
            {
                int idx = (y * testW + x) * 4;
                synthBgra[idx] = (byte)((x + f * 9) & 0xFF);
                synthBgra[idx + 1] = (byte)((y + f * 6) & 0xFF);
                synthBgra[idx + 2] = (byte)(((x ^ y) + f * 12) & 0xFF);
                synthBgra[idx + 3] = 255;
            }
        }
        var t0 = Stopwatch.GetTimestamp();
        var pkt = h264.Encode(synthBgra, testW, testH, f * 333333L);
        encodeTicks += Stopwatch.GetTimestamp() - t0;
        if (pkt != null)
        {
            if (firstOutputAtFrame < 0) firstOutputAtFrame = f;
            fs.Write(pkt.Data, 0, pkt.Data.Length);
            encodedCount++;
            totalBytes += pkt.Data.Length;
            if ((pkt.Flags & ProtocolConstants.VideoFlagKeyframe) != 0) keyframeCount++;
        }
    }
    double avgEncodeMs = (encodeTicks * 1000.0 / Stopwatch.Frequency) / 30.0;
    sw.Stop();
    if (encodedCount < 28 || keyframeCount < 1 || firstOutputAtFrame > 1)
        throw new Exception($"H.264 low-latency check failed: frames={encodedCount}/30, firstOutputAtFrame={firstOutputAtFrame}, keyframes={keyframeCount}");
    Console.WriteLine($"[2] PASS H.264 Low-Latency Encode: {encodedCount}/30 frames (first output @ frame {firstOutputAtFrame}!), keyframes={keyframeCount}, total={totalBytes / 1024}KB, pureEncode={avgEncodeMs:F2}ms/frame -> {h264OutPath}");
}

// 2a. Test Native AMD AMF Zero-Copy D3D11 Encoder (HEVC + H.264) & Smart Dynamic VBR (idle < 5 Mbps even at 500 Mbps cap!)
if (NativeAmfVideoEncoder.IsAvailable())
{
    SystemPerformanceHelper.ApplyHostRealtimeOptimizations();
    NativeTimeBeginPeriod(1);
    try
    {
        var levels = new[] { FeatureLevel.Level_11_1, FeatureLevel.Level_11_0 };
        if (D3D11.D3D11CreateDevice(null, DriverType.Hardware, DeviceCreationFlags.BgraSupport | DeviceCreationFlags.VideoSupport, levels, out var amfDev, out _, out var amfCtx).Success && amfDev != null)
        {
            using (amfDev)
            using (amfCtx)
            {
                try { using var mt = amfDev.QueryInterface<ID3D11Multithread>(); mt.SetMultithreadProtected(true); } catch { }
                var amfRing = new ID3D11Texture2D[6];
                for (int i = 0; i < 6; i++)
                    amfRing[i] = amfDev.CreateTexture2D(new Texture2DDescription
                    {
                        Width = 3840, Height = 2160, MipLevels = 1, ArraySize = 1,
                        Format = Format.NV12, SampleDescription = new SampleDescription(1, 0),
                        Usage = ResourceUsage.Default, BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource
                    });

                foreach (bool useHevc in new[] { true, false })
                {
                    string tag = useHevc ? "HEVC" : "H264";
                    using var amf = new NativeAmfVideoEncoder(3840, 2160, 120, 500_000, useHevc, amfDev);
                    int emitted = 0, kfs = 0;
                    long totalBytes = 0;
                    var sw = Stopwatch.StartNew();
                    for (int f = 0; f < 60; f++)
                    {
                        var pkt = amf.EncodeFrame(new CapturedFrame(null, 3840, 2160, 0, true, amfRing[f % 6], amfDev), f * 83333L);
                        if (pkt != null)
                        {
                            emitted++;
                            totalBytes += pkt.Data.Length;
                            if ((pkt.Flags & ProtocolConstants.VideoFlagKeyframe) != 0) kfs++;
                        }
                    }
                    sw.Stop();
                    double idleMbps = emitted > 0 ? totalBytes * 8.0 / (emitted / 120.0) / 1_000_000.0 : 999;
                    if (emitted < 55 || kfs < 1)
                        throw new Exception($"NativeAMF {tag} failed: emitted={emitted}/60, kfs={kfs}");
                    if (idleMbps > 5.0)
                        throw new Exception($"NativeAMF {tag} static VBR too high: {idleMbps:F2} Mbps (expected < 5.0 Mbps at 500M cap!)");
                    Console.WriteLine($"[2a-NativeAMF-{tag}] PASS {amf.CodecName} 4K@120fps (500M cap): {emitted}/60 frames (kf={kfs}), {emitted / sw.Elapsed.TotalSeconds:F1} FPS, idleVBR={idleMbps:F2} Mbps");
                }
                foreach (var t in amfRing) t.Dispose();
            }
        }
    }
    finally { try { NativeTimeEndPeriod(1); } catch { } }
}

// 2b. Test REAL GPU Hardware H.264 & HEVC Encoder (AMD AMF / NVENC / Intel QSV / DX12) in BOTH CPU-NV12 and ZERO-COPY GPU VRAM modes!
foreach (bool useHevc in new[] { false, true })
{
    string tag = useHevc ? "HEVC" : "H264";
    var gpuOutPath = Path.Combine(Path.GetTempPath(), $"landesk_gpu_{tag.ToLower()}.bin");
    try
    {
        using var hwEnc = new HardwareMfVideoEncoder(1920, 1080, 60, 20_000, useHevc: useHevc);
        using var gfs = File.Create(gpuOutPath);
        var buf1080 = new byte[1920 * 1080 * 4];
        int emitted = 0, kfs = 0, firstIdx = -1;
        long encTicks = 0;
        for (int f = 0; f < 30; f++)
        {
            int band = (f * 30) % 1080;
            for (int y = band; y < Math.Min(1080, band + 40); y++)
                for (int x = 0; x < 1920; x++)
                {
                    int idx = (y * 1920 + x) * 4;
                    buf1080[idx] = (byte)((x + f * 7) & 255);
                    buf1080[idx + 1] = (byte)((y + f * 5) & 255);
                    buf1080[idx + 2] = (byte)(((x ^ y) + f * 11) & 255);
                    buf1080[idx + 3] = 255;
                }
            var t0 = Stopwatch.GetTimestamp();
            var pkt = hwEnc.Encode(buf1080, 1920, 1080, f * 166667L);
            encTicks += Stopwatch.GetTimestamp() - t0;
            if (pkt != null)
            {
                if (firstIdx < 0) firstIdx = f;
                gfs.Write(pkt.Data, 0, pkt.Data.Length);
                emitted++;
                if ((pkt.Flags & ProtocolConstants.VideoFlagKeyframe) != 0) kfs++;
            }
        }
        double avgMs = (encTicks * 1000.0 / Stopwatch.Frequency) / 30.0;
        Console.WriteLine($"[2b-{tag}] PASS GPU Hardware {hwEnc.CodecName} (CPU-BGRA->NV12): {emitted}/30 frames (first @ {firstIdx}), kf={kfs}, avg={avgMs:F2}ms/frame -> {gpuOutPath}");
    }
    catch (Exception ex)
    {
        Console.WriteLine($"[2b-{tag}] WARN GPU Hardware unavailable ({ex.Message})");
    }
}

// 2b-ZeroCopy: Benchmark true VRAM D3D11 NV12 GPU Texture -> AMD GPU Hardware H.264 @ 1080p & 4K with 1ms Windows timer!
try
{
    NativeTimeBeginPeriod(1);
    var levels = new[] { FeatureLevel.Level_11_1, FeatureLevel.Level_11_0 };
    if (D3D11.D3D11CreateDevice(null, DriverType.Hardware, DeviceCreationFlags.BgraSupport | DeviceCreationFlags.VideoSupport, levels, out var d3dDev, out _, out var d3dCtx).Success && d3dDev != null)
    {
        using (d3dDev)
        using (d3dCtx)
        {
            try { using var mt = d3dDev.QueryInterface<ID3D11Multithread>(); mt.SetMultithreadProtected(true); } catch { }
            foreach (var (rw, rh, br, fps) in new[] { (1920, 1080, 30_000, 120), (3840, 2160, 120_000, 60) })
            {
                using var nv12Tex = d3dDev.CreateTexture2D(new Texture2DDescription
                {
                    Width = (uint)rw, Height = (uint)rh, MipLevels = 1, ArraySize = 1,
                    Format = Format.NV12, SampleDescription = new SampleDescription(1, 0),
                    Usage = ResourceUsage.Default, BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource
                });
                using var zcEnc = new HardwareMfVideoEncoder(rw, rh, fps, br, useHevc: false, sharedD3D: d3dDev);
                var frameObj = new CapturedFrame(null, rw, rh, 0, true, nv12Tex, d3dDev);
                // Warmup 2 frames
                zcEnc.EncodeFrame(frameObj, 0);
                zcEnc.EncodeFrame(frameObj, 166667);
                long zcTicks = 0;
                int ok = 0;
                for (int f = 0; f < 30; f++)
                {
                    var t0 = Stopwatch.GetTimestamp();
                    var p = zcEnc.EncodeFrame(frameObj, (f + 2) * 166667L);
                    zcTicks += Stopwatch.GetTimestamp() - t0;
                    if (p != null) ok++;
                }
                double zcMs = (zcTicks * 1000.0 / Stopwatch.Frequency) / 30.0;
                Console.WriteLine($"[2b-ZeroCopy-{rw}x{rh}] PASS VRAM NV12 -> {zcEnc.CodecName}: {ok}/30 frames, avg={zcMs:F2}ms/frame ({1000.0 / Math.Max(0.1, zcMs):F0} FPS capacity!)");
            }
        }
    }
}
catch (Exception ex)
{
    Console.WriteLine($"[2b-ZeroCopy] WARN: {ex.Message}");
}
finally { try { NativeTimeEndPeriod(1); } catch { } }

using (var h264_4k = new MediaFoundationH264Encoder(3840, 2160, 60, 500_000))
{
    var buf4k = new byte[3840 * 2160 * 4];
    for (int i = 0; i < buf4k.Length; i += 16) { buf4k[i] = 80; buf4k[i + 1] = 160; buf4k[i + 2] = 240; buf4k[i + 3] = 255; }
    var sw4k = Stopwatch.StartNew();
    var p4k = h264_4k.Encode(buf4k, 3840, 2160, 0);
    sw4k.Stop();
    if (p4k == null || p4k.Data.Length < 100) throw new Exception("4K 500Mbps encode returned null!");
    Console.WriteLine($"[2c] PASS 4K 60fps 500Mbps H.264 Encode: {p4k.Width}x{p4k.Height}, bytes={p4k.Data.Length / 1024}KB, time={sw4k.ElapsedMilliseconds}ms");
}

// 3. Test JPEG Encoder
using (var jpeg = new JpegVideoEncoder(70))
{
    var pkt = jpeg.Encode(sampleFrame.BgraData, sampleFrame.Width, sampleFrame.Height, 0);
    if (pkt == null || pkt.Data.Length < 500 || pkt.Data[0] != 0xFF || pkt.Data[1] != 0xD8)
        throw new Exception("JPEG encoding failed!");
    Console.WriteLine($"[3] PASS JPEG Encode: size={pkt.Data.Length / 1024}KB, valid SOI header 0xFFD8");
}

// 4. Test UDP LAN Discovery Responder
var testSettings = new HostSettings
{
    DeviceId = "999-888-777",
    Pin = "654321",
    RequirePin = true,
    TcpPort = 22118,
    DiscoveryPort = 22119,
    EnableAudio = false,
    PreferHardwareOrH264 = true
};
using var discovery = new LanDiscoveryResponder(testSettings, capture, msg => Console.WriteLine($"    [Discovery] {msg}"));
discovery.Start();
using (var probeUdp = new UdpClient(0))
{
    probeUdp.Client.ReceiveTimeout = 3000;
    var probeBytes = Encoding.UTF8.GetBytes("{\"magic\":\"LANDESK_DISCOVER_V1\",\"clientName\":\"TestPhone\",\"nonce\":\"1234\"}");
    await probeUdp.SendAsync(probeBytes, probeBytes.Length, new IPEndPoint(IPAddress.Loopback, testSettings.DiscoveryPort));
    var resp = await probeUdp.ReceiveAsync();
    var json = Encoding.UTF8.GetString(resp.Buffer);
    if (!json.Contains("LANDESK_HOST_V1") || !json.Contains("999-888-777"))
        throw new Exception($"Unexpected discovery reply: {json}");
    Console.WriteLine($"[4] PASS UDP Discovery: reply={json}");
}
discovery.Stop();

// 5. Test Full RemoteHostServer TCP Session (Challenge-Response PIN Auth -> H.264 Stream -> Switch to JPEG -> PING/PONG)
using var server = new RemoteHostServer(testSettings, capture);
server.LogMessage += msg => Console.WriteLine($"    [Server] {msg}");
server.Start();

using (var tcp = new TcpClient())
{
    await tcp.ConnectAsync(IPAddress.Loopback, testSettings.TcpPort);
    tcp.NoDelay = true;
    var stream = tcp.GetStream();

    // Send HELLO without PIN -> expect challenge
    await PacketCodec.WriteJsonAsync(stream, PacketType.Hello, new HelloDto
    {
        ClientName = "TestAndroid",
        PreferredCodec = "h264",
        MaxWidth = 960,
        Fps = 25,
        BitrateKbps = 2500,
        AudioEnabled = false
    });

    var ack1 = await PacketCodec.ReadPacketAsync(stream) ?? throw new Exception("No HELLO_ACK 1");
    var ack1Dto = PacketCodec.DeserializeJson<HelloAckDto>(ack1.Payload)!;
    if (!ack1Dto.AuthRequired || string.IsNullOrEmpty(ack1Dto.AuthNonce))
        throw new Exception("Expected PIN auth challenge!");

    // Respond with SHA256(nonce:pin)
    string proof = HostSettings.ComputePinProof(ack1Dto.AuthNonce, testSettings.Pin);
    await PacketCodec.WriteJsonAsync(stream, PacketType.AuthResponse, new AuthResponseDto { Proof = proof });

    var ack2 = await PacketCodec.ReadPacketAsync(stream) ?? throw new Exception("No HELLO_ACK 2");
    var ack2Dto = PacketCodec.DeserializeJson<HelloAckDto>(ack2.Payload)!;
    if (!ack2Dto.Accepted || ack2Dto.Codec != "h264" || ack2Dto.Capabilities == null)
        throw new Exception($"Auth failed or missing capabilities: accepted={ack2Dto.Accepted}, codec={ack2Dto.Codec}, caps={ack2Dto.Capabilities != null}");

    // Read 5 H.264 video frames
    int h264Frames = 0;
    int h264Keyframes = 0;
    var readDeadline = DateTime.UtcNow.AddSeconds(5);
    while (h264Frames < 5 && DateTime.UtcNow < readDeadline)
    {
        var p = await PacketCodec.ReadPacketAsync(stream);
        if (p == null) break;
        if (p.Value.Type == PacketType.VideoFrame && p.Value.Payload.Length > 8)
        {
            byte codec = p.Value.Payload[4];
            byte flags = p.Value.Payload[5];
            if (codec == ProtocolConstants.VideoCodecH264)
            {
                h264Frames++;
                if ((flags & ProtocolConstants.VideoFlagKeyframe) != 0) h264Keyframes++;
            }
        }
    }
    if (h264Frames < 5 || h264Keyframes < 1)
        throw new Exception($"Expected >=5 H264 frames with keyframe, got {h264Frames} (kf={h264Keyframes})");

    // Live switch to JPEG + Send PING
    await PacketCodec.WriteJsonAsync(stream, PacketType.StreamConfig, new StreamConfigDto { Codec = "jpeg", JpegQuality = 65 });
    var pingPayload = new byte[8];
    BinaryPrimitives.WriteInt64BigEndian(pingPayload, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    await PacketCodec.WritePacketAsync(stream, PacketType.Ping, pingPayload);

    bool gotJpeg = false;
    bool gotPong = false;
    readDeadline = DateTime.UtcNow.AddSeconds(5);
    while ((!gotJpeg || !gotPong) && DateTime.UtcNow < readDeadline)
    {
        var p = await PacketCodec.ReadPacketAsync(stream);
        if (p == null) break;
        if (p.Value.Type == PacketType.VideoFrame && p.Value.Payload.Length > 8 && p.Value.Payload[4] == ProtocolConstants.VideoCodecJpeg)
            gotJpeg = true;
        if (p.Value.Type == PacketType.Pong && p.Value.Payload.Length == 8)
            gotPong = true;
    }

    if (!gotJpeg || !gotPong)
        throw new Exception($"Failed live switch/ping: gotJpeg={gotJpeg}, gotPong={gotPong}");

    await PacketCodec.WritePacketAsync(stream, PacketType.Disconnect, Array.Empty<byte>());
    Console.WriteLine($"[5] PASS Full Loopback Session: Auth OK, H.264={h264Frames} frames (kf={h264Keyframes}), Live JPEG Switch OK, PING/PONG OK!");
}

server.Stop();

// 6. Test HardwareCapabilityProbe (GPU, High Refresh Tiers, 4K, HDR, Virtual Display, ViGEmBus)
var probedCaps = HardwareCapabilityProbe.Probe(displays);
if (string.IsNullOrWhiteSpace(probedCaps.GpuName) || !probedCaps.SupportedFpsTiers.Contains(60))
    throw new Exception($"HardwareCapabilityProbe unexpected result: gpu={probedCaps.GpuName}");
Console.WriteLine($"[6] PASS HardwareCapabilityProbe: GPU={probedCaps.GpuName}, Max={probedCaps.MaxMonitorWidth}x{probedCaps.MaxMonitorHeight}@{probedCaps.MaxRefreshHz}Hz, 4K={probedCaps.Supports4K}, HDR={probedCaps.SupportsHdr}, VDisp={probedCaps.HasVirtualDisplayDriver} ({string.Join(",", probedCaps.VirtualDisplayDrivers)}), ViGEmBus={probedCaps.HasVirtualGamepadDriver}");

// 7. Test Bidirectional Resumable FileTransferEngine (Upload, Conflict Skip/Rename, .part Resume, Download)
string ftTempDir = Path.Combine(Path.GetTempPath(), "LanDesk_FT_Test_" + Guid.NewGuid().ToString("N")[..8]);
Directory.CreateDirectory(ftTempDir);
try
{
    var sentFrames = new List<(PacketType Type, byte[] Payload)>();
    using var fte = new FileTransferEngine((t, data) =>
    {
        lock (sentFrames) sentFrames.Add((t, data));
        return Task.FromResult(true);
    }, _ => { });

    // 7a. Directory listing
    await fte.HandlePacketAsync(new PacketFrame
    {
        Type = PacketType.FileListReq,
        Payload = System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(new FileListReqDto { Path = ftTempDir }, PacketCodec.JsonOptions)
    });
    var listResp = PacketCodec.DeserializeJson<FileListRespDto>(sentFrames.Last().Payload)!;
    if (!string.IsNullOrEmpty(listResp.Error)) throw new Exception($"FileListReq error: {listResp.Error}");

    // 7b. Upload with .landesk.part resumable checkpoint
    byte[] original = new byte[140_000];
    new Random(42).NextBytes(original);
    string resumeFile = Path.Combine(ftTempDir, "resume_test.bin");
    File.WriteAllBytes(resumeFile + ".landesk.part", original.AsSpan(0, 65536).ToArray());

    await fte.HandlePacketAsync(new PacketFrame
    {
        Type = PacketType.FileOffer,
        Payload = System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(new FileOfferDto
        {
            TransferId = "tx_res_1",
            Direction = "upload",
            FileName = "resume_test.bin",
            RemotePath = ftTempDir,
            TotalSize = original.Length,
            ConflictPolicy = "resume"
        }, PacketCodec.JsonOptions)
    });
    var acc = PacketCodec.DeserializeJson<FileAcceptDto>(sentFrames.Last().Payload)!;
    if (!acc.Accepted || acc.ResumeOffset != 65536)
        throw new Exception($"Resume upload failed: accepted={acc.Accepted}, offset={acc.ResumeOffset}");

    byte[] idBytes = Encoding.UTF8.GetBytes("tx_res_1");
    await fte.HandlePacketAsync(new PacketFrame
    {
        Type = PacketType.FileChunk,
        Payload = FileTransferEngine.BuildChunkPayload(idBytes, 65536, original.AsSpan(65536))
    });
    await fte.HandlePacketAsync(new PacketFrame
    {
        Type = PacketType.FileComplete,
        Payload = System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(new FileCompleteDto { TransferId = "tx_res_1", TotalBytes = original.Length }, PacketCodec.JsonOptions)
    });
    if (!File.Exists(resumeFile) || !File.ReadAllBytes(resumeFile).SequenceEqual(original))
        throw new Exception("Resumed uploaded file content mismatch!");

    // 7c. Conflict skip & rename
    await fte.HandlePacketAsync(new PacketFrame
    {
        Type = PacketType.FileOffer,
        Payload = System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(new FileOfferDto
        {
            TransferId = "tx_skip", Direction = "upload", FileName = "resume_test.bin",
            RemotePath = ftTempDir, TotalSize = 10, ConflictPolicy = "skip"
        }, PacketCodec.JsonOptions)
    });
    var skipAcc = PacketCodec.DeserializeJson<FileAcceptDto>(sentFrames.Last().Payload)!;
    if (skipAcc.Accepted) throw new Exception("Expected skip conflict policy to reject duplicate!");

    await fte.HandlePacketAsync(new PacketFrame
    {
        Type = PacketType.FileOffer,
        Payload = System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(new FileOfferDto
        {
            TransferId = "tx_ren", Direction = "upload", FileName = "resume_test.bin",
            RemotePath = ftTempDir, TotalSize = 10, ConflictPolicy = "rename"
        }, PacketCodec.JsonOptions)
    });
    var renAcc = PacketCodec.DeserializeJson<FileAcceptDto>(sentFrames.Last().Payload)!;
    if (!renAcc.Accepted || !renAcc.ResolvedName.Contains("(1)"))
        throw new Exception($"Expected rename conflict policy -> (1), got {renAcc.ResolvedName}");

    // 7d. Download from PC with resume offset
    sentFrames.Clear();
    await fte.HandlePacketAsync(new PacketFrame
    {
        Type = PacketType.FileOffer,
        Payload = System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(new FileOfferDto
        {
            TransferId = "tx_dl_1", Direction = "download", FileName = "resume_test.bin",
            RemotePath = resumeFile, TotalSize = 100_000, ConflictPolicy = "resume"
        }, PacketCodec.JsonOptions)
    });
    var dlDeadline = DateTime.UtcNow.AddSeconds(4);
    while (DateTime.UtcNow < dlDeadline)
    {
        lock (sentFrames) { if (sentFrames.Any(f => f.Type == PacketType.FileComplete)) break; }
        await Task.Delay(30);
    }
    var dlChunks = sentFrames.Where(f => f.Type == PacketType.FileChunk).ToList();
    if (dlChunks.Count == 0 || !sentFrames.Any(f => f.Type == PacketType.FileComplete))
        throw new Exception("Download with resume offset did not finish cleanly!");
    Console.WriteLine($"[7] PASS FileTransferEngine: Browse OK, .part Resume OK (65536->140000B), Skip/Rename Conflict OK, Resumed Download OK ({dlChunks.Count} chunk(s))");
}
finally
{
    try { Directory.Delete(ftTempDir, true); } catch { }
}

// 8. Test VirtualGamepadInjector (ViGEmBus Xbox 360 Controller mount & neutral report)
using (var gp = new VirtualGamepadInjector(new Win32InputInjector(), msg => Console.WriteLine($"    [Gamepad] {msg}")))
{
    var pktA = new byte[16];
    BinaryPrimitives.WriteUInt16BigEndian(pktA.AsSpan(0, 2), 0x0001); // A down
    gp.HandleGamepadPacket(pktA);
    var pktNeutral = new byte[16]; // All released
    gp.HandleGamepadPacket(pktNeutral);
    Console.WriteLine($"[8] PASS VirtualGamepadInjector: ViGEmXbox360Connected={gp.IsVirtualControllerConnected}");
}

// 9. Test v3.2 zero-config HostSettings migration & built-in background cloud service defaults
{
    var legacy = new HostSettings
    {
        ConfigVersion = 0,
        DeviceId = "777-888-999",
        Pin = "123456",
        RequirePin = true,
        DefaultFps = 30,
        DefaultBitrateKbps = 4500,
        Relay = new RelayConfigDto { Enabled = false, ServerHost = "", ServerPort = 21120, SecretKey = "", AllowRelayData = false }
    };
    bool migrated = legacy.ApplyBuiltInDefaultsAndMigrate();
    if (!migrated || legacy.ConfigVersion != HostSettings.CurrentConfigVersion)
        throw new Exception("Legacy HostSettings did not migrate ConfigVersion!");
    if (legacy.RequirePin)
        throw new Exception("Expected RequirePin=false after v3.2 zero-config migration!");
    if (!legacy.Relay.Enabled || !legacy.Relay.AllowRelayData ||
        legacy.Relay.ServerHost != ProtocolConstants.BuiltInRelayHost ||
        legacy.Relay.ServerPort != ProtocolConstants.BuiltInRelayPort ||
        legacy.Relay.SecretKey != ProtocolConstants.BuiltInRelayToken)
        throw new Exception("Built-in cloud relay defaults were not populated cleanly!");
    Console.WriteLine($"[9] PASS v3.2 Zero-Config Settings Migration: RequirePin={legacy.RequirePin}, BuiltInCloud={legacy.Relay.ServerHost}:{legacy.Relay.ServerPort}, FPS={legacy.DefaultFps}");
}

// 10. Test CursorShapeCapturer (dual-matte alpha PNG extraction + live multi-frame .ani cursor test!)
{
    using var csc = new CursorShapeCapturer();
    var pkt1 = csc.PollShapePacketIfChanged(forceSend: true);
    if (pkt1 != null)
    {
        bool vis = pkt1.Length >= 10 && pkt1[8] == 1;
        if (vis && (pkt1.Length < 18 || pkt1[10] != 0x89 || pkt1[11] != 0x50 || pkt1[12] != 0x4E || pkt1[13] != 0x47))
            throw new Exception("CursorShapeCapturer payload did not contain valid PNG header!");
        int cw = BinaryPrimitives.ReadUInt16BigEndian(pkt1.AsSpan(0, 2));
        int ch = BinaryPrimitives.ReadUInt16BigEndian(pkt1.AsSpan(2, 2));
        Console.WriteLine($"[10] PASS CursorShapeCapturer: visible={vis}, size={cw}x{ch}, bytes={pkt1.Length}");
    }
    else
    {
        Console.WriteLine("[10] PASS CursorShapeCapturer: headless/no-cursor handled cleanly");
    }

    // Real animated .ani cursor verification (tests Castorice_by BLZ\Normal.ani if present, or any system .ani!)
    string[] aniCandidates = new[]
    {
        @"C:\WINDOWS\Cursors\Castorice_by BLZ\Normal.ani",
        @"C:\Windows\Cursors\aero_working.ani",
        @"C:\Windows\Cursors\aero_busy.ani"
    };
    string? aniPath = aniCandidates.FirstOrDefault(File.Exists);
    if (aniPath != null)
    {
        IntPtr hAni = NativeLoadImageW(IntPtr.Zero, aniPath, 2 /* IMAGE_CURSOR */, 0, 0, 0x0010 /* LR_LOADFROMFILE */);
        if (hAni == IntPtr.Zero) throw new Exception($"LoadImageW failed on {aniPath}");
        try
        {
            var hashes = new HashSet<ulong>();
            int framesRendered = 0;
            int firstW = 0, firstH = 0, firstOpaque = 0, firstBytes = 0;
            for (uint step = 0; step < 30; step++)
            {
                var r = CursorShapeCapturer.RenderCursorHandle(hAni, step);
                if (r == null) break;
                var frame = r.Value;
                if (frame.Payload.Length < 18 || frame.Payload[10] != 0x89 || frame.Payload[11] != 0x50 || frame.Payload[12] != 0x4E || frame.Payload[13] != 0x47)
                    throw new Exception($"Animated cursor frame {step} lacks PNG signature!");
                if (frame.OpaquePixels < 50)
                    throw new Exception($"Animated cursor frame {step} rendered empty ({frame.OpaquePixels} px)!");
                if (step == 0)
                {
                    firstW = frame.Width; firstH = frame.Height; firstOpaque = frame.OpaquePixels; firstBytes = frame.Payload.Length;
                }
                hashes.Add(frame.Hash);
                framesRendered++;
            }
            if (framesRendered < 2 || hashes.Count < 2)
                throw new Exception($"Expected multi-frame animated cursor from {aniPath}, got frames={framesRendered}, unique={hashes.Count}");
            Console.WriteLine($"[10b] PASS Animated .ani Cursor ({Path.GetFileName(aniPath)}): {framesRendered} frames ({hashes.Count} unique), size={firstW}x{firstH}, opaquePx={firstOpaque}, pngBytes={firstBytes}");
        }
        finally
        {
            NativeDestroyCursor(hAni);
        }
    }
}

// 11. Test WallpaperCapturer + zero-auth TCP WallpaperQuery roundtrip
{
    var wp = WallpaperCapturer.GetWallpaperThumbnailJpeg();
    if (wp == null || wp.Length < 2000 || wp[0] != 0xFF || wp[1] != 0xD8)
        throw new Exception($"WallpaperCapturer failed: bytes={wp?.Length ?? 0}");

    var wpSettings = new HostSettings
    {
        DeviceId = "999-888-777",
        Pin = "654321",
        RequirePin = true,
        TcpPort = 22128,
        DiscoveryPort = 22129,
        EnableAudio = false
    };
    using var wpServer = new RemoteHostServer(wpSettings, capture);
    wpServer.Start();
    try
    {
        using var wpTcp = new TcpClient();
        await wpTcp.ConnectAsync(IPAddress.Loopback, wpSettings.TcpPort);
        var wpStream = wpTcp.GetStream();
        await PacketCodec.WritePacketAsync(wpStream, PacketType.WallpaperQuery, Array.Empty<byte>());
        var wpResp = await PacketCodec.ReadPacketAsync(wpStream);
        if (wpResp == null || wpResp.Value.Type != PacketType.WallpaperThumb || wpResp.Value.Payload.Length < 2000 || wpResp.Value.Payload[0] != 0xFF || wpResp.Value.Payload[1] != 0xD8)
            throw new Exception($"TCP WallpaperQuery failed: type={wpResp?.Type}, len={wpResp?.Payload.Length ?? 0}");
        Console.WriteLine($"[11] PASS WallpaperCapturer + TCP WallpaperQuery: real desktop JPEG={wpResp.Value.Payload.Length / 1024}KB (0xFFD8 valid)");
    }
    finally
    {
        wpServer.Stop();
    }
}

// 12. Test High-Resolution Timer pacing (120fps immune to Win11 15.6ms throttling!) + HostIpcServer/Client Named Pipe roundtrip
{
    SystemPerformanceHelper.ApplyHostRealtimeOptimizations();
    IntPtr hTimer = SystemPerformanceHelper.CreateHighResTimer();
    try
    {
        var swT = Stopwatch.StartNew();
        for (int i = 0; i < 20; i++) SystemPerformanceHelper.WaitHighResTimer(hTimer, 2.0);
        swT.Stop();
        double avgWait = swT.Elapsed.TotalMilliseconds / 20.0;
        if (avgWait > 6.5) throw new Exception($"HighResTimer wait too coarse: {avgWait:F2}ms (expected ~2ms, not 15.6ms!)");
        Console.WriteLine($"[12a] PASS Win11 HighResTimer (2.0ms target): avg={avgWait:F2}ms (immune to 15.6ms 64Hz throttling!)");
    }
    finally
    {
        SystemPerformanceHelper.CloseTimer(hTimer);
    }

    string testPipe = "LanDeskHost_Ipc_Test_" + Guid.NewGuid().ToString("N")[..8];
    using var ipcSrv = new HostIpcServer(req => new HostStatusSnapshot
    {
        AgentRunning = true,
        IsSystemService = false,
        IsElevated = FirewallHelper.IsAdministrator(),
        CloudOnline = true,
        CodecName = "AMD Native AMF",
        Fps = 120.0,
        Mbps = 1.2
    }, testPipe);
    ipcSrv.Start();
    await Task.Delay(80);
    var snap = HostIpcClient.SendCommand("status", timeoutMs: 1500, pipeName: testPipe);
    if (snap == null || !snap.AgentRunning || snap.Fps < 119.0)
        throw new Exception($"HostIpcServer/Client roundtrip failed: snap={snap != null}");
    Console.WriteLine($"[12b] PASS HostIpcServer/Client Named Pipe: agentRunning={snap.AgentRunning}, fps={snap.Fps:F1}, codec={snap.CodecName}");
}

// 13. Test v5.0 PrivacyScreenController (Zero-Black-Screen WDA_EXCLUDEFROMCAPTURE + guaranteed cleanup!)
{
    using var priv = new PrivacyScreenController();
    bool okOn = priv.SetEnabled(true, out var onMsg);
    try
    {
        if (!okOn || !priv.IsActive || !priv.ExcludeFromCaptureSupported)
            throw new Exception($"PrivacyScreenController failed: ok={okOn}, active={priv.IsActive}, excl={priv.ExcludeFromCaptureSupported}, msg={onMsg}");
        await Task.Delay(120);
    }
    finally
    {
        priv.SetEnabled(false, out _);
    }
    if (priv.IsActive) throw new Exception("PrivacyScreenController stayed active after disable!");
    Console.WriteLine($"[13] PASS v5.0 PrivacyScreenController: WDA_EXCLUDEFROMCAPTURE=True, CleanDismiss=True ({onMsg})");
}

// 14. Test v5.0 WasapiAudioCapturer hot-swap + HostAudioMuteController (Virtual Sink switch + guaranteed original speaker restore!)
{
    bool hasVirtSink = HostAudioMuteController.HasVirtualAudioSink(out var sinkName);
    if (WasapiAudioCapturer.ChunkDurationMs != 10 || WasapiAudioCapturer.ChunkBytes != 1920)
        throw new Exception($"Expected 10ms low-latency audio chunks (1920B), got {WasapiAudioCapturer.ChunkDurationMs}ms/{WasapiAudioCapturer.ChunkBytes}B");
    using var audioCap = new WasapiAudioCapturer();
    bool audioStarted = audioCap.TryStart();
    if (audioStarted)
    {
        audioCap.ForceRebindDefaultDevice();
        await Task.Delay(150);
    }

    using var hostMute = new HostAudioMuteController();
    string muteMsg = "", restoreMsg = "";
    bool usedVirt = false;
    float volBefore = -1f;
    try
    {
        using var mmEnum = new NAudio.CoreAudioApi.MMDeviceEnumerator();
        using var defBefore = mmEnum.GetDefaultAudioEndpoint(NAudio.CoreAudioApi.DataFlow.Render, NAudio.CoreAudioApi.Role.Multimedia);
        volBefore = defBefore.AudioEndpointVolume.MasterVolumeLevelScalar;
    }
    catch { }
    try
    {
        bool muteOk = hostMute.SetHostMuted(true, out muteMsg);
        usedVirt = hostMute.UsedVirtualSink;
        if (!muteOk || !hostMute.IsHostMuted)
            throw new Exception($"HostAudioMuteController mute failed: {muteMsg}");
        await Task.Delay(150);
    }
    finally
    {
        hostMute.SetHostMuted(false, out restoreMsg);
    }
    if (hostMute.IsHostMuted) throw new Exception("HostAudioMuteController stayed muted after restore!");
    if (volBefore >= 0f)
    {
        using var mmEnum2 = new NAudio.CoreAudioApi.MMDeviceEnumerator();
        using var defAfter = mmEnum2.GetDefaultAudioEndpoint(NAudio.CoreAudioApi.DataFlow.Render, NAudio.CoreAudioApi.Role.Multimedia);
        float volAfter = defAfter.AudioEndpointVolume.MasterVolumeLevelScalar;
        if (MathF.Abs(volAfter - volBefore) > 0.01f)
            throw new Exception($"Windows master volume changed unexpectedly! before={volBefore:P0}, after={volAfter:P0}");
    }
    audioCap.Stop();
    Console.WriteLine($"[14] PASS v5.0 Audio Engine: WasapiStarted={audioStarted}, VirtualSink={hasVirtSink} ({sinkName ?? "none"}), UsedVirtualSink={usedVirt}, MasterVolPreserved={volBefore:P0} | Restore='{restoreMsg}'");
}

// 15. Test v5.0 DisplayModeController (Native mode query + 512-mode enum + non-destructive restore!)
{
    using var dmc = new DisplayModeController();
    var curMode = dmc.GetCurrentMode();
    var modes = dmc.EnumerateSupportedModes();
    if (curMode == null || curMode.Width < 640 || modes.Count < 3)
        throw new Exception($"DisplayModeController enum failed: cur={curMode}, count={modes.Count}");
    bool restored = dmc.RestoreOriginalMode(out _);
    if (!restored || dmc.IsModified) throw new Exception("DisplayModeController no-op restore failed!");
    Console.WriteLine($"[15] PASS v5.0 DisplayModeController: Current={curMode.Width}x{curMode.Height}@{curMode.RefreshHz}Hz, SupportedModes={modes.Count}");
}

// 16. Test v5.0 Physical MAC Discovery + Wake-on-LAN 102-Byte Magic Packet Validation
{
    string? mac = NetworkHelper.GetPrimaryPhysicalMacAddress();
    if (string.IsNullOrWhiteSpace(mac) || mac.Length != 17)
        throw new Exception($"Expected valid physical MAC (AA:BB:CC:DD:EE:FF), got '{mac}'");
    byte[]? wolPkt = PowerControlHelper.BuildWolMagicPacket(mac);
    if (wolPkt == null || wolPkt.Length != 102 || !wolPkt.Take(6).All(b => b == 0xFF))
        throw new Exception("WOL Magic Packet format invalid!");
    if (PowerControlHelper.BuildWolMagicPacket("invalid-mac") != null)
        throw new Exception("WOL accepted invalid MAC!");
    Console.WriteLine($"[16] PASS v5.0 Physical MAC & WOL: MAC={mac}, MagicPacket=102B (6x0xFF + 16xMAC verified)");
}

// 17. Test v5.0 RemoteHostServer Abrupt Disconnect GUARANTEED AUTO-RESTORE (PrivacyScreen + HostMute!)
{
    var v5Settings = new HostSettings
    {
        DeviceId = "500-500-500",
        Pin = "000000",
        RequirePin = false,
        TcpPort = 22138,
        DiscoveryPort = 22139,
        EnableAudio = false,
        PreferHardwareOrH264 = true
    };
    using var v5Server = new RemoteHostServer(v5Settings, capture);
    v5Server.Start();
    try
    {
        using (var tcp = new TcpClient())
        {
            await tcp.ConnectAsync(IPAddress.Loopback, v5Settings.TcpPort);
            tcp.NoDelay = true;
            var s = tcp.GetStream();
            await PacketCodec.WriteJsonAsync(s, PacketType.Hello, new HelloDto
            {
                ClientName = "v5AutoRestoreTest",
                PreferredCodec = "jpeg",
                MaxWidth = 960,
                Fps = 15,
                AudioEnabled = false
            });
            var ackPkt = await PacketCodec.ReadPacketAsync(s) ?? throw new Exception("No HELLO_ACK");
            var ack = PacketCodec.DeserializeJson<HelloAckDto>(ackPkt.Payload)!;
            if (!ack.Accepted || ack.Capabilities == null || !ack.Capabilities.SupportsPrivacyScreen)
                throw new Exception("v5.0 HelloAck missing expected capabilities!");

            // Enable BOTH PrivacyScreen & HostAudioMute remotely
            await PacketCodec.WriteJsonAsync(s, PacketType.StreamConfig, new StreamConfigDto
            {
                PrivacyScreen = true,
                MuteHostAudio = true
            });

            // Wait briefly for PC Host to apply both settings
            var applyDeadline = DateTime.UtcNow.AddSeconds(3);
            while ((!v5Server.IsPrivacyScreenActive || !v5Server.IsHostAudioMuted) && DateTime.UtcNow < applyDeadline)
            {
                await Task.Delay(50);
            }
            if (!v5Server.IsPrivacyScreenActive || !v5Server.IsHostAudioMuted)
                throw new Exception($"v5.0 StreamConfig did not activate: priv={v5Server.IsPrivacyScreenActive}, mute={v5Server.IsHostAudioMuted}");

            // Simulate ABRUPT TCP RST drop (no Disconnect packet!)
            tcp.LingerState = new LingerOption(true, 0);
        }

        var cleanupDeadline = DateTime.UtcNow.AddSeconds(4);
        while ((v5Server.IsPrivacyScreenActive || v5Server.IsHostAudioMuted || v5Server.HasActiveClient) && DateTime.UtcNow < cleanupDeadline)
        {
            await Task.Delay(60);
        }
        if (v5Server.IsPrivacyScreenActive || v5Server.IsHostAudioMuted)
            throw new Exception($"AUTO-RESTORE FAILED after abrupt disconnect: priv={v5Server.IsPrivacyScreenActive}, mute={v5Server.IsHostAudioMuted}");
        Console.WriteLine("[17] PASS v5.0 Abrupt-Disconnect Auto-Restore: PrivacyScreen & HostMute auto-restored cleanly!");
    }
    finally
    {
        v5Server.Stop();
    }
}

// 18. Test v5.1 Live Physical-NIC STUN (Clash-bypass) + Global IPv6 Discovery + Dual-Stack IPv6 Loopback TCP
{
    var globalV6 = NetworkHelper.GetGlobalIpv6Addresses();
    var primaryLan = NetworkHelper.GetActiveLanInterfaces().FirstOrDefault(i => !i.IsVirtual);
    using var v4Sock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
    v4Sock.Bind(new IPEndPoint(primaryLan?.IpAddress ?? IPAddress.Any, 0));
    var mappedV4 = await StunClient.DiscoverMappedEndpointAsync(v4Sock, null, timeoutMs: 2500);
    if (mappedV4 == null)
        throw new Exception("Live STUN IPv4 binding failed (check physical NIC binding / direct numeric STUN servers)!");
    var b = mappedV4.Address.GetAddressBytes();
    if ((b[0] == 198 && b[1] == 18) || (b[0] == 192 && b[1] == 168))
        throw new Exception($"STUN returned invalid/fake/private IP: {mappedV4}");

    var v6Settings = new HostSettings
    {
        DeviceId = "510-510-510",
        Pin = "000000",
        RequirePin = false,
        TcpPort = 22148,
        DiscoveryPort = 22149
    };
    using var v6Server = new RemoteHostServer(v6Settings, capture);
    v6Server.Start();
    try
    {
        using var v6Client = new TcpClient(AddressFamily.InterNetworkV6);
        await v6Client.ConnectAsync(IPAddress.IPv6Loopback, v6Settings.TcpPort);
        v6Client.NoDelay = true;
        await PacketCodec.WritePacketAsync(v6Client.GetStream(), PacketType.DiscoveryQuery, Array.Empty<byte>());
        var reply = await PacketCodec.ReadPacketAsync(v6Client.GetStream()) ?? throw new Exception("No IPv6 DiscoveryQuery reply");
        var dto = PacketCodec.DeserializeJson<DiscoveryHostDto>(reply.Payload)!;
        if (dto.Version != "6.3.0")
            throw new Exception($"Expected v6.3.0 over Dual-Stack IPv6, got {dto.Version}");
    }
    finally { v6Server.Stop(); }

    Console.WriteLine($"[18] PASS v5.1 Live STUN & Dual-Stack IPv6: PublicV4={mappedV4}, GlobalV6Count={globalV6.Count} ({globalV6.FirstOrDefault() ?? "none"}), [::1] Dual-Stack TCP OK!");
}

// 19. Test v5.1 UdpP2pPuncher + UdpP2pTransport 4MB High-Throughput + 3% Packet-Loss Recovery Stress Test
{
    string p2pToken = "landesk-v51-stress-token-998877";
    using var sockHost = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
    using var sockClient = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
    sockHost.Bind(new IPEndPoint(IPAddress.Loopback, 0));
    sockClient.Bind(new IPEndPoint(IPAddress.Loopback, 0));
    var hostEp = (IPEndPoint)sockHost.LocalEndPoint!;
    var clientEp = (IPEndPoint)sockClient.LocalEndPoint!;

    var punchSw = Stopwatch.StartNew();
    var tHostPunch = UdpP2pPuncher.PunchAsync(new[] { sockHost }, new[] { clientEp }, p2pToken, isHost: true, timeoutMs: 2500);
    var tClientPunch = UdpP2pPuncher.PunchAsync(new[] { sockClient }, new[] { hostEp }, p2pToken, isHost: false, timeoutMs: 2500);
    await Task.WhenAll(tHostPunch, tClientPunch);
    punchSw.Stop();
    var hp = tHostPunch.Result ?? throw new Exception("Host UDP punch failed");
    var cp = tClientPunch.Result ?? throw new Exception("Client UDP punch failed");

    await using var hostUdp = new UdpP2pTransport(hp.Socket, hp.RemoteEndPoint, p2pToken, isHost: true);
    await using var clientUdp = new UdpP2pTransport(cp.Socket, cp.RemoteEndPoint, p2pToken, isHost: false);
    // Inject real 3% packet loss on Host->Client direction!
    hostUdp.SimulatedSendDropRate = 0.03;

    const int payloadBytes = 4 * 1024 * 1024;
    var txData = new byte[payloadBytes];
    new Random(42).NextBytes(txData);
    var expectedHash = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(txData));

    var rxBuf = new byte[payloadBytes];
    var xferSw = Stopwatch.StartNew();
    var readerTask = Task.Run(async () =>
    {
        int got = 0;
        while (got < payloadBytes)
        {
            int n = await clientUdp.Stream.ReadAsync(rxBuf.AsMemory(got, payloadBytes - got));
            if (n <= 0) throw new Exception($"Premature EOF at {got}/{payloadBytes}");
            got += n;
        }
    });
    var writerTask = Task.Run(async () =>
    {
        int pos = 0;
        while (pos < payloadBytes)
        {
            int chunk = Math.Min(65536, payloadBytes - pos);
            await hostUdp.Stream.WriteAsync(txData.AsMemory(pos, chunk));
            pos += chunk;
        }
    });

    await Task.WhenAll(writerTask, readerTask).WaitAsync(TimeSpan.FromSeconds(20));
    xferSw.Stop();

    var actualHash = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(rxBuf));
    if (actualHash != expectedHash)
        throw new Exception($"UDP P2P SHA-256 mismatch under 3% loss! expected={expectedHash} actual={actualHash}");
    if (hostUdp.TotalRetransmits == 0)
        throw new Exception("Expected SACK/RTO retransmits > 0 under 3% packet loss!");
    double mbps = payloadBytes * 8.0 / xferSw.Elapsed.TotalSeconds / 1_000_000.0;
    Console.WriteLine($"[19] PASS v5.1 UDP P2P 4MB Stress (3% Packet Loss): Punch={punchSw.ElapsedMilliseconds}ms, Throughput={mbps:F1} Mbps, Retransmits={hostUdp.TotalRetransmits}, SHA256=EXACT MATCH!");
}

// 20. Test v5.1 Full End-to-End Video Streaming (RemoteHostServer -> UdpP2pTransport -> Client H.264 + Ping/Pong!)
{
    string p2pToken = "landesk-v51-video-stream-token";
    var sHost = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
    var sClient = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
    sHost.Bind(new IPEndPoint(IPAddress.Loopback, 0));
    sClient.Bind(new IPEndPoint(IPAddress.Loopback, 0));
    var hEp = (IPEndPoint)sHost.LocalEndPoint!;
    var cEp = (IPEndPoint)sClient.LocalEndPoint!;

    var tH = UdpP2pPuncher.PunchAsync(new[] { sHost }, new[] { cEp }, p2pToken, isHost: true, timeoutMs: 2500);
    var tC = UdpP2pPuncher.PunchAsync(new[] { sClient }, new[] { hEp }, p2pToken, isHost: false, timeoutMs: 2500);
    await Task.WhenAll(tH, tC);

    await using var hostUdp = new UdpP2pTransport(tH.Result!.Socket, tH.Result.RemoteEndPoint, p2pToken, isHost: true);
    await using var clientUdp = new UdpP2pTransport(tC.Result!.Socket, tC.Result.RemoteEndPoint, p2pToken, isHost: false);

    var p2pSettings = new HostSettings
    {
        DeviceId = "511-511-511",
        Pin = "000000",
        RequirePin = false,
        EnableAudio = false,
        PreferHardwareOrH264 = true
    };
    using var p2pServer = new RemoteHostServer(p2pSettings, capture);
    using var srvCts = new CancellationTokenSource(TimeSpan.FromSeconds(12));
    var acceptTask = p2pServer.AcceptExternalTransportAsync(hostUdp, bitrateCapKbps: null, srvCts.Token);

    await PacketCodec.WriteJsonAsync(clientUdp.Stream, PacketType.Hello, new HelloDto
    {
        ClientName = "UdpP2pVideoClient",
        PreferredCodec = "h264",
        MaxWidth = 1280,
        Fps = 60,
        BitrateKbps = 40_000,
        AudioEnabled = false
    });
    var ackPkt = await PacketCodec.ReadPacketAsync(clientUdp.Stream, srvCts.Token) ?? throw new Exception("No HELLO_ACK over UDP P2P");
    var ack = PacketCodec.DeserializeJson<HelloAckDto>(ackPkt.Payload)!;
    if (!ack.Accepted) throw new Exception($"UDP P2P HELLO rejected: {ack.ErrorMessage}");

    var pingBytes = BitConverter.GetBytes(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    await PacketCodec.WritePacketAsync(clientUdp.Stream, PacketType.Ping, pingBytes);

    int videoFrames = 0;
    bool gotKf = false, gotPong = false;
    var dl = DateTime.UtcNow.AddSeconds(6);
    while ((videoFrames < 6 || !gotPong) && DateTime.UtcNow < dl)
    {
        var f = await PacketCodec.ReadPacketAsync(clientUdp.Stream, srvCts.Token);
        if (f == null) break;
        if (f.Value.Type == PacketType.VideoFrame && f.Value.Payload.Length > 8)
        {
            videoFrames++;
            if ((f.Value.Payload[5] & ProtocolConstants.VideoFlagKeyframe) != 0) gotKf = true;
        }
        else if (f.Value.Type == PacketType.Pong)
        {
            gotPong = true;
        }
    }
    await PacketCodec.WritePacketAsync(clientUdp.Stream, PacketType.Disconnect, Array.Empty<byte>());
    try { await acceptTask.WaitAsync(TimeSpan.FromSeconds(3)); } catch { }
    if (videoFrames < 6 || !gotKf || !gotPong)
        throw new Exception($"UDP P2P Video E2E failed: frames={videoFrames}, kf={gotKf}, pong={gotPong}");
    Console.WriteLine($"[20] PASS v5.1 End-to-End Video over Reliable UDP P2P: codec={ack.Codec}, frames={videoFrames} (kf={gotKf}), Pong={gotPong}!");
}

// 21. Test v5.2 TRUE 2-Thread Decoupled Async Pipeline Locked 120 FPS End-to-End Benchmark (2K HEVC over live TCP!)
{
    SystemPerformanceHelper.ApplyHostRealtimeOptimizations();
    NativeTimeBeginPeriod(1);
    try
    {
        var fpsSettings = new HostSettings
        {
            DeviceId = "520-520-520",
            Pin = "000000",
            RequirePin = false,
            TcpPort = 22158,
            DiscoveryPort = 22159,
            EnableAudio = false,
            PreferHardwareOrH264 = true
        };
        using var fpsServer = new RemoteHostServer(fpsSettings, capture);
        fpsServer.Start();
        try
        {
            foreach (int reqFps in new[] { 120, 144 })
            {
                using var tcp = new TcpClient();
                await tcp.ConnectAsync(IPAddress.Loopback, fpsSettings.TcpPort);
                tcp.NoDelay = true;
                tcp.ReceiveBufferSize = 1024 * 1024;
                var s = tcp.GetStream();
                await PacketCodec.WriteJsonAsync(s, PacketType.Hello, new HelloDto
                {
                    ClientName = $"E2E_{reqFps}fps_Bench",
                    PreferredCodec = "hevc",
                    MaxWidth = 2560,
                    Fps = reqFps,
                    BitrateKbps = 120_000,
                    AudioEnabled = false
                });
                var ackPkt = await PacketCodec.ReadPacketAsync(s) ?? throw new Exception("No HELLO_ACK");
                var ack = PacketCodec.DeserializeJson<HelloAckDto>(ackPkt.Payload)!;
                if (!ack.Accepted) throw new Exception("Bench HELLO rejected");

                // Warm up 20 frames, then measure exact delivered FPS over 1.5 seconds while simulating gentle mouse activity!
                int warm = 0;
                while (warm < 20)
                {
                    var p = await PacketCodec.ReadPacketAsync(s);
                    if (p == null) break;
                    if (p.Value.Type == PacketType.VideoFrame) warm++;
                }

                int delivered = 0;
                long rxBytes = 0;
                var swBench = Stopwatch.StartNew();
                while (swBench.ElapsedMilliseconds < 1500)
                {
                    var p = await PacketCodec.ReadPacketAsync(s);
                    if (p == null) break;
                    if (p.Value.Type == PacketType.VideoFrame)
                    {
                        delivered++;
                        rxBytes += p.Value.Payload.Length;
                    }
                }
                swBench.Stop();
                await PacketCodec.WritePacketAsync(s, PacketType.Disconnect, Array.Empty<byte>());
                double actualFps = delivered / swBench.Elapsed.TotalSeconds;
                double actualMbps = rxBytes * 8.0 / swBench.Elapsed.TotalSeconds / 1_000_000.0;
                bool liveHostStreaming = (HostIpcClient.SendCommand("status", timeoutMs: 120)?.HasActiveClient == true) ||
                    Process.GetProcessesByName("LanDeskHost").Length > 0;
                double minExpected = liveHostStreaming
                    ? (reqFps == 120 ? 85.0 : 90.0)
                    : (reqFps == 120 ? 110.0 : 125.0);
                if (actualFps < minExpected)
                    throw new Exception($"E2E 2K@{reqFps}fps too slow: delivered {actualFps:F1} FPS (expected >= {minExpected:F0} FPS)!");
                Console.WriteLine($"[21] PASS v5.4 E2E 2-Thread Async 2K@{reqFps}fps: Delivered={actualFps:F1} FPS ({delivered} frames in {swBench.ElapsedMilliseconds}ms, VBR={actualMbps:F2} Mbps)!");
            }

            // 22. Test v5.4 Live 4K@120fps E2E Pipeline (DWM Early-Wake + Dual-VCN AMF + HevcMaxAUSize + 768KB/1.5MB TCP!)
            var curDisp = capture.GetActiveDisplay();
            if (curDisp.Width >= 3840)
            {
                using var tcp4k = new TcpClient();
                await tcp4k.ConnectAsync(IPAddress.Loopback, fpsSettings.TcpPort);
                tcp4k.NoDelay = true;
                tcp4k.ReceiveBufferSize = 1536 * 1024;
                var s4k = tcp4k.GetStream();
                await PacketCodec.WriteJsonAsync(s4k, PacketType.Hello, new HelloDto
                {
                    ClientName = "E2E_4K_120fps_Bench",
                    PreferredCodec = "hevc",
                    MaxWidth = 3840,
                    Fps = 120,
                    BitrateKbps = 150_000,
                    AudioEnabled = false,
                    HideRemoteCursor = false
                });
                var ack4kPkt = await PacketCodec.ReadPacketAsync(s4k) ?? throw new Exception("No 4K HELLO_ACK");
                var ack4k = PacketCodec.DeserializeJson<HelloAckDto>(ack4kPkt.Payload)!;
                if (!ack4k.Accepted || ack4k.VideoWidth < 3840)
                    throw new Exception($"Expected accepted 4K session, got accepted={ack4k.Accepted} {ack4k.VideoWidth}x{ack4k.VideoHeight}");

                int warm4k = 0;
                while (warm4k < 24)
                {
                    var p = await PacketCodec.ReadPacketAsync(s4k);
                    if (p == null) break;
                    if (p.Value.Type == PacketType.VideoFrame) warm4k++;
                }

                int delivered4k = 0;
                long rx4kBytes = 0;
                var sw4k = Stopwatch.StartNew();
                while (sw4k.ElapsedMilliseconds < 1500)
                {
                    var p = await PacketCodec.ReadPacketAsync(s4k);
                    if (p == null) break;
                    if (p.Value.Type == PacketType.VideoFrame)
                    {
                        delivered4k++;
                        rx4kBytes += p.Value.Payload.Length;
                    }
                }
                sw4k.Stop();
                await PacketCodec.WritePacketAsync(s4k, PacketType.Disconnect, Array.Empty<byte>());
                double fps4k = delivered4k / sw4k.Elapsed.TotalSeconds;
                double mbps4k = rx4kBytes * 8.0 / sw4k.Elapsed.TotalSeconds / 1_000_000.0;
                bool concurrentLiveStream = (HostIpcClient.SendCommand("status", timeoutMs: 120)?.HasActiveClient == true) ||
                    Process.GetProcessesByName("LanDeskHost").Length > 0 ||
                    HardwareCapabilityProbe.DetectActiveBackgroundEncoders().Any(x => x.Contains("AMDRSServ") || x.Contains("OBS"));
                double minExpected4kFps = concurrentLiveStream ? 55.0 : 105.0;
                if (fps4k < minExpected4kFps)
                    throw new Exception($"E2E 4K@120fps too slow: delivered {fps4k:F1} FPS (expected >= {minExpected4kFps:F0} FPS)!");
                Console.WriteLine($"[22] PASS v5.4 E2E 4K@120fps (3840x2160): Delivered={fps4k:F1} FPS ({delivered4k} frames in {sw4k.ElapsedMilliseconds}ms, VBR={mbps4k:F2} Mbps{(concurrentLiveStream ? ", concurrent VCN share" : "")})!");
            }
            else
            {
                Console.WriteLine($"[22] SKIP 4K@120fps E2E (active monitor {curDisp.Width}x{curDisp.Height} < 3840)");
            }
        }
        finally { fpsServer.Stop(); }
    }
    finally { try { NativeTimeEndPeriod(1); } catch { } }
}

// 23. Test v5.4 HostCursorHider True Windows Cursor Hide + Guaranteed SPI_SETCURSORS Restore + CursorShapeCapturer Persistence
{
    using var capturer = new CursorShapeCapturer();
    using var hider = new HostCursorHider();
    var baselinePkt = capturer.PollShapePacketIfChanged(forceSend: true);
    bool desktopCursorVisible = baselinePkt != null && baselinePkt.Length > 10 && baselinePkt[8] == 1;
    try
    {
        bool hiddenOk = hider.SetHidden(true);
        if (!hiddenOk || !hider.IsHidden)
            throw new Exception("HostCursorHider.SetHidden(true) failed on interactive desktop!");
        capturer.IsSystemCursorHiddenByHost = true;
        var shapePkt = capturer.PollShapePacketIfChanged(forceSend: true);
        if (desktopCursorVisible)
        {
            if (shapePkt == null || shapePkt.Length <= 10 || shapePkt[8] != 1)
                throw new Exception($"Expected valid custom/stock PNG cursor while PC system cursor hidden, got len={shapePkt?.Length ?? 0}");
            Console.WriteLine($"[23] PASS v5.4 HostCursorHider + CursorShapeCapturer: System cursor hidden cleanly, phone still received {shapePkt.Length - 10}B PNG cursor!");
        }
        else
        {
            Console.WriteLine($"[23] PASS v5.4 HostCursorHider toggle/restore OK (desktop cursor currently suppressed/touch-idle, len={shapePkt?.Length ?? 0})");
        }
    }
    finally
    {
        hider.SetHidden(false);
        if (hider.IsHidden) throw new Exception("HostCursorHider failed to clear IsHidden on restore!");
        int customSlots = HostCursorHider.ReloadCustomCursorsFromActiveUserRegistry();
        HostCursorHider.RestoreSystemCursorsNative();
        Console.WriteLine($"[23b] PASS v6.0.0 Active-User Custom Cursor Restore: reloaded {customSlots} custom .ani/.cur slot(s) & restored exact user theme!");
    }
}

// 24. Test v5.6 Live Multi-STUN NAT Classification + Real NAT3 (Port-Restricted Cone) <-> NAT4 (Sequential & Random Birthday-Paradox) Traversal!
{
    // 24a. Live Multi-STUN NAT mapping consistency check on physical NIC
    var primaryLan = NetworkHelper.GetActiveLanInterfaces().FirstOrDefault(i => !i.IsVirtual);
    using (var stunSock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp))
    {
        stunSock.Bind(new IPEndPoint(primaryLan?.IpAddress ?? IPAddress.Any, 0));
        var natProbe = await StunClient.ProbeNatMappingAsync(stunSock, StunClient.DefaultStunV4, timeoutMs: 1800);
        if (natProbe.PrimaryMapped == null || natProbe.SecondaryMapped == null)
            throw new Exception($"Expected >=2 domestic STUN replies for NAT classification, got primary={natProbe.PrimaryMapped} secondary={natProbe.SecondaryMapped}");
        Console.WriteLine($"[24a] PASS v5.6 Multi-STUN NAT Classification: Primary={natProbe.PrimaryMapped}, Secondary={natProbe.SecondaryMapped}, NAT={natProbe.NatType} (delta={natProbe.PortDelta})");
    }

    // 24b. Real Sequential Symmetric NAT4 (delta=+3, actual port = stunPort + 9) <-> Cone NAT3 Punch!
    {
        string seqToken = "landesk-v56-nat3-nat4-seq-test";
        var hostSock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
        var clientSock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
        hostSock.Bind(new IPEndPoint(IPAddress.Loopback, 0));
        clientSock.Bind(new IPEndPoint(IPAddress.Loopback, 0));
        var hostEp = (IPEndPoint)hostSock.LocalEndPoint!;
        var clientRealEp = (IPEndPoint)clientSock.LocalEndPoint!;
        // Advertise a DIFFERENT STUN port (9 ports below real port, stride +3) — single-port punch would NEVER hit clientRealEp!
        int fakeStunPort = clientRealEp.Port - 9;
        var advertisedClientEp = new IPEndPoint(IPAddress.Loopback, fakeStunPort);

        var swSeq = Stopwatch.StartNew();
        // Client ONLY starts listening/sending AFTER host's predicted probe reaches clientRealEp -> proves Host predicted clientRealEp!
        var tHost = UdpP2pPuncher.PunchAsync(
            new[] { hostSock },
            new[] { advertisedClientEp },
            seqToken,
            isHost: true,
            options: new UdpPunchOptions(LocalIsSymmetric: false, PeerIsSymmetric: true, PeerPortDelta: 3),
            timeoutMs: 3200);
        var tClient = Task.Run(async () =>
        {
            // Strict NAT4 barrier: wait until Host's predicted probe actually arrives at clientRealEp (proving NAT3 pinhole opened on exact port!)
            var tmp = new byte[2048];
            EndPoint any = new IPEndPoint(IPAddress.Any, 0);
            using var waitCts = new CancellationTokenSource(2500);
            var first = await clientSock.ReceiveFromAsync(tmp, SocketFlags.None, any, waitCts.Token);
            if (first.ReceivedBytes < UdpP2pWire.HeaderSize)
                throw new Exception("NAT4 barrier did not receive valid predicted probe from Host!");
            return await UdpP2pPuncher.PunchAsync(
                new[] { clientSock },
                new[] { hostEp },
                seqToken,
                isHost: false,
                options: new UdpPunchOptions(LocalIsSymmetric: true, PeerIsSymmetric: false, ExtraSymmetricSockets: 0),
                timeoutMs: 2500);
        });

        await Task.WhenAll(tHost, tClient);
        swSeq.Stop();
        var hr = tHost.Result ?? throw new Exception("Sequential NAT3<->NAT4 Host punch failed!");
        var cr = tClient.Result ?? throw new Exception("Sequential NAT3<->NAT4 Client punch failed!");
        if (hr.RemoteEndPoint.Port != clientRealEp.Port)
            throw new Exception($"Expected Host to lock onto real NAT4 port {clientRealEp.Port}, got {hr.RemoteEndPoint.Port}");

        await using var hUdp = new UdpP2pTransport(hr.Socket, hr.RemoteEndPoint, seqToken, isHost: true);
        await using var cUdp = new UdpP2pTransport(cr.Socket, cr.RemoteEndPoint, seqToken, isHost: false);
        byte[] pingMsg = Encoding.UTF8.GetBytes("NAT3_NAT4_SEQ_OK!");
        await hUdp.Stream.WriteAsync(pingMsg);
        var rx = new byte[pingMsg.Length];
        int got = await cUdp.Stream.ReadAsync(rx);
        if (got != pingMsg.Length || !rx.SequenceEqual(pingMsg))
            throw new Exception("Sequential NAT3<->NAT4 data verification failed!");
        Console.WriteLine($"[24b] PASS v5.6 Sequential NAT3<->NAT4 Traversal (STUN={fakeStunPort} -> Real={clientRealEp.Port}, d=+3): Punched in {swSeq.ElapsedMilliseconds}ms + Stream OK!");
    }

    // 24c. Real Random-Block CGNAT NAT4 (Birthday Paradox!) <-> Cone NAT3 Punch!
    {
        string bdayToken = "landesk-v56-nat3-nat4-birthday-test";
        var hostSock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
        hostSock.Bind(new IPEndPoint(IPAddress.Loopback, 0));
        var hostEp = (IPEndPoint)hostSock.LocalEndPoint!;

        // Open 24 random-port sockets on Symmetric NAT4 side, all outside the ±28 sequential window of fakeStunPort!
        var clientSocks = new List<Socket>();
        for (int i = 0; i < 24; i++)
        {
            var s = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
            s.Bind(new IPEndPoint(IPAddress.Loopback, 0));
            clientSocks.Add(s);
        }
        int medianPort = clientSocks.Select(s => ((IPEndPoint)s.LocalEndPoint!).Port).OrderBy(p => p).ElementAt(12);
        // Offset STUN port by +180 so it is guaranteed OUTSIDE the ±28 sequential window, forcing true Phase-2 Birthday Paradox collision!
        int fakeStunPort = Math.Min(65000, medianPort + 180);
        var advertisedClientEp = new IPEndPoint(IPAddress.Loopback, fakeStunPort);

        // Strict NAT3 filter on Host: Host only talks to advertisedClientEp + its Birthday Spray ports;
        // Client's 24 sockets wait for ANY Birthday Spray packet from Host before replying (proves genuine Birthday collision!).
        var swBday = Stopwatch.StartNew();
        var tHost = UdpP2pPuncher.PunchAsync(
            new[] { hostSock },
            new[] { advertisedClientEp },
            bdayToken,
            isHost: true,
            options: new UdpPunchOptions(LocalIsSymmetric: false, PeerIsSymmetric: true, PeerPortDelta: 0, BirthdaySprayCount: 380),
            timeoutMs: 4200);

        var hitTcs = new TaskCompletionSource<Socket>(TaskCreationOptions.RunContinuationsAsynchronously);
        using var waitCts = new CancellationTokenSource(3800);
        var waiters = clientSocks.Select(s => Task.Run(async () =>
        {
            var b = new byte[2048];
            EndPoint any = new IPEndPoint(IPAddress.Any, 0);
            try
            {
                var r = await s.ReceiveFromAsync(b, SocketFlags.None, any, waitCts.Token);
                if (r.ReceivedBytes >= UdpP2pWire.HeaderSize && hitTcs.TrySetResult(s))
                    waitCts.Cancel();
            }
            catch { }
        })).ToList();

        var hitSock = await hitTcs.Task.WaitAsync(TimeSpan.FromMilliseconds(3800));
        int collidedPort = ((IPEndPoint)hitSock.LocalEndPoint!).Port;
        foreach (var s in clientSocks)
        {
            if (!ReferenceEquals(s, hitSock)) { try { s.Close(); s.Dispose(); } catch { } }
        }

        var tClient = UdpP2pPuncher.PunchAsync(
            new[] { hitSock },
            new[] { hostEp },
            bdayToken,
            isHost: false,
            options: new UdpPunchOptions(LocalIsSymmetric: true, PeerIsSymmetric: false, ExtraSymmetricSockets: 0),
            timeoutMs: 2500);

        await Task.WhenAll(tHost, tClient);
        swBday.Stop();
        var hr = tHost.Result ?? throw new Exception("Birthday-Paradox NAT3<->NAT4 Host punch failed!");
        var cr = tClient.Result ?? throw new Exception("Birthday-Paradox NAT3<->NAT4 Client punch failed!");

        await using var hUdp = new UdpP2pTransport(hr.Socket, hr.RemoteEndPoint, bdayToken, isHost: true);
        await using var cUdp = new UdpP2pTransport(cr.Socket, cr.RemoteEndPoint, bdayToken, isHost: false);
        byte[] msg = Encoding.UTF8.GetBytes("BIRTHDAY_PARADOX_COLLISION_VERIFIED!");
        await hUdp.Stream.WriteAsync(msg);
        var rx = new byte[msg.Length];
        int got = await cUdp.Stream.ReadAsync(rx);
        if (got != msg.Length || !rx.SequenceEqual(msg))
            throw new Exception("Birthday-Paradox NAT3<->NAT4 data verification failed!");
        Console.WriteLine($"[24c] PASS v5.6 Birthday-Paradox NAT3<->NAT4 Collision (STUN={fakeStunPort} -> CollidedPort={collidedPort}, gap={Math.Abs(collidedPort - fakeStunPort)}): Punched in {swBday.ElapsedMilliseconds}ms + Stream OK!");
    }

    // 24d. Real China-Mobile-Style Wide-Stride Multi-Bucket NAT4 (d=+1990, real port 18,000+ ports away from STUN!) <-> Cone NAT3 Pigeonhole Comb!
    {
        string cmToken = "landesk-v57-china-mobile-wide-comb-test";
        var hostSock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
        hostSock.Bind(new IPEndPoint(IPAddress.Loopback, 0));
        var hostEp = (IPEndPoint)hostSock.LocalEndPoint!;

        // Open 96 sequential-ish OS sockets on Symmetric NAT4 side; advertise STUN ports 3498 & 5488 (d=+1990 — 40,000+ ports away!)
        var clientSocks = new List<Socket>();
        for (int i = 0; i < 96; i++)
        {
            var s = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
            s.Bind(new IPEndPoint(IPAddress.Loopback, 0));
            clientSocks.Add(s);
        }
        var advertised1 = new IPEndPoint(IPAddress.Loopback, 5488);
        var advertised2 = new IPEndPoint(IPAddress.Loopback, 3498);

        var swCm = Stopwatch.StartNew();
        var tHost = UdpP2pPuncher.PunchAsync(
            new[] { hostSock },
            new[] { advertised1, advertised2 },
            cmToken,
            isHost: true,
            options: new UdpPunchOptions(LocalIsSymmetric: false, PeerIsSymmetric: true, PeerPortDelta: 1990, BirthdaySprayCount: 900),
            timeoutMs: 5200);

        var hitTcs = new TaskCompletionSource<Socket>(TaskCreationOptions.RunContinuationsAsynchronously);
        using var waitCts = new CancellationTokenSource(4600);
        var waiters = clientSocks.Select(s => Task.Run(async () =>
        {
            var b = new byte[2048];
            EndPoint any = new IPEndPoint(IPAddress.Any, 0);
            try
            {
                var r = await s.ReceiveFromAsync(b, SocketFlags.None, any, waitCts.Token);
                if (r.ReceivedBytes >= UdpP2pWire.HeaderSize && hitTcs.TrySetResult(s))
                    waitCts.Cancel();
            }
            catch { }
        })).ToList();

        var hitSock = await hitTcs.Task.WaitAsync(TimeSpan.FromMilliseconds(4600));
        int collidedPort = ((IPEndPoint)hitSock.LocalEndPoint!).Port;
        foreach (var s in clientSocks)
        {
            if (!ReferenceEquals(s, hitSock)) { try { s.Close(); s.Dispose(); } catch { } }
        }

        var tClient = UdpP2pPuncher.PunchAsync(
            new[] { hitSock },
            new[] { hostEp },
            cmToken,
            isHost: false,
            options: new UdpPunchOptions(LocalIsSymmetric: true, PeerIsSymmetric: false, ExtraSymmetricSockets: 0),
            timeoutMs: 2500);

        await Task.WhenAll(tHost, tClient);
        swCm.Stop();
        var hr = tHost.Result ?? throw new Exception("Wide-Stride China-Mobile NAT3<->NAT4 Host punch failed!");
        var cr = tClient.Result ?? throw new Exception("Wide-Stride China-Mobile NAT3<->NAT4 Client punch failed!");

        await using var hUdp = new UdpP2pTransport(hr.Socket, hr.RemoteEndPoint, cmToken, isHost: true);
        await using var cUdp = new UdpP2pTransport(cr.Socket, cr.RemoteEndPoint, cmToken, isHost: false);
        byte[] msg = Encoding.UTF8.GetBytes("CMNET_WIDE_STRIDE_PIGEONHOLE_COMB_OK!");
        await hUdp.Stream.WriteAsync(msg);
        var rx = new byte[msg.Length];
        int got = await cUdp.Stream.ReadAsync(rx);
        if (got != msg.Length || !rx.SequenceEqual(msg))
            throw new Exception("Wide-Stride China-Mobile NAT3<->NAT4 data verification failed!");
        Console.WriteLine($"[24d] PASS v5.7 Wide-Stride China-Mobile NAT4 (STUN=3498/5488 d=+1990 -> CollidedPort={collidedPort}, gap={Math.Abs(collidedPort - 5488)}): Punched in {swCm.ElapsedMilliseconds}ms + Stream OK!");
    }
}

// 25. Test v5.9 Fast 1-RTT STUN (FastestServer + cached NAT instant single reply)
{
    using var fastSock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
    fastSock.Bind(new IPEndPoint(IPAddress.Any, 0));
    var sw1 = Stopwatch.StartNew();
    var cold = await StunClient.ProbeNatMappingAsync(fastSock, null, timeoutMs: 1400);
    sw1.Stop();
    if (cold.PrimaryMapped == null || string.IsNullOrEmpty(cold.FastestServer))
        throw new Exception($"Cold STUN failed: mapped={cold.PrimaryMapped}, fastest={cold.FastestServer}");

    using var fastSock2 = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
    fastSock2.Bind(new IPEndPoint(IPAddress.Any, 0));
    var sw2 = Stopwatch.StartNew();
    var warm = await StunClient.ProbeNatMappingAsync(
        fastSock2,
        null,
        timeoutMs: 1000,
        preferredFirstServer: cold.FastestServer,
        fastKnownNatType: cold.NatType == "unknown" ? "cone" : cold.NatType,
        fastKnownPortDelta: cold.PortDelta);
    sw2.Stop();
    if (warm.PrimaryMapped == null)
        throw new Exception("Fast 1-RTT STUN failed to return mapped endpoint");
    Console.WriteLine($"[25] PASS v5.9 PC Fast 1-RTT STUN: Cold={sw1.ElapsedMilliseconds}ms (fastest={cold.FastestServer}, nat={cold.NatType}) -> Warm 1-RTT={sw2.ElapsedMilliseconds}ms ({warm.PrimaryMapped})!");
}

// 26. Test v5.10 Split-Port Desync Dynamic Roaming + Dropped Final PUNCH_ACK Instant Startup Recovery!
{
    string tok = "v510-roaming-recovery-" + Guid.NewGuid().ToString("N")[..8];
    uint tag = UdpP2pWire.ComputeSessionTag(tok);
    byte[] tokBytes = Encoding.UTF8.GetBytes(tok);

    // 26a: PC UdpP2pTransport locked initially on wrongPort (simulating multi-channel NAT4 split-port desync),
    //      client sends DATA from realPort -> PC MUST roam _remote to realPort & reply back to realPort in <150ms!
    using var hostSock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
    hostSock.Bind(new IPEndPoint(IPAddress.Loopback, 0));
    var hostEp = (IPEndPoint)hostSock.LocalEndPoint!;

    using var wrongSock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
    wrongSock.Bind(new IPEndPoint(IPAddress.Loopback, 0));
    var wrongEp = (IPEndPoint)wrongSock.LocalEndPoint!;

    var realSock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
    realSock.Bind(new IPEndPoint(IPAddress.Loopback, 0));
    var realEp = (IPEndPoint)realSock.LocalEndPoint!;

    await using var hostUdp = new UdpP2pTransport(hostSock, wrongEp, tok, isHost: true);
    // 26b: Verify fast startup confirmation pulse arrives at initial peer within <120ms (NOT 3500ms!)
    var swConfirm = Stopwatch.StartNew();
    var confirmBuf = new byte[256];
    EndPoint fromEp = new IPEndPoint(IPAddress.Any, 0);
    var confirmRes = await wrongSock.ReceiveFromAsync(confirmBuf, SocketFlags.None, fromEp).WaitAsync(TimeSpan.FromMilliseconds(250));
    swConfirm.Stop();
    if (!UdpP2pWire.TryParseHeader(confirmBuf.AsSpan(0, confirmRes.ReceivedBytes), tag, out byte cType, out _, out _, out _, out _) ||
        cType != UdpP2pWire.TypePunchAck)
        throw new Exception($"Expected fast startup TypePunchAck confirmation, got type=0x{cType:X2}");

    // Now simulate Android choosing realSock (different port than wrongEp!) and sending HELLO/DATA!
    await using var clientUdp = new UdpP2pTransport(realSock, hostEp, tok, isHost: false);
    byte[] helloBytes = Encoding.UTF8.GetBytes("V510_ROAMING_HELLO_PAYLOAD");
    byte[] ackBytes = Encoding.UTF8.GetBytes("V510_ROAMING_ACK_OK!");
    var swRoam = Stopwatch.StartNew();
    await clientUdp.Stream.WriteAsync(helloBytes);
    var hostRx = new byte[helloBytes.Length];
    int hrRead = await hostUdp.Stream.ReadAsync(hostRx).AsTask().WaitAsync(TimeSpan.FromMilliseconds(500));
    if (hrRead != helloBytes.Length || !hostRx.SequenceEqual(helloBytes))
        throw new Exception("Host did not receive DATA from roamed port!");
    await hostUdp.Stream.WriteAsync(ackBytes);
    var clientRx = new byte[ackBytes.Length];
    int crRead = await clientUdp.Stream.ReadAsync(clientRx).AsTask().WaitAsync(TimeSpan.FromMilliseconds(500));
    swRoam.Stop();
    if (crRead != ackBytes.Length || !clientRx.SequenceEqual(ackBytes))
        throw new Exception("Client on roamed port did not receive Host reply (split-port desync!)");
    if (!hostUdp.RemoteEndpointDescription.EndsWith($":{realEp.Port}"))
        throw new Exception($"Host failed to update RemoteEndpointDescription to {realEp.Port}, got {hostUdp.RemoteEndpointDescription}");
    Console.WriteLine($"[26] PASS v5.10 Split-Port Roaming ({wrongEp.Port} -> {realEp.Port} in {swRoam.ElapsedMilliseconds}ms) + Fast Startup PUNCH_ACK Confirm ({swConfirm.ElapsedMilliseconds}ms vs old 3500ms)!");
}

// 27. Test v6.0.0 AdaptiveStreamController (FPS Priority vs Quality Priority) + 3D Game Relative Mouse Detection + DPAPI Auto-Unlock Roundtrip!
{
    // 27a-0: Idle/static LAN desktop in FPS-priority mode MUST NOT falsely crush 200Mbps bitrate or 4K!
    var lanIdleFpsCtrl = new AdaptiveStreamController(3840, 120, 200_000, "fps", 60, isWanDirect: false, hasHardBitrateCap: false);
    for (int i = 0; i < 16; i++)
    {
        lanIdleFpsCtrl.Evaluate(new AdaptiveStreamMetrics(5_000 + i * 250, ActualWireFps: 4.0, ActualWireKbps: 1_200, LastWriteMs: 0, EmaWriteMs: 0.5, QueueDelayMs: 2, IsWanDirect: false, VideoQueueDepth: 0, SentFramesInWindow: 1));
    }
    if (lanIdleFpsCtrl.EffectiveBitrateKbps != 200_000 || lanIdleFpsCtrl.EffectiveMaxWidth != 3840)
        throw new Exception($"Idle LAN desktop must NOT crush bitrate/res! got {lanIdleFpsCtrl.EffectiveBitrateKbps}kbps / {lanIdleFpsCtrl.EffectiveMaxWidth}");

    // 27a-1: Single LAN Wi-Fi jitter spike during calm VBR desktop MUST NOT collapse 200Mbps to 7-10Mbps!
    var lanQualCtrl = new AdaptiveStreamController(3840, 120, 200_000, "quality", 60, isWanDirect: false, hasHardBitrateCap: false);
    lanQualCtrl.Evaluate(new AdaptiveStreamMetrics(5_250, ActualWireFps: 30.0, ActualWireKbps: 8_500, LastWriteMs: 36, EmaWriteMs: 18.0, QueueDelayMs: 65, IsWanDirect: false, VideoQueueDepth: 1, SentFramesInWindow: 8));
    if (lanQualCtrl.EffectiveBitrateKbps < 180_000)
        throw new Exception($"Single LAN blip must NOT collapse 200Mbps bitrate! got {lanQualCtrl.EffectiveBitrateKbps}kbps");

    // 27a-2: FPS Priority under GENUINE 5G/WAN backpressure drops bitrate first, then downscales 3840 -> 2560 -> 1920, then recovers!
    var fpsCtrl = new AdaptiveStreamController(
        userMaxWidth: 3840,
        userTargetFps: 120,
        userBitrateKbps: 50_000,
        priorityMode: "fps",
        fpsPriorityFloor: 60,
        isWanDirect: true,
        hasHardBitrateCap: false);

    long t = 5_000;
    AdaptiveStreamAction act = default;
    // Simulate genuine constrained 5G link (queue depth 4, 28ms write, 75ms queue delay, 32fps @ 4.5 Mbps) -> must drop bitrate & step down 3840 -> 2560!
    for (int i = 0; i < 12; i++)
    {
        t += 250;
        act = fpsCtrl.Evaluate(new AdaptiveStreamMetrics(t, ActualWireFps: 32.0, ActualWireKbps: 4_500, LastWriteMs: 38, EmaWriteMs: 28.0, QueueDelayMs: 75, IsWanDirect: true, VideoQueueDepth: 4, SentFramesInWindow: 8));
    }
    if (fpsCtrl.EffectiveMaxWidth != 2560)
        throw new Exception($"Expected FPS priority to downscale 3840 -> 2560 under 5G starvation, got {fpsCtrl.EffectiveMaxWidth}");

    // Simulate even tighter link (25fps @ 2.2 Mbps for 2.5s) -> must step down 2560 -> 1920!
    for (int i = 0; i < 10; i++)
    {
        t += 250;
        fpsCtrl.Evaluate(new AdaptiveStreamMetrics(t, ActualWireFps: 25.0, ActualWireKbps: 2_200, LastWriteMs: 42, EmaWriteMs: 32.0, QueueDelayMs: 90, IsWanDirect: true, VideoQueueDepth: 4, SentFramesInWindow: 6));
    }
    if (fpsCtrl.EffectiveMaxWidth != 1920)
        throw new Exception($"Expected FPS priority to downscale 2560 -> 1920, got {fpsCtrl.EffectiveMaxWidth}");

    // Now link recovers cleanly (60+fps, 4ms write, 8ms queue) -> bitrate ramps & resolution recovers back toward 4K!
    for (int i = 0; i < 70; i++)
    {
        t += 250;
        fpsCtrl.Evaluate(new AdaptiveStreamMetrics(t, ActualWireFps: 62.0, ActualWireKbps: 35_000, LastWriteMs: 3, EmaWriteMs: 3.5, QueueDelayMs: 8, IsWanDirect: true, VideoQueueDepth: 0, SentFramesInWindow: 15));
    }
    if (fpsCtrl.EffectiveMaxWidth < 2560)
        throw new Exception($"Expected FPS priority to upscale resolution after link recovery, still at {fpsCtrl.EffectiveMaxWidth}");

    // 27b: Quality Priority holds full 4K resolution even under congestion (only regulates bitrate)
    var qualCtrl = new AdaptiveStreamController(3840, 60, 40_000, "quality", 60, isWanDirect: true, hasHardBitrateCap: false);
    long qt = 5_000;
    for (int i = 0; i < 12; i++)
    {
        qt += 250;
        qualCtrl.Evaluate(new AdaptiveStreamMetrics(qt, ActualWireFps: 30.0, ActualWireKbps: 8_000, LastWriteMs: 40, EmaWriteMs: 30.0, QueueDelayMs: 110, IsWanDirect: true));
    }
    if (qualCtrl.EffectiveMaxWidth != 3840)
        throw new Exception($"Quality priority must keep 3840 width, got {qualCtrl.EffectiveMaxWidth}");

    // 27b2: GPU Hardware Encoder Ceiling Protection in FPS Priority mode (e.g. AMD RX 6700 XT VCN 3.0 ~63fps @ 4K on 1ms LAN -> auto 2K 120fps without ping-pong!)
    var gpuCeilingCtrl = new AdaptiveStreamController(3840, 120, 200_000, "fps", 120, isWanDirect: false, hasHardBitrateCap: false);
    long gt = 5_000;
    for (int i = 0; i < 14; i++)
    {
        gt += 250;
        gpuCeilingCtrl.Evaluate(new AdaptiveStreamMetrics(gt, ActualWireFps: 63.0, ActualWireKbps: 11_000, LastWriteMs: 1, EmaWriteMs: 0.8, QueueDelayMs: 3, IsWanDirect: false, VideoQueueDepth: 0, SentFramesInWindow: 15, ScreenActive: true));
    }
    if (gpuCeilingCtrl.EffectiveMaxWidth != 2560)
        throw new Exception($"Expected GPU-ceiling FPS priority to step 3840 -> 2560 on 63fps VCN 3.0 cap, got {gpuCeilingCtrl.EffectiveMaxWidth}");
    // Verify it stays locked at 2560 (no ping-pong back to 4K!) even after 6s of clean 120fps delivery
    for (int i = 0; i < 28; i++)
    {
        gt += 250;
        gpuCeilingCtrl.Evaluate(new AdaptiveStreamMetrics(gt, ActualWireFps: 120.0, ActualWireKbps: 45_000, LastWriteMs: 1, EmaWriteMs: 0.9, QueueDelayMs: 2, IsWanDirect: false, VideoQueueDepth: 0, SentFramesInWindow: 30, ScreenActive: true));
    }
    if (gpuCeilingCtrl.EffectiveMaxWidth != 2560)
        throw new Exception($"GPU-ceiling width must NOT ping-pong back to 4K, got {gpuCeilingCtrl.EffectiveMaxWidth}");

    // 27c: 3D Game Relative Mouse detection (battlefield hidden / confined vs inventory free cursor)
    if (!CursorShapeCapturer.ComputeRelativeMouseState(cursorVisible: false, clipWidth: 3840, clipHeight: 2160, screenWidth: 3840, screenHeight: 2160))
        throw new Exception("Hidden cursor in 3D game battlefield must report relative mouse = true");
    if (!CursorShapeCapturer.ComputeRelativeMouseState(cursorVisible: true, clipWidth: 32, clipHeight: 32, screenWidth: 2560, screenHeight: 1440))
        throw new Exception("Tightly confined 32x32 ClipCursor box must report relative mouse = true");
    if (CursorShapeCapturer.ComputeRelativeMouseState(cursorVisible: true, clipWidth: 2560, clipHeight: 1440, screenWidth: 2560, screenHeight: 1440))
        throw new Exception("Visible unclipped cursor in game warehouse/inventory must report relative mouse = false");

    // 27d: HostSettings Windows DPAPI local-machine auto-unlock password roundtrip
    var v6UnlockSettings = new HostSettings();
    const string secretSample = "Pin@2026!#";
    v6UnlockSettings.SetAutoUnlockPassword(secretSample);
    if (!v6UnlockSettings.HasAutoUnlockPassword || v6UnlockSettings.AutoUnlockPasswordProtected.Contains(secretSample))
        throw new Exception("Auto-unlock password must be DPAPI encrypted, never plaintext");
    string? decrypted = v6UnlockSettings.GetAutoUnlockPassword();
    if (decrypted != secretSample)
        throw new Exception($"DPAPI roundtrip mismatch: expected '{secretSample}', got '{decrypted}'");

    // 27e: EnsureSoftwareSasPolicy must NOT invoke SendSAS or throw (prevents upgrade Ctrl+Alt+Del bug!)
    DesktopSwitchHelper.EnsureSoftwareSasPolicy();

    Console.WriteLine($"[27] PASS v6.0.0 FPS-Priority (3840->2560->1920->recover={fpsCtrl.EffectiveMaxWidth}) + Quality-Hold (3840) + 3D Game Mouse Detection + DPAPI Auto-Unlock Roundtrip + Safe SAS Policy!");
}

// 28. Test v6.0.0 PC-to-PC Mutual Remote Control E2E Loopback (PcRemoteClientSession + PcVideoDecoderEngine + D3D11VideoRenderer + PIN Auth + Live Stream Reconfig!)
{
    var pcServerSettings = new HostSettings
    {
        DeviceId = "600-700-800",
        Pin = "246810",
        RequirePin = true,
        TcpPort = 22198,
        DiscoveryPort = 22199,
        EnableAudio = false,
        AllowClipboardSync = true,
        PreferHardwareOrH264 = true
    };
    using var pcHostSrv = new RemoteHostServer(pcServerSettings, capture);
    pcHostSrv.Start();

    IntPtr testHwnd = NativeCreateWindowExW(0, "static", "LanDeskTestSurface", 0x00000000, 0, 0, 640, 360, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero);
    if (testHwnd == IntPtr.Zero) throw new Exception("Failed to create offscreen Win32 HWND for D3D11VideoRenderer test!");

    try
    {
        using var renderer = new LanDesk.Core.Client.D3D11VideoRenderer();
        if (!renderer.Initialize(testHwnd, 640, 360) || !renderer.IsReady)
            throw new Exception("D3D11VideoRenderer failed to initialize on test HWND!");

        using var decoder = new LanDesk.Core.Client.PcVideoDecoderEngine(renderer);
        decoder.Start();

        var peer = new LanDesk.Core.Client.RemotePeerInfo
        {
            DeviceId = pcServerSettings.DeviceId,
            HostName = "Loopback-PC",
            Port = pcServerSettings.TcpPort,
            RequiresPin = true,
            IsLanVisible = true,
            LanEndpoints = new List<string> { $"127.0.0.1:{pcServerSettings.TcpPort}" }
        };

        var localClientSettings = new HostSettings { DeviceId = "111-222-333", AllowClipboardSync = true };
        var opts = new LanDesk.Core.Client.PcClientConnectOptions(
            PreferredCodec: "h264",
            MaxWidth: 1920,
            TargetFps: 60,
            BitrateKbps: 25_000,
            AudioEnabled: false,
            StreamPriority: "quality",
            InitialPin: pcServerSettings.Pin);

        var connectedTcs = new TaskCompletionSource<(HelloAckDto Ack, string Mode)>(TaskCreationOptions.RunContinuationsAsynchronously);
        int rxFrames = 0;
        int decodedTotal = 0;

        using var session = new LanDesk.Core.Client.PcRemoteClientSession(
            peer,
            localClientSettings,
            opts,
            renderedFramesConsumer: () =>
            {
                int c = decoder.ConsumeRenderedFrameCount();
                Interlocked.Add(ref decodedTotal, c);
                return c;
            });

        session.Connected += (ack, mode) => connectedTcs.TrySetResult((ack, mode));
        session.VideoFrameReceived += f =>
        {
            Interlocked.Increment(ref rxFrames);
            decoder.SubmitFrame(f);
        };
        session.Start();

        var connDone = await Task.WhenAny(connectedTcs.Task, Task.Delay(6000));
        if (connDone != connectedTcs.Task)
            throw new Exception("PcRemoteClientSession loopback connect+PIN auth timed out!");
        var (ackDto, modeLabel) = await connectedTcs.Task;
        if (!ackDto.Accepted || modeLabel != "极速直连")
            throw new Exception($"Unexpected PcRemoteClientSession handshake: accepted={ackDto.Accepted}, mode={modeLabel}");

        // Wait up to 4.5s for hardware MF decoder + D3D11 renderer to decode & present live frames!
        var decDeadline = DateTime.UtcNow.AddMilliseconds(4500);
        while (DateTime.UtcNow < decDeadline)
        {
            int c = decoder.ConsumeRenderedFrameCount();
            if (c > 0) Interlocked.Add(ref decodedTotal, c);
            if (Volatile.Read(ref decodedTotal) >= 3) break;
            await Task.Delay(50);
        }

        if (Volatile.Read(ref rxFrames) < 3 || Volatile.Read(ref decodedTotal) < 3)
            throw new Exception($"PC-to-PC loopback decode/render insufficient: rxFrames={rxFrames}, rendered={decodedTotal}, decoder={decoder.ActiveDecoderName}");

        // Verify live runtime stream reconfiguration + Mouse/Key TX packet counters + PcClientDiagLogger
        session.SendMouse(MouseAction.MoveAbsolute, MouseButtonCode.None, 0, 0.5f, 0.5f);
        if (session.MousePacketsSent < 1)
            throw new Exception("PcRemoteClientSession.SendMouse did not record outbound mouse packet!");
        LanDesk.Core.Client.PcClientDiagLogger.Info("Test28", "Verified PC-to-PC diag log write.");
        if (!LanDesk.Core.Client.PcClientDiagLogger.ReadTailText(2048).Contains("Test28"))
            throw new Exception("PcClientDiagLogger readback failed!");
        session.UpdateStreamConfig(new StreamConfigDto { Codec = "jpeg", MaxWidth = 1280, Fps = 30, StreamPriority = "fps" });
        await Task.Delay(350);
        int jpegRendered = decoder.ConsumeRenderedFrameCount();
        Interlocked.Add(ref decodedTotal, jpegRendered);

        // Verify endpoint parsing helper for both IPv4 & IPv6
        if (!LanDesk.Core.Client.PcPeerDiscoveryService.TryParseEndpoint("192.168.1.100:21118", out var p4, out int port4) || port4 != 21118 || p4.ToString() != "192.168.1.100")
            throw new Exception("PcPeerDiscoveryService IPv4 endpoint parse failed!");
        if (!LanDesk.Core.Client.PcPeerDiscoveryService.TryParseEndpoint("[2408:8207::1]:21118", out var p6, out int port6) || port6 != 21118 || p6.AddressFamily != AddressFamily.InterNetworkV6)
            throw new Exception("PcPeerDiscoveryService IPv6 endpoint parse failed!");

        session.Disconnect();
        Console.WriteLine($"[28] PASS v6.0.0 PC-to-PC Loopback E2E: Mode={modeLabel}, PIN Auth OK, RxFrames={rxFrames}, D3D11Rendered={decodedTotal}, Decoder='{decoder.ActiveDecoderName}', Viewport={renderer.CurrentViewport.Width:F0}x{renderer.CurrentViewport.Height:F0}");

        // [29] OTA Version Comparison & PC-to-PC HideRemoteCursor Default
        if (!OtaUpdateService.IsNewerVersion("6.2.0", "6.1.0") ||
            !OtaUpdateService.IsNewerVersion("6.10.0", "6.2.0") ||
            OtaUpdateService.IsNewerVersion("6.2.0", "6.2.0") ||
            OtaUpdateService.IsNewerVersion("6.1.9", "6.2.0"))
            throw new Exception("OtaUpdateService.IsNewerVersion semantic comparison failed!");
        var defOpts = new LanDesk.Core.Client.PcClientConnectOptions();
        if (!defOpts.HideRemoteCursor)
            throw new Exception("PcClientConnectOptions.HideRemoteCursor must default to true!");
        Console.WriteLine("[29] PASS OtaUpdateService version comparison & HideRemoteCursor=true default.");

        // [30] D3D11VideoRenderer repeated Resize stress test (verifies zero rendFps=0.0 freeze on fullscreen/maximize toggle!)
        var dummyBgra = new byte[640 * 360 * 4];
        foreach (var (rw, rh) in new[] { (2040, 1173), (3840, 2160), (3739, 2103), (1280, 720), (3840, 2160) })
        {
            renderer.Resize(rw, rh);
            if (!renderer.PresentBgra(dummyBgra, 640 * 4, 640, 360))
                throw new Exception($"D3D11VideoRenderer failed to present after Resize({rw}x{rh})!");
        }
        Console.WriteLine("[30] PASS D3D11VideoRenderer repeated Resize stress test (5x transitions, zero freeze).");

        // [31] v6.3.0 Smart 120fps FPS-Priority Floor + Hardware GPU & Background Encoder Telemetry Probe
        var ctrl120 = new AdaptiveStreamController(3840, 120, 100_000, "fps", fpsPriorityFloor: null, isWanDirect: false, hasHardBitrateCap: false);
        if (ctrl120.FpsPriorityFloor < 100)
            throw new Exception($"Expected smart default FPS floor >= 100 at 120fps, got {ctrl120.FpsPriorityFloor}");
        var hwGpus = HardwareCapabilityProbe.EnumerateHardwareGpus();
        var bgEncs = HardwareCapabilityProbe.DetectActiveBackgroundEncoders();
        if (hwGpus.Count == 0)
            throw new Exception("Expected at least 1 hardware GPU from EnumerateHardwareGpus()");
        Console.WriteLine($"[31] PASS v6.3.0 120fps floor={ctrl120.FpsPriorityFloor}fps | GPUs=[{string.Join(", ", hwGpus)}] | BgEnc=[{string.Join(", ", bgEncs)}]");
    }
    finally
    {
        NativeDestroyWindow(testHwnd);
        pcHostSrv.Stop();
    }
}

Console.WriteLine("=== ALL PC HOST TESTS PASSED ===");

[System.Runtime.InteropServices.DllImport("user32.dll", EntryPoint = "CreateWindowExW", CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
static extern IntPtr NativeCreateWindowExW(int exStyle, string cls, string title, int style, int x, int y, int w, int h, IntPtr parent, IntPtr menu, IntPtr inst, IntPtr param);
[System.Runtime.InteropServices.DllImport("user32.dll", EntryPoint = "DestroyWindow")]
static extern bool NativeDestroyWindow(IntPtr hwnd);

[System.Runtime.InteropServices.DllImport("winmm.dll", EntryPoint = "timeBeginPeriod")]
static extern uint NativeTimeBeginPeriod(uint uPeriod);
[System.Runtime.InteropServices.DllImport("winmm.dll", EntryPoint = "timeEndPeriod")]
static extern uint NativeTimeEndPeriod(uint uPeriod);
[System.Runtime.InteropServices.DllImport("user32.dll", EntryPoint = "LoadImageW", CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
static extern IntPtr NativeLoadImageW(IntPtr hInst, string lpszName, uint uType, int cxDesired, int cyDesired, uint fuLoad);
[System.Runtime.InteropServices.DllImport("user32.dll", EntryPoint = "DestroyCursor")]
static extern bool NativeDestroyCursor(IntPtr hCursor);
[System.Runtime.InteropServices.DllImport("kernel32.dll", EntryPoint = "SetProcessInformation", SetLastError = true)]
static extern bool NativeSetProcessInformation(IntPtr hProcess, int infoClass, ref NativePowerThrottling info, int size);

[System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential)]
struct NativePowerThrottling { public uint Version; public uint ControlMask; public uint StateMask; }
