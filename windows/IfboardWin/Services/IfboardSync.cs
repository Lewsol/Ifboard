using System.IO;
using System.Net;
using System.Net.Http;
using System.Runtime.InteropServices;
using System.Text.Json;
using IfboardWin.Models;

namespace IfboardWin.Services;

public static class IfboardSync
{
    public const string ProjectHomeUrl = "https://github.com/Lewsol/Ifboard";

    public const string DefaultAppReleaseApi =
        "https://api.github.com/repos/Lewsol/Ifboard/releases?per_page=10";

    #region DPAPI Credential Storage

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DATA_BLOB
    {
        public int cbData;
        public nint pbData;
    }

    [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool CryptProtectData(
        ref DATA_BLOB pDataIn,
        string? szDataDescr,
        nint pOptionalEntropy,
        nint pvReserved,
        nint pPromptStruct,
        int dwFlags,
        ref DATA_BLOB pDataOut
    );

    [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool CryptUnprotectData(
        ref DATA_BLOB pDataIn,
        nint ppszDataDescr,
        nint pOptionalEntropy,
        nint pvReserved,
        nint pPromptStruct,
        int dwFlags,
        ref DATA_BLOB pDataOut
    );

    [DllImport("kernel32.dll")]
    private static extern nint LocalFree(nint hMem);

    internal static byte[] DpapiProtect(byte[] plain)
    {
        var inBlob = new DATA_BLOB();
        var outBlob = new DATA_BLOB();
        var inPtr = Marshal.AllocHGlobal(plain.Length);
        try
        {
            Marshal.Copy(plain, 0, inPtr, plain.Length);
            inBlob.cbData = plain.Length;
            inBlob.pbData = inPtr;

            if (!CryptProtectData(ref inBlob, "IfboardWebDav", nint.Zero, nint.Zero, nint.Zero, 0x1, ref outBlob))
                throw new InvalidOperationException($"DPAPI 加密失败: 0x{Marshal.GetLastWin32Error():X}");

            var result = new byte[outBlob.cbData];
            Marshal.Copy(outBlob.pbData, result, 0, result.Length);
            return result;
        }
        finally
        {
            Marshal.FreeHGlobal(inPtr);
            if (outBlob.pbData != nint.Zero) LocalFree(outBlob.pbData);
        }
    }

    internal static byte[] DpapiUnprotect(byte[] cipher)
    {
        var inBlob = new DATA_BLOB();
        var outBlob = new DATA_BLOB();
        var inPtr = Marshal.AllocHGlobal(cipher.Length);
        try
        {
            Marshal.Copy(cipher, 0, inPtr, cipher.Length);
            inBlob.cbData = cipher.Length;
            inBlob.pbData = inPtr;

            if (!CryptUnprotectData(ref inBlob, nint.Zero, nint.Zero, nint.Zero, nint.Zero, 0x1, ref outBlob))
                throw new InvalidOperationException($"DPAPI 解密失败: 0x{Marshal.GetLastWin32Error():X}");

            var result = new byte[outBlob.cbData];
            Marshal.Copy(outBlob.pbData, result, 0, result.Length);
            return result;
        }
        finally
        {
            Marshal.FreeHGlobal(inPtr);
            if (outBlob.pbData != nint.Zero) LocalFree(outBlob.pbData);
        }
    }

    #endregion

    private static string CloudSettingsStateFile(CloudStore cloud) => Path.Combine(Paths.IfboardDataDir, cloud.SettingsStateName);

    /// <summary>清空全部本机同步进度记录（用于导入备份后防止旧数据静默覆盖云端）</summary>
    public static void ClearSyncProgress(string? dataDir = null)
    {
        var dir = dataDir ?? Paths.IfboardDataDir;
        var names = new[] { "settings_sync_state.json", "settings_sync_state_cf.json", "settings_sync_state_od.json" };
        foreach (var p in names.Select(name => Path.Combine(dir, name))
                     .Concat(Directory.EnumerateFiles(dir, "settings_sync_state_self_*")))
        {
            try { if (File.Exists(p)) File.Delete(p); } catch { }
        }
    }

    /// <summary>仅向当前选中的中继同步词库与设置。成功后才记录同步时间。</summary>
    public static async Task<SyncResult> SyncUserDbAsync(
        IProgress<string>? progress = null,
        CancellationToken ct = default,
        SettingsSyncEngine.ConflictStrategy strategy = SettingsSyncEngine.ConflictStrategy.Default)
    {
        using var cloud = CloudStore.TryCreate()
            ?? throw new InvalidOperationException("请先配置中继地址并完成配对。");

        var res = await SyncWithStoreAsync(cloud, CloudSettingsStateFile(cloud), cloud.Label, progress, ct, strategy);
        var latest = AppSettingsService.Load();
        latest.LastSyncVia = cloud.Label;
        latest.LastSyncAppVersion = typeof(Paths).Assembly.GetName().Version?.ToString() ?? "";
        latest.LastSyncUnixMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        AppSettingsService.Save(latest);

        await SyncDevices.RecordAsync(cloud, ct);
        return res with { Via = cloud.Label };
    }

    /// <summary>和放在内存里的「云端」同步一次：手机和电脑配对后搬词库、短语用（见 <see cref="MoveSettings"/>），不影响平时同步的进度</summary>
    internal static async Task ExchangeAsync(SettingsSyncEngine.IRemoteStore store, CancellationToken ct)
    {
        var state = Path.Combine(Path.GetTempPath(), $"ifb-move-{Guid.NewGuid():N}.json");
        try { await SyncWithStoreAsync(store, state, "", null, ct); }
        finally { File.Delete(state); }
    }

    /// <summary>中继同步和配对后搬设置共用的词库与设置合并流程。</summary>
    private static async Task<SyncResult> SyncWithStoreAsync(
        SettingsSyncEngine.IRemoteStore store,
        string settingsStateFile,
        string via,
        IProgress<string>? progress,
        CancellationToken ct,
        SettingsSyncEngine.ConflictStrategy strategy = SettingsSyncEngine.ConflictStrategy.Default)
    {
        var cloud = store as CloudStore;

        progress?.Report("1/5 正在导出本地词频快照...");
        Directory.CreateDirectory(GetSyncRoot());
        var preSyncCode = await RimeProcessService.SyncAsync();
        if (preSyncCode != 0)
            throw new InvalidOperationException($"本地词库导出失败（返回码 {preSyncCode}）。");

        var syncRoot = GetSyncRoot();
        var deviceId = ResolveDeviceId(syncRoot);
        var localDeviceDir = Path.Combine(syncRoot, deviceId);
        Directory.CreateDirectory(localDeviceDir);
        await store.EnsureDirAsync(deviceId, ct);

        progress?.Report("2/5 正在扫描并拉取其他设备词库...");
        var otherDevices = new List<string>();
        int downloaded = 0;
        foreach (var dev in await store.ListDirsAsync("", ct))
        {
            // 跳过本机目录及下划线开头的系统配置快照目录（如 _pc_profile）
            if (string.Equals(dev, deviceId, StringComparison.Ordinal)) continue;
            if (dev.StartsWith("_", StringComparison.Ordinal) || dev.StartsWith(".", StringComparison.Ordinal)) continue;
            otherDevices.Add(dev);
            var targetLocalDir = Path.Combine(syncRoot, dev);
            foreach (var name in await store.ListNamesAsync(dev, ct))
            {
                if (!name.EndsWith(".userdb.txt", StringComparison.OrdinalIgnoreCase)) continue;
                var localPath = Path.Combine(targetLocalDir, name);
                if (cloud != null && File.Exists(localPath) &&
                    (await cloud.EntryAsync($"{dev}/{name}", ct))?.Sha256 == CloudStore.Sha256Hex(await File.ReadAllBytesAsync(localPath, ct)))
                    continue;
                var blob = await store.GetWithMetaAsync($"{dev}/{name}", ct);
                if (blob == null || blob.Bytes.Length == 0) continue;
                Directory.CreateDirectory(targetLocalDir);
                var tmp = localPath + ".tmp";
                await File.WriteAllBytesAsync(tmp, blob.Bytes, ct);
                File.Move(tmp, localPath, overwrite: true);
                if (store is MoveSettings.MemStore || name == "ifb_learn.userdb.txt")
                    MoveSettings.PrepareDict(Paths.RimeUserDir, name);
                downloaded++;
            }
        }

        if (downloaded > 0)
        {
            progress?.Report($"3/5 已获取 {downloaded} 份云端词库，正在合并生效...");
            var mergeCode = await RimeProcessService.SyncAsync();
            if (mergeCode != 0)
                throw new InvalidOperationException($"云端词库已拉取，但合并时返回码 {mergeCode}，请点击左侧「重新部署」重试。");
        }
        else
        {
            progress?.Report("3/5 云端暂无更多其他设备词库需要合并");
        }

        progress?.Report($"4/5 正在经{via}上传本机词库（已含合并结果）...");
        int uploaded = 0;
        foreach (var file in Directory.GetFiles(localDeviceDir, "*.userdb.txt"))
        {
            if (new FileInfo(file).Length == 0) continue;
            var name = Path.GetFileName(file);
            var bytes = await File.ReadAllBytesAsync(file, ct);
            // Cloudflare 上内容没变就不传
            if (cloud != null && (await cloud.EntryAsync($"{deviceId}/{name}", ct))?.Sha256 == CloudStore.Sha256Hex(bytes))
                continue;
            await store.PutAsync($"{deviceId}/{name}", bytes, "text/plain", ct);
            uploaded++;
        }

        progress?.Report("5/5 正在同步个人设置与自定义短语...");
        SettingsSyncEngine.SyncOutcome settingsRes;
        LightFilesIgnoreUntilUtc = DateTime.MaxValue; // 自己写下来的文件不用再触发一次轻量上传
        try
        {
            settingsRes = await SettingsSyncEngine.SyncAllAsync(
                Paths.RimeUserDir,
                settingsStateFile,
                store,
                deviceId,
                ct,
                strategy: strategy);
        }
        finally
        {
            LightFilesIgnoreUntilUtc = DateTime.UtcNow.AddSeconds(3);
        }
        if (settingsRes.Downloaded > 0)
        {
            progress?.Report($"正在应用 {settingsRes.Downloaded} 项设置并重新部署...");
            RimeConfigService.EnsurePostSyncSupportFiles();
            var deployCode = await RimeProcessService.DeployAsync();
            if (deployCode != 0)
                throw new InvalidOperationException($"云端设置已拉取，但部署返回码 {deployCode}，请点击左侧「重新部署」重试。");
        }

        var touchSamples = 0;
        try
        {
            var touch = await store.GetWithMetaAsync("_touch_model/touch_model.json", ct);
            if (touch != null)
            {
                using var doc = JsonDocument.Parse(touch.Bytes);
                if (doc.RootElement.TryGetProperty("samples", out var sm) && sm.TryGetInt32(out var count))
                    touchSamples = Math.Max(0, count);
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch
        {
            // 云端没有触摸习惯或暂不可读时静默忽略
        }

        return new SyncResult(
            uploaded,
            downloaded,
            otherDevices,
            touchSamples,
            settingsRes.Uploaded,
            settingsRes.Downloaded,
            settingsRes.ChangedFiles.Any(LightFiles.Contains));
    }

    /// <summary>同步正在写个人词条 / 屏蔽表：这段时间里的文件变动是自己造成的</summary>
    public static DateTime LightFilesIgnoreUntilUtc = DateTime.MinValue;

    /// <summary>轻量同步个人补全词条、屏蔽和清除记录、候选偏好，无需重新部署。</summary>
    public static readonly IReadOnlySet<string> LightFiles =
        new HashSet<string>(StringComparer.OrdinalIgnoreCase) { LearnLua.CompletionsFile, LearnLua.BlockFile, LearnedWordsService.ClearFile, CandidateOrder.FileName };

    public static async Task<SettingsSyncEngine.SyncOutcome?> SyncLightAsync(CancellationToken ct = default)
    {
        if (AppSettingsService.Load().PendingRestoreSyncChoice) return null;

        using var cloud = CloudStore.TryCreate();
        if (cloud == null) return null;

        var syncRoot = GetSyncRoot();
        Directory.CreateDirectory(syncRoot);
        var result = await SettingsSyncEngine.SyncAllAsync(
            Paths.RimeUserDir, CloudSettingsStateFile(cloud), cloud, ResolveDeviceId(syncRoot), ct, LightFiles);

        await SyncDevices.RecordAsync(cloud, ct);
        return result;
    }

    public static async Task<WindowsRelease?> CheckAppReleaseAsync(CancellationToken ct = default)
    {
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(12) };
        http.DefaultRequestHeaders.UserAgent.ParseAdd(Paths.UserAgent);
        http.DefaultRequestHeaders.Accept.ParseAdd("application/vnd.github+json");

        HttpResponseMessage resp;
        try
        {
            resp = await http.GetAsync(DefaultAppReleaseApi, ct);
        }
        catch (TaskCanceledException ex) when (!ct.IsCancellationRequested)
        {
            throw new InvalidOperationException("连接 GitHub 查询最新版本超时，请检查网络连接。", ex);
        }
        catch (HttpRequestException ex)
        {
            throw new InvalidOperationException("没连上 GitHub，检查一下网络再试。", ex);
        }

        using (resp)
        {
            if (!resp.IsSuccessStatusCode)
            {
                var code = (int)resp.StatusCode;
                if (resp.StatusCode is HttpStatusCode.Forbidden or HttpStatusCode.TooManyRequests)
                    throw new InvalidOperationException("GitHub 的查询次数用完了，过一会儿再试。");
                throw new InvalidOperationException("GitHub 暂时有问题，没查到最新版本，过一会儿再试。");
            }

            using var doc = JsonDocument.Parse(await resp.Content.ReadAsStringAsync(ct));
            return WindowsRelease.Latest(doc.RootElement, Version.Parse(Paths.AppVersion));
        }
    }

    internal static string GetSyncRoot() =>
        Paths.ReadInstallationSyncDir() ?? Path.Combine(Paths.RimeUserDir, "sync");

    internal static string ResolveDeviceId(string syncRoot)
    {
        var fromYaml = Paths.ReadInstallationId();
        if (!string.IsNullOrWhiteSpace(fromYaml)) return fromYaml;

        if (Directory.Exists(syncRoot))
        {
            foreach (var sub in Directory.GetDirectories(syncRoot))
            {
                if (Directory.GetFiles(sub, "*.userdb.txt").Length > 0)
                    return Path.GetFileName(sub);
            }
        }
        return $"PC-{Environment.MachineName}";
    }
}
