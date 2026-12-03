using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Core.Input;

/// <summary>
/// Reliable Win32 SendInput injector with:
/// - Dedicated ordered input worker (never blocks TCP receive loop on click/tap hold durations!)
/// - Full x64 40-byte INPUT struct (MOUSEINPUT + KEYBDINPUT + HARDWAREINPUT)
/// - Pixel-accurate PerMonitorV2 virtual desktop absolute coordinates + SetCursorPos backup
/// - Realistic 12ms button/key press hold so DirectX / 60Hz games & Electron apps never miss clicks
/// - Hardware scan codes (MapVirtualKey) for DirectInput/RawInput game compatibility
/// - UIPI (ERROR_ACCESS_DENIED) detection & throttled alert callback when targeting elevated windows
/// </summary>
public sealed class Win32InputInjector : IDisposable
{
    private readonly BlockingCollection<Action> _dispatchQueue = new(new ConcurrentQueue<Action>(), 512);
    private readonly Thread _workerThread;
    private volatile bool _disposed;

    private DateTime _lastUipiWarnUtc = DateTime.MinValue;
    private bool _leftHeld, _rightHeld, _middleHeld;
    private readonly HashSet<ushort> _heldKeys = new();

    public event Action<string>? InputWarning;

    public Win32InputInjector()
    {
        _workerThread = new Thread(ProcessLoop)
        {
            Name = "LanDesk-InputInjector",
            IsBackground = true,
            Priority = ThreadPriority.Highest
        };
        _workerThread.Start();
    }

    private void ProcessLoop()
    {
        long lastDeskCheck = 0;
        try
        {
            foreach (var action in _dispatchQueue.GetConsumingEnumerable())
            {
                if (_disposed) break;
                long now = Environment.TickCount64;
                if (now - lastDeskCheck >= 150)
                {
                    lastDeskCheck = now;
                    DesktopSwitchHelper.EnsureThreadOnInputDesktop(out _, out _);
                }
                try { action(); } catch { }
            }
        }
        catch { }
    }

    private void Enqueue(Action act)
    {
        if (_disposed) return;
        // If backlog ever builds up, still never block network receive thread
        _dispatchQueue.TryAdd(act);
    }

    public void HandleMousePacket(ReadOnlySpan<byte> payload, DisplayInfoDto activeDisplay)
    {
        if (payload.Length < 16) return;

        var action = (MouseAction)payload[0];
        var button = (MouseButtonCode)payload[1];
        short wheelDelta = BinaryPrimitives.ReadInt16BigEndian(payload.Slice(2, 2));
        float normX = BitConverter.Int32BitsToSingle(BinaryPrimitives.ReadInt32BigEndian(payload.Slice(4, 4)));
        float normY = BitConverter.Int32BitsToSingle(BinaryPrimitives.ReadInt32BigEndian(payload.Slice(8, 4)));
        short relDx = BinaryPrimitives.ReadInt16BigEndian(payload.Slice(12, 2));
        short relDy = BinaryPrimitives.ReadInt16BigEndian(payload.Slice(14, 2));

        // Snapshot display coords by value so input thread is 100% lock-free
        int dLeft = activeDisplay.Left;
        int dTop = activeDisplay.Top;
        int dW = activeDisplay.Width;
        int dH = activeDisplay.Height;

        switch (action)
        {
            case MouseAction.MoveAbsolute:
                Enqueue(() => MoveAbsolute(normX, normY, dLeft, dTop, dW, dH));
                break;

            case MouseAction.MoveRelative:
                Enqueue(() => SendMouseRelative(relDx, relDy));
                break;

            case MouseAction.ButtonDown:
                Enqueue(() =>
                {
                    if (normX >= 0f && normY >= 0f) MoveAbsolute(normX, normY, dLeft, dTop, dW, dH);
                    SendMouseButton(button, down: true);
                });
                break;

            case MouseAction.ButtonUp:
                Enqueue(() =>
                {
                    if (normX >= 0f && normY >= 0f) MoveAbsolute(normX, normY, dLeft, dTop, dW, dH);
                    SendMouseButton(button, down: false);
                });
                break;

            case MouseAction.WheelVertical:
                Enqueue(() => SendMouseWheel(wheelDelta, horizontal: false));
                break;

            case MouseAction.WheelHorizontal:
                Enqueue(() => SendMouseWheel(wheelDelta, horizontal: true));
                break;

            case MouseAction.ClickAbsolute:
                Enqueue(() =>
                {
                    MoveAbsolute(normX, normY, dLeft, dTop, dW, dH);
                    SendMouseButton(button, down: true);
                    Thread.Sleep(12);
                    SendMouseButton(button, down: false);
                });
                break;

            case MouseAction.ClickCurrent:
                Enqueue(() =>
                {
                    SendMouseButton(button, down: true);
                    Thread.Sleep(12);
                    SendMouseButton(button, down: false);
                });
                break;

            case MouseAction.DoubleClickCurrent:
                Enqueue(() =>
                {
                    SendMouseButton(button, down: true);
                    Thread.Sleep(10);
                    SendMouseButton(button, down: false);
                    Thread.Sleep(35);
                    SendMouseButton(button, down: true);
                    Thread.Sleep(10);
                    SendMouseButton(button, down: false);
                });
                break;
        }
    }

    public void HandleKeyPacket(ReadOnlySpan<byte> payload)
    {
        if (payload.Length < 8) return;
        var action = (KeyAction)payload[0];
        byte modifiers = payload[1];
        ushort vk = BinaryPrimitives.ReadUInt16BigEndian(payload.Slice(2, 2));
        if (vk == 0) return;

        Enqueue(() =>
        {
            if (action == KeyAction.Tap)
            {
                SendModifiers(modifiers, down: true);
                SendKey(vk, down: true);
                Thread.Sleep(12);
                SendKey(vk, down: false);
                SendModifiers(modifiers, down: false);
            }
            else if (action == KeyAction.Down)
            {
                SendKey(vk, down: true);
            }
            else if (action == KeyAction.Up)
            {
                SendKey(vk, down: false);
            }
        });
    }

    public void HandleUnicodeText(string text)
    {
        if (string.IsNullOrEmpty(text)) return;

        Enqueue(() =>
        {
            var inputs = new List<INPUT>(text.Length * 2);
            foreach (char ch in text)
            {
                if (ch == '\r') continue;
                if (ch == '\n')
                {
                    inputs.Add(CreateVkInput(0x0D, down: true));
                    inputs.Add(CreateVkInput(0x0D, down: false));
                    continue;
                }

                inputs.Add(new INPUT
                {
                    type = INPUT_KEYBOARD,
                    u = new InputUnion
                    {
                        ki = new KEYBDINPUT { wVk = 0, wScan = ch, dwFlags = KEYEVENTF_UNICODE }
                    }
                });
                inputs.Add(new INPUT
                {
                    type = INPUT_KEYBOARD,
                    u = new InputUnion
                    {
                        ki = new KEYBDINPUT { wVk = 0, wScan = ch, dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP }
                    }
                });
            }

            if (inputs.Count > 0)
            {
                var arr = inputs.ToArray();
                SendInputChecked(arr);
            }
        });
    }

    public void HandleShortcut(string name)
    {
        var key = name.ToUpperInvariant();
        Enqueue(() =>
        {
            switch (key)
            {
                case "WIN_D":
                case "SHOW_DESKTOP":
                    SendCombo(0x5B, 0x44);
                    break;
                case "TASK_VIEW":
                    SendCombo(0x5B, 0x09);
                    break;
                case "ALT_TAB":
                    SendCombo(0x12, 0x09);
                    break;
                case "TASK_MGR":
                    SendCombo(0x11, 0x10, 0x1B);
                    break;
                case "LOCK_PC":
                    PowerControlHelper.LockPc();
                    break;
                case "SLEEP_PC":
                    ReleaseAllPressedInline();
                    PowerControlHelper.SleepPc();
                    break;
                case "RESTART_PC":
                    ReleaseAllPressedInline();
                    PowerControlHelper.RestartPc(3);
                    break;
                case "SHUTDOWN_PC":
                    ReleaseAllPressedInline();
                    PowerControlHelper.ShutdownPc(3);
                    break;
                case "WAKE_DISPLAY":
                    PowerControlHelper.WakeDisplay();
                    break;
                case "RELEASE_ALL_INPUT":
                    ReleaseAllPressedInline();
                    break;
                case "CTRL_ALT_DEL":
                case "UNLOCK_SCREEN":
                    // Wake display + send Windows Secure Attention Sequence (Ctrl+Alt+Del) + dismiss lock curtain!
                    SendMouseRelative(1, 0);
                    Thread.Sleep(40);
                    if (!DesktopSwitchHelper.TrySendCtrlAltDel())
                    {
                        SendKey(0x20, down: true); // Space dismisses Win11 lock screen wallpaper curtain
                        Thread.Sleep(20);
                        SendKey(0x20, down: false);
                    }
                    break;
                case "CTRL_C":
                    SendCombo(0x11, 0x43);
                    break;
                case "CTRL_V":
                    SendCombo(0x11, 0x56);
                    break;
                case "CTRL_X":
                    SendCombo(0x11, 0x58);
                    break;
                case "CTRL_Z":
                    SendCombo(0x11, 0x5A);
                    break;
                case "CTRL_A":
                    SendCombo(0x11, 0x41);
                    break;
                case "CTRL_S":
                    SendCombo(0x11, 0x53);
                    break;
                case "CTRL_Y":
                    SendCombo(0x11, 0x59);
                    break;
                case "CTRL_F":
                    SendCombo(0x11, 0x46);
                    break;
                case "CTRL_W":
                    SendCombo(0x11, 0x57);
                    break;
                case "CTRL_SHIFT_S":
                    SendCombo(0x11, 0x10, 0x53);
                    break;
                case "WIN_SHIFT_S":
                    SendCombo(0x5B, 0x10, 0x53);
                    break;
                case "CAPS_LOCK":
                    TapVk(0x14);
                    break;
                case "ALT_F4":
                    SendCombo(0x12, 0x73);
                    break;
                case "WIN_KEY":
                    TapVk(0x5B);
                    break;
                case "ESC":
                    TapVk(0x1B);
                    break;
                case "ENTER":
                    TapVk(0x0D);
                    break;
                case "BACKSPACE":
                    TapVk(0x08);
                    break;
                case "TAB":
                    TapVk(0x09);
                    break;
                case "DELETE":
                    TapVk(0x2E);
                    break;
                case "VOL_UP":
                    TapVk(0xAF);
                    break;
                case "VOL_DOWN":
                    TapVk(0xAE);
                    break;
                case "VOL_MUTE":
                    TapVk(0xAD);
                    break;
                case "UP":
                    TapVk(0x26);
                    break;
                case "DOWN":
                    TapVk(0x28);
                    break;
                case "LEFT":
                    TapVk(0x25);
                    break;
                case "RIGHT":
                    TapVk(0x27);
                    break;
                case "PRINTSCREEN":
                    TapVk(0x2C);
                    break;
            }
        });
    }

    public void ReleaseAllPressed()
    {
        Enqueue(ReleaseAllPressedInline);
    }

    /// <summary>
    /// Safely dismisses the Windows 10/11 Lock Screen curtain and enters a Windows Hello PIN / login password
    /// directly on the Winlogon input desktop using real VK + hardware scan codes (100% compatible with PIN boxes!).
    /// Never types if the active desktop is NOT the Windows Lock Screen (e.g. already unlocked or UAC consent.exe).
    /// </summary>
    public Task<bool> TryTypeLockScreenPasswordAsync(string credential, CancellationToken ct = default)
    {
        var tcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        if (string.IsNullOrEmpty(credential) || _disposed)
        {
            tcs.TrySetResult(false);
            return tcs.Task;
        }

        Enqueue(() =>
        {
            try
            {
                if (ct.IsCancellationRequested || !DesktopSwitchHelper.IsWindowsLockScreenActive())
                {
                    tcs.TrySetResult(false);
                    return;
                }

                DesktopSwitchHelper.EnsureThreadOnInputDesktop(out _, out _);
                ReleaseAllPressedInline();
                PowerControlHelper.WakeDisplay();

                // 1. Nudge mouse & tap Space to lift Windows 10/11 LockApp wallpaper curtain and focus PIN/Password box
                SendMouseRelative(2, 0);
                Thread.Sleep(50);
                TapVk(0x20); // VK_SPACE
                Thread.Sleep(520);

                if (ct.IsCancellationRequested || !DesktopSwitchHelper.IsWindowsLockScreenActive())
                {
                    tcs.TrySetResult(!DesktopSwitchHelper.IsCurrentlyOnSecureDesktop());
                    return;
                }

                DesktopSwitchHelper.EnsureThreadOnInputDesktop(out _, out _);

                // 2. Clear any accidental stray characters in the login field
                SendCombo(0x11, 0x41); // Ctrl+A
                Thread.Sleep(35);
                TapVk(0x08);           // Backspace
                Thread.Sleep(60);

                // 3. Inject each character with real VK+ScanCode (works on BOTH Windows Hello PIN & standard passwords!)
                foreach (char ch in credential)
                {
                    if (ct.IsCancellationRequested) break;
                    if (!DesktopSwitchHelper.IsWindowsLockScreenActive())
                    {
                        // Windows Hello PIN auto-unlocked as soon as final digit arrived!
                        tcs.TrySetResult(true);
                        return;
                    }
                    TypeCredentialChar(ch);
                    Thread.Sleep(28);
                }

                Thread.Sleep(90);

                // 4. Only tap Enter if we are STILL on the Lock Screen (PIN auto-submits; password needs Enter!)
                if (!ct.IsCancellationRequested && DesktopSwitchHelper.IsWindowsLockScreenActive())
                {
                    TapVk(0x0D); // VK_RETURN
                }

                // 5. Wait briefly up to 2.2s to verify Windows transitioned back to User "Default" desktop!
                for (int i = 0; i < 18 && !ct.IsCancellationRequested; i++)
                {
                    Thread.Sleep(120);
                    if (!DesktopSwitchHelper.IsCurrentlyOnSecureDesktop())
                    {
                        tcs.TrySetResult(true);
                        return;
                    }
                }
                tcs.TrySetResult(!DesktopSwitchHelper.IsCurrentlyOnSecureDesktop());
            }
            catch
            {
                tcs.TrySetResult(false);
            }
        });

        return tcs.Task;
    }

    private void TypeCredentialChar(char ch)
    {
        if (ch >= 0x20 && ch <= 0x7E)
        {
            short vkScan = VkKeyScanW(ch);
            if (vkScan != -1)
            {
                ushort vk = (ushort)(vkScan & 0xFF);
                byte shiftState = (byte)((vkScan >> 8) & 0xFF);
                bool needShift = (shiftState & 1) != 0;
                bool needCtrl = (shiftState & 2) != 0;
                bool needAlt = (shiftState & 4) != 0;

                if (needShift) SendKey(0x10, true);
                if (needCtrl) SendKey(0x11, true);
                if (needAlt) SendKey(0x12, true);
                SendKey(vk, true);
                Thread.Sleep(12);
                SendKey(vk, false);
                if (needAlt) SendKey(0x12, false);
                if (needCtrl) SendKey(0x11, false);
                if (needShift) SendKey(0x10, false);
                return;
            }
        }

        // Fallback for non-ASCII / special Unicode characters
        var down = new INPUT
        {
            type = INPUT_KEYBOARD,
            u = new InputUnion { ki = new KEYBDINPUT { wVk = 0, wScan = ch, dwFlags = KEYEVENTF_UNICODE } }
        };
        var up = new INPUT
        {
            type = INPUT_KEYBOARD,
            u = new InputUnion { ki = new KEYBDINPUT { wVk = 0, wScan = ch, dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP } }
        };
        SendInputChecked(new[] { down, up });
    }

    private void ReleaseAllPressedInline()
    {
        if (_leftHeld) SendMouseButton(MouseButtonCode.Left, false);
        if (_rightHeld) SendMouseButton(MouseButtonCode.Right, false);
        if (_middleHeld) SendMouseButton(MouseButtonCode.Middle, false);
        foreach (var vk in _heldKeys.ToArray())
        {
            SendKey(vk, false);
        }
        _heldKeys.Clear();
    }

    private void MoveAbsolute(float normX, float normY, int dLeft, int dTop, int dWidth, int dHeight)
    {
        normX = Math.Clamp(normX, 0f, 1f);
        normY = Math.Clamp(normY, 0f, 1f);

        int px = dLeft + (int)Math.Round(normX * Math.Max(1, dWidth - 1));
        int py = dTop + (int)Math.Round(normY * Math.Max(1, dHeight - 1));

        int vLeft = GetSystemMetrics(SM_XVIRTUALSCREEN);
        int vTop = GetSystemMetrics(SM_YVIRTUALSCREEN);
        int vWidth = Math.Max(1, GetSystemMetrics(SM_CXVIRTUALSCREEN));
        int vHeight = Math.Max(1, GetSystemMetrics(SM_CYVIRTUALSCREEN));

        // Exact Win32 absolute coordinate formula: (x * 65536 + width/2) / width
        int absX = (int)Math.Round((double)(px - vLeft) * 65535.0 / Math.Max(1, vWidth - 1));
        int absY = (int)Math.Round((double)(py - vTop) * 65535.0 / Math.Max(1, vHeight - 1));

        var input = new INPUT
        {
            type = INPUT_MOUSE,
            u = new InputUnion
            {
                mi = new MOUSEINPUT
                {
                    dx = Math.Clamp(absX, 0, 65535),
                    dy = Math.Clamp(absY, 0, 65535),
                    dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK
                }
            }
        };

        if (!SendInputChecked(new[] { input }))
        {
            // Fallback for desktop environments where SendInput absolute was filtered
            try { SetCursorPos(px, py); } catch { }
        }
    }

    private void SendMouseRelative(int dx, int dy)
    {
        if (dx == 0 && dy == 0) return;
        var input = new INPUT
        {
            type = INPUT_MOUSE,
            u = new InputUnion
            {
                mi = new MOUSEINPUT
                {
                    dx = dx,
                    dy = dy,
                    dwFlags = MOUSEEVENTF_MOVE
                }
            }
        };
        if (!SendInputChecked(new[] { input }))
        {
            if (GetCursorPos(out var pt))
            {
                try { SetCursorPos(pt.X + dx, pt.Y + dy); } catch { }
            }
        }
    }

    private void SendMouseButton(MouseButtonCode button, bool down)
    {
        uint flag = (button, down) switch
        {
            (MouseButtonCode.Left, true) => MOUSEEVENTF_LEFTDOWN,
            (MouseButtonCode.Left, false) => MOUSEEVENTF_LEFTUP,
            (MouseButtonCode.Right, true) => MOUSEEVENTF_RIGHTDOWN,
            (MouseButtonCode.Right, false) => MOUSEEVENTF_RIGHTUP,
            (MouseButtonCode.Middle, true) => MOUSEEVENTF_MIDDLEDOWN,
            (MouseButtonCode.Middle, false) => MOUSEEVENTF_MIDDLEUP,
            _ => 0u
        };
        if (flag == 0) return;

        if (button == MouseButtonCode.Left) _leftHeld = down;
        else if (button == MouseButtonCode.Right) _rightHeld = down;
        else if (button == MouseButtonCode.Middle) _middleHeld = down;

        var input = new INPUT
        {
            type = INPUT_MOUSE,
            u = new InputUnion { mi = new MOUSEINPUT { dwFlags = flag } }
        };
        SendInputChecked(new[] { input });
    }

    private void SendMouseWheel(int delta, bool horizontal)
    {
        if (delta == 0) return;
        var input = new INPUT
        {
            type = INPUT_MOUSE,
            u = new InputUnion
            {
                mi = new MOUSEINPUT
                {
                    mouseData = unchecked((uint)delta),
                    dwFlags = horizontal ? MOUSEEVENTF_HWHEEL : MOUSEEVENTF_WHEEL
                }
            }
        };
        SendInputChecked(new[] { input });
    }

    private void SendModifiers(byte mods, bool down)
    {
        if ((mods & 0x01) != 0) SendKey(0x11, down);
        if ((mods & 0x02) != 0) SendKey(0x12, down);
        if ((mods & 0x04) != 0) SendKey(0x10, down);
        if ((mods & 0x08) != 0) SendKey(0x5B, down);
    }

    private void SendCombo(params ushort[] vks)
    {
        foreach (var vk in vks) SendKey(vk, down: true);
        Thread.Sleep(15);
        for (int i = vks.Length - 1; i >= 0; i--) SendKey(vks[i], down: false);
    }

    private void TapVk(ushort vk)
    {
        SendKey(vk, down: true);
        Thread.Sleep(12);
        SendKey(vk, down: false);
    }

    private void SendKey(ushort vk, bool down)
    {
        if (down) _heldKeys.Add(vk); else _heldKeys.Remove(vk);
        var input = CreateVkInput(vk, down);
        SendInputChecked(new[] { input });
    }

    private bool SendInputChecked(INPUT[] inputs)
    {
        uint sent = SendInput((uint)inputs.Length, inputs, Marshal.SizeOf<INPUT>());
        if (sent == inputs.Length) return true;

        int err = Marshal.GetLastWin32Error();
        if (err == 5 /* ERROR_ACCESS_DENIED (UIPI) */ && (DateTime.UtcNow - _lastUipiWarnUtc).TotalSeconds >= 6)
        {
            _lastUipiWarnUtc = DateTime.UtcNow;
            InputWarning?.Invoke("电脑当前前台窗口为管理员权限（或反作弊游戏），Windows UIPI 拦截了键鼠控制！请在电脑端点击「以管理员模式重启」即可恢复操控。");
        }
        return false;
    }

    private static INPUT CreateVkInput(ushort vk, bool down)
    {
        uint flags = down ? 0u : KEYEVENTF_KEYUP;
        if (IsExtendedKey(vk)) flags |= KEYEVENTF_EXTENDEDKEY;
        ushort scan = (ushort)MapVirtualKey(vk, 0);
        return new INPUT
        {
            type = INPUT_KEYBOARD,
            u = new InputUnion
            {
                ki = new KEYBDINPUT
                {
                    wVk = vk,
                    wScan = scan,
                    dwFlags = flags
                }
            }
        };
    }

    private static bool IsExtendedKey(ushort vk) => vk is
        0x21 or 0x22 or 0x23 or 0x24 or
        0x25 or 0x26 or 0x27 or 0x28 or
        0x2C or 0x2D or 0x2E or
        0x5B or 0x5C or 0x5D or
        0xA3 or 0xA5 or 0x6F;

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        try { _dispatchQueue.CompleteAdding(); } catch { }
        try { _workerThread.Join(300); } catch { }
        _dispatchQueue.Dispose();
    }

    private const int SM_XVIRTUALSCREEN = 76;
    private const int SM_YVIRTUALSCREEN = 77;
    private const int SM_CXVIRTUALSCREEN = 78;
    private const int SM_CYVIRTUALSCREEN = 79;

    private const uint INPUT_MOUSE = 0;
    private const uint INPUT_KEYBOARD = 1;

    private const uint MOUSEEVENTF_MOVE = 0x0001;
    private const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    private const uint MOUSEEVENTF_LEFTUP = 0x0004;
    private const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
    private const uint MOUSEEVENTF_RIGHTUP = 0x0010;
    private const uint MOUSEEVENTF_MIDDLEDOWN = 0x0020;
    private const uint MOUSEEVENTF_MIDDLEUP = 0x0040;
    private const uint MOUSEEVENTF_WHEEL = 0x0800;
    private const uint MOUSEEVENTF_HWHEEL = 0x01000;
    private const uint MOUSEEVENTF_VIRTUALDESK = 0x4000;
    private const uint MOUSEEVENTF_ABSOLUTE = 0x8000;

    private const uint KEYEVENTF_EXTENDEDKEY = 0x0001;
    private const uint KEYEVENTF_KEYUP = 0x0002;
    private const uint KEYEVENTF_UNICODE = 0x0004;

    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int nIndex);

    [DllImport("user32.dll")]
    private static extern bool SetCursorPos(int x, int y);

    [DllImport("user32.dll")]
    private static extern bool GetCursorPos(out POINT lpPoint);

    [DllImport("user32.dll")]
    private static extern uint MapVirtualKey(uint uCode, uint uMapType);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern short VkKeyScanW(char ch);

    [DllImport("user32.dll")]
    private static extern bool LockWorkStation();

    [DllImport("user32.dll", SetLastError = true)]
    private static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X, Y; }

    [StructLayout(LayoutKind.Sequential)]
    private struct INPUT
    {
        public uint type;
        public InputUnion u;
    }

    [StructLayout(LayoutKind.Explicit)]
    private struct InputUnion
    {
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public KEYBDINPUT ki;
        [FieldOffset(0)] public HARDWAREINPUT hi;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MOUSEINPUT
    {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct KEYBDINPUT
    {
        public ushort wVk;
        public ushort wScan;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct HARDWAREINPUT
    {
        public uint uMsg;
        public ushort wParamL;
        public ushort wParamH;
    }
}
