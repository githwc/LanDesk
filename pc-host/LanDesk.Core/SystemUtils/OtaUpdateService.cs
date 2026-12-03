using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Reflection;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;
using LanDesk.Core.Protocol;

namespace LanDesk.Core.SystemUtils;

public sealed class OtaArtifactInfo
{
    [JsonPropertyName("filename")] public string Filename { get; set; } = "";
    [JsonPropertyName("url")] public string Url { get; set; } = "";
    [JsonPropertyName("size")] public long Size { get; set; }
    [JsonPropertyName("sha256")] public string Sha256 { get; set; } = "";
}

public sealed class OtaManifestDto
{
    [JsonPropertyName("version")] public string Version { get; set; } = "";
    [JsonPropertyName("versionCode")] public int VersionCode { get; set; }
    [JsonPropertyName("releasedAt")] public string ReleasedAt { get; set; } = "";
    [JsonPropertyName("changelog")] public string Changelog { get; set; } = "";
    [JsonPropertyName("pc")] public OtaArtifactInfo? Pc { get; set; }
    [JsonPropertyName("android")] public OtaArtifactInfo? Android { get; set; }
}

public readonly record struct OtaCheckResult(
    bool HasUpdate,
    string CurrentVersion,
    OtaManifestDto? Manifest,
    string? ErrorMessage);

public readonly record struct OtaDownloadProgress(
    long BytesDownloaded,
    long TotalBytes,
    double BytesPerSecond)
{
    public double Percent => TotalBytes > 0 ? Math.Clamp(BytesDownloaded * 100.0 / TotalBytes, 0, 100) : 0;
}

/// <summary>
/// Optional Self-Hosted OTA Auto-Update Client for LanDesk Windows PC Host:
/// - Queries http://&lt;self-hosted-server&gt;:&lt;port&gt;/ota/latest.json when configured (disabled when blank)
/// - Compares semantic versions cleanly (e.g., 6.3.0 > 6.2.0, 6.10.0 > 6.3.0)
/// - Downloads verified SHA-256 setup installer with live progress &amp; auto-cleans old downloads
/// - Launches Inno Setup with /SILENT /CLOSEAPPLICATIONS /RESTARTAPPLICATIONS for 1-click upgrade!
/// </summary>
public static class OtaUpdateService
{
    public static string DefaultManifestUrl =>
        string.IsNullOrWhiteSpace(ProtocolConstants.BuiltInRelayHost)
            ? ""
            : $"http://{ProtocolConstants.BuiltInRelayHost}:{ProtocolConstants.BuiltInRelayPort}/ota/latest.json";

    private static readonly HttpClient SharedHttp = new(new SocketsHttpHandler
    {
        PooledConnectionLifetime = TimeSpan.FromMinutes(2),
        ConnectTimeout = TimeSpan.FromSeconds(8)
    })
    {
        Timeout = TimeSpan.FromMinutes(10)
    };

    private static readonly JsonSerializerOptions JsonOpts = new()
    {
        PropertyNameCaseInsensitive = true
    };

    public static string GetCurrentAppVersion(Assembly? entryAssembly = null)
    {
        var asm = entryAssembly ?? Assembly.GetEntryAssembly() ?? Assembly.GetExecutingAssembly();
        var infoVer = asm.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion;
        if (!string.IsNullOrWhiteSpace(infoVer))
        {
            int plus = infoVer.IndexOf('+');
            string clean = (plus >= 0 ? infoVer[..plus] : infoVer).Trim().TrimStart('v', 'V');
            if (!string.IsNullOrWhiteSpace(clean)) return clean;
        }
        var v = asm.GetName().Version;
        return v != null ? $"{v.Major}.{v.Minor}.{Math.Max(0, v.Build)}" : "6.3.0";
    }

    public static bool IsNewerVersion(string? remoteVersion, string? currentVersion)
    {
        if (string.IsNullOrWhiteSpace(remoteVersion)) return false;
        var r = ParseVersionParts(remoteVersion);
        var c = ParseVersionParts(currentVersion ?? "0.0.0");
        int len = Math.Max(r.Length, c.Length);
        for (int i = 0; i < len; i++)
        {
            int rv = i < r.Length ? r[i] : 0;
            int cv = i < c.Length ? c[i] : 0;
            if (rv != cv) return rv > cv;
        }
        return false;
    }

    private static int[] ParseVersionParts(string raw)
    {
        string cleaned = raw.Trim().TrimStart('v', 'V');
        int dash = cleaned.IndexOfAny(new[] { '-', '+' });
        if (dash >= 0) cleaned = cleaned[..dash];
        var segs = cleaned.Split('.', StringSplitOptions.RemoveEmptyEntries);
        var nums = new int[segs.Length];
        for (int i = 0; i < segs.Length; i++)
            int.TryParse(segs[i], out nums[i]);
        return nums;
    }

    public static async Task<OtaCheckResult> CheckForUpdateAsync(
        string currentVersion,
        string? manifestUrl = null,
        CancellationToken ct = default)
    {
        string url = string.IsNullOrWhiteSpace(manifestUrl) ? DefaultManifestUrl : manifestUrl.Trim();
        if (string.IsNullOrWhiteSpace(url))
            return new OtaCheckResult(false, currentVersion, null, "未配置自建 OTA 更新服务器，请前往 GitHub Releases 获取最新版");
        try
        {
            using var reqCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            reqCts.CancelAfter(TimeSpan.FromSeconds(10));
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.CacheControl = new System.Net.Http.Headers.CacheControlHeaderValue { NoCache = true };
            using var resp = await SharedHttp.SendAsync(req, HttpCompletionOption.ResponseContentRead, reqCts.Token).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode)
            {
                return new OtaCheckResult(false, currentVersion, null, $"服务器返回 HTTP {(int)resp.StatusCode}");
            }

            string json = await resp.Content.ReadAsStringAsync(reqCts.Token).ConfigureAwait(false);
            var manifest = JsonSerializer.Deserialize<OtaManifestDto>(json, JsonOpts);
            if (manifest == null || string.IsNullOrWhiteSpace(manifest.Version) || manifest.Pc == null || string.IsNullOrWhiteSpace(manifest.Pc.Url))
            {
                return new OtaCheckResult(false, currentVersion, null, "更新清单格式无效");
            }

            bool hasUpdate = IsNewerVersion(manifest.Version, currentVersion);
            return new OtaCheckResult(hasUpdate, currentVersion, manifest, null);
        }
        catch (OperationCanceledException)
        {
            return new OtaCheckResult(false, currentVersion, null, "连接更新服务器超时");
        }
        catch (Exception ex)
        {
            return new OtaCheckResult(false, currentVersion, null, ex.Message);
        }
    }

    public static async Task<string> DownloadPcInstallerAsync(
        OtaArtifactInfo artifact,
        IProgress<OtaDownloadProgress>? progress = null,
        CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(artifact.Url))
            throw new InvalidOperationException("安装包下载地址为空");

        string safeName = Path.GetFileName(string.IsNullOrWhiteSpace(artifact.Filename) ? "LanDeskHost-Setup-Latest.exe" : artifact.Filename);
        string updateDir = Path.Combine(Path.GetTempPath(), "LanDeskUpdate");
        Directory.CreateDirectory(updateDir);

        // Clean up older downloaded setup files before fetching the newest one
        try
        {
            foreach (var old in Directory.GetFiles(updateDir, "LanDeskHost-Setup-*.exe"))
            {
                if (!string.Equals(Path.GetFileName(old), safeName, StringComparison.OrdinalIgnoreCase))
                {
                    try { File.Delete(old); } catch { }
                }
            }
        }
        catch { }

        string finalPath = Path.Combine(updateDir, safeName);
        string tmpPath = finalPath + ".downloading";
        try { if (File.Exists(tmpPath)) File.Delete(tmpPath); } catch { }

        // If already downloaded and SHA-256 matches, reuse immediately!
        if (File.Exists(finalPath) && !string.IsNullOrWhiteSpace(artifact.Sha256))
        {
            string existingHash = ComputeSha256Hex(finalPath);
            if (string.Equals(existingHash, artifact.Sha256.Trim(), StringComparison.OrdinalIgnoreCase))
            {
                long sz = new FileInfo(finalPath).Length;
                progress?.Report(new OtaDownloadProgress(sz, sz, 0));
                return finalPath;
            }
        }

        using var resp = await SharedHttp.GetAsync(artifact.Url, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
        resp.EnsureSuccessStatusCode();

        long totalBytes = resp.Content.Headers.ContentLength ?? artifact.Size;
        await using (var netStream = await resp.Content.ReadAsStreamAsync(ct).ConfigureAwait(false))
        await using (var fileStream = new FileStream(tmpPath, FileMode.Create, FileAccess.Write, FileShare.None, 65536, useAsync: true))
        {
            var buf = new byte[65536];
            long downloaded = 0;
            var sw = Stopwatch.StartNew();
            long lastReportMs = 0;
            int read;
            while ((read = await netStream.ReadAsync(buf.AsMemory(0, buf.Length), ct).ConfigureAwait(false)) > 0)
            {
                await fileStream.WriteAsync(buf.AsMemory(0, read), ct).ConfigureAwait(false);
                downloaded += read;
                long nowMs = sw.ElapsedMilliseconds;
                if (nowMs - lastReportMs >= 80 || (totalBytes > 0 && downloaded >= totalBytes))
                {
                    lastReportMs = nowMs;
                    double bps = sw.Elapsed.TotalSeconds > 0.05 ? downloaded / sw.Elapsed.TotalSeconds : 0;
                    progress?.Report(new OtaDownloadProgress(downloaded, totalBytes, bps));
                }
            }
        }

        if (!string.IsNullOrWhiteSpace(artifact.Sha256))
        {
            string actualHash = ComputeSha256Hex(tmpPath);
            if (!string.Equals(actualHash, artifact.Sha256.Trim(), StringComparison.OrdinalIgnoreCase))
            {
                try { File.Delete(tmpPath); } catch { }
                throw new InvalidOperationException("安装包 SHA-256 校验失败，请重试下载");
            }
        }

        File.Move(tmpPath, finalPath, overwrite: true);
        return finalPath;
    }

    public static void LaunchInstaller(string installerPath)
    {
        if (!File.Exists(installerPath))
            throw new FileNotFoundException("找不到已下载的安装包", installerPath);

        var psi = new ProcessStartInfo
        {
            FileName = installerPath,
            Arguments = "/SILENT /CLOSEAPPLICATIONS /RESTARTAPPLICATIONS /SP-",
            UseShellExecute = true
        };
        Process.Start(psi);
    }

    public static string ComputeSha256Hex(string filePath)
    {
        using var sha = SHA256.Create();
        using var fs = File.OpenRead(filePath);
        byte[] hash = sha.ComputeHash(fs);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }
}
