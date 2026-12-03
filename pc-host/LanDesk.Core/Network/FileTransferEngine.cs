using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.IO;
using System.Text;
using System.Text.Json;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Core.Network;

public sealed class FileEntryDto
{
    public string Name { get; set; } = string.Empty;
    public string FullPath { get; set; } = string.Empty;
    public bool IsDir { get; set; }
    public long Size { get; set; }
    public long ModifiedMs { get; set; }
}

public sealed class FileListReqDto
{
    public string Path { get; set; } = string.Empty;
}

public sealed class FileListRespDto
{
    public string Path { get; set; } = string.Empty;
    public string ParentPath { get; set; } = string.Empty;
    public List<FileEntryDto> Entries { get; set; } = new();
    public string? Error { get; set; }
}

public sealed class FileOfferDto
{
    public string TransferId { get; set; } = string.Empty;
    public string Direction { get; set; } = "upload"; // "upload" (phone->pc) or "download" (pc->phone)
    public string FileName { get; set; } = string.Empty;
    public string RemotePath { get; set; } = string.Empty; // dest folder (upload) or full source file path (download)
    public long TotalSize { get; set; }
    public string ConflictPolicy { get; set; } = "rename"; // "rename" | "overwrite" | "skip" | "resume"
}

public sealed class FileAcceptDto
{
    public string TransferId { get; set; } = string.Empty;
    public bool Accepted { get; set; }
    public long ResumeOffset { get; set; }
    public long TotalSize { get; set; }
    public string ResolvedName { get; set; } = string.Empty;
    public string? Reason { get; set; }
}

public sealed class FileCompleteDto
{
    public string TransferId { get; set; } = string.Empty;
    public long TotalBytes { get; set; }
    public string SavedPath { get; set; } = string.Empty;
}

public sealed class FileControlDto
{
    public string TransferId { get; set; } = string.Empty;
    public string Action { get; set; } = string.Empty; // "pause" | "resume" | "cancel" | "error"
    public string? Message { get; set; }
}

/// <summary>
/// Bidirectional chunked file transfer engine supporting batch transfers,
/// real-time progress, pause/resume, cancel, .landesk.part resumable checkpoints,
/// and same-name conflict policies (rename / overwrite / skip / resume).
/// </summary>
public sealed class FileTransferEngine : IDisposable
{
    private sealed class IncomingTransfer : IDisposable
    {
        public string TransferId { get; init; } = "";
        public string PartPath { get; init; } = "";
        public string FinalPath { get; init; } = "";
        public long TotalSize { get; init; }
        public FileStream? Stream { get; set; }
        public long ReceivedBytes { get; set; }
        public bool Paused { get; set; }
        public void Dispose() { try { Stream?.Dispose(); } catch { } Stream = null; }
    }

    private sealed class OutgoingTransfer : IDisposable
    {
        public string TransferId { get; init; } = "";
        public string SourcePath { get; init; } = "";
        public long TotalSize { get; init; }
        public volatile bool Paused;
        public volatile bool Cancelled;
        public ManualResetEventSlim ResumeGate { get; } = new(true);
        public void Dispose() { try { ResumeGate.Dispose(); } catch { } }
    }

    private readonly Func<PacketType, byte[], Task<bool>> _sendPacket;
    private readonly Action<string> _log;
    private readonly ConcurrentDictionary<string, IncomingTransfer> _incoming = new();
    private readonly ConcurrentDictionary<string, OutgoingTransfer> _outgoing = new();
    private readonly CancellationTokenSource _cts = new();

    private readonly string? _customReceiveFolder;

    public static string DefaultReceiveFolder
    {
        get
        {
            string? profile = DesktopSwitchHelper.GetActiveUserProfileDirectory();
            string baseDir = !string.IsNullOrWhiteSpace(profile)
                ? profile
                : Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            return Path.Combine(baseDir, "Downloads", "LanDesk");
        }
    }

    public string EffectiveReceiveFolder =>
        !string.IsNullOrWhiteSpace(_customReceiveFolder) ? _customReceiveFolder : DefaultReceiveFolder;

    public FileTransferEngine(Func<PacketType, byte[], Task<bool>> sendPacket, Action<string> log, string? customReceiveFolder = null)
    {
        _sendPacket = sendPacket;
        _log = log;
        _customReceiveFolder = customReceiveFolder;
    }

    public async Task HandlePacketAsync(PacketFrame pkt)
    {
        switch (pkt.Type)
        {
            case PacketType.FileListReq:
                await HandleListRequestAsync(pkt.Payload).ConfigureAwait(false);
                break;
            case PacketType.FileOffer:
                await HandleFileOfferAsync(pkt.Payload).ConfigureAwait(false);
                break;
            case PacketType.FileAccept:
                HandleFileAccept(pkt.Payload);
                break;
            case PacketType.FileChunk:
                HandleFileChunk(pkt.Payload);
                break;
            case PacketType.FileComplete:
                await HandleFileCompleteAsync(pkt.Payload).ConfigureAwait(false);
                break;
            case PacketType.FileControl:
                HandleFileControl(pkt.Payload);
                break;
        }
    }

    private async Task HandleListRequestAsync(byte[] payload)
    {
        var req = PacketCodec.DeserializeJson<FileListReqDto>(payload) ?? new FileListReqDto();
        var resp = new FileListRespDto { Path = req.Path ?? "" };

        try
        {
            if (string.IsNullOrWhiteSpace(req.Path))
            {
                // Quick Access roots: Desktop, Downloads, Documents, LanDesk folder, and all ready drives
                void addSpecial(string label, string dir)
                {
                    if (Directory.Exists(dir))
                        resp.Entries.Add(new FileEntryDto { Name = label, FullPath = dir, IsDir = true });
                }

                string userProf = DesktopSwitchHelper.GetActiveUserProfileDirectory()
                    ?? Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
                Directory.CreateDirectory(EffectiveReceiveFolder);
                addSpecial("📁 LanDesk 接收目录", EffectiveReceiveFolder);
                addSpecial("🖥️ 桌面", Path.Combine(userProf, "Desktop"));
                addSpecial("⬇️ 下载", Path.Combine(userProf, "Downloads"));
                addSpecial("📄 文档", Path.Combine(userProf, "Documents"));

                foreach (var drv in DriveInfo.GetDrives().Where(d => d.IsReady))
                {
                    string lbl = string.IsNullOrWhiteSpace(drv.VolumeLabel) ? $"磁盘 {drv.Name}" : $"{drv.VolumeLabel} ({drv.Name})";
                    resp.Entries.Add(new FileEntryDto { Name = $"💽 {lbl}", FullPath = drv.RootDirectory.FullName, IsDir = true, Size = drv.TotalSize });
                }
            }
            else
            {
                var di = new DirectoryInfo(req.Path);
                if (!di.Exists)
                {
                    resp.Error = "目录不存在";
                }
                else
                {
                    resp.Path = di.FullName;
                    resp.ParentPath = di.Parent?.FullName ?? "";

                    foreach (var d in di.EnumerateDirectories().OrderBy(x => x.Name).Take(200))
                    {
                        try
                        {
                            resp.Entries.Add(new FileEntryDto
                            {
                                Name = d.Name,
                                FullPath = d.FullName,
                                IsDir = true,
                                ModifiedMs = new DateTimeOffset(d.LastWriteTimeUtc).ToUnixTimeMilliseconds()
                            });
                        }
                        catch { }
                    }
                    foreach (var f in di.EnumerateFiles().OrderBy(x => x.Name).Take(300))
                    {
                        try
                        {
                            resp.Entries.Add(new FileEntryDto
                            {
                                Name = f.Name,
                                FullPath = f.FullName,
                                IsDir = false,
                                Size = f.Length,
                                ModifiedMs = new DateTimeOffset(f.LastWriteTimeUtc).ToUnixTimeMilliseconds()
                            });
                        }
                        catch { }
                    }
                }
            }
        }
        catch (Exception ex)
        {
            resp.Error = ex.Message;
        }

        var jsonBytes = JsonSerializer.SerializeToUtf8Bytes(resp, PacketCodec.JsonOptions);
        await _sendPacket(PacketType.FileListResp, jsonBytes).ConfigureAwait(false);
    }

    private async Task HandleFileOfferAsync(byte[] payload)
    {
        var offer = PacketCodec.DeserializeJson<FileOfferDto>(payload);
        if (offer == null || string.IsNullOrWhiteSpace(offer.TransferId)) return;

        // Direction == "download" means phone asks PC to SEND a PC file to phone!
        if (string.Equals(offer.Direction, "download", StringComparison.OrdinalIgnoreCase))
        {
            await StartSendFileToPhoneAsync(offer).ConfigureAwait(false);
            return;
        }

        // Direction == "upload" means phone wants to UPLOAD a file to PC!
        try
        {
            string destDir = string.IsNullOrWhiteSpace(offer.RemotePath) ? EffectiveReceiveFolder : offer.RemotePath;
            Directory.CreateDirectory(destDir);

            string safeName = SanitizeFileName(offer.FileName);
            string finalPath = Path.Combine(destDir, safeName);
            string partPath = finalPath + ".landesk.part";
            long resumeOffset = 0;

            string policy = (offer.ConflictPolicy ?? "rename").ToLowerInvariant();
            if (policy == "resume" && File.Exists(partPath))
            {
                resumeOffset = Math.Min(new FileInfo(partPath).Length, offer.TotalSize);
            }
            else if (File.Exists(finalPath))
            {
                if (policy == "skip")
                {
                    await SendJsonAsync(PacketType.FileAccept, new FileAcceptDto
                    {
                        TransferId = offer.TransferId,
                        Accepted = false,
                        ResolvedName = safeName,
                        Reason = "同名文件已跳过"
                    }).ConfigureAwait(false);
                    return;
                }
                else if (policy == "rename" || policy == "resume")
                {
                    finalPath = MakeUniqueFilePath(destDir, safeName);
                    safeName = Path.GetFileName(finalPath);
                    partPath = finalPath + ".landesk.part";
                    if (policy == "resume" && File.Exists(partPath))
                        resumeOffset = Math.Min(new FileInfo(partPath).Length, offer.TotalSize);
                }
                // policy == "overwrite": overwrite finalPath on completion
            }

            var fs = new FileStream(partPath, FileMode.OpenOrCreate, FileAccess.Write, FileShare.Read);
            fs.SetLength(resumeOffset);
            fs.Seek(resumeOffset, SeekOrigin.Begin);

            var inc = new IncomingTransfer
            {
                TransferId = offer.TransferId,
                PartPath = partPath,
                FinalPath = finalPath,
                TotalSize = offer.TotalSize,
                Stream = fs,
                ReceivedBytes = resumeOffset
            };
            _incoming[offer.TransferId] = inc;

            await SendJsonAsync(PacketType.FileAccept, new FileAcceptDto
            {
                TransferId = offer.TransferId,
                Accepted = true,
                ResumeOffset = resumeOffset,
                TotalSize = offer.TotalSize,
                ResolvedName = safeName
            }).ConfigureAwait(false);

            _log($"[{DateTime.Now:HH:mm:ss}] 开始接收手机文件: {safeName} ({offer.TotalSize / 1024} KB, 续传起点 {resumeOffset / 1024} KB)");
        }
        catch (Exception ex)
        {
            await SendJsonAsync(PacketType.FileAccept, new FileAcceptDto
            {
                TransferId = offer.TransferId,
                Accepted = false,
                Reason = $"无法创建目标文件: {ex.Message}"
            }).ConfigureAwait(false);
        }
    }

    private async Task StartSendFileToPhoneAsync(FileOfferDto offer)
    {
        if (string.IsNullOrWhiteSpace(offer.RemotePath) || !File.Exists(offer.RemotePath))
        {
            await SendJsonAsync(PacketType.FileAccept, new FileAcceptDto
            {
                TransferId = offer.TransferId,
                Accepted = false,
                Reason = "电脑端找不到该文件"
            }).ConfigureAwait(false);
            return;
        }

        var fi = new FileInfo(offer.RemotePath);
        long startOffset = Math.Clamp(offer.TotalSize, 0, fi.Length); // Client passes its resumeOffset in offer.TotalSize for download!

        var outTx = new OutgoingTransfer
        {
            TransferId = offer.TransferId,
            SourcePath = fi.FullName,
            TotalSize = fi.Length
        };
        _outgoing[offer.TransferId] = outTx;

        await SendJsonAsync(PacketType.FileAccept, new FileAcceptDto
        {
            TransferId = offer.TransferId,
            Accepted = true,
            ResumeOffset = startOffset,
            TotalSize = fi.Length,
            ResolvedName = fi.Name
        }).ConfigureAwait(false);

        _log($"[{DateTime.Now:HH:mm:ss}] 开始向手机发送电脑文件: {fi.Name} ({fi.Length / 1024} KB, 起点 {startOffset / 1024} KB)");

        _ = Task.Run(async () =>
        {
            try
            {
                byte[] idBytes = Encoding.UTF8.GetBytes(outTx.TransferId);
                byte[] chunkBuf = new byte[64 * 1024];
                using var fs = new FileStream(outTx.SourcePath, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
                fs.Seek(startOffset, SeekOrigin.Begin);
                long offset = startOffset;

                while (!_cts.IsCancellationRequested && !outTx.Cancelled)
                {
                    if (outTx.Paused)
                    {
                        outTx.ResumeGate.Wait(_cts.Token);
                        if (outTx.Cancelled) break;
                    }

                    int read = await fs.ReadAsync(chunkBuf, 0, chunkBuf.Length, _cts.Token).ConfigureAwait(false);
                    if (read <= 0) break;

                    var packetPayload = BuildChunkPayload(idBytes, offset, chunkBuf.AsSpan(0, read));
                    bool ok = await _sendPacket(PacketType.FileChunk, packetPayload).ConfigureAwait(false);
                    if (!ok) break;
                    offset += read;
                }

                if (!outTx.Cancelled && offset >= fi.Length)
                {
                    await SendJsonAsync(PacketType.FileComplete, new FileCompleteDto
                    {
                        TransferId = outTx.TransferId,
                        TotalBytes = offset,
                        SavedPath = fi.Name
                    }).ConfigureAwait(false);
                    _log($"[{DateTime.Now:HH:mm:ss}] 电脑文件发送完成: {fi.Name}");
                }
            }
            catch (Exception ex)
            {
                await SendJsonAsync(PacketType.FileControl, new FileControlDto
                {
                    TransferId = outTx.TransferId,
                    Action = "error",
                    Message = ex.Message
                }).ConfigureAwait(false);
            }
            finally
            {
                if (_outgoing.TryRemove(outTx.TransferId, out var rem)) rem.Dispose();
            }
        });
    }

    private void HandleFileAccept(byte[] payload)
    {
        // Reserved if host initiates transfers directly
    }

    private void HandleFileChunk(byte[] payload)
    {
        if (payload.Length < 10) return;
        int idLen = BinaryPrimitives.ReadUInt16BigEndian(payload.AsSpan(0, 2));
        if (payload.Length < 2 + idLen + 8) return;

        string transferId = Encoding.UTF8.GetString(payload, 2, idLen);
        long offset = BinaryPrimitives.ReadInt64BigEndian(payload.AsSpan(2 + idLen, 8));
        int dataStart = 2 + idLen + 8;
        int dataLen = payload.Length - dataStart;

        if (_incoming.TryGetValue(transferId, out var inc) && inc.Stream != null && !inc.Paused)
        {
            if (inc.Stream.Position != offset)
                inc.Stream.Seek(offset, SeekOrigin.Begin);
            inc.Stream.Write(payload, dataStart, dataLen);
            inc.ReceivedBytes = Math.Max(inc.ReceivedBytes, offset + dataLen);
        }
    }

    private async Task HandleFileCompleteAsync(byte[] payload)
    {
        var comp = PacketCodec.DeserializeJson<FileCompleteDto>(payload);
        if (comp == null || !_incoming.TryRemove(comp.TransferId, out var inc)) return;

        try
        {
            inc.Stream?.Flush();
            inc.Dispose();
            File.Move(inc.PartPath, inc.FinalPath, overwrite: true);

            await SendJsonAsync(PacketType.FileComplete, new FileCompleteDto
            {
                TransferId = comp.TransferId,
                TotalBytes = inc.ReceivedBytes,
                SavedPath = inc.FinalPath
            }).ConfigureAwait(false);
            _log($"[{DateTime.Now:HH:mm:ss}] 手机文件接收完成: {inc.FinalPath}");
        }
        catch (Exception ex)
        {
            await SendJsonAsync(PacketType.FileControl, new FileControlDto
            {
                TransferId = comp.TransferId,
                Action = "error",
                Message = ex.Message
            }).ConfigureAwait(false);
        }
    }

    private void HandleFileControl(byte[] payload)
    {
        var ctrl = PacketCodec.DeserializeJson<FileControlDto>(payload);
        if (ctrl == null || string.IsNullOrWhiteSpace(ctrl.TransferId)) return;

        string act = (ctrl.Action ?? "").ToLowerInvariant();
        if (_outgoing.TryGetValue(ctrl.TransferId, out var outTx))
        {
            if (act == "pause") { outTx.Paused = true; outTx.ResumeGate.Reset(); }
            else if (act == "resume") { outTx.Paused = false; outTx.ResumeGate.Set(); }
            else if (act == "cancel") { outTx.Cancelled = true; outTx.Paused = false; outTx.ResumeGate.Set(); }
        }

        if (_incoming.TryGetValue(ctrl.TransferId, out var inc))
        {
            if (act == "pause") { inc.Paused = true; inc.Stream?.Flush(); }
            else if (act == "resume") { inc.Paused = false; }
            else if (act == "cancel")
            {
                if (_incoming.TryRemove(ctrl.TransferId, out var removed))
                {
                    removed.Dispose();
                    // Keep .landesk.part if user wants resume later, or delete on explicit cancel
                    try { if (File.Exists(removed.PartPath)) File.Delete(removed.PartPath); } catch { }
                    _log($"[{DateTime.Now:HH:mm:ss}] 文件传输已取消: {Path.GetFileName(removed.FinalPath)}");
                }
            }
        }
    }

    public static byte[] BuildChunkPayload(byte[] idBytes, long offset, ReadOnlySpan<byte> data)
    {
        var buf = new byte[2 + idBytes.Length + 8 + data.Length];
        BinaryPrimitives.WriteUInt16BigEndian(buf.AsSpan(0, 2), (ushort)idBytes.Length);
        Buffer.BlockCopy(idBytes, 0, buf, 2, idBytes.Length);
        BinaryPrimitives.WriteInt64BigEndian(buf.AsSpan(2 + idBytes.Length, 8), offset);
        data.CopyTo(buf.AsSpan(2 + idBytes.Length + 8));
        return buf;
    }

    private Task<bool> SendJsonAsync<T>(PacketType type, T obj)
    {
        var bytes = JsonSerializer.SerializeToUtf8Bytes(obj, PacketCodec.JsonOptions);
        return _sendPacket(type, bytes);
    }

    private static string SanitizeFileName(string name)
    {
        var baseName = Path.GetFileName(name ?? "file.bin");
        foreach (char c in Path.GetInvalidFileNameChars())
            baseName = baseName.Replace(c, '_');
        return string.IsNullOrWhiteSpace(baseName) ? "file.bin" : baseName;
    }

    private static string MakeUniqueFilePath(string dir, string fileName)
    {
        string stem = Path.GetFileNameWithoutExtension(fileName);
        string ext = Path.GetExtension(fileName);
        for (int i = 1; i < 1000; i++)
        {
            string candidate = Path.Combine(dir, $"{stem} ({i}){ext}");
            if (!File.Exists(candidate)) return candidate;
        }
        return Path.Combine(dir, $"{stem}_{Guid.NewGuid():N}{ext}");
    }

    public void Dispose()
    {
        try { _cts.Cancel(); } catch { }
        foreach (var kv in _outgoing) { kv.Value.Cancelled = true; kv.Value.ResumeGate.Set(); kv.Value.Dispose(); }
        _outgoing.Clear();
        foreach (var kv in _incoming) kv.Value.Dispose();
        _incoming.Clear();
        _cts.Dispose();
    }
}
