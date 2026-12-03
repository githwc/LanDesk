using System.IO;
using System.Text;

namespace LanDesk.Core.Client;

/// <summary>
/// Persistent PC-to-PC Remote Client diagnostic logger (%LocalAppData%\LanDesk\pc_client_diag.log).
/// Automatically records connection waterfall, auth, HWND surface creation, mouse/keyboard TX counts,
/// viewport mapping, decoded/rendered FPS, and disconnects so any issue can be diagnosed immediately.
/// </summary>
public static class PcClientDiagLogger
{
    private static readonly object FileLock = new();
    private const long MaxLogBytes = 2 * 1024 * 1024;

    public static string LogFilePath
    {
        get
        {
            string dir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "LanDesk");
            return Path.Combine(dir, "pc_client_diag.log");
        }
    }

    public static void Info(string category, string message)
    {
        WriteLine("INFO", category, message);
    }

    public static void Warn(string category, string message)
    {
        WriteLine("WARN", category, message);
    }

    public static void Error(string category, string message)
    {
        WriteLine("ERR ", category, message);
    }

    public static string ReadTailText(int maxChars = 16_000)
    {
        lock (FileLock)
        {
            try
            {
                string path = LogFilePath;
                if (!File.Exists(path)) return "(暂无 PC 互控诊断日志)";
                string all = File.ReadAllText(path, Encoding.UTF8);
                return all.Length > maxChars ? all[^maxChars..] : all;
            }
            catch (Exception ex)
            {
                return $"读取日志失败: {ex.Message}";
            }
        }
    }

    private static void WriteLine(string level, string category, string message)
    {
        lock (FileLock)
        {
            try
            {
                string path = LogFilePath;
                string? dir = Path.GetDirectoryName(path);
                if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);

                if (File.Exists(path) && new FileInfo(path).Length > MaxLogBytes)
                {
                    string prev = path + ".old";
                    try { File.Delete(prev); } catch { }
                    try { File.Move(path, prev); } catch { }
                }

                string line = $"[{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff}] [{level}] [{category}] {message}{Environment.NewLine}";
                File.AppendAllText(path, line, Encoding.UTF8);
            }
            catch { }
        }
    }
}
