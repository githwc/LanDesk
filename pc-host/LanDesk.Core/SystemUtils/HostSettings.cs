using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Text;
using System.Text.Json;
using LanDesk.Core.Protocol;
using Microsoft.Win32;

namespace LanDesk.Core.SystemUtils;

public sealed class HostSettings
{
    public const int CurrentConfigVersion = 2;

    public int ConfigVersion { get; set; } = 0;
    public string DeviceId { get; set; } = string.Empty;
    public string Pin { get; set; } = string.Empty;
    public bool RequirePin { get; set; } = false;
    public bool AutoStartInitialized { get; set; } = false;
    public int TcpPort { get; set; } = ProtocolConstants.DefaultTcpPort;
    public int DiscoveryPort { get; set; } = ProtocolConstants.DefaultDiscoveryPort;
    public bool EnableAudio { get; set; } = true;
    public bool PreferHardwareOrH264 { get; set; } = true;
    public int DefaultMaxWidth { get; set; } = 1920;
    public int DefaultFps { get; set; } = 60;
    public int DefaultBitrateKbps { get; set; } = 20000;
    public bool MinimizeToTrayOnClose { get; set; } = true;
    public bool PreventSleep { get; set; } = true;
    public bool AllowClipboardSync { get; set; } = true;
    public bool AllowAssist { get; set; } = true;
    public bool AutoUnlockEnabled { get; set; } = false;
    public string AutoUnlockPasswordProtected { get; set; } = string.Empty;
    public string FileTransferDirectory { get; set; } = string.Empty;
    public RelayConfigDto Relay { get; set; } = new();

    [System.Text.Json.Serialization.JsonIgnore]
    public bool HasAutoUnlockPassword => !string.IsNullOrWhiteSpace(AutoUnlockPasswordProtected);

    public void SetAutoUnlockPassword(string? plainPassword)
    {
        if (string.IsNullOrEmpty(plainPassword))
        {
            AutoUnlockPasswordProtected = string.Empty;
            return;
        }
        AutoUnlockPasswordProtected = DpapiProtectMachine(plainPassword);
    }

    public string? GetAutoUnlockPassword()
    {
        if (string.IsNullOrWhiteSpace(AutoUnlockPasswordProtected)) return null;
        return DpapiUnprotectMachine(AutoUnlockPasswordProtected);
    }

    private static readonly byte[] AutoUnlockEntropy = Encoding.UTF8.GetBytes("LanDesk-AutoUnlock-v6-DPAPI");

    public static string DpapiProtectMachine(string plainText)
    {
        byte[] plainBytes = Encoding.UTF8.GetBytes(plainText);
        if (TryCryptProtect(plainBytes, AutoUnlockEntropy, out var cipher) && cipher != null)
            return "dpapi:" + Convert.ToBase64String(cipher);
        return string.Empty;
    }

    public static string? DpapiUnprotectMachine(string stored)
    {
        if (string.IsNullOrWhiteSpace(stored)) return null;
        string b64 = stored.StartsWith("dpapi:", StringComparison.Ordinal) ? stored.Substring(6) : stored;
        try
        {
            byte[] cipher = Convert.FromBase64String(b64);
            if (TryCryptUnprotect(cipher, AutoUnlockEntropy, out var plain) && plain != null)
                return Encoding.UTF8.GetString(plain);
        }
        catch { }
        return null;
    }

    [System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential)]
    private struct DATA_BLOB
    {
        public int cbData;
        public IntPtr pbData;
    }

    private const int CRYPTPROTECT_UI_FORBIDDEN = 0x1;
    private const int CRYPTPROTECT_LOCAL_MACHINE = 0x4;

    [System.Runtime.InteropServices.DllImport("crypt32.dll", SetLastError = true, CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private static extern bool CryptProtectData(
        ref DATA_BLOB pDataIn,
        string? szDataDescr,
        ref DATA_BLOB pOptionalEntropy,
        IntPtr pvReserved,
        IntPtr pPromptStruct,
        int dwFlags,
        out DATA_BLOB pDataOut);

    [System.Runtime.InteropServices.DllImport("crypt32.dll", SetLastError = true, CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private static extern bool CryptUnprotectData(
        ref DATA_BLOB pDataIn,
        IntPtr ppszDataDescr,
        ref DATA_BLOB pOptionalEntropy,
        IntPtr pvReserved,
        IntPtr pPromptStruct,
        int dwFlags,
        out DATA_BLOB pDataOut);

    [System.Runtime.InteropServices.DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr LocalFree(IntPtr hMem);

    private static bool TryCryptProtect(byte[] plain, byte[] entropy, out byte[]? cipher)
    {
        cipher = null;
        var inBlob = default(DATA_BLOB);
        var entBlob = default(DATA_BLOB);
        var outBlob = default(DATA_BLOB);
        try
        {
            inBlob.cbData = plain.Length;
            inBlob.pbData = System.Runtime.InteropServices.Marshal.AllocHGlobal(plain.Length);
            System.Runtime.InteropServices.Marshal.Copy(plain, 0, inBlob.pbData, plain.Length);

            entBlob.cbData = entropy.Length;
            entBlob.pbData = System.Runtime.InteropServices.Marshal.AllocHGlobal(entropy.Length);
            System.Runtime.InteropServices.Marshal.Copy(entropy, 0, entBlob.pbData, entropy.Length);

            if (!CryptProtectData(ref inBlob, "LanDeskAutoUnlock", ref entBlob, IntPtr.Zero, IntPtr.Zero,
                    CRYPTPROTECT_LOCAL_MACHINE | CRYPTPROTECT_UI_FORBIDDEN, out outBlob))
                return false;

            cipher = new byte[outBlob.cbData];
            System.Runtime.InteropServices.Marshal.Copy(outBlob.pbData, cipher, 0, outBlob.cbData);
            return true;
        }
        catch { return false; }
        finally
        {
            if (inBlob.pbData != IntPtr.Zero) System.Runtime.InteropServices.Marshal.FreeHGlobal(inBlob.pbData);
            if (entBlob.pbData != IntPtr.Zero) System.Runtime.InteropServices.Marshal.FreeHGlobal(entBlob.pbData);
            if (outBlob.pbData != IntPtr.Zero) LocalFree(outBlob.pbData);
        }
    }

    private static bool TryCryptUnprotect(byte[] cipher, byte[] entropy, out byte[]? plain)
    {
        plain = null;
        var inBlob = default(DATA_BLOB);
        var entBlob = default(DATA_BLOB);
        var outBlob = default(DATA_BLOB);
        try
        {
            inBlob.cbData = cipher.Length;
            inBlob.pbData = System.Runtime.InteropServices.Marshal.AllocHGlobal(cipher.Length);
            System.Runtime.InteropServices.Marshal.Copy(cipher, 0, inBlob.pbData, cipher.Length);

            entBlob.cbData = entropy.Length;
            entBlob.pbData = System.Runtime.InteropServices.Marshal.AllocHGlobal(entropy.Length);
            System.Runtime.InteropServices.Marshal.Copy(entropy, 0, entBlob.pbData, entropy.Length);

            if (!CryptUnprotectData(ref inBlob, IntPtr.Zero, ref entBlob, IntPtr.Zero, IntPtr.Zero,
                    CRYPTPROTECT_UI_FORBIDDEN, out outBlob))
                return false;

            plain = new byte[outBlob.cbData];
            System.Runtime.InteropServices.Marshal.Copy(outBlob.pbData, plain, 0, outBlob.cbData);
            return true;
        }
        catch { return false; }
        finally
        {
            if (inBlob.pbData != IntPtr.Zero) System.Runtime.InteropServices.Marshal.FreeHGlobal(inBlob.pbData);
            if (entBlob.pbData != IntPtr.Zero) System.Runtime.InteropServices.Marshal.FreeHGlobal(entBlob.pbData);
            if (outBlob.pbData != IntPtr.Zero) LocalFree(outBlob.pbData);
        }
    }

    // Short-lived Temporary Assistance code (in-memory, expires automatically after 5 minutes)
    [System.Text.Json.Serialization.JsonIgnore]
    public string AssistCode { get; private set; } = GeneratePin();
    [System.Text.Json.Serialization.JsonIgnore]
    public DateTime AssistCodeExpiresUtc { get; private set; } = DateTime.UtcNow.AddMinutes(5);

    public string RefreshAssistCode(int validMinutes = 5)
    {
        AssistCode = GeneratePin();
        AssistCodeExpiresUtc = DateTime.UtcNow.AddMinutes(validMinutes);
        return AssistCode;
    }

    public bool ValidateAssistCode(string? code)
    {
        if (string.IsNullOrWhiteSpace(code)) return false;
        if (DateTime.UtcNow > AssistCodeExpiresUtc) return false;
        return string.Equals(code.Trim(), AssistCode.Trim(), StringComparison.Ordinal);
    }

    private static string SharedProgramDataPath =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "LanDesk", "host-settings.json");

    private static string UserAppDataPath
    {
        get
        {
            string? prof = DesktopSwitchHelper.GetActiveUserProfileDirectory();
            if (!string.IsNullOrWhiteSpace(prof))
                return Path.Combine(prof, "AppData", "Roaming", "LanDesk", "host-settings.json");
            return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "LanDesk", "host-settings.json");
        }
    }

    public static string SettingsPath
    {
        get
        {
            // Shared C:\ProgramData\LanDesk lets both LocalSystem Service (--agent) and Desktop UI share identical settings!
            try
            {
                string dir = Path.GetDirectoryName(SharedProgramDataPath)!;
                Directory.CreateDirectory(dir);
                return SharedProgramDataPath;
            }
            catch
            {
                return UserAppDataPath;
            }
        }
    }

    public bool ApplyBuiltInDefaultsAndMigrate()
    {
        bool changed = false;
        if (string.IsNullOrWhiteSpace(DeviceId)) { DeviceId = GenerateDeviceId(); changed = true; }
        if (string.IsNullOrWhiteSpace(Pin)) { Pin = GeneratePin(); changed = true; }

        if (Relay == null)
        {
            Relay = new RelayConfigDto();
            changed = true;
        }

        // One-time seamless migration to zero-config LAN-first mode (WAN relay server stays blank until user configures)
        if (ConfigVersion < CurrentConfigVersion)
        {
            RequirePin = false;
            if (DefaultFps < 60) DefaultFps = 60;
            if (DefaultBitrateKbps < 20000) DefaultBitrateKbps = 20000;
            if (string.IsNullOrWhiteSpace(Relay.ServerHost) || Relay.ServerPort == 21120)
            {
                Relay.ServerHost = ProtocolConstants.BuiltInRelayHost;
                Relay.ServerPort = ProtocolConstants.BuiltInRelayPort;
            }
            if (string.IsNullOrWhiteSpace(Relay.SecretKey))
            {
                Relay.SecretKey = ProtocolConstants.BuiltInRelayToken;
            }
            bool hasRelayCreds = !string.IsNullOrWhiteSpace(Relay.ServerHost) && !string.IsNullOrWhiteSpace(Relay.SecretKey);
            Relay.Enabled = hasRelayCreds;
            Relay.AllowRelayData = hasRelayCreds;
            ConfigVersion = CurrentConfigVersion;
            changed = true;
        }

        if (Relay.ServerPort <= 0 || Relay.ServerPort == 21120)
        {
            Relay.ServerPort = ProtocolConstants.BuiltInRelayPort;
            changed = true;
        }
        if (string.IsNullOrWhiteSpace(Relay.ServerHost) || string.IsNullOrWhiteSpace(Relay.SecretKey))
        {
            if (Relay.Enabled) { Relay.Enabled = false; changed = true; }
        }

        return changed;
    }

    public static HostSettings LoadOrCreate()
    {
        // Seamless one-time migration from per-user %APPDATA% into shared C:\ProgramData\LanDesk
        try
        {
            string primary = SettingsPath;
            string legacy = UserAppDataPath;
            if (!File.Exists(primary) && File.Exists(legacy) && !string.Equals(primary, legacy, StringComparison.OrdinalIgnoreCase))
            {
                Directory.CreateDirectory(Path.GetDirectoryName(primary)!);
                File.Copy(legacy, primary, overwrite: false);
            }
        }
        catch { }

        try
        {
            string path = File.Exists(SettingsPath) ? SettingsPath : UserAppDataPath;
            if (File.Exists(path))
            {
                var json = File.ReadAllText(path, Encoding.UTF8);
                var loaded = JsonSerializer.Deserialize<HostSettings>(json, PacketCodec.JsonOptions);
                if (loaded != null)
                {
                    if (loaded.ApplyBuiltInDefaultsAndMigrate()) loaded.Save();
                    return loaded;
                }
            }
        }
        catch { }

        var created = new HostSettings
        {
            ConfigVersion = CurrentConfigVersion,
            DeviceId = GenerateDeviceId(),
            Pin = GeneratePin(),
            RequirePin = false,
            DefaultFps = 60,
            DefaultBitrateKbps = 20000,
            PreventSleep = true,
            AllowClipboardSync = true,
            AllowAssist = true,
            Relay = new RelayConfigDto()
        };
        created.Save();
        return created;
    }

    public void Save()
    {
        var json = JsonSerializer.Serialize(this, new JsonSerializerOptions(PacketCodec.JsonOptions) { WriteIndented = true });
        try
        {
            var dir = Path.GetDirectoryName(SharedProgramDataPath)!;
            Directory.CreateDirectory(dir);
            File.WriteAllText(SharedProgramDataPath, json, Encoding.UTF8);
            try
            {
                // Ensure both LocalSystem service and standard desktop user can read/update shared config
                var di = new DirectoryInfo(dir);
                var acl = di.GetAccessControl();
                acl.AddAccessRule(new System.Security.AccessControl.FileSystemAccessRule(
                    new SecurityIdentifier(WellKnownSidType.AuthenticatedUserSid, null),
                    System.Security.AccessControl.FileSystemRights.Modify,
                    System.Security.AccessControl.InheritanceFlags.ContainerInherit | System.Security.AccessControl.InheritanceFlags.ObjectInherit,
                    System.Security.AccessControl.PropagationFlags.None,
                    System.Security.AccessControl.AccessControlType.Allow));
                di.SetAccessControl(acl);
            }
            catch { }
        }
        catch
        {
            try
            {
                var dir = Path.GetDirectoryName(UserAppDataPath)!;
                Directory.CreateDirectory(dir);
                File.WriteAllText(UserAppDataPath, json, Encoding.UTF8);
            }
            catch { }
        }
    }

    public static string GenerateDeviceId()
    {
        int a = RandomNumberGenerator.GetInt32(100, 999);
        int b = RandomNumberGenerator.GetInt32(100, 999);
        int c = RandomNumberGenerator.GetInt32(100, 999);
        return $"{a}-{b}-{c}";
    }

    public static string GeneratePin()
    {
        return RandomNumberGenerator.GetInt32(100000, 999999).ToString();
    }

    public static string ComputePinProof(string nonce, string pin)
    {
        var raw = Encoding.UTF8.GetBytes($"{nonce}:{pin}");
        var hash = SHA256.HashData(raw);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }
}

public sealed record LanInterfaceInfo(
    string AdapterName,
    IPAddress IpAddress,
    IPAddress SubnetMask,
    IPAddress BroadcastAddress,
    bool IsVirtual,
    string MacAddress = "");

public static class NetworkHelper
{
    private static readonly string[] VirtualKeywords =
    [
        "virtual", "vmware", "virtualbox", "vbox", "hyper-v", "vethernet", "wsl",
        "docker", "loopback", "tap-", "tun", "tailscale", "zerotier", "clash",
        "meta", "wireguard", "hamachi", "radmin", "bluetooth", "npcap", "todesk"
    ];

    public static List<LanInterfaceInfo> GetActiveLanInterfaces()
    {
        var result = new List<LanInterfaceInfo>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Tunnel) continue;

                var desc = $"{ni.Name} {ni.Description}".ToLowerInvariant();
                bool isVirtual = VirtualKeywords.Any(k => desc.Contains(k)) || desc.Contains("wintun");

                var ipProps = ni.GetIPProperties();
                foreach (var ua in ipProps.UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    var ipBytes = ua.Address.GetAddressBytes();
                    if (ipBytes[0] == 127) continue;
                    if (ipBytes[0] == 169 && ipBytes[1] == 254) continue; // APIPA
                    bool entryVirtual = isVirtual || (ipBytes[0] == 198 && (ipBytes[1] == 18 || ipBytes[1] == 19)); // Proxy/TUN fake-ip range

                    var mask = ua.IPv4Mask ?? IPAddress.Parse("255.255.255.0");
                    var maskBytes = mask.GetAddressBytes();
                    var bcastBytes = new byte[4];
                    for (int i = 0; i < 4; i++)
                        bcastBytes[i] = (byte)(ipBytes[i] | ~maskBytes[i]);

                    string macFormatted = FormatMacAddress(ni.GetPhysicalAddress().GetAddressBytes());

                    result.Add(new LanInterfaceInfo(
                        ni.Name,
                        ua.Address,
                        mask,
                        new IPAddress(bcastBytes),
                        entryVirtual,
                        macFormatted));
                }
            }
        }
        catch { }

        // Physical LAN interfaces first (192.168.x.x / 10.x.x.x / 172.16-31.x.x)
        return result
            .OrderBy(x => x.IsVirtual ? 1 : 0)
            .ThenBy(x => IsPrivateLanIp(x.IpAddress) ? 0 : 1)
            .ToList();
    }

    public static string? GetPrimaryPhysicalMacAddress(IPAddress? preferredPeerIp = null)
    {
        var ifaces = GetActiveLanInterfaces().Where(i => !i.IsVirtual && !string.IsNullOrEmpty(i.MacAddress)).ToList();
        if (preferredPeerIp != null && preferredPeerIp.AddressFamily == AddressFamily.InterNetwork)
        {
            var same = ifaces.FirstOrDefault(i => IsSameSubnet(i.IpAddress, preferredPeerIp, i.SubnetMask));
            if (same != null) return same.MacAddress;
        }
        return ifaces.FirstOrDefault()?.MacAddress;
    }

    private static string FormatMacAddress(byte[] bytes)
    {
        if (bytes == null || bytes.Length != 6) return string.Empty;
        if (bytes.All(b => b == 0)) return string.Empty;
        return string.Join(":", bytes.Select(b => b.ToString("X2")));
    }

    public static List<string> GetOrderedLanIps(IPAddress? preferredPeerIp = null)
    {
        var ifaces = GetActiveLanInterfaces();
        if (preferredPeerIp != null && preferredPeerIp.AddressFamily == AddressFamily.InterNetwork)
        {
            ifaces = ifaces
                .OrderByDescending(i => IsSameSubnet(i.IpAddress, preferredPeerIp, i.SubnetMask))
                .ThenBy(i => i.IsVirtual ? 1 : 0)
                .ToList();
        }
        var ips = ifaces.Select(i => i.IpAddress.ToString()).Distinct().ToList();
        if (ips.Count == 0) ips.Add("127.0.0.1");
        return ips;
    }

    /// <summary>
    /// Returns all active global unicast public IPv6 addresses on physical NICs (2000::/3),
    /// excluding virtual/VPN/link-local/ULA/Teredo addresses, ordered with stable DHCP/EUI-64
    /// addresses first followed by temporary outbound addresses.
    /// </summary>
    public static List<string> GetGlobalIpv6Addresses()
    {
        var entries = new List<(string Addr, int Priority)>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Tunnel) continue;

                var desc = $"{ni.Name} {ni.Description}".ToLowerInvariant();
                if (VirtualKeywords.Any(k => desc.Contains(k)) || desc.Contains("wintun")) continue;

                var ipProps = ni.GetIPProperties();
                foreach (var ua in ipProps.UnicastAddresses)
                {
                    var addr = ua.Address;
                    if (addr.AddressFamily != AddressFamily.InterNetworkV6) continue;
                    if (addr.IsIPv6LinkLocal || addr.IsIPv6SiteLocal || addr.IsIPv6Multicast || addr.IsIPv6Teredo || addr.IsIPv4MappedToIPv6) continue;
                    if (IPAddress.IsLoopback(addr)) continue;

                    var bytes = addr.GetAddressBytes();
                    // Global Unicast IPv6 is 2000::/3 (first byte 0x20..0x3F). Exclude ULA fc00::/7 & fe80::/10.
                    if ((bytes[0] & 0xE0) != 0x20) continue;

                    // Strip scope id if any
                    string clean = new IPAddress(bytes).ToString();
                    // Prefer stable/DHCPv6 addresses first, then Random (temporary privacy)
                    int prio = ua.SuffixOrigin == SuffixOrigin.Random ? 2 : 1;
                    entries.Add((clean, prio));
                }
            }
        }
        catch { }

        return entries
            .OrderBy(e => e.Priority)
            .Select(e => e.Addr)
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    public static bool IsSameSubnet(IPAddress a, IPAddress b, IPAddress mask)
    {
        var ab = a.GetAddressBytes();
        var bb = b.GetAddressBytes();
        var mb = mask.GetAddressBytes();
        for (int i = 0; i < 4; i++)
        {
            if ((ab[i] & mb[i]) != (bb[i] & mb[i])) return false;
        }
        return true;
    }

    private static bool IsPrivateLanIp(IPAddress ip)
    {
        var b = ip.GetAddressBytes();
        return b[0] == 192 && b[1] == 168
            || b[0] == 10
            || (b[0] == 172 && b[1] >= 16 && b[1] <= 31);
    }
}

public static class FirewallHelper
{
    public static bool IsAdministrator()
    {
        try
        {
            using var id = WindowsIdentity.GetCurrent();
            return new WindowsPrincipal(id).IsInRole(WindowsBuiltInRole.Administrator);
        }
        catch { return false; }
    }

    public static bool AddFirewallRulesElevated(int tcpPort, int udpPort, string? exePath = null)
    {
        exePath ??= Environment.ProcessPath ?? string.Empty;
        var cmds = new StringBuilder();
        cmds.Append($"netsh advfirewall firewall delete rule name=\"LanDesk Remote TCP\" >nul 2>&1 & ");
        cmds.Append($"netsh advfirewall firewall delete rule name=\"LanDesk Remote UDP\" >nul 2>&1 & ");
        cmds.Append($"netsh advfirewall firewall add rule name=\"LanDesk Remote TCP\" dir=in action=allow protocol=TCP localport={tcpPort} profile=any enable=yes & ");
        cmds.Append($"netsh advfirewall firewall add rule name=\"LanDesk Remote UDP\" dir=in action=allow protocol=UDP localport={udpPort} profile=any enable=yes");
        if (!string.IsNullOrEmpty(exePath))
        {
            cmds.Append($" & netsh advfirewall firewall delete rule name=\"LanDesk Host App\" >nul 2>&1");
            cmds.Append($" & netsh advfirewall firewall add rule name=\"LanDesk Host App\" dir=in action=allow program=\"{exePath}\" profile=any enable=yes");
        }

        try
        {
            var psi = new ProcessStartInfo("cmd.exe", $"/c {cmds}")
            {
                UseShellExecute = true,
                Verb = "runas",
                WindowStyle = ProcessWindowStyle.Hidden
            };
            using var p = Process.Start(psi);
            p?.WaitForExit(15000);
            return p != null && p.ExitCode == 0;
        }
        catch
        {
            return false;
        }
    }

    public static bool RestartAsAdministrator(string arguments = "--wait-mutex")
    {
        var exe = Environment.ProcessPath;
        if (string.IsNullOrEmpty(exe)) return false;
        try
        {
            Process.Start(new ProcessStartInfo(exe, arguments)
            {
                UseShellExecute = true,
                Verb = "runas"
            });
            return true;
        }
        catch { return false; }
    }
}

public static class StartupHelper
{
    private const string RunKey = @"SOFTWARE\Microsoft\Windows\CurrentVersion\Run";
    private const string AppName = "LanDeskHost";

    public static bool IsAutoStartEnabled()
    {
        if (WindowsServiceHost.IsServiceInstalled()) return true;
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKey, false);
            return !string.IsNullOrEmpty(key?.GetValue(AppName) as string);
        }
        catch { return false; }
    }

    public static void SetAutoStart(bool enabled)
    {
        try
        {
            if (enabled)
            {
                // Prefer installing the LocalSystem Windows Service when elevated -> works BEFORE Lock Screen login!
                if (FirewallHelper.IsAdministrator() && WindowsServiceHost.InstallAndStartService())
                {
                    // Remove legacy HKCU\Run entry to avoid launching duplicate tray process
                    try
                    {
                        using var rk = Registry.CurrentUser.OpenSubKey(RunKey, true);
                        rk?.DeleteValue(AppName, false);
                    }
                    catch { }
                    return;
                }

                using var key = Registry.CurrentUser.OpenSubKey(RunKey, true);
                var exe = Environment.ProcessPath;
                if (key != null && !string.IsNullOrEmpty(exe))
                    key.SetValue(AppName, $"\"{exe}\" --minimized");
            }
            else
            {
                if (FirewallHelper.IsAdministrator() && WindowsServiceHost.IsServiceInstalled())
                {
                    WindowsServiceHost.StopAndRemoveService();
                }
                using var key = Registry.CurrentUser.OpenSubKey(RunKey, true);
                key?.DeleteValue(AppName, false);
            }
        }
        catch { }
    }
}
