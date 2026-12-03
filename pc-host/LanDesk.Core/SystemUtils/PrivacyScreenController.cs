using System.Runtime.InteropServices;

namespace LanDesk.Core.SystemUtils;

/// <summary>
/// True Zero-Black-Screen Privacy Curtain (防窥隐私屏) using Windows 10/11 WDA_EXCLUDEFROMCAPTURE:
/// - Covers the entire physical virtual desktop with an opaque pure-black topmost window so onlookers
///   in front of the PC monitor cannot see anything you are doing remotely.
/// - Sets WS_EX_TRANSPARENT | WS_EX_NOACTIVATE so all remote mouse clicks, drags &amp; keyboard focus pass
///   seamlessly through to underlying windows without interference.
/// - Calls SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE) so DXGI Desktop Duplication captures
///   the full 120 FPS live desktop as if the privacy screen didn't exist (ZERO black screen on phone!).
/// - Guaranteed automatic dismissal on disconnect, Dispose, or Win32 message-loop exit.
/// </summary>
public sealed class PrivacyScreenController : IDisposable
{
    private readonly object _lock = new();
    private Thread? _uiThread;
    private volatile IntPtr _hwnd = IntPtr.Zero;
    private volatile bool _active;
    private volatile bool _disposed;
    private ManualResetEventSlim? _readyEvent;
    private bool _affinityApplied;
    private WndProcDelegate? _wndProcKeepAlive;

    public bool IsActive => _active;
    public bool ExcludeFromCaptureSupported => _affinityApplied;

    public bool SetEnabled(bool enable, out string statusMessage)
    {
        statusMessage = "";
        lock (_lock)
        {
            if (_disposed && enable)
            {
                statusMessage = "隐私屏控制器已释放";
                return false;
            }

            if (enable)
            {
                if (_active && _hwnd != IntPtr.Zero)
                {
                    statusMessage = "隐私防窥屏已处于开启状态";
                    return true;
                }

                _readyEvent = new ManualResetEventSlim(false);
                _affinityApplied = false;
                _uiThread = new Thread(RunCurtainWindowLoop)
                {
                    Name = "LanDesk-PrivacyCurtain",
                    IsBackground = true
                };
                _uiThread.SetApartmentState(ApartmentState.STA);
                _uiThread.Start();

                bool started = _readyEvent.Wait(2500);
                _readyEvent.Dispose();
                _readyEvent = null;

                if (!started || !_active || _hwnd == IntPtr.Zero)
                {
                    ShutdownLocked();
                    statusMessage = "当前系统不支持无黑屏隐私防窥（需要 Windows 10 2004 / Windows 11 桌面会话）";
                    return false;
                }

                statusMessage = "隐私防窥屏已开启（电脑物理屏幕已隐藏，手机画面不受影响）";
                return true;
            }
            else
            {
                bool wasActive = _active;
                ShutdownLocked();
                statusMessage = wasActive ? "隐私防窥屏已关闭，电脑画面已恢复" : "隐私防窥屏未开启";
                return true;
            }
        }
    }

    private void ShutdownLocked()
    {
        _active = false;
        IntPtr h = _hwnd;
        if (h != IntPtr.Zero)
        {
            try { PostMessage(h, WM_CLOSE, IntPtr.Zero, IntPtr.Zero); } catch { }
        }
        try { _uiThread?.Join(1200); } catch { }
        _uiThread = null;
        _hwnd = IntPtr.Zero;
        _affinityApplied = false;
    }

    private void RunCurtainWindowLoop()
    {
        IntPtr hwnd = IntPtr.Zero;
        IntPtr blackBrush = IntPtr.Zero;
        string className = $"LanDeskPrivacyCurtain_{Environment.CurrentManagedThreadId}_{Environment.TickCount64}";

        try
        {
            DesktopSwitchHelper.EnsureThreadOnInputDesktop(out _, out _);

            blackBrush = CreateSolidBrush(0x000A0A0D); // Deep matte obsidian black
            _wndProcKeepAlive = CurtainWndProc;

            var wc = new WNDCLASSEX
            {
                cbSize = (uint)Marshal.SizeOf<WNDCLASSEX>(),
                style = CS_HREDRAW | CS_VREDRAW,
                lpfnWndProc = Marshal.GetFunctionPointerForDelegate(_wndProcKeepAlive),
                hInstance = GetModuleHandle(null),
                hbrBackground = blackBrush,
                lpszClassName = className
            };
            RegisterClassEx(ref wc);

            int vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
            int vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
            int vw = Math.Max(640, GetSystemMetrics(SM_CXVIRTUALSCREEN));
            int vh = Math.Max(480, GetSystemMetrics(SM_CYVIRTUALSCREEN));

            uint exStyle = WS_EX_TOPMOST | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE | WS_EX_LAYERED | WS_EX_TRANSPARENT;
            hwnd = CreateWindowEx(
                exStyle,
                className,
                "LanDesk 隐私防窥屏",
                WS_POPUP,
                vx, vy, vw, vh,
                IntPtr.Zero,
                IntPtr.Zero,
                wc.hInstance,
                IntPtr.Zero);

            if (hwnd == IntPtr.Zero)
            {
                _readyEvent?.Set();
                return;
            }

            // 100% opaque on physical display while click-through for remote mouse/touch!
            SetLayeredWindowAttributes(hwnd, 0, 255, LWA_ALPHA);

            // CRITICAL: Exclude window from DXGI Desktop Duplication & screenshots so phone sees crisp live desktop!
            // If WDA_EXCLUDEFROMCAPTURE fails (e.g. legacy OS), abort immediately rather than streaming a black screen!
            bool excluded = SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE);
            if (!excluded)
            {
                DestroyWindow(hwnd);
                hwnd = IntPtr.Zero;
                _readyEvent?.Set();
                return;
            }

            _affinityApplied = true;
            _hwnd = hwnd;
            _active = true;

            ShowWindow(hwnd, SW_SHOWNOACTIVATE);
            SetWindowPos(hwnd, HWND_TOPMOST, vx, vy, vw, vh, SWP_NOACTIVATE | SWP_SHOWWINDOW);
            UpdateWindow(hwnd);

            // Re-assert topmost & virtual desktop bounds every 1.2s (in case new popups or resolution changes appear)
            SetTimer(hwnd, (IntPtr)1, 1200, IntPtr.Zero);

            _readyEvent?.Set();

            while (GetMessage(out MSG msg, IntPtr.Zero, 0, 0) > 0)
            {
                TranslateMessage(ref msg);
                DispatchMessage(ref msg);
            }
        }
        catch
        {
            _readyEvent?.Set();
        }
        finally
        {
            _active = false;
            _hwnd = IntPtr.Zero;
            if (hwnd != IntPtr.Zero)
            {
                try { KillTimer(hwnd, (IntPtr)1); } catch { }
                try { DestroyWindow(hwnd); } catch { }
            }
            if (blackBrush != IntPtr.Zero)
            {
                try { DeleteObject(blackBrush); } catch { }
            }
            try { UnregisterClass(className, GetModuleHandle(null)); } catch { }
        }
    }

    private IntPtr CurtainWndProc(IntPtr hwnd, uint msg, IntPtr wParam, IntPtr lParam)
    {
        switch (msg)
        {
            case WM_PAINT:
                {
                    IntPtr hdc = BeginPaint(hwnd, out PAINTSTRUCT ps);
                    try
                    {
                        GetClientRect(hwnd, out RECT rc);
                        IntPtr brush = CreateSolidBrush(0x000A0A0D);
                        FillRect(hdc, ref rc, brush);
                        DeleteObject(brush);

                        SetBkMode(hdc, TRANSPARENT);
                        SetTextColor(hdc, 0x00788292); // Subtle muted slate gray

                        IntPtr font = CreateFont(
                            -26, 0, 0, 0, 600, 0, 0, 0, 1, 0, 0, 5, 0, "Microsoft YaHei UI");
                        IntPtr oldFont = SelectObject(hdc, font);
                        string title = "LanDesk 隐私防窥模式已开启";
                        RECT titleRc = new() { Left = rc.Left, Top = (rc.Bottom - rc.Top) / 2 - 42, Right = rc.Right, Bottom = (rc.Bottom - rc.Top) / 2 };
                        DrawText(hdc, title, -1, ref titleRc, DT_CENTER | DT_SINGLELINE | DT_VCENTER);
                        SelectObject(hdc, oldFont);
                        DeleteObject(font);

                        IntPtr subFont = CreateFont(
                            -16, 0, 0, 0, 400, 0, 0, 0, 1, 0, 0, 5, 0, "Microsoft YaHei UI");
                        IntPtr oldSub = SelectObject(hdc, subFont);
                        SetTextColor(hdc, 0x00525B69);
                        string sub = "本机正在远程连接中 · 断开远控或按 Ctrl+Alt+Del 可随时恢复显示";
                        RECT subRc = new() { Left = rc.Left, Top = (rc.Bottom - rc.Top) / 2 + 6, Right = rc.Right, Bottom = (rc.Bottom - rc.Top) / 2 + 38 };
                        DrawText(hdc, sub, -1, ref subRc, DT_CENTER | DT_SINGLELINE | DT_VCENTER);
                        SelectObject(hdc, oldSub);
                        DeleteObject(subFont);
                    }
                    finally
                    {
                        EndPaint(hwnd, ref ps);
                    }
                    return IntPtr.Zero;
                }

            case WM_TIMER:
                {
                    int vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
                    int vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
                    int vw = Math.Max(640, GetSystemMetrics(SM_CXVIRTUALSCREEN));
                    int vh = Math.Max(480, GetSystemMetrics(SM_CYVIRTUALSCREEN));
                    SetWindowPos(hwnd, HWND_TOPMOST, vx, vy, vw, vh, SWP_NOACTIVATE | SWP_SHOWWINDOW);
                    return IntPtr.Zero;
                }

            case WM_CLOSE:
                DestroyWindow(hwnd);
                return IntPtr.Zero;

            case WM_DESTROY:
                PostQuitMessage(0);
                return IntPtr.Zero;
        }

        return DefWindowProc(hwnd, msg, wParam, lParam);
    }

    public void Dispose()
    {
        lock (_lock)
        {
            _disposed = true;
            ShutdownLocked();
        }
    }

    private delegate IntPtr WndProcDelegate(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

    private const uint CS_HREDRAW = 0x0002;
    private const uint CS_VREDRAW = 0x0001;
    private const uint WS_POPUP = 0x80000000;
    private const uint WS_EX_TOPMOST = 0x00000008;
    private const uint WS_EX_TRANSPARENT = 0x00000020;
    private const uint WS_EX_TOOLWINDOW = 0x00000080;
    private const uint WS_EX_LAYERED = 0x00080000;
    private const uint WS_EX_NOACTIVATE = 0x08000000;
    private const uint LWA_ALPHA = 0x00000002;
    private const uint WDA_EXCLUDEFROMCAPTURE = 0x00000011;
    private const int SW_SHOWNOACTIVATE = 4;
    private const uint SWP_NOACTIVATE = 0x0010;
    private const uint SWP_SHOWWINDOW = 0x0040;
    private static readonly IntPtr HWND_TOPMOST = new(-1);

    private const uint WM_DESTROY = 0x0002;
    private const uint WM_PAINT = 0x000F;
    private const uint WM_CLOSE = 0x0010;
    private const uint WM_TIMER = 0x0113;

    private const int SM_XVIRTUALSCREEN = 76;
    private const int SM_YVIRTUALSCREEN = 77;
    private const int SM_CXVIRTUALSCREEN = 78;
    private const int SM_CYVIRTUALSCREEN = 79;

    private const int TRANSPARENT = 1;
    private const uint DT_CENTER = 0x00000001;
    private const uint DT_VCENTER = 0x00000004;
    private const uint DT_SINGLELINE = 0x00000020;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct WNDCLASSEX
    {
        public uint cbSize;
        public uint style;
        public IntPtr lpfnWndProc;
        public int cbClsExtra;
        public int cbWndExtra;
        public IntPtr hInstance;
        public IntPtr hIcon;
        public IntPtr hCursor;
        public IntPtr hbrBackground;
        public string? lpszMenuName;
        public string lpszClassName;
        public IntPtr hIconSm;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT { public int Left, Top, Right, Bottom; }

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X, Y; }

    [StructLayout(LayoutKind.Sequential)]
    private struct MSG
    {
        public IntPtr hwnd;
        public uint message;
        public IntPtr wParam;
        public IntPtr lParam;
        public uint time;
        public POINT pt;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PAINTSTRUCT
    {
        public IntPtr hdc;
        public bool fErase;
        public RECT rcPaint;
        public bool fRestore;
        public bool fIncUpdate;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 32)]
        public byte[] rgbReserved;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr GetModuleHandle(string? lpModuleName);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern ushort RegisterClassEx(ref WNDCLASSEX lpwcx);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool UnregisterClass(string lpClassName, IntPtr hInstance);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateWindowEx(
        uint dwExStyle, string lpClassName, string lpWindowName, uint dwStyle,
        int x, int y, int nWidth, int nHeight,
        IntPtr hWndParent, IntPtr hMenu, IntPtr hInstance, IntPtr lpParam);

    [DllImport("user32.dll")]
    private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

    [DllImport("user32.dll")]
    private static extern bool UpdateWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern bool DestroyWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern bool SetLayeredWindowAttributes(IntPtr hwnd, uint crKey, byte bAlpha, uint dwFlags);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SetWindowDisplayAffinity(IntPtr hwnd, uint dwAffinity);

    [DllImport("user32.dll")]
    private static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int X, int Y, int cx, int cy, uint uFlags);

    [DllImport("user32.dll")]
    private static extern IntPtr SetTimer(IntPtr hWnd, IntPtr nIDEvent, uint uElapse, IntPtr lpTimerFunc);

    [DllImport("user32.dll")]
    private static extern bool KillTimer(IntPtr hWnd, IntPtr uIDEvent);

    [DllImport("user32.dll")]
    private static extern bool PostMessage(IntPtr hWnd, uint Msg, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern void PostQuitMessage(int nExitCode);

    [DllImport("user32.dll")]
    private static extern int GetMessage(out MSG lpMsg, IntPtr hWnd, uint wMsgFilterMin, uint wMsgFilterMax);

    [DllImport("user32.dll")]
    private static extern bool TranslateMessage(ref MSG lpMsg);

    [DllImport("user32.dll")]
    private static extern IntPtr DispatchMessage(ref MSG lpMsg);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr DefWindowProc(IntPtr hWnd, uint uMsg, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern IntPtr BeginPaint(IntPtr hwnd, out PAINTSTRUCT lpPaint);

    [DllImport("user32.dll")]
    private static extern bool EndPaint(IntPtr hWnd, ref PAINTSTRUCT lpPaint);

    [DllImport("user32.dll")]
    private static extern bool GetClientRect(IntPtr hWnd, out RECT lpRect);

    [DllImport("user32.dll")]
    private static extern int FillRect(IntPtr hDC, ref RECT lprc, IntPtr hbr);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int DrawText(IntPtr hDC, string lpchText, int nCount, ref RECT lpRect, uint uFormat);

    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int nIndex);

    [DllImport("gdi32.dll")]
    private static extern IntPtr CreateSolidBrush(uint crColor);

    [DllImport("gdi32.dll")]
    private static extern int SetBkMode(IntPtr hdc, int mode);

    [DllImport("gdi32.dll")]
    private static extern uint SetTextColor(IntPtr hdc, uint color);

    [DllImport("gdi32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr CreateFont(
        int cHeight, int cWidth, int cEscapement, int cOrientation, int cWeight,
        uint bItalic, uint bUnderline, uint bStrikeOut, uint iCharSet,
        uint iOutPrecision, uint iClipPrecision, uint iQuality, uint iPitchAndFamily, string pszFaceName);

    [DllImport("gdi32.dll")]
    private static extern IntPtr SelectObject(IntPtr hdc, IntPtr hgdiobj);

    [DllImport("gdi32.dll")]
    private static extern bool DeleteObject(IntPtr hObject);
}
