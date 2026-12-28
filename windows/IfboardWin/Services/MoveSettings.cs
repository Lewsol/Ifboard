using System.IO;
using System.IO.Compression;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;
using IfboardWin.Models;
using IfboardWin.Theme;

namespace IfboardWin.Services;

/// <summary>
/// 配对后搬一次设置，与安卓端 MoveSettings.kt 一致。电脑之间搬整份备份（<see cref="BackupService"/>）；
/// 手机和电脑之间搬一个 zip：prefs.json 是模糊音、全拼还是双拼、主色和自动同步的时间，files/ 是词库快照、短语和补全词条，
/// 目录和云同步一样。收到以后当成「云端」同步一次，所以词是合并的，不会盖掉这台电脑原来有的。
/// </summary>
internal static partial class MoveSettings
{
    public sealed class Auto
    {
        [JsonPropertyName("on")] public bool On { get; set; } = true;
        [JsonPropertyName("mode")] public string Mode { get; set; } = "interval";
        [JsonPropertyName("interval")] public int Interval { get; set; } = 1440;
        [JsonPropertyName("times")] public string Times { get; set; } = "";
        [JsonPropertyName("wifi")] public bool Wifi { get; set; }
    }

    public sealed class Prefs
    {
        [JsonPropertyName("v")] public int V { get; set; } = 1;
        [JsonPropertyName("fuzzy")] public List<string>? Fuzzy { get; set; }
        /// <summary>输入方案的名字：rime_ice 是全拼，double_pinyin_flypy 是小鹤</summary>
        [JsonPropertyName("layout")] public string? Layout { get; set; }
        [JsonPropertyName("accent")] public string? AccentId { get; set; }
        [JsonPropertyName("accentColor")] public string? AccentColor { get; set; }
        [JsonPropertyName("auto")] public Auto? AutoSync { get; set; }
    }

    /// <summary>放在内存里的「云端」</summary>
    public sealed class MemStore(Dictionary<string, SettingsSyncEngine.RemoteBlob>? files = null) : SettingsSyncEngine.IRemoteStore
    {
        public Dictionary<string, SettingsSyncEngine.RemoteBlob> Files { get; } = files ?? new(StringComparer.Ordinal);

        public Task EnsureDirAsync(string relPath, CancellationToken ct) => Task.CompletedTask;
        public Task<SettingsSyncEngine.RemoteBlob?> GetWithMetaAsync(string relPath, CancellationToken ct) => Task.FromResult(Files.GetValueOrDefault(relPath));
        public Task PutAsync(string relPath, byte[] bytes, string contentType, CancellationToken ct)
        {
            Files[relPath] = new(bytes, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            return Task.CompletedTask;
        }
        private IEnumerable<string> Under(string rel) => Files.Keys.Where(k => rel.Length == 0 || k.StartsWith(rel + "/", StringComparison.Ordinal)).Select(k => rel.Length == 0 ? k : k[(rel.Length + 1)..]);
        public Task<IReadOnlyList<string>> ListNamesAsync(string relPath, CancellationToken ct) =>
            Task.FromResult<IReadOnlyList<string>>(Under(relPath).Where(k => !k.Contains('/')).ToList());
        public Task<IReadOnlyList<string>> ListDirsAsync(string relPath, CancellationToken ct) =>
            Task.FromResult<IReadOnlyList<string>>(Under(relPath).Where(k => k.Contains('/')).Select(k => k[..k.IndexOf('/')]).Distinct().ToList());
        public Task DeleteAsync(string relPath, CancellationToken ct)
        {
            Files.Remove(relPath);
            return Task.CompletedTask;
        }
    }

    [GeneratedRegex(@"\A(?:[A-Za-z0-9][A-Za-z0-9_-]{0,63}/[A-Za-z0-9][A-Za-z0-9_.-]{0,80}\.userdb\.txt|_settings/shared/(?:meta\.json|[A-Za-z0-9_]{1,60}\.txt))\z")]
    private static partial Regex Wanted();

    /// <summary>只要两边都认识的；对方发来的路径也靠它挡住 ../ 之类</summary>
    public static bool Accepts(string path) => Wanted().IsMatch(path);

    private static readonly JsonSerializerOptions Json = new() { DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull };

    public static byte[] Zip(Prefs prefs, IReadOnlyDictionary<string, SettingsSyncEngine.RemoteBlob> files)
    {
        using var ms = new MemoryStream();
        using (var zip = new ZipArchive(ms, ZipArchiveMode.Create, leaveOpen: true))
        {
            void Add(string name, byte[] data, long mtime)
            {
                var e = zip.CreateEntry(name, CompressionLevel.Optimal);
                if (mtime > 0) e.LastWriteTime = DateTimeOffset.FromUnixTimeMilliseconds(mtime).ToLocalTime();
                using var s = e.Open();
                s.Write(data);
            }
            Add("prefs.json", JsonSerializer.SerializeToUtf8Bytes(prefs, Json), 0);
            foreach (var (path, blob) in files.Where(f => Accepts(f.Key))) Add("files/" + path, blob.Bytes, blob.LastModifiedMs);
        }
        return ms.ToArray();
    }

    private const long MaxUnpacked = 200L * 1024 * 1024;

    public static (Prefs Prefs, Dictionary<string, SettingsSyncEngine.RemoteBlob> Files) Unzip(byte[] data)
    {
        try
        {
            Prefs? prefs = null;
            var files = new Dictionary<string, SettingsSyncEngine.RemoteBlob>(StringComparer.Ordinal);
            var total = 0L;
            using var zip = new ZipArchive(new MemoryStream(data), ZipArchiveMode.Read);
            foreach (var e in zip.Entries)
            {
                var path = e.FullName.StartsWith("files/", StringComparison.Ordinal) ? e.FullName[6..] : null;
                if (e.FullName != "prefs.json" && (path == null || !Accepts(path))) continue;
                using var s = e.Open();
                using var ms = new MemoryStream();
                var buf = new byte[64 * 1024];
                int n;
                while ((n = s.Read(buf)) > 0)
                {
                    if ((total += n) > MaxUnpacked) throw new InvalidDataException("收到的内容太大");
                    ms.Write(buf, 0, n);
                }
                if (path == null) prefs = JsonSerializer.Deserialize<Prefs>(ms.ToArray(), Json);
                else files[path] = new(ms.ToArray(), Math.Max(0, e.LastWriteTime.ToUnixTimeMilliseconds()));
            }
            return (prefs ?? throw new InvalidDataException("收到的内容不对"), files);
        }
        catch (JsonException e)
        {
            throw new InvalidDataException("收到的内容不对", e);
        }
    }

    // ---------------------------------------------------------------- 这台电脑上的

    /// <summary>模糊音在手机上的名字</summary>
    private static readonly (string Key, Func<RimePreferences, bool> Get, Action<RimePreferences, bool> Set)[] Fuzzy =
    [
        ("z_zh", p => p.FuzzyZZh, (p, v) => p.FuzzyZZh = v),
        ("c_ch", p => p.FuzzyCCh, (p, v) => p.FuzzyCCh = v),
        ("s_sh", p => p.FuzzySSh, (p, v) => p.FuzzySSh = v),
        ("n_l", p => p.FuzzyNL, (p, v) => p.FuzzyNL = v),
        ("f_h", p => p.FuzzyFH, (p, v) => p.FuzzyFH = v),
        ("r_l", p => p.FuzzyRL, (p, v) => p.FuzzyRL = v),
        ("an_ang", p => p.FuzzyAnAng, (p, v) => p.FuzzyAnAng = v),
        ("en_eng", p => p.FuzzyEnEng, (p, v) => p.FuzzyEnEng = v),
        ("in_ing", p => p.FuzzyInIng, (p, v) => p.FuzzyInIng = v),
        ("ian_iang", p => p.FuzzyIanIang, (p, v) => p.FuzzyIanIang = v),
        ("uan_uang", p => p.FuzzyUanUang, (p, v) => p.FuzzyUanUang = v)
    ];

    /// <summary>手机和电脑都有的方案：雾凇全拼和各种双拼</summary>
    private static bool Portable(string? id) => id == RimeSchemaCatalog.RimeIce || (id != null && RimeSchemaCatalog.Find(id)?.IsDoublePinyin == true);

    public static Prefs Current(AppSettings s, RimePreferences rime) => new()
    {
        Fuzzy = Fuzzy.Where(f => f.Get(rime)).Select(f => f.Key).ToList(),
        Layout = Portable(rime.PrimarySchema) ? rime.PrimarySchema : null,
        // 跟随 Windows 的颜色手机上没有
        AccentId = s.Accent == Accent.FollowWindows ? null : Accent.Of(s.Accent).Id,
        AccentColor = Accent.TryParse(s.AccentColor) is { } c ? Accent.Hex(c) : null,
        AutoSync = new Auto { On = s.AutoSyncDaily, Mode = s.AutoSyncMode, Interval = SyncPolicy.NormalizeIntervalMin(s.AutoSyncIntervalMin), Times = s.AutoSyncTimes ?? "", Wifi = s.AutoSyncWifiOnly }
    };

    /// <summary>把收到的填进设置里（不保存）。返回没能用上的，给用户看</summary>
    public static List<string> Fill(Prefs p, AppSettings s, RimePreferences rime, Func<string, bool> installed)
    {
        var left = new List<string>();
        if (p.Fuzzy != null)
            foreach (var f in Fuzzy) f.Set(rime, p.Fuzzy.Contains(f.Key));
        if (Portable(p.Layout) && p.Layout != rime.PrimarySchema)
        {
            if (installed(p.Layout!))
            {
                // 原来用的是自己加的方案时，留在方案菜单里
                if (RimeSchemaCatalog.Find(rime.PrimarySchema) == null && !rime.ExtraSchemas.Contains(rime.PrimarySchema)) rime.ExtraSchemas.Insert(0, rime.PrimarySchema);
                rime.PrimarySchema = p.Layout!;
            }
            else left.Add("输入方案（这台电脑上没有同样的方案）");
        }
        var color = Accent.TryParse(p.AccentColor);
        if (p.AccentId != null && p.AccentId != Accent.FollowWindows && Accent.All.Any(a => a.Id == p.AccentId) && (p.AccentId != Accent.Custom || color != null))
        {
            s.Accent = p.AccentId;
            if (p.AccentId == Accent.Custom) s.AccentColor = Accent.Hex(color!.Value);
        }
        if (p.AutoSync is { } a2)
        {
            s.AutoSyncDaily = a2.On;
            s.AutoSyncWifiOnly = a2.Wifi;
            if (SyncPolicy.AllowedIntervalMinutes.Contains(a2.Interval)) s.AutoSyncIntervalMin = a2.Interval;
            var (ok, _, times, _) = SyncPolicy.ParseAndValidateTimes(a2.Times);
            if (ok) s.AutoSyncTimes = times;
            s.AutoSyncMode = ok && a2.Mode == SyncPolicy.AutoModeTimes ? SyncPolicy.AutoModeTimes : SyncPolicy.AutoModeInterval;
        }
        return left;
    }

    // ---------------------------------------------------------------- 搬

    /// <summary>搬之前的样子，存着给「换回搬设置之前的样子」用</summary>
    public static string UndoFile => Path.Combine(Paths.IfboardDataDir, "before_move.zip");

    private static async Task<byte[]> BackupAsync()
    {
        var root = WebDavService.GetSyncRoot();
        Directory.CreateDirectory(root);
        var code = await RimeProcessService.SyncAsync();
        if (code != 0) throw new InvalidOperationException($"词库没有导出成功（返回码 {code}）");
        return BackupService.CreateBackupZipBytes(Paths.RimeUserDir, root, WebDavService.ResolveDeviceId(root), AppSettingsService.Load(), dictsDir: UserDictService.Dir).ZipBytes;
    }

    private static async Task<T> AloneAsync<T>(Func<Task<T>> work)
    {
        if (!await App.OperationGate.WaitAsync(TimeSpan.FromMinutes(2))) throw new InvalidOperationException("这台电脑正在做别的事（比如同步），过一会儿再试");
        try { return await work(); }
        finally { App.OperationGate.Release(); }
    }

    /// <summary>打包给别的设备</summary>
    public static Task<byte[]> PackAsync(bool full, CancellationToken ct) => AloneAsync(async () =>
    {
        if (full) return await BackupAsync();
        var store = new MemStore();
        await WebDavService.ExchangeAsync(store, ct);
        return Zip(Current(AppSettingsService.Load(), RimeConfigService.LoadPreferences()), store.Files);
    });

    /// <summary>换到一半失败：有的已经换了，要告诉用户可以换回去</summary>
    public sealed class HalfwayException(Exception inner) : Exception(inner.Message, inner);

    /// <summary>用上收到的那份，之前先存一份现在的。返回没能用上的。开始换以后出错抛 <see cref="HalfwayException"/></summary>
    public static Task<List<string>> ApplyAsync(bool full, byte[] data, CancellationToken ct) => AloneAsync(async () =>
    {
        var got = full ? default : Unzip(data);
        SettingsSyncEngine.WriteAtomically(UndoFile, await BackupAsync(), 0L);
        var before = PersonalFiles(Paths.RimeUserDir);
        try
        {
            if (!full) return await ApplySharedAsync(got.Prefs, got.Files, ct);
            await BackupService.ImportZipAsync(data, null, ct);
            return new List<string>();
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            throw new HalfwayException(e);
        }
        finally
        {
            File.WriteAllLines(CreatedFile, PersonalFiles(Paths.RimeUserDir).Except(before, StringComparer.OrdinalIgnoreCase));
        }
    });

    /// <summary>
    /// Rime 只合并本机已经有的词库，还没打过字的新电脑一个都没有，搬来的词会丢。
    /// 先放一个空文件夹，合并时它会自己在里面建库
    /// </summary>
    internal static void PrepareDict(string rimeDir, string snapshot) =>
        Directory.CreateDirectory(Path.Combine(rimeDir, snapshot[..^".txt".Length]));

    private static async Task<List<string>> ApplySharedAsync(Prefs prefs, Dictionary<string, SettingsSyncEngine.RemoteBlob> files, CancellationToken ct)
    {
        await WebDavService.ExchangeAsync(new MemStore(files), ct);
        var s = AppSettingsService.Load();
        var rime = RimeConfigService.LoadPreferences();
        var left = Fill(prefs, s, rime, RimeSchemaCatalog.Installed);
        AppSettingsService.Save(s);
        RimeConfigService.ApplyPreferences(rime);
        if (await RimeProcessService.DeployAsync() != 0) left.Add("输入方案和模糊音（重新部署没有成功，可以点左下角「重新部署」再试）");
        return left;
    }

    /// <summary>搬过来以后才有的设置文件，每行一个名字：备份里没有它们，换回去时要拿掉</summary>
    private static string CreatedFile => Path.Combine(Paths.IfboardDataDir, "before_move.new.txt");

    /// <summary>Rime 文件夹里的个人设置和短语（不进子文件夹）</summary>
    internal static List<string> PersonalFiles(string dir) => !Directory.Exists(dir) ? [] :
        Directory.GetFiles(dir).Select(f => Path.GetFileName(f)!)
            .Where(n => n.EndsWith(".custom.yaml", StringComparison.OrdinalIgnoreCase) || n.EndsWith(".txt", StringComparison.OrdinalIgnoreCase)).ToList();

    /// <summary>把搬来的文件挪进备份文件夹，不直接删</summary>
    internal static void SetAside(string dir, IEnumerable<string> names)
    {
        var keep = Path.Combine(dir, "_backup_before_restore");
        foreach (var n in names.Intersect(PersonalFiles(dir), StringComparer.OrdinalIgnoreCase).ToList())
        {
            Directory.CreateDirectory(keep);
            File.Move(Path.Combine(dir, n), Path.Combine(keep, n), overwrite: true);
        }
    }

    /// <summary>换回搬设置之前的样子；学到的词是合并进来的，留着</summary>
    public static async Task UndoAsync(IProgress<string>? progress, CancellationToken ct = default)
    {
        var zip = await File.ReadAllBytesAsync(UndoFile, ct);
        if (File.Exists(CreatedFile)) SetAside(Paths.RimeUserDir, await File.ReadAllLinesAsync(CreatedFile, ct));
        await BackupService.ImportZipAsync(zip, progress, ct);
        File.Delete(CreatedFile);
        File.Delete(UndoFile);
    }
}
