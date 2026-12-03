using System.Windows;
using System.Windows.Threading;
using LanDesk.Core.Network;

namespace LanDesk.Host;

public partial class AssistApprovalWindow : Window
{
    private readonly DispatcherTimer _timer;
    private int _secondsLeft = 45;

    public AssistDecision Result { get; private set; } = new(false);

    public AssistApprovalWindow(AssistRequest req)
    {
        InitializeComponent();
        TxtRequester.Text = req.ClientName;
        TxtEndpoint.Text = $"来源地址: {req.ClientEndpoint}  ·  验证码已核验 ✓";

        _timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _timer.Tick += (_, _) =>
        {
            _secondsLeft--;
            if (_secondsLeft <= 0)
            {
                _timer.Stop();
                Result = new AssistDecision(false);
                DialogResult = false;
                Close();
            }
            else
            {
                TxtCountdown.Text = $"请在 {_secondsLeft} 秒内确认本次权限";
            }
        };
        _timer.Start();
    }

    protected override void OnClosed(EventArgs e)
    {
        _timer.Stop();
        base.OnClosed(e);
    }

    private void BtnApprove_Click(object sender, RoutedEventArgs e)
    {
        Result = new AssistDecision(
            Approved: true,
            AllowControl: ChkAllowControl.IsChecked ?? true,
            AllowAudio: ChkAllowAudio.IsChecked ?? true,
            AllowClipboard: ChkAllowClipboard.IsChecked ?? true);
        DialogResult = true;
        Close();
    }

    private void BtnViewOnly_Click(object sender, RoutedEventArgs e)
    {
        Result = new AssistDecision(
            Approved: true,
            AllowControl: false,
            AllowAudio: ChkAllowAudio.IsChecked ?? true,
            AllowClipboard: false);
        DialogResult = true;
        Close();
    }

    private void BtnReject_Click(object sender, RoutedEventArgs e)
    {
        Result = new AssistDecision(false);
        DialogResult = false;
        Close();
    }
}
