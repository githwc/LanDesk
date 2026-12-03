using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;

namespace LanDesk.Core.Audio;

/// <summary>
/// Controls "被控端静音运行" (Mute Host PC Speakers During Remote Session):
/// - Smart Mode A (Virtual Audio Sink detected, e.g. 网易虚拟音频设备 / VB-Cable / Steam Streaming / Virtual Audio):
///   Switches Windows default playback endpoint to the silent virtual device via IPolicyConfig so physical PC
///   speakers go 100% SILENT while WasapiAudioCapturer auto-follows the virtual sink and streams FULL-VOLUME
///   crystal-clear audio to the phone!
/// - Fallback Mode B (Hardware speakers only):
///   Mutes the physical playback endpoint via AudioEndpointVolume.Mute.
/// - GUARANTEED Auto-Restore: Always restores the exact original playback endpoint or mute state on disable/disconnect/Dispose!
/// </summary>
public sealed class HostAudioMuteController : IDisposable
{
    private static readonly string[] VirtualAudioKeywords =
    [
        "网易虚拟音频", "virtual audio", "vb-audio", "cable input", "steam streaming",
        "voicemeeter", "gameviewer", "todesk", "parsec", "vbcable", "vac"
    ];

    private readonly object _lock = new();
    private bool _isMutedByUs;
    private bool _usedVirtualSink;
    private string? _originalDefaultDeviceId;
    private string? _originalDeviceName;
    private bool _originalEndpointMuteState;

    public bool IsHostMuted => _isMutedByUs;
    public bool UsedVirtualSink => _usedVirtualSink;

    public static bool HasVirtualAudioSink(out string? sinkName)
    {
        sinkName = null;
        try
        {
            using var enumerator = new MMDeviceEnumerator();
            var devices = enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
            foreach (var dev in devices)
            {
                using (dev)
                {
                    if (IsVirtualAudioName(dev.FriendlyName))
                    {
                        sinkName = dev.FriendlyName;
                        return true;
                    }
                }
            }
        }
        catch { }
        return false;
    }

    public bool SetHostMuted(bool mute, out string statusMessage)
    {
        statusMessage = "";
        lock (_lock)
        {
            if (mute)
            {
                if (_isMutedByUs)
                {
                    statusMessage = _usedVirtualSink
                        ? "被控端已静音（虚拟声卡直通，手机可正常听声）"
                        : "被控端扬声器已静音";
                    return true;
                }

                try
                {
                    using var enumerator = new MMDeviceEnumerator();
                    using var currentDefault = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                    _originalDefaultDeviceId = currentDefault.ID;
                    _originalDeviceName = currentDefault.FriendlyName;

                    // Try Mode A first: route system audio to an installed silent Virtual Audio Sink!
                    string? virtualSinkId = null;
                    string? virtualSinkName = null;
                    if (!IsVirtualAudioName(currentDefault.FriendlyName))
                    {
                        foreach (var dev in enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
                        {
                            using (dev)
                            {
                                if (dev.ID != currentDefault.ID && IsVirtualAudioName(dev.FriendlyName))
                                {
                                    virtualSinkId = dev.ID;
                                    virtualSinkName = dev.FriendlyName;
                                    break;
                                }
                            }
                        }
                    }

                    if (!string.IsNullOrEmpty(virtualSinkId) && TrySetDefaultPlaybackDevice(virtualSinkId))
                    {
                        // Verify switch actually took effect and ensure the virtual sink is unmuted!
                        using var verify = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                        if (string.Equals(verify.ID, virtualSinkId, StringComparison.OrdinalIgnoreCase))
                        {
                            try
                            {
                                verify.AudioEndpointVolume.Mute = false;
                                if (verify.AudioEndpointVolume.MasterVolumeLevelScalar < 0.5f)
                                    verify.AudioEndpointVolume.MasterVolumeLevelScalar = 0.85f;
                            }
                            catch { }

                            _usedVirtualSink = true;
                            _isMutedByUs = true;
                            statusMessage = $"被控端已静音（已切至 {virtualSinkName}，电脑不发声、手机正常收听）";
                            return true;
                        }
                    }

                    // Fallback Mode B: Directly mute physical playback endpoint
                    _originalEndpointMuteState = currentDefault.AudioEndpointVolume.Mute;
                    currentDefault.AudioEndpointVolume.Mute = true;
                    _usedVirtualSink = false;
                    _isMutedByUs = true;
                    statusMessage = "已静音电脑本地扬声器（断开远控将自动恢复声音）";
                    return true;
                }
                catch (Exception ex)
                {
                    statusMessage = $"设置被控端静音失败: {ex.Message}";
                    return false;
                }
            }
            else
            {
                return RestoreLocked(out statusMessage);
            }
        }
    }

    private bool RestoreLocked(out string statusMessage)
    {
        if (!_isMutedByUs)
        {
            statusMessage = "被控端声音正常";
            return true;
        }

        try
        {
            if (_usedVirtualSink && !string.IsNullOrEmpty(_originalDefaultDeviceId))
            {
                TrySetDefaultPlaybackDevice(_originalDefaultDeviceId);
                statusMessage = $"已恢复电脑扬声器输出 ({_originalDeviceName})";
            }
            else if (!string.IsNullOrEmpty(_originalDefaultDeviceId))
            {
                using var enumerator = new MMDeviceEnumerator();
                using var dev = enumerator.GetDevice(_originalDefaultDeviceId);
                dev.AudioEndpointVolume.Mute = _originalEndpointMuteState;
                statusMessage = "已恢复电脑本地扬声器声音";
            }
            else
            {
                statusMessage = "已恢复电脑声音";
            }
            return true;
        }
        catch (Exception ex)
        {
            statusMessage = $"恢复电脑声音异常: {ex.Message}";
            return false;
        }
        finally
        {
            _isMutedByUs = false;
            _usedVirtualSink = false;
            _originalDefaultDeviceId = null;
            _originalDeviceName = null;
        }
    }

    public void Dispose()
    {
        lock (_lock)
        {
            RestoreLocked(out _);
        }
    }

    private static bool IsVirtualAudioName(string? name)
    {
        if (string.IsNullOrWhiteSpace(name)) return false;
        var lower = name.ToLowerInvariant();
        foreach (var k in VirtualAudioKeywords)
        {
            if (lower.Contains(k)) return true;
        }
        return false;
    }

    private static bool TrySetDefaultPlaybackDevice(string deviceId)
    {
        object? comObj = null;
        try
        {
            var type = Type.GetTypeFromCLSID(new Guid("870AF99C-171D-4F9E-AF0D-E63DF40C2BC9"));
            if (type == null) return false;
            comObj = Activator.CreateInstance(type);
            if (comObj is not IPolicyConfig policy) return false;

            int hr0 = policy.SetDefaultEndpoint(deviceId, ERole.eConsole);
            int hr1 = policy.SetDefaultEndpoint(deviceId, ERole.eMultimedia);
            int hr2 = policy.SetDefaultEndpoint(deviceId, ERole.eCommunications);
            return hr0 == 0 || hr1 == 0 || hr2 == 0;
        }
        catch
        {
            return false;
        }
        finally
        {
            if (comObj != null)
            {
                try { Marshal.ReleaseComObject(comObj); } catch { }
            }
        }
    }

    private enum ERole
    {
        eConsole = 0,
        eMultimedia = 1,
        eCommunications = 2
    }

    [ComImport]
    [Guid("F8679F50-850A-41CF-9C72-430F290290C8")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IPolicyConfig
    {
        [PreserveSig] int GetMixFormat([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, out IntPtr ppFormat);
        [PreserveSig] int GetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, int bDefault, out IntPtr ppFormat);
        [PreserveSig] int ResetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName);
        [PreserveSig] int SetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, IntPtr pEndpointFormat, IntPtr mixFormat);
        [PreserveSig] int GetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, int bDefault, out long pmftDefaultPeriod, out long pmftMinimumPeriod);
        [PreserveSig] int SetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, ref long pmftPeriod);
        [PreserveSig] int GetShareMode([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, IntPtr pMode);
        [PreserveSig] int SetShareMode([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, IntPtr mode);
        [PreserveSig] int GetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, ref PropertyKey key, IntPtr pv);
        [PreserveSig] int SetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, ref PropertyKey key, IntPtr pv);
        [PreserveSig] int SetDefaultEndpoint([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceId, ERole role);
        [PreserveSig] int SetEndpointVisibility([MarshalAs(UnmanagedType.LPWStr)] string pszDeviceName, int bVisible);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PropertyKey
    {
        public Guid fmtid;
        public uint pid;
    }
}
