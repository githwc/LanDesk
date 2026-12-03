using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Media;

namespace LanDesk.Host;

/// <summary>
/// Click-through semi-transparent bottom-right network telemetry HUD (exact UU Remote style),
/// hosted in an owned layered Win32 window (WS_EX_TRANSPARENT | WS_EX_NOACTIVATE) so it floats
/// cleanly ABOVE the D3D11 SwapChain HwndHost with ZERO Airspace clipping and ZERO mouse capture!
/// </summary>
public sealed class ViewerTelemetryHudWindow : Window
{
    private const int GWL_EXSTYLE = -20;
    private const int WS_EX_TRANSPARENT = 0x00000020;
    private const int WS_EX_NOACTIVATE = 0x08000000;
    private const int WS_EX_TOOLWINDOW = 0x00000080;

    private readonly TextBlock _txtBody;

    public ViewerTelemetryHudWindow(Window owner)
    {
        Owner = owner;
        WindowStyle = WindowStyle.None;
        AllowsTransparency = true;
        Background = System.Windows.Media.Brushes.Transparent;
        ResizeMode = ResizeMode.NoResize;
        ShowInTaskbar = false;
        ShowActivated = false;
        Focusable = false;
        IsHitTestVisible = false;
        SizeToContent = SizeToContent.WidthAndHeight;

        _txtBody = new TextBlock
        {
            Text = "00:00:00\nLAN\n-- fps\n-- Mbps\n-- ms",
            FontFamily = new System.Windows.Media.FontFamily("Consolas"),
            FontSize = 11.5,
            LineHeight = 16,
            Foreground = new SolidColorBrush(System.Windows.Media.Color.FromRgb(235, 240, 248))
        };

        Content = new Border
        {
            Background = new SolidColorBrush(System.Windows.Media.Color.FromArgb(148, 12, 16, 24)),
            CornerRadius = new CornerRadius(7),
            Padding = new Thickness(9, 6, 11, 6),
            Child = _txtBody
        };
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        var hwnd = new WindowInteropHelper(this).Handle;
        if (hwnd != IntPtr.Zero)
        {
            int ex = GetWindowLong(hwnd, GWL_EXSTYLE);
            SetWindowLong(hwnd, GWL_EXSTYLE, ex | WS_EX_TRANSPARENT | WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW);
        }
    }

    public void UpdateText(string text)
    {
        _txtBody.Text = text;
    }

    public void RepositionOverOwner(Window owner)
    {
        if (!IsVisible || owner.WindowState == WindowState.Minimized) return;
        try
        {
            var pt = owner.PointToScreen(new System.Windows.Point(owner.ActualWidth, owner.ActualHeight));
            var src = PresentationSource.FromVisual(owner);
            double dpiX = src?.CompositionTarget?.TransformToDevice.M11 ?? 1.0;
            double dpiY = src?.CompositionTarget?.TransformToDevice.M22 ?? 1.0;

            double rightDip = pt.X / dpiX;
            double bottomDip = pt.Y / dpiY;
            double w = ActualWidth > 10 ? ActualWidth : 104;
            double h = ActualHeight > 10 ? ActualHeight : 138;

            Left = rightDip - w - 18;
            Top = bottomDip - h - 18;
        }
        catch { }
    }

    [DllImport("user32.dll")]
    private static extern int GetWindowLong(IntPtr hwnd, int index);

    [DllImport("user32.dll")]
    private static extern int SetWindowLong(IntPtr hwnd, int index, int newStyle);
}
