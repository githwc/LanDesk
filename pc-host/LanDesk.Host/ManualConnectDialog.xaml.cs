using System.Net;
using System.Text.RegularExpressions;
using System.Windows;
using System.Windows.Input;
using LanDesk.Core.Client;
using LanDesk.Core.Protocol;

namespace LanDesk.Host;

public partial class ManualConnectDialog : Window
{
    public RemotePeerInfo? ResolvedPeer { get; private set; }
    public string? EnteredPin { get; private set; }
    public bool ForceRelayOnly { get; private set; }

    public ManualConnectDialog()
    {
        InitializeComponent();
        Loaded += (_, _) => TxtTarget.Focus();
    }

    private void Input_KeyDown(object sender, System.Windows.Input.KeyEventArgs e)
    {
        if (e.Key == Key.Enter) TryConfirm();
        else if (e.Key == Key.Escape) Close();
    }

    private void BtnCancel_Click(object sender, RoutedEventArgs e)
    {
        DialogResult = false;
        Close();
    }

    private void BtnConnect_Click(object sender, RoutedEventArgs e) => TryConfirm();

    private void TryConfirm()
    {
        string raw = TxtTarget.Text.Trim();
        if (string.IsNullOrWhiteSpace(raw))
        {
            System.Windows.MessageBox.Show(this, "请输入目标电脑的局域网 IP 地址或 9 位设备识别码。", "提示", MessageBoxButton.OK, MessageBoxImage.Information);
            TxtTarget.Focus();
            return;
        }

        var peer = new RemotePeerInfo
        {
            HostName = raw,
            Port = ProtocolConstants.DefaultTcpPort,
            LastSeenTickMs = Environment.TickCount64
        };

        // Check if input is a 9-digit Device ID like "842-915-307" or "824170992"
        string digitsOnly = Regex.Replace(raw, @"[\s\-]", "");
        if (digitsOnly.Length == 9 && digitsOnly.All(char.IsDigit))
        {
            string formatted = $"{digitsOnly[..3]}-{digitsOnly.Substring(3, 3)}-{digitsOnly[6..]}";
            peer.DeviceId = formatted;
            peer.HostName = $"电脑 {formatted}";
            peer.IsCloudOnline = true;
            peer.P2pCapable = true;
        }
        else if (raw.StartsWith('[') || raw.Count(c => c == ':') >= 2)
        {
            // IPv6 literal with or without port
            string ep = raw.StartsWith('[') && raw.Contains("]:")
                ? raw
                : (raw.StartsWith('[') ? $"{raw}:{ProtocolConstants.DefaultTcpPort}" : $"[{raw}]:{ProtocolConstants.DefaultTcpPort}");
            peer.Ipv6Endpoints.Add(ep);
            peer.HostName = ep;
        }
        else
        {
            // IPv4 / Hostname with optional :port
            int colon = raw.LastIndexOf(':');
            if (colon > 0 && int.TryParse(raw[(colon + 1)..], out int customPort) && customPort > 0 && customPort <= 65535)
            {
                peer.Port = customPort;
                peer.LanEndpoints.Add(raw);
                peer.HostName = raw[..colon];
            }
            else if (IPAddress.TryParse(raw, out _))
            {
                peer.LanEndpoints.Add($"{raw}:{ProtocolConstants.DefaultTcpPort}");
                peer.HostName = raw;
            }
            else
            {
                // Treat arbitrary non-IP string as hostname or custom DeviceId
                peer.DeviceId = raw;
                peer.LanEndpoints.Add($"{raw}:{ProtocolConstants.DefaultTcpPort}");
                peer.HostName = raw;
            }
            peer.IsLanVisible = true;
        }

        ResolvedPeer = peer;
        EnteredPin = string.IsNullOrWhiteSpace(PwdPin.Password) ? null : PwdPin.Password.Trim();
        ForceRelayOnly = ChkForceRelay.IsChecked == true;
        DialogResult = true;
        Close();
    }
}
