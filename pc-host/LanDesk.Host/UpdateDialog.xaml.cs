using System.Windows;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Host;

public partial class UpdateDialog : Window
{
    private readonly OtaManifestDto _manifest;
    private CancellationTokenSource? _downloadCts;
    private bool _downloading;

    public bool UpdateLaunched { get; private set; }

    public UpdateDialog(string currentVersion, OtaManifestDto manifest)
    {
        InitializeComponent();
        _manifest = manifest;

        TxtCurVer.Text = $"当前 v{currentVersion}";
        TxtNewVer.Text = $"最新 v{manifest.Version}";
        if (manifest.Pc != null && manifest.Pc.Size > 0)
            TxtSizeBadge.Text = $"{manifest.Pc.Size / (1024.0 * 1024.0):0.0} MB";
        TxtChangelog.Text = string.IsNullOrWhiteSpace(manifest.Changelog)
            ? "包含最新画质/帧率优化与功能改进，建议立即更新。"
            : manifest.Changelog;
    }

    private async void BtnUpdateNow_Click(object sender, RoutedEventArgs e)
    {
        if (_downloading || _manifest.Pc == null) return;
        _downloading = true;
        BtnUpdateNow.IsEnabled = false;
        BtnUpdateNow.Content = "正在下载安装包...";
        BtnLater.Content = "取消下载";
        TxtError.Visibility = Visibility.Collapsed;
        ProgressPanel.Visibility = Visibility.Visible;
        ProgressFill.Width = 0;
        TxtProgressPct.Text = "0%";

        _downloadCts = new CancellationTokenSource();
        var ct = _downloadCts.Token;

        try
        {
            var progress = new Progress<OtaDownloadProgress>(p =>
            {
                double pct = p.Percent;
                double maxW = Math.Max(100, ProgressPanel.ActualWidth);
                ProgressFill.Width = maxW * (pct / 100.0);
                TxtProgressPct.Text = $"{pct:0}%";
                string speedStr = p.BytesPerSecond >= 1024 * 1024
                    ? $"{p.BytesPerSecond / (1024.0 * 1024.0):0.0} MB/s"
                    : $"{p.BytesPerSecond / 1024.0:0} KB/s";
                string dlMb = $"{p.BytesDownloaded / (1024.0 * 1024.0):0.0}";
                string totMb = p.TotalBytes > 0 ? $"/{p.TotalBytes / (1024.0 * 1024.0):0.0} MB" : " MB";
                TxtProgressStatus.Text = $"在线下载中 · {dlMb}{totMb} ({speedStr})";
            });

            string setupPath = await OtaUpdateService.DownloadPcInstallerAsync(_manifest.Pc, progress, ct);
            TxtProgressStatus.Text = "校验通过，正在启动自动升级安装...";
            TxtProgressPct.Text = "100%";
            ProgressFill.Width = Math.Max(100, ProgressPanel.ActualWidth);

            OtaUpdateService.LaunchInstaller(setupPath);
            UpdateLaunched = true;
            DialogResult = true;
            Close();
        }
        catch (OperationCanceledException)
        {
            _downloading = false;
            BtnUpdateNow.IsEnabled = true;
            BtnUpdateNow.Content = "立即在线更新";
            BtnLater.Content = "暂不更新";
            ProgressPanel.Visibility = Visibility.Collapsed;
        }
        catch (Exception ex)
        {
            _downloading = false;
            BtnUpdateNow.IsEnabled = true;
            BtnUpdateNow.Content = "重试下载更新";
            BtnLater.Content = "暂不更新";
            TxtError.Text = $"下载更新失败：{ex.Message}";
            TxtError.Visibility = Visibility.Visible;
        }
    }

    private void BtnLater_Click(object sender, RoutedEventArgs e)
    {
        if (_downloading)
        {
            try { _downloadCts?.Cancel(); } catch { }
            return;
        }
        DialogResult = false;
        Close();
    }

    protected override void OnClosed(EventArgs e)
    {
        try { _downloadCts?.Cancel(); } catch { }
        try { _downloadCts?.Dispose(); } catch { }
        base.OnClosed(e);
    }
}
