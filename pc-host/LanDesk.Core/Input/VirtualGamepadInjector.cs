using System.Buffers.Binary;
using Nefarius.ViGEm.Client;
using Nefarius.ViGEm.Client.Targets;
using Nefarius.ViGEm.Client.Targets.Xbox360;

namespace LanDesk.Core.Input;

/// <summary>
/// Injects physical/virtual mobile gamepad state directly into Windows as a REAL Xbox 360 Controller
/// via Nefarius ViGEmBus (XInput). Automatically falls back to WASD + Relative Mouse Look if ViGEmBus
/// is not installed on the target PC.
/// </summary>
public sealed class VirtualGamepadInjector : IDisposable
{
    private readonly Win32InputInjector _fallbackInput;
    private readonly Action<string> _log;
    private readonly object _sync = new();

    private ViGEmClient? _client;
    private IXbox360Controller? _xbox;
    private bool _initAttempted;
    private bool _usingViGEm;

    // Fallback keyboard state for PCs without ViGEmBus
    private bool _fbW, _fbA, _fbS, _fbD, _fbSpace, _fbLClick, _fbRClick;

    public bool IsVirtualControllerConnected => _usingViGEm && _xbox != null;

    public VirtualGamepadInjector(Win32InputInjector fallbackInput, Action<string> log)
    {
        _fallbackInput = fallbackInput;
        _log = log;
    }

    public static bool IsViGEmBusAvailable()
    {
        try
        {
            using var client = new ViGEmClient();
            return true;
        }
        catch
        {
            return false;
        }
    }

    /// <summary>
    /// Handles 16-byte big-endian INPUT_GAMEPAD payload:
    /// [uint16 buttonsMask][uint8 l2][uint8 r2][int16 lx][int16 ly][int16 rx][int16 ry][uint8 flags][uint8 reserved]
    /// </summary>
    public void HandleGamepadPacket(ReadOnlySpan<byte> payload)
    {
        if (payload.Length < 14) return;

        ushort buttons = BinaryPrimitives.ReadUInt16BigEndian(payload.Slice(0, 2));
        byte l2 = payload[2];
        byte r2 = payload[3];
        short lx = BinaryPrimitives.ReadInt16BigEndian(payload.Slice(4, 2));
        short ly = BinaryPrimitives.ReadInt16BigEndian(payload.Slice(6, 2));
        short rx = BinaryPrimitives.ReadInt16BigEndian(payload.Slice(8, 2));
        short ry = BinaryPrimitives.ReadInt16BigEndian(payload.Slice(10, 2));
        byte flags = payload.Length >= 13 ? payload[12] : (byte)0;
        bool rightStickMouseLook = (flags & 0x01) != 0;

        lock (_sync)
        {
            EnsureInitializedLocked();

            if (_usingViGEm && _xbox != null)
            {
                _xbox.SetButtonState(Xbox360Button.A, (buttons & (1 << 0)) != 0);
                _xbox.SetButtonState(Xbox360Button.B, (buttons & (1 << 1)) != 0);
                _xbox.SetButtonState(Xbox360Button.X, (buttons & (1 << 2)) != 0);
                _xbox.SetButtonState(Xbox360Button.Y, (buttons & (1 << 3)) != 0);
                _xbox.SetButtonState(Xbox360Button.LeftShoulder, (buttons & (1 << 4)) != 0);
                _xbox.SetButtonState(Xbox360Button.RightShoulder, (buttons & (1 << 5)) != 0);
                _xbox.SetButtonState(Xbox360Button.Back, (buttons & (1 << 6)) != 0);
                _xbox.SetButtonState(Xbox360Button.Start, (buttons & (1 << 7)) != 0);
                _xbox.SetButtonState(Xbox360Button.Guide, (buttons & (1 << 8)) != 0);
                _xbox.SetButtonState(Xbox360Button.LeftThumb, (buttons & (1 << 9)) != 0);
                _xbox.SetButtonState(Xbox360Button.RightThumb, (buttons & (1 << 10)) != 0);
                _xbox.SetButtonState(Xbox360Button.Up, (buttons & (1 << 11)) != 0);
                _xbox.SetButtonState(Xbox360Button.Down, (buttons & (1 << 12)) != 0);
                _xbox.SetButtonState(Xbox360Button.Left, (buttons & (1 << 13)) != 0);
                _xbox.SetButtonState(Xbox360Button.Right, (buttons & (1 << 14)) != 0);

                _xbox.SetSliderValue(Xbox360Slider.LeftTrigger, l2);
                _xbox.SetSliderValue(Xbox360Slider.RightTrigger, r2);
                _xbox.SetAxisValue(Xbox360Axis.LeftThumbX, lx);
                _xbox.SetAxisValue(Xbox360Axis.LeftThumbY, ly);
                _xbox.SetAxisValue(Xbox360Axis.RightThumbX, rightStickMouseLook ? (short)0 : rx);
                _xbox.SetAxisValue(Xbox360Axis.RightThumbY, rightStickMouseLook ? (short)0 : ry);
                _xbox.SubmitReport();

                if (rightStickMouseLook)
                {
                    InjectRightStickMouseLook(rx, ry);
                }
            }
            else
            {
                // Fallback mode when ViGEmBus is absent: WASD + Mouse Look + Space/Clicks
                ApplyKeyboardFallback(buttons, l2, r2, lx, ly, rx, ry);
            }
        }
    }

    private void InjectRightStickMouseLook(short rx, short ry)
    {
        int dx = (int)Math.Round(rx / 1800.0);
        int dy = (int)Math.Round(-ry / 1800.0);
        if (dx != 0 || dy != 0)
        {
            var buf = new byte[16];
            buf[0] = (byte)Protocol.MouseAction.MoveRelative;
            BinaryPrimitives.WriteInt16BigEndian(buf.AsSpan(12, 2), (short)Math.Clamp(dx, -200, 200));
            BinaryPrimitives.WriteInt16BigEndian(buf.AsSpan(14, 2), (short)Math.Clamp(dy, -200, 200));
            _fallbackInput.HandleMousePacket(buf, new Protocol.DisplayInfoDto { Width = 1920, Height = 1080 });
        }
    }

    private void ApplyKeyboardFallback(ushort buttons, byte l2, byte r2, short lx, short ly, short rx, short ry)
    {
        void syncKey(ref bool state, bool want, ushort vk)
        {
            if (state == want) return;
            state = want;
            var k = new byte[8];
            k[0] = (byte)(want ? Protocol.KeyAction.Down : Protocol.KeyAction.Up);
            BinaryPrimitives.WriteUInt16BigEndian(k.AsSpan(2, 2), vk);
            _fallbackInput.HandleKeyPacket(k);
        }

        syncKey(ref _fbW, ly > 10000, 0x57); // W
        syncKey(ref _fbS, ly < -10000, 0x53); // S
        syncKey(ref _fbA, lx < -10000, 0x41); // A
        syncKey(ref _fbD, lx > 10000, 0x44); // D
        syncKey(ref _fbSpace, (buttons & 1) != 0, 0x20); // A -> Space

        bool wantL = r2 > 80;
        if (_fbLClick != wantL)
        {
            _fbLClick = wantL;
            var m = new byte[16];
            m[0] = (byte)(wantL ? Protocol.MouseAction.ButtonDown : Protocol.MouseAction.ButtonUp);
            m[1] = (byte)Protocol.MouseButtonCode.Left;
            _fallbackInput.HandleMousePacket(m, new Protocol.DisplayInfoDto { Width = 1920, Height = 1080 });
        }

        bool wantR = l2 > 80;
        if (_fbRClick != wantR)
        {
            _fbRClick = wantR;
            var m = new byte[16];
            m[0] = (byte)(wantR ? Protocol.MouseAction.ButtonDown : Protocol.MouseAction.ButtonUp);
            m[1] = (byte)Protocol.MouseButtonCode.Right;
            _fallbackInput.HandleMousePacket(m, new Protocol.DisplayInfoDto { Width = 1920, Height = 1080 });
        }

        InjectRightStickMouseLook(rx, ry);
    }

    private void EnsureInitializedLocked()
    {
        if (_initAttempted) return;
        _initAttempted = true;
        try
        {
            _client = new ViGEmClient();
            _xbox = _client.CreateXbox360Controller();
            _xbox.AutoSubmitReport = false;
            _xbox.Connect();
            _usingViGEm = true;
            _log($"[{DateTime.Now:HH:mm:ss}] 虚拟 Xbox 360 手柄已接入 Windows (ViGEmBus)，手机手柄将实时映射到本机游戏！");
        }
        catch (Exception ex)
        {
            _usingViGEm = false;
            _log($"[{DateTime.Now:HH:mm:ss}] 未检测到 ViGEmBus 驱动，手柄自动切换为键鼠映射模式 ({ex.Message})");
            CleanupViGEmLocked();
        }
    }

    private void CleanupViGEmLocked()
    {
        try { _xbox?.Disconnect(); } catch { }
        _xbox = null;
        try { _client?.Dispose(); } catch { }
        _client = null;
        _usingViGEm = false;
    }

    public void Dispose()
    {
        lock (_sync)
        {
            CleanupViGEmLocked();
            _initAttempted = false;
        }
    }
}
