using System.Runtime.InteropServices;
using System.Windows.Interop;
using LanDesk.Core.Client;
using LanDesk.Core.Protocol;

namespace LanDesk.Host;

/// <summary>
/// Production-grade Win32 Child HWND hosted inside WPF for 4K 120/144/160 FPS D3D11 SwapChain rendering:
/// - Registers a dedicated Win32 window class (CS_DBLCLKS | CS_OWNDC, DefWindowProcW) — NEVER uses Win32 "static"
///   (whose default WM_NCHITTEST returns HTTRANSPARENT and silently eats all mouse input!).
/// - Handles WM_NCHITTEST -> HTCLIENT, WM_MOUSEACTIVATE -> MA_ACTIVATE + SetFocus, pixel-exact aspect-ratio mouse mapping,
///   Win32 Raw Input (WM_INPUT) 3D game relative mouse lock, AND direct child-HWND keyboard forwarding!
/// </summary>
public sealed class VideoSurfaceHwndHost : HwndHost
{
    private const string WindowClassName = "LanDeskVideoSurfaceHostClass_v6";

    private const int WS_CHILD = 0x40000000;
    private const int WS_VISIBLE = 0x10000000;
    private const int WS_CLIPSIBLINGS = 0x04000000;
    private const int WS_TABSTOP = 0x00010000;

    private const uint CS_VREDRAW = 0x0001;
    private const uint CS_HREDRAW = 0x0002;
    private const uint CS_DBLCLKS = 0x0008;
    private const uint CS_OWNDC = 0x0020;

    private const int WM_SIZE = 0x0005;
    private const int WM_SETCURSOR = 0x0020;
    private const int WM_MOUSEACTIVATE = 0x0021;
    private const int WM_NCHITTEST = 0x0084;
    private const int WM_INPUT = 0x00FF;
    private const int WM_KEYDOWN = 0x0100;
    private const int WM_KEYUP = 0x0101;
    private const int WM_SYSKEYDOWN = 0x0104;
    private const int WM_SYSKEYUP = 0x0105;
    private const int WM_MOUSEMOVE = 0x0200;
    private const int WM_LBUTTONDOWN = 0x0201;
    private const int WM_LBUTTONUP = 0x0202;
    private const int WM_LBUTTONDBLCLK = 0x0203;
    private const int WM_RBUTTONDOWN = 0x0204;
    private const int WM_RBUTTONUP = 0x0205;
    private const int WM_MBUTTONDOWN = 0x0207;
    private const int WM_MBUTTONUP = 0x0208;
    private const int WM_MOUSEWHEEL = 0x020A;
    private const int WM_MOUSEHWHEEL = 0x020E;

    private const int HTCLIENT = 1;
    private const int MA_ACTIVATE = 1;
    private const int IDC_ARROW = 32512;

    private const uint RIM_TYPEMOUSE = 0;
    private const uint RID_INPUT = 0x10000003;
    private const ushort MOUSE_MOVE_ABSOLUTE = 0x01;
    private const uint RIDEV_REMOVE = 0x00000001;

    private static readonly object ClassRegLock = new();
    private static bool _classRegistered;
    private static WndProcDelegate? _staticWndProcDelegate; // pinned so GC never collects WNDCLASSEX.lpfnWndProc!

    private readonly D3D11VideoRenderer _renderer;
    private IntPtr _hwnd;
    private IntPtr _arrowCursor;
    private bool _relativeLocked;
    private bool _cursorHidden;
    private int _clientW = 1280;
    private int _clientH = 720;
    private long _mouseEventsReceived;
    private long _keyEventsReceived;
    private float _lastNormX = -1f;
    private float _lastNormY = -1f;

    public IntPtr NativeHandle => _hwnd;
    public bool IsRelativeMouseLocked => _relativeLocked;
    public long MouseEventsReceived => Interlocked.Read(ref _mouseEventsReceived);
    public long KeyEventsReceived => Interlocked.Read(ref _keyEventsReceived);
    public float LastNormX => _lastNormX;
    public float LastNormY => _lastNormY;

    public event Action<IntPtr, int, int>? SurfaceCreated;
    public event Action<MouseAction, MouseButtonCode, short, float, float, short, short>? MouseEvent;
    public event Action<bool, ushort, ushort, bool>? RawKeyEvent; // isDown, vk, scanCode, isExtended
    public event Action<int>? SurfaceTopHoverY;
    public event Action? SurfaceClicked;

    public VideoSurfaceHwndHost(D3D11VideoRenderer renderer)
    {
        _renderer = renderer;
        _arrowCursor = LoadCursor(IntPtr.Zero, new IntPtr(IDC_ARROW));
    }

    public void FocusSurface()
    {
        if (_hwnd != IntPtr.Zero)
        {
            SetFocus(_hwnd);
        }
    }

    public void SetRelativeMouseLock(bool locked)
    {
        if (_relativeLocked == locked) return;
        _relativeLocked = locked;
        PcClientDiagLogger.Info("Input", $"RelativeMouseLock -> {locked}");

        if (_hwnd == IntPtr.Zero) return;

        if (locked)
        {
            RegisterRawMouse(_hwnd, enable: true);
            ClipToSurface();
            if (!_cursorHidden)
            {
                ShowCursor(false);
                _cursorHidden = true;
            }
        }
        else
        {
            RegisterRawMouse(_hwnd, enable: false);
            ClipCursor(IntPtr.Zero);
            if (_cursorHidden)
            {
                ShowCursor(true);
                _cursorHidden = false;
            }
        }
    }

    private static void EnsureWindowClassRegistered()
    {
        lock (ClassRegLock)
        {
            if (_classRegistered) return;
            _staticWndProcDelegate = DefWindowProcW;
            var wc = new WNDCLASSEX
            {
                cbSize = (uint)Marshal.SizeOf<WNDCLASSEX>(),
                style = CS_DBLCLKS | CS_HREDRAW | CS_VREDRAW | CS_OWNDC,
                lpfnWndProc = Marshal.GetFunctionPointerForDelegate(_staticWndProcDelegate),
                cbClsExtra = 0,
                cbWndExtra = 0,
                hInstance = GetModuleHandle(null),
                hIcon = IntPtr.Zero,
                hCursor = LoadCursor(IntPtr.Zero, new IntPtr(IDC_ARROW)),
                hbrBackground = IntPtr.Zero,
                lpszMenuName = null,
                lpszClassName = WindowClassName,
                hIconSm = IntPtr.Zero
            };
            ushort atom = RegisterClassExW(ref wc);
            int err = Marshal.GetLastWin32Error();
            if (atom != 0 || err == 1410 /* ERROR_CLASS_ALREADY_EXISTS */)
            {
                _classRegistered = true;
            }
            else
            {
                PcClientDiagLogger.Error("Surface", $"RegisterClassExW failed: win32Err={err}");
            }
        }
    }

    protected override HandleRef BuildWindowCore(HandleRef hwndParent)
    {
        EnsureWindowClassRegistered();
        GetClientRect(hwndParent.Handle, out var rc);
        _clientW = Math.Max(64, rc.Right - rc.Left);
        _clientH = Math.Max(64, rc.Bottom - rc.Top);

        _hwnd = CreateWindowExW(
            0,
            WindowClassName,
            "LanDeskVideoSurface",
            WS_CHILD | WS_VISIBLE | WS_CLIPSIBLINGS | WS_TABSTOP,
            0, 0, _clientW, _clientH,
            hwndParent.Handle,
            IntPtr.Zero,
            GetModuleHandle(null),
            IntPtr.Zero);

        if (_hwnd == IntPtr.Zero)
        {
            int err = Marshal.GetLastWin32Error();
            PcClientDiagLogger.Error("Surface", $"CreateWindowExW failed (win32Err={err}), falling back to static+SS_NOTIFY");
            const int SS_NOTIFY = 0x00000100;
            _hwnd = CreateWindowExW(
                0,
                "static",
                "",
                WS_CHILD | WS_VISIBLE | WS_CLIPSIBLINGS | SS_NOTIFY,
                0, 0, _clientW, _clientH,
                hwndParent.Handle,
                IntPtr.Zero,
                IntPtr.Zero,
                IntPtr.Zero);
        }

        PcClientDiagLogger.Info("Surface", $"Created child HWND=0x{_hwnd.ToInt64():X} size={_clientW}x{_clientH} class={WindowClassName}");
        SurfaceCreated?.Invoke(_hwnd, _clientW, _clientH);
        return new HandleRef(this, _hwnd);
    }

    protected override void DestroyWindowCore(HandleRef hwnd)
    {
        SetRelativeMouseLock(false);
        if (hwnd.Handle != IntPtr.Zero)
        {
            DestroyWindow(hwnd.Handle);
        }
        _hwnd = IntPtr.Zero;
    }

    protected override IntPtr WndProc(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        switch (msg)
        {
            case WM_NCHITTEST:
                handled = true;
                return new IntPtr(HTCLIENT);

            case WM_MOUSEACTIVATE:
                SetFocus(hwnd);
                SurfaceClicked?.Invoke();
                handled = true;
                return new IntPtr(MA_ACTIVATE);

            case WM_SIZE:
            {
                int w = unchecked((short)(lParam.ToInt64() & 0xFFFF));
                int h = unchecked((short)((lParam.ToInt64() >> 16) & 0xFFFF));
                if (w > 16 && h > 16)
                {
                    _clientW = w;
                    _clientH = h;
                    _renderer.Resize(w, h);
                    if (_relativeLocked) ClipToSurface();
                }
                break;
            }

            case WM_SETCURSOR:
            {
                if (_relativeLocked)
                {
                    SetCursor(IntPtr.Zero);
                    handled = true;
                    return new IntPtr(1);
                }
                if (_arrowCursor != IntPtr.Zero)
                {
                    SetCursor(_arrowCursor);
                    handled = true;
                    return new IntPtr(1);
                }
                break;
            }

            case WM_KEYDOWN:
            case WM_KEYUP:
            case WM_SYSKEYDOWN:
            case WM_SYSKEYUP:
            {
                bool isDown = msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN;
                ushort vk = (ushort)(wParam.ToInt64() & 0xFFFF);
                ushort scan = (ushort)((lParam.ToInt64() >> 16) & 0xFF);
                bool isExtended = (lParam.ToInt64() & (1L << 24)) != 0;
                Interlocked.Increment(ref _keyEventsReceived);
                RawKeyEvent?.Invoke(isDown, vk, scan, isExtended);
                handled = true;
                return IntPtr.Zero;
            }

            case WM_INPUT:
            {
                if (_relativeLocked)
                {
                    HandleRawMouseInput(lParam);
                    handled = true;
                    return IntPtr.Zero;
                }
                break;
            }

            case WM_MOUSEMOVE:
            {
                GetClientXY(lParam, out int x, out int y);
                SurfaceTopHoverY?.Invoke(y);
                if (!_relativeLocked)
                {
                    var (nx, ny) = MapToNormalized(x, y);
                    _lastNormX = nx;
                    _lastNormY = ny;
                    Interlocked.Increment(ref _mouseEventsReceived);
                    MouseEvent?.Invoke(MouseAction.MoveAbsolute, MouseButtonCode.None, 0, nx, ny, 0, 0);
                }
                handled = true;
                return IntPtr.Zero;
            }

            case WM_LBUTTONDOWN:
                SetFocus(hwnd);
                SurfaceClicked?.Invoke();
                EmitButton(MouseAction.ButtonDown, MouseButtonCode.Left, lParam);
                SetCapture(hwnd);
                handled = true;
                return IntPtr.Zero;

            case WM_LBUTTONUP:
                EmitButton(MouseAction.ButtonUp, MouseButtonCode.Left, lParam);
                ReleaseCapture();
                handled = true;
                return IntPtr.Zero;

            case WM_LBUTTONDBLCLK:
                SetFocus(hwnd);
                SurfaceClicked?.Invoke();
                EmitButton(MouseAction.ButtonDown, MouseButtonCode.Left, lParam);
                SetCapture(hwnd);
                handled = true;
                return IntPtr.Zero;

            case WM_RBUTTONDOWN:
                SetFocus(hwnd);
                SurfaceClicked?.Invoke();
                EmitButton(MouseAction.ButtonDown, MouseButtonCode.Right, lParam);
                handled = true;
                return IntPtr.Zero;

            case WM_RBUTTONUP:
                EmitButton(MouseAction.ButtonUp, MouseButtonCode.Right, lParam);
                handled = true;
                return IntPtr.Zero;

            case WM_MBUTTONDOWN:
                SetFocus(hwnd);
                SurfaceClicked?.Invoke();
                EmitButton(MouseAction.ButtonDown, MouseButtonCode.Middle, lParam);
                handled = true;
                return IntPtr.Zero;

            case WM_MBUTTONUP:
                EmitButton(MouseAction.ButtonUp, MouseButtonCode.Middle, lParam);
                handled = true;
                return IntPtr.Zero;

            case WM_MOUSEWHEEL:
            {
                short delta = unchecked((short)((wParam.ToInt64() >> 16) & 0xFFFF));
                Interlocked.Increment(ref _mouseEventsReceived);
                MouseEvent?.Invoke(MouseAction.WheelVertical, MouseButtonCode.None, delta, -1f, -1f, 0, 0);
                handled = true;
                return IntPtr.Zero;
            }

            case WM_MOUSEHWHEEL:
            {
                short delta = unchecked((short)((wParam.ToInt64() >> 16) & 0xFFFF));
                Interlocked.Increment(ref _mouseEventsReceived);
                MouseEvent?.Invoke(MouseAction.WheelHorizontal, MouseButtonCode.None, delta, -1f, -1f, 0, 0);
                handled = true;
                return IntPtr.Zero;
            }
        }

        return base.WndProc(hwnd, msg, wParam, lParam, ref handled);
    }

    private void EmitButton(MouseAction action, MouseButtonCode btn, IntPtr lParam)
    {
        Interlocked.Increment(ref _mouseEventsReceived);
        if (_relativeLocked)
        {
            MouseEvent?.Invoke(action, btn, 0, -1f, -1f, 0, 0);
        }
        else
        {
            GetClientXY(lParam, out int x, out int y);
            var (nx, ny) = MapToNormalized(x, y);
            _lastNormX = nx;
            _lastNormY = ny;
            MouseEvent?.Invoke(action, btn, 0, nx, ny, 0, 0);
        }
    }

    private (float nx, float ny) MapToNormalized(int x, int y)
    {
        var vp = _renderer.CurrentViewport;
        if (vp.Width <= 1f || vp.Height <= 1f)
        {
            float fx = _clientW > 1 ? Math.Clamp((float)x / _clientW, 0f, 1f) : 0.5f;
            float fy = _clientH > 1 ? Math.Clamp((float)y / _clientH, 0f, 1f) : 0.5f;
            return (fx, fy);
        }
        float nx = Math.Clamp((x - vp.Left) / vp.Width, 0f, 1f);
        float ny = Math.Clamp((y - vp.Top) / vp.Height, 0f, 1f);
        return (nx, ny);
    }

    private static void GetClientXY(IntPtr lParam, out int x, out int y)
    {
        long v = lParam.ToInt64();
        x = unchecked((short)(v & 0xFFFF));
        y = unchecked((short)((v >> 16) & 0xFFFF));
    }

    private void ClipToSurface()
    {
        if (_hwnd == IntPtr.Zero) return;
        if (GetWindowRect(_hwnd, out var rc))
        {
            if (rc.Right - rc.Left > 8 && rc.Bottom - rc.Top > 8)
            {
                rc.Left += 2;
                rc.Top += 2;
                rc.Right -= 2;
                rc.Bottom -= 2;
            }
            ClipCursor(ref rc);
        }
    }

    private void HandleRawMouseInput(IntPtr hRawInput)
    {
        uint size = 0;
        uint headerSize = (uint)Marshal.SizeOf<RAWINPUTHEADER>();
        if (GetRawInputData(hRawInput, RID_INPUT, IntPtr.Zero, ref size, headerSize) != 0 || size == 0)
            return;

        IntPtr buf = Marshal.AllocHGlobal((int)size);
        try
        {
            if (GetRawInputData(hRawInput, RID_INPUT, buf, ref size, headerSize) == size)
            {
                var header = Marshal.PtrToStructure<RAWINPUTHEADER>(buf);
                if (header.dwType == RIM_TYPEMOUSE)
                {
                    var mouse = Marshal.PtrToStructure<RAWMOUSE>(IntPtr.Add(buf, (int)headerSize));
                    if ((mouse.usFlags & MOUSE_MOVE_ABSOLUTE) == 0 && (mouse.lLastX != 0 || mouse.lLastY != 0))
                    {
                        short dx = (short)Math.Clamp(mouse.lLastX, short.MinValue, short.MaxValue);
                        short dy = (short)Math.Clamp(mouse.lLastY, short.MinValue, short.MaxValue);
                        Interlocked.Increment(ref _mouseEventsReceived);
                        MouseEvent?.Invoke(MouseAction.MoveRelative, MouseButtonCode.None, 0, -1f, -1f, dx, dy);
                    }
                }
            }
        }
        finally
        {
            Marshal.FreeHGlobal(buf);
        }
    }

    private static void RegisterRawMouse(IntPtr hwnd, bool enable)
    {
        var rid = new RAWINPUTDEVICE
        {
            usUsagePage = 0x01,
            usUsage = 0x02,
            dwFlags = enable ? 0u : RIDEV_REMOVE,
            hwndTarget = enable ? hwnd : IntPtr.Zero
        };
        RegisterRawInputDevices(new[] { rid }, 1, (uint)Marshal.SizeOf<RAWINPUTDEVICE>());
    }

    private delegate IntPtr WndProcDelegate(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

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
    private struct RAWINPUTDEVICE
    {
        public ushort usUsagePage;
        public ushort usUsage;
        public uint dwFlags;
        public IntPtr hwndTarget;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct RAWINPUTHEADER
    {
        public uint dwType;
        public uint dwSize;
        public IntPtr hDevice;
        public IntPtr wParam;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct RAWMOUSE
    {
        public ushort usFlags;
        public ushort usPad;
        public uint ulButtons;
        public uint ulRawButtons;
        public int lLastX;
        public int lLastY;
        public uint ulExtraInformation;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr GetModuleHandle(string? lpModuleName);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern ushort RegisterClassExW(ref WNDCLASSEX lpwcx);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr DefWindowProcW(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateWindowExW(
        int exStyle, string className, string windowName, int style,
        int x, int y, int width, int height,
        IntPtr hwndParent, IntPtr hMenu, IntPtr hInstance, IntPtr lpParam);

    [DllImport("user32.dll")]
    private static extern bool DestroyWindow(IntPtr hwnd);

    [DllImport("user32.dll")]
    private static extern IntPtr SetFocus(IntPtr hwnd);

    [DllImport("user32.dll")]
    private static extern bool GetClientRect(IntPtr hwnd, out RECT lpRect);

    [DllImport("user32.dll")]
    private static extern bool GetWindowRect(IntPtr hwnd, out RECT lpRect);

    [DllImport("user32.dll")]
    private static extern bool ClipCursor(ref RECT lpRect);

    [DllImport("user32.dll")]
    private static extern bool ClipCursor(IntPtr lpRect);

    [DllImport("user32.dll")]
    private static extern int ShowCursor(bool bShow);

    [DllImport("user32.dll")]
    private static extern IntPtr LoadCursor(IntPtr hInstance, IntPtr lpCursorName);

    [DllImport("user32.dll")]
    private static extern IntPtr SetCursor(IntPtr hCursor);

    [DllImport("user32.dll")]
    private static extern IntPtr SetCapture(IntPtr hwnd);

    [DllImport("user32.dll")]
    private static extern bool ReleaseCapture();

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool RegisterRawInputDevices(RAWINPUTDEVICE[] pRawInputDevices, uint uiNumDevices, uint cbSize);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern uint GetRawInputData(IntPtr hRawInput, uint uiCommand, IntPtr pData, ref uint pcbSize, uint cbSizeHeader);
}
