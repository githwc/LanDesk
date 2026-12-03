using LanDesk.Core.Input;

namespace LanDesk.Core.SystemUtils;

/// <summary>
/// Safe, anti-lockout Windows Lock Screen Auto-Unlock Coordinator:
/// - Automatically runs when an authenticated personal remote session connects while Windows is on the Lock Screen
///   (Winlogon + LogonUI.exe, NEVER on UAC consent.exe!).
/// - Supports BOTH PC-saved DPAPI-encrypted password (HostSettings) AND phone-supplied personal password.
/// - Anti-lockout safety: at most 1 automatic attempt per lock-screen episode (resets automatically once Windows
///   returns to the unlocked Default desktop, or when the user explicitly triggers a manual retry / new password).
/// </summary>
public sealed class AutoUnlockController
{
    private readonly object _lock = new();
    private bool _attemptedOnCurrentLock;
    private long _lastAttemptTickMs;
    private bool _inProgress;

    public void NotifyDesktopUnlocked()
    {
        lock (_lock)
        {
            _attemptedOnCurrentLock = false;
        }
    }

    public async Task<(bool attempted, bool unlocked, string? notice)> TryUnlockIfLockedAsync(
        Win32InputInjector input,
        string? password,
        bool isManualRetry,
        Action<string>? log = null,
        CancellationToken ct = default)
    {
        if (string.IsNullOrEmpty(password))
            return (false, false, null);

        if (!DesktopSwitchHelper.IsWindowsLockScreenActive())
        {
            if (!DesktopSwitchHelper.IsCurrentlyOnSecureDesktop())
                NotifyDesktopUnlocked();
            return (false, false, null);
        }

        lock (_lock)
        {
            if (_inProgress) return (false, false, null);
            long now = Environment.TickCount64;
            if (!isManualRetry && _attemptedOnCurrentLock)
                return (false, false, null);
            if (isManualRetry && now - _lastAttemptTickMs < 2500)
                return (false, false, null);

            _inProgress = true;
            _attemptedOnCurrentLock = true;
            _lastAttemptTickMs = now;
        }

        try
        {
            log?.Invoke("检测到 Windows 锁屏界面，正在自动输入密码进入桌面...");
            bool ok = await input.TryTypeLockScreenPasswordAsync(password, ct).ConfigureAwait(false);
            if (ok)
            {
                NotifyDesktopUnlocked();
                log?.Invoke("已自动输入 Windows 锁屏密码并进入桌面");
                return (true, true, "已自动输入电脑锁屏密码并进入桌面");
            }
            log?.Invoke("已尝试自动输入锁屏密码，请确认 Windows 密码或 PIN 是否正确");
            return (true, false, "自动解锁未进入桌面，请核对锁屏密码/PIN 或手动输入");
        }
        finally
        {
            lock (_lock) _inProgress = false;
        }
    }
}
