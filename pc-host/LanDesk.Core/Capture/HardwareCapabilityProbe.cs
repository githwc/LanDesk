using System.Diagnostics;
using System.Runtime.InteropServices;
using LanDesk.Core.Audio;
using LanDesk.Core.Input;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;
using Microsoft.Win32;
using Vortice.DXGI;

namespace LanDesk.Core.Capture;

/// <summary>
/// Probes real Windows GPU, monitor refresh rates (up to 144Hz+), 4K, HDR10,
/// virtual display adapters, headless status, and ViGEmBus virtual gamepad driver.
/// </summary>
public static class HardwareCapabilityProbe
{
    private static readonly object _cacheLock = new();
    private static string _cachedKey = "";
    private static long _cachedAtTickMs;
    private static HostCapabilitiesDto? _cachedCaps;

    public static HostCapabilitiesDto Probe(List<DisplayInfoDto> displays)
    {
        int maxW = displays.Count > 0 ? displays.Max(d => d.Width) : 1920;
        int maxH = displays.Count > 0 ? displays.Max(d => d.Height) : 1080;
        string cacheKey = $"{displays.Count}:{maxW}x{maxH}";
        long nowTick = Environment.TickCount64;
        lock (_cacheLock)
        {
            if (_cachedCaps != null && _cachedKey == cacheKey && (nowTick - _cachedAtTickMs) < 60_000)
            {
                return _cachedCaps;
            }
        }

        var caps = new HostCapabilitiesDto();
        caps.MaxMonitorWidth = maxW;
        caps.MaxMonitorHeight = maxH;
        caps.Supports4K = maxW >= 3840 || maxH >= 2160;
        caps.IsHeadlessHost = displays.Count == 0;

        // 1. Probe real monitor max refresh rate via EnumDisplaySettings
        int maxHz = ProbeMaxMonitorRefreshHz();
        caps.MaxRefreshHz = Math.Max(60, maxHz);
        var tiers = new List<int> { 30, 60 };
        if (caps.MaxRefreshHz >= 90) tiers.Add(90);
        if (caps.MaxRefreshHz >= 120) tiers.Add(120);
        if (caps.MaxRefreshHz >= 144) tiers.Add(144);
        caps.SupportedFpsTiers = tiers;

        // 2. Probe DXGI adapters (GPU name, virtual display adapters, HDR10 output colorspace)
        try
        {
            using var factory = DXGI.CreateDXGIFactory1<IDXGIFactory1>();
            string primaryGpu = "";
            var vddNames = new List<string>();
            bool hdrDetected = false;

            for (uint a = 0; factory.EnumAdapters1(a, out var adapter).Success; a++)
            {
                using (adapter)
                {
                    var desc = adapter.Description1;
                    string name = desc.Description?.Trim() ?? "";
                    if (string.IsNullOrEmpty(name)) continue;

                    if (name.Contains("Virtual", StringComparison.OrdinalIgnoreCase) ||
                        name.Contains("Idd", StringComparison.OrdinalIgnoreCase) ||
                        name.Contains("Parsec", StringComparison.OrdinalIgnoreCase) ||
                        name.Contains("GameViewer", StringComparison.OrdinalIgnoreCase) ||
                        name.Contains("Todesk", StringComparison.OrdinalIgnoreCase))
                    {
                        if (!vddNames.Contains(name)) vddNames.Add(name);
                    }
                    else if (string.IsNullOrEmpty(primaryGpu) && !name.Contains("Microsoft Basic", StringComparison.OrdinalIgnoreCase))
                    {
                        primaryGpu = name;
                    }

                    for (uint o = 0; adapter.EnumOutputs(o, out var output).Success; o++)
                    {
                        using (output)
                        {
                            try
                            {
                                using var out6 = output.QueryInterface<IDXGIOutput6>();
                                var d1 = out6.Description1;
                                if (d1.ColorSpace == ColorSpaceType.RgbFullG2084NoneP2020)
                                    hdrDetected = true;
                            }
                            catch { }
                        }
                    }
                }
            }

            caps.GpuName = string.IsNullOrEmpty(primaryGpu) ? "Windows Display GPU" : primaryGpu;
            caps.VirtualDisplayDrivers = vddNames;
            caps.HasVirtualDisplayDriver = vddNames.Count > 0;
            caps.SupportsHdr = hdrDetected;
        }
        catch
        {
            caps.GpuName = "Windows Display GPU";
        }

        // 2b. Also check Windows Display Driver registry class for installed Indirect/Virtual Display Drivers
        // (IDD adapters like GameViewer / Parsec / IddSampleDriver / Todesk appear here even when idle)
        try
        {
            using var displayClassKey = Registry.LocalMachine.OpenSubKey(
                @"SYSTEM\CurrentControlSet\Control\Class\{4d36e968-e325-11ce-bfc1-08002be10318}");
            if (displayClassKey != null)
            {
                foreach (var sub in displayClassKey.GetSubKeyNames())
                {
                    if (sub.Length != 4) continue;
                    using var sk = displayClassKey.OpenSubKey(sub);
                    var desc = sk?.GetValue("DriverDesc")?.ToString()?.Trim();
                    if (string.IsNullOrEmpty(desc)) continue;
                    if (desc.Contains("Virtual", StringComparison.OrdinalIgnoreCase) ||
                        desc.Contains("Idd", StringComparison.OrdinalIgnoreCase) ||
                        desc.Contains("Parsec", StringComparison.OrdinalIgnoreCase) ||
                        desc.Contains("GameViewer", StringComparison.OrdinalIgnoreCase) ||
                        desc.Contains("Todesk", StringComparison.OrdinalIgnoreCase))
                    {
                        if (!caps.VirtualDisplayDrivers.Contains(desc))
                            caps.VirtualDisplayDrivers.Add(desc);
                    }
                }
                caps.HasVirtualDisplayDriver = caps.VirtualDisplayDrivers.Count > 0;
            }
        }
        catch { }

        // 3. Probe ViGEmBus virtual Xbox 360 gamepad driver, virtual audio sink & physical WOL MAC
        caps.HasVirtualGamepadDriver = VirtualGamepadInjector.IsViGEmBusAvailable();
        caps.Supports444 = true; // Supported via High-Fidelity RGB/JPEG Q95 4:4:4 mode
        caps.SupportsPrivacyScreen = true;
        caps.SupportsHostMute = true;
        caps.HasVirtualAudioDevice = HostAudioMuteController.HasVirtualAudioSink(out _);
        caps.MacAddress = NetworkHelper.GetPrimaryPhysicalMacAddress();
        lock (_cacheLock)
        {
            _cachedKey = cacheKey;
            _cachedAtTickMs = Environment.TickCount64;
            _cachedCaps = caps;
        }
        return caps;
    }

    public static bool SwitchToExtendedDisplayTopology()
    {
        try
        {
            Process.Start(new ProcessStartInfo("DisplaySwitch.exe", "/extend")
            {
                UseShellExecute = false,
                CreateNoWindow = true
            });
            return true;
        }
        catch
        {
            return false;
        }
    }

    private static int ProbeMaxMonitorRefreshHz()
    {
        int best = 60;
        try
        {
            var dev = new DISPLAY_DEVICE { cb = Marshal.SizeOf<DISPLAY_DEVICE>() };
            for (uint i = 0; EnumDisplayDevices(null, i, ref dev, 0); i++)
            {
                if ((dev.StateFlags & 1) != 0) // DISPLAY_DEVICE_ATTACHED_TO_DESKTOP
                {
                    var dm = new DEVMODE { dmSize = (ushort)Marshal.SizeOf<DEVMODE>() };
                    if (EnumDisplaySettings(dev.DeviceName, -1 /* ENUM_CURRENT_SETTINGS */, ref dm))
                    {
                        if (dm.dmDisplayFrequency > best && dm.dmDisplayFrequency <= 360)
                            best = dm.dmDisplayFrequency;
                    }
                    // Also check max supported mode on this monitor (up to 512 modes for 4K high-Hz displays)
                    for (int m = 0; m < 512 && EnumDisplaySettings(dev.DeviceName, m, ref dm); m++)
                    {
                        if (dm.dmDisplayFrequency > best && dm.dmDisplayFrequency <= 240)
                            best = dm.dmDisplayFrequency;
                    }
                }
                dev.cb = Marshal.SizeOf<DISPLAY_DEVICE>();
            }
        }
        catch { }
        return best;
    }

    /// <summary>
    /// Enumerates all physical hardware GPUs (dGPU + iGPU) on this PC, excluding virtual display adapters & WARP.
    /// Useful for diagnostics and identifying secondary iGPU (Intel QSV / Ryzen iGPU) offload availability.
    /// </summary>
    public static List<string> EnumerateHardwareGpus()
    {
        var gpus = new List<string>();
        try
        {
            using var factory = DXGI.CreateDXGIFactory1<IDXGIFactory1>();
            for (uint a = 0; factory.EnumAdapters1(a, out var adapter).Success; a++)
            {
                using (adapter)
                {
                    var desc = adapter.Description1;
                    string name = desc.Description?.Trim() ?? "";
                    if (string.IsNullOrEmpty(name)) continue;
                    if (name.Contains("Microsoft Basic", StringComparison.OrdinalIgnoreCase) ||
                        name.Contains("Virtual", StringComparison.OrdinalIgnoreCase) ||
                        name.Contains("Idd", StringComparison.OrdinalIgnoreCase) ||
                        name.Contains("Parsec", StringComparison.OrdinalIgnoreCase) ||
                        name.Contains("GameViewer", StringComparison.OrdinalIgnoreCase) ||
                        name.Contains("Todesk", StringComparison.OrdinalIgnoreCase))
                        continue;
                    string tagged = $"{name} (0x{desc.VendorId:X4})";
                    if (!gpus.Contains(tagged)) gpus.Add(tagged);
                }
            }
        }
        catch { }
        return gpus;
    }

    /// <summary>
    /// Detects background processes that commonly share/contend for GPU hardware video encoders (VCN / NVENC / QSV),
    /// such as AMD Instant Replay (AMDRSServ), OBS Studio, Wallpaper Engine, or ShadowPlay/ShareX.
    /// Never modifies or terminates any process; purely diagnostic telemetry.
    /// </summary>
    public static List<string> DetectActiveBackgroundEncoders()
    {
        var found = new List<string>();
        try
        {
            var known = new (string Proc, string Label)[]
            {
                ("AMDRSServ", "AMD即时回放(AMDRSServ)"),
                ("obs64", "OBS Studio"),
                ("obs32", "OBS Studio"),
                ("bdcam", "Bandicam"),
                ("wallpaper64", "WallpaperEngine"),
                ("wallpaper32", "WallpaperEngine"),
                ("GameBarFTServer", "XboxGameBar")
            };
            foreach (var (proc, label) in known)
            {
                try
                {
                    var list = Process.GetProcessesByName(proc);
                    if (list.Length > 0)
                    {
                        if (!found.Contains(label)) found.Add(label);
                        foreach (var p in list) p.Dispose();
                    }
                }
                catch { }
            }
        }
        catch { }
        return found;
    }

    [DllImport("user32.dll", CharSet = CharSet.Auto)]
    private static extern bool EnumDisplayDevices(string? lpDevice, uint iDevNum, ref DISPLAY_DEVICE lpDisplayDevice, uint dwFlags);

    [DllImport("user32.dll", CharSet = CharSet.Auto)]
    private static extern bool EnumDisplaySettings(string lpszDeviceName, int iModeNum, ref DEVMODE lpDevMode);

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Auto)]
    private struct DISPLAY_DEVICE
    {
        public int cb;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string DeviceName;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceString;
        public int StateFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceID;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceKey;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Auto)]
    private struct DEVMODE
    {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmDeviceName;
        public ushort dmSpecVersion;
        public ushort dmDriverVersion;
        public ushort dmSize;
        public ushort dmDriverExtra;
        public uint dmFields;
        public int dmPositionX;
        public int dmPositionY;
        public uint dmDisplayOrientation;
        public uint dmDisplayFixedOutput;
        public short dmColor;
        public short dmDuplex;
        public short dmYResolution;
        public short dmTTOption;
        public short dmCollate;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmFormName;
        public ushort dmLogPixels;
        public int dmBitsPerPel;
        public int dmPelsWidth;
        public int dmPelsHeight;
        public int dmDisplayFlags;
        public int dmDisplayFrequency;
    }
}
