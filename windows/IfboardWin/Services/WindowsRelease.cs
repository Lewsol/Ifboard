using System.IO;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text.Json;

namespace IfboardWin.Services;

public sealed record WindowsRelease(Version Version, string Tag, string Notes, long Size, string? Digest)
{
    internal static readonly string DownloadDir = Path.Combine(Paths.IfboardDataDir, "updates");
    public string Summary => $"新版本 v{Version}（当前 v{Paths.AppVersion}）";
    internal string Page => $"{WebDavService.ProjectHomeUrl}/releases/tag/{Uri.EscapeDataString(Tag)}";
    internal bool CanDownload => Size > 0 && Digest is { Length: 71 } &&
        Digest.StartsWith("sha256:", StringComparison.Ordinal) && Digest.Skip(7).All(Uri.IsHexDigit);

    internal static WindowsRelease? Latest(JsonElement releases, Version current)
    {
        WindowsRelease? best = null;
        foreach (var release in releases.EnumerateArray())
        {
            if (release.TryGetProperty("draft", out var draft) && draft.GetBoolean() ||
                release.TryGetProperty("prerelease", out var pre) && pre.GetBoolean() ||
                !release.TryGetProperty("assets", out var assets)) continue;

            var tag = release.GetProperty("tag_name").GetString()!;
            if (!Version.TryParse(tag.TrimStart('v', 'V').Split('-', '+')[0], out var version) ||
                version <= (best?.Version ?? current)) continue;

            foreach (var asset in assets.EnumerateArray())
            {
                if (asset.GetProperty("name").GetString() != $"Ifboard-Windows-Setup-{version}.exe") continue;

                best = new WindowsRelease(version, tag,
                    release.TryGetProperty("body", out var body) ? body.GetString() ?? "" : "",
                    asset.TryGetProperty("size", out var size) ? size.GetInt64() : 0,
                    asset.TryGetProperty("digest", out var digest) ? digest.GetString() : null);
                break;
            }
        }
        return best;
    }

    // 安装程序启动后仍要读取自身。下次启动时再清理，跳过仍被占用的文件。
    internal static void CleanDownloads()
    {
        if (!Directory.Exists(DownloadDir)) return;
        try
        {
            foreach (var file in Directory.EnumerateFiles(DownloadDir, "Ifboard-Setup-*.exe"))
                File.Delete(file);
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    internal async Task DownloadAndLaunchAsync(HttpClient http, string directory, IProgress<long> progress,
        Action<string> launch, CancellationToken ct)
    {
        if (!CanDownload) throw new InvalidDataException("发布页未提供有效的文件大小或 SHA-256，无法安全更新。");

        var url = $"{WebDavService.ProjectHomeUrl}/releases/download/{Uri.EscapeDataString(Tag)}/Ifboard-Windows-Setup-{Version}.exe";
        using var response = await http.GetAsync(url, HttpCompletionOption.ResponseHeadersRead, ct);
        response.EnsureSuccessStatusCode();
        await using var input = await response.Content.ReadAsStreamAsync(ct);

        Directory.CreateDirectory(directory);
        var path = Path.Combine(directory, $"Ifboard-Setup-{Guid.NewGuid():N}.exe");
        try
        {
            await using (var output = new FileStream(path, FileMode.CreateNew, FileAccess.Write, FileShare.None, 65536, true))
            {
                var buffer = new byte[65536];
                long done = 0;
                int count;
                while ((count = await input.ReadAsync(buffer, ct)) > 0)
                {
                    done += count;
                    if (done > Size) throw new InvalidDataException("安装包大小超出预期，已停止下载。");

                    await output.WriteAsync(buffer.AsMemory(0, count), ct);
                    progress.Report(done);
                }
            }

            // 从磁盘校验，直到安装程序启动前都不允许其他进程改写或替换文件。
            using var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 65536, true);
            if (file.Length != Size) throw new InvalidDataException("安装包未下载完整，请重试。");

            var hash = await SHA256.HashDataAsync(file, ct);
            if (!Convert.ToHexString(hash).Equals(Digest![7..], StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException("安装包 SHA-256 校验失败，已取消安装。");

            ct.ThrowIfCancellationRequested();
            launch(path);
        }
        catch
        {
            File.Delete(path);
            throw;
        }
    }
}
