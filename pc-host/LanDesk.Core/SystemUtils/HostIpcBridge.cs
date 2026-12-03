using System.IO;
using System.IO.Pipes;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;
using System.Text.Json;
using LanDesk.Core.Protocol;

namespace LanDesk.Core.SystemUtils;

public sealed class HostStatusSnapshot
{
    public bool AgentRunning { get; set; }
    public bool IsSystemService { get; set; }
    public bool IsElevated { get; set; }
    public bool CloudOnline { get; set; }
    public string CloudStatusText { get; set; } = "已就绪";
    public bool HasActiveClient { get; set; }
    public string ClientName { get; set; } = "";
    public string Endpoint { get; set; } = "";
    public string CodecName { get; set; } = "GPU 硬件待机";
    public string CaptureBackend { get; set; } = "DXGI 零拷贝";
    public int Width { get; set; }
    public int Height { get; set; }
    public double Fps { get; set; }
    public double Mbps { get; set; }
    public bool AudioEnabled { get; set; }
    public bool PrivacyScreenActive { get; set; }
    public bool HostAudioMuted { get; set; }
    public bool DisplayModeMatched { get; set; }
    public string GpuName { get; set; } = "";
    public int MaxRefreshHz { get; set; } = 60;
    public bool HasVirtualGamepad { get; set; }
    public bool HasVirtualDisplay { get; set; }
    public List<string> RecentLogs { get; set; } = new();
}

public sealed class IpcCommandRequest
{
    public string Action { get; set; } = "status"; // "status" | "disconnect" | "reload_settings" | "refresh_online" | "select_display" | "stop_agent"
    public int IntArg { get; set; }
}

/// <summary>
/// Lightweight Named Pipe IPC bridge between the background LocalSystem service agent (--agent)
/// and the interactive WPF desktop GUI so opening/closing the window NEVER interrupts streaming!
/// </summary>
public sealed class HostIpcServer : IDisposable
{
    public const string PipeName = "LanDeskHost_Ipc_v1";

    private readonly Func<IpcCommandRequest, HostStatusSnapshot> _handler;
    private readonly string _pipeName;
    private CancellationTokenSource? _cts;
    private Task? _loopTask;

    public HostIpcServer(Func<IpcCommandRequest, HostStatusSnapshot> handler, string pipeName = PipeName)
    {
        _handler = handler;
        _pipeName = pipeName;
    }

    public void Start()
    {
        _cts = new CancellationTokenSource();
        _loopTask = Task.Run(() => ListenLoopAsync(_cts.Token));
    }

    private async Task ListenLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            NamedPipeServerStream? pipe = null;
            try
            {
                var ps = new PipeSecurity();
                ps.AddAccessRule(new PipeAccessRule(
                    new SecurityIdentifier(WellKnownSidType.AuthenticatedUserSid, null),
                    PipeAccessRights.ReadWrite,
                    AccessControlType.Allow));
                ps.AddAccessRule(new PipeAccessRule(
                    new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null),
                    PipeAccessRights.FullControl,
                    AccessControlType.Allow));

                pipe = NamedPipeServerStreamAcl.Create(
                    _pipeName,
                    PipeDirection.InOut,
                    NamedPipeServerStream.MaxAllowedServerInstances,
                    PipeTransmissionMode.Byte,
                    PipeOptions.Asynchronous,
                    4096,
                    16384,
                    ps);

                await pipe.WaitForConnectionAsync(ct).ConfigureAwait(false);
                using var reader = new StreamReader(pipe, Encoding.UTF8, leaveOpen: true);
                using var writer = new StreamWriter(pipe, Encoding.UTF8, leaveOpen: true) { AutoFlush = true };

                string? line = await reader.ReadLineAsync(ct).ConfigureAwait(false);
                var req = string.IsNullOrWhiteSpace(line)
                    ? new IpcCommandRequest()
                    : (JsonSerializer.Deserialize<IpcCommandRequest>(line, PacketCodec.JsonOptions) ?? new IpcCommandRequest());

                var snap = _handler(req);
                string resp = JsonSerializer.Serialize(snap, PacketCodec.JsonOptions);
                await writer.WriteLineAsync(resp).ConfigureAwait(false);
            }
            catch (OperationCanceledException) { break; }
            catch
            {
                try { await Task.Delay(120, ct).ConfigureAwait(false); } catch { break; }
            }
            finally
            {
                try { pipe?.Dispose(); } catch { }
            }
        }
    }

    public void Dispose()
    {
        try { _cts?.Cancel(); } catch { }
        try { _loopTask?.Wait(500); } catch { }
        _cts?.Dispose();
    }
}

public static class HostIpcClient
{
    public static HostStatusSnapshot? SendCommand(string action, int intArg = 0, int timeoutMs = 450, string pipeName = HostIpcServer.PipeName)
    {
        try
        {
            using var pipe = new NamedPipeClientStream(".", pipeName, PipeDirection.InOut);
            pipe.Connect(timeoutMs);
            using var writer = new StreamWriter(pipe, Encoding.UTF8, leaveOpen: true) { AutoFlush = true };
            using var reader = new StreamReader(pipe, Encoding.UTF8, leaveOpen: true);
            string req = JsonSerializer.Serialize(new IpcCommandRequest { Action = action, IntArg = intArg }, PacketCodec.JsonOptions);
            writer.WriteLine(req);
            string? resp = reader.ReadLine();
            if (string.IsNullOrWhiteSpace(resp)) return null;
            return JsonSerializer.Deserialize<HostStatusSnapshot>(resp, PacketCodec.JsonOptions);
        }
        catch
        {
            return null;
        }
    }
}
