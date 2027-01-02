using System.IO;
using System.IO.Compression;
using System.Text;
using System.Text.Json;
using IfboardWin.Models;
using IfboardWin.Services;
using Xunit;

namespace IfboardWin.Tests;

public class CloudAndBackupTests
{
    private sealed class MemoryStore : SettingsSyncEngine.IRemoteStore
    {
        public Dictionary<string, SettingsSyncEngine.RemoteBlob> Files { get; } = new();
        public Task EnsureDirAsync(string path, CancellationToken ct) => Task.CompletedTask;
        public Task<SettingsSyncEngine.RemoteBlob?> GetWithMetaAsync(string path, CancellationToken ct) =>
            Task.FromResult(Files.GetValueOrDefault(path));

        public Task PutAsync(string path, byte[] bytes, string type, CancellationToken ct)
        {
            Files[path] = new(bytes, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            return Task.CompletedTask;
        }

        public Task<IReadOnlyList<string>> ListNamesAsync(string path, CancellationToken ct) =>
            Task.FromResult<IReadOnlyList<string>>(Files.Keys.Where(key => key.StartsWith(path + "/", StringComparison.Ordinal))
                .Select(key => key[(path.Length + 1)..]).Where(name => !name.Contains('/')).ToArray());

        public Task<IReadOnlyList<string>> ListDirsAsync(string path, CancellationToken ct) => throw new NotSupportedException();

        public Task DeleteAsync(string path, CancellationToken ct)
        {
            Files.Remove(path);
            return Task.CompletedTask;
        }
    }

    [Fact]
    public async Task DeviceRecordsAreRoomScopedAndIndependentOfAliasesAndUserFiles()
    {
        var store = new MemoryStore();
        var ct = CancellationToken.None;
        Task<List<SyncDevice>> List() => SyncDevices.ListAsync(store, "pc1", "本机", ct);
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        store.Files["_devices/pc1.json"] = new("""{"id":"pc1","name":"电脑","plat":"windows","synced":true}"""u8.ToArray(), now);
        store.Files["_devices/pc2.json"] = new("""{"id":"pc2","name":"旧电脑","plat":"windows"}"""u8.ToArray(), now);
        store.Files["_devices/ad1.json"] = new("""{"id":"ad1","name":"手机","plat":"android","synced":true}"""u8.ToArray(), 123);
        store.Files["_devices/bad.json"] = new("{"u8.ToArray(), now);
        store.Files["_devices/other.json"] = store.Files["_devices/ad1.json"];
        store.Files["ad1/words.txt"] = new([42], now);

        await SyncDevices.RenameAsync(store, "ad1", "  小手机  ", ct);
        var list = await List();
        Assert.Equal("已知 3 台（含本机） · 近 7 天同步过 1 台", SyncDevices.Summary(list));
        Assert.True(list[0].IsSelf);
        Assert.Equal(("小手机", "Android", 123L), (list[1].Name, list[1].Kind, list[1].SyncedMs));
        Assert.Equal(0, list[2].SyncedMs);
        await Assert.ThrowsAsync<InvalidOperationException>(() => SyncDevices.RemoveAsync(store, list[0], ct));
        Assert.Single(await SyncDevices.ListAsync(new MemoryStore(), "pc1", "本机", ct));

        var phone = store.Files["_devices/ad1.json"];
        store.Files["_devices/ad1.json"] = phone with { LastModifiedMs = now };
        Assert.Equal("小手机", (await List()).Single(d => d.Id == "ad1").Name);
        await SyncDevices.RenameAsync(store, "ad1", "", ct);
        Assert.Equal("手机", (await List()).Single(d => d.Id == "ad1").Name);
        await SyncDevices.RenameAsync(store, "ad1", "新名字", ct);
        await SyncDevices.RemoveAsync(store, list[1], ct);
        Assert.Equal(2, (await List()).Count);
        Assert.False(store.Files.ContainsKey("_device_names/ad1.txt"));
        Assert.True(store.Files.ContainsKey("ad1/words.txt"));
        store.Files["_devices/ad1.json"] = phone;
        Assert.Equal("手机", (await List())[1].Name);
    }

    [Fact]
    public async Task BackupExcludesSecretsDeviceIdAndLargeModelsAndRestoreSetsChoiceFlag()
    {
        var tmp = Path.Combine(Path.GetTempPath(), $"ifb-bak-test-{Guid.NewGuid():N}");
        var rimeA = Path.Combine(tmp, "rimeA");
        var syncA = Path.Combine(tmp, "syncA");
        var rimeB = Path.Combine(tmp, "rimeB");
        var dataB = Path.Combine(tmp, "dataB");
        var syncB = Path.Combine(tmp, "syncB");
        Directory.CreateDirectory(rimeA);
        Directory.CreateDirectory(Path.Combine(syncA, "dev-A"));
        Directory.CreateDirectory(Path.Combine(rimeA, "wanxiang_dicts"));
        Directory.CreateDirectory(dataB);

        try
        {
            // 源机器文件（包含敏感和大模型文件）
            File.WriteAllText(Path.Combine(rimeA, "default.custom.yaml"), "patch:\n  menu/page_size: 7\n");
            File.WriteAllText(Path.Combine(rimeA, "installation.yaml"), "installation_id: secret-device-id\n");
            File.WriteAllBytes(Path.Combine(rimeA, "wanxiang-lts-zh-hans.gram"), new byte[1024]);
            File.WriteAllText(Path.Combine(rimeA, "wanxiang_dicts", "zi.dict.yaml"), "big dict");
            File.WriteAllText(Path.Combine(rimeA, LearnLua.CompletionsFile), "gm = alice@example.com\n");
            File.WriteAllText(Path.Combine(syncA, "dev-A", "rime_ice.userdb.txt"), "ni\t你\tc=5 d=1 t=1\n");

            var srcSettings = new AppSettings
            {
                FontPoint = 15,
                ClipSyncDeviceId = "pc-secret-A",
                ClipPairProtected = "DPAPI-SECRET-A",
                LastSyncUnixMs = 999999999,
                LastSyncVia = "Cloudflare"
            };

            var (zipBytes, summary) = BackupService.CreateBackupZipBytes(rimeA, syncA, "dev-A", srcSettings, "AlicePC", new DateTime(2026, 12, 20, 10, 30, 0));
            Assert.Equal("windows-AlicePC-20261220-1030.zip", summary.FileName);

            // 校验 ZIP 内容：绝不含设备号、密钥、大模型
            using (var zip = new ZipArchive(new MemoryStream(zipBytes), ZipArchiveMode.Read))
            {
                var entries = zip.Entries.Select(e => e.FullName).ToList();
                Assert.Contains("rime/default.custom.yaml", entries);
                Assert.Contains("rime/ifb_completions.txt", entries);
                Assert.Contains("userdb/rime_ice.userdb.txt", entries);
                Assert.DoesNotContain(entries, e => e.Contains("installation.yaml"));
                Assert.DoesNotContain(entries, e => e.Contains(".gram"));
                Assert.DoesNotContain(entries, e => e.Contains("wanxiang_dicts"));

                using var sr = new StreamReader(zip.GetEntry("app/settings.json")!.Open(), Encoding.UTF8);
                var savedInZip = JsonSerializer.Deserialize<AppSettings>(sr.ReadToEnd())!;
                Assert.Equal(15, savedInZip.FontPoint);
                Assert.Null(savedInZip.ClipSyncDeviceId);
                Assert.Null(savedInZip.ClipPairProtected);
                Assert.Equal(0, savedInZip.LastSyncUnixMs);
            }

            // 目标机器已有自己的设备号、密钥和旧同步进度文件
            File.WriteAllText(Path.Combine(dataB, "settings_sync_state.json"), "{\"version\":1}");
            File.WriteAllText(Path.Combine(dataB, "settings_sync_state_cf.json"), "{\"version\":1}");
            var localB = new AppSettings
            {
                FontPoint = 12,
                ClipSyncDeviceId = "pc-local-B",
                ClipPairProtected = "DPAPI-SECRET-B",
                SyncMethod = SyncPolicy.MethodLan,
                RelayUrl = "https://keep-me.workers.dev"
            };
            AppSettings? savedB = null;

            var res = await BackupService.ImportBackupZipBytesAsync(
                zipBytes, rimeB, dataB, syncB, localB, s => savedB = s);

            Assert.True(res.RestoredFiles >= 2);
            Assert.Equal(1, res.MergedUserDbFiles);
            // 没打过字的新电脑：要先有这个文件夹，引擎才会把搬来的词合进去
            Assert.True(Directory.Exists(Path.Combine(rimeB, "rime_ice.userdb")));
            Assert.NotNull(savedB);
            Assert.Equal(15, savedB!.FontPoint);
            // 保留本机设备号、密钥与同步配置
            Assert.Equal("pc-local-B", savedB.ClipSyncDeviceId);
            Assert.Equal("DPAPI-SECRET-B", savedB.ClipPairProtected);
            Assert.Equal(SyncPolicy.MethodLan, savedB.SyncMethod);
            Assert.Equal("https://keep-me.workers.dev", savedB.RelayUrl);
            // 清空同步进度并置首同步询问标志
            Assert.True(savedB.PendingRestoreSyncChoice);
            Assert.Equal(0, savedB.LastSyncUnixMs);
            Assert.False(File.Exists(Path.Combine(dataB, "settings_sync_state.json")));
            Assert.False(File.Exists(Path.Combine(dataB, "settings_sync_state_cf.json")));
        }
        finally
        {
            try { if (Directory.Exists(tmp)) Directory.Delete(tmp, recursive: true); } catch { }
        }
    }

    [Fact]
    public async Task ImportedDictsTravelWithTheBackup()
    {
        var root = Path.Combine(Path.GetTempPath(), "ifb-dicts-" + Guid.NewGuid().ToString("N"));
        try
        {
            string New(params string[] p) => Directory.CreateDirectory(Path.Combine([root, .. p])).FullName;
            var (rimeA, dictsA, rimeB, dataB) = (New("a", "rime"), New("a", "dicts"), New("b", "rime"), New("b", "data"));
            var dictsB = New("b", "data", "dicts");
            File.WriteAllText(Path.Combine(dictsA, "地名.txt"), "布达佩斯\tbu da pei si\n");
            File.WriteAllText(Path.Combine(dictsA, "五笔.codes.off"), "aaaa\t工\n");
            File.WriteAllText(Path.Combine(dictsA, "code_place"), "second");
            File.WriteAllText(Path.Combine(dictsA, "x.part"), "半截文件");
            File.WriteAllText(Path.Combine(dictsB, "地名.txt.off"), "旧的\tjiu de\n");

            var (zip, _) = BackupService.CreateBackupZipBytes(rimeA, null, null, new AppSettings(), "PC", dictsDir: dictsA);
            await BackupService.ImportBackupZipBytesAsync(zip, rimeB, dataB, null, new AppSettings(), _ => { });

            Assert.Equal(["code_place", "五笔.codes.off", "地名.txt"],
                Directory.GetFiles(dictsB).Select(f => Path.GetFileName(f)!).Order(StringComparer.Ordinal));
            var list = UserDictService.List(dictsB);
            Assert.True(list.Single(d => d.Name == "地名").Enabled);
            Assert.False(list.Single(d => d.Name == "五笔").Enabled);
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    [Fact]
    public async Task CloudBackupRetainsAtMostThreePerDeviceAndRejectsOver15Mb()
    {
        var store = new MemoryStore();

        // 先放一份其他设备的备份，确认不会被误删
        await store.PutAsync("_backups/android-Phone-20261201-0800.zip", [1, 2, 3], "application/zip", CancellationToken.None);

        var times = new[]
        {
            new DateTime(2026, 12, 20, 9, 0, 0),
            new DateTime(2026, 12, 20, 10, 0, 0),
            new DateTime(2026, 12, 20, 11, 0, 0),
            new DateTime(2026, 12, 20, 12, 0, 0)
        };
        foreach (var t in times)
        {
            var name = BackupService.BuildBackupFileName("MyPC", t);
            var sum = new BackupService.BackupSummary(1, 3, name, ["app/settings.json"]);
            await BackupService.UploadBackupToStoreAsync(store, [1, 2, 3], sum, "MyPC");
        }

        var listed = await BackupService.ListCloudBackupsFromStoreAsync(store);
        var names = listed.Select(x => x.FileName).ToList();
        Assert.DoesNotContain("android-Phone-20261201-0800.zip", names); // 手机的备份这里用不了
        Assert.DoesNotContain("windows-MyPC-20261220-0900.zip", names);
        Assert.Equal(3, names.Count(n => n.StartsWith("windows-MyPC-", StringComparison.Ordinal)));

        // 超过中继允许的 15 MB 时提示改用本地备份
        var oversized = new byte[BackupService.MaxCloudBackupBytes + 1];
        var bigSum = new BackupService.BackupSummary(1, oversized.Length, "windows-MyPC-20261220-1300.zip", []);
        await Assert.ThrowsAsync<BackupService.BackupTooLargeException>(() =>
            BackupService.UploadBackupToStoreAsync(store, oversized, bigSum, "MyPC"));
    }

    [Fact]
    public void SettingsSyncConflictStrategyHonorsPreferRemoteAndPreferLocal()
    {
        var local = "patch:\n  menu/page_size: 5\n"u8.ToArray();
        var remote = "patch:\n  menu/page_size: 9\n"u8.ToArray();

        // 即使本地时间戳更新，PreferRemote（以云端为准）也必须下载远端
        var dRemote = SettingsSyncEngine.Decide("default.custom.yaml", local, localMtimeMs: 9000, remote, remoteEffectiveMtimeMs: 1000, lastSync: null, SettingsSyncEngine.ConflictStrategy.PreferRemote);
        Assert.Equal(SettingsSyncEngine.SyncDecision.DownloadWithBackup, dRemote);

        // 即使远端时间戳更新，PreferLocal（以备份为准）也必须上传本地
        var dLocal = SettingsSyncEngine.Decide("default.custom.yaml", local, localMtimeMs: 1000, remote, remoteEffectiveMtimeMs: 9000, lastSync: null, SettingsSyncEngine.ConflictStrategy.PreferLocal);
        Assert.Equal(SettingsSyncEngine.SyncDecision.UploadConflict, dLocal);
    }

    [Fact]
    public async Task SwitchingSelfHostedServersMergesCompletionsOnFirstSync()
    {
        var root = Directory.CreateTempSubdirectory("ifb-relay-state");
        try
        {
            var key = new string('a', 64);
            var url = $"https://a.example.org/ifboard/{key}";
            using var a = new CloudStore(url, "room", [], "token", "dev");
            using var b = new CloudStore($"https://b.example.org/ifboard/{key}", "room", [], "token", "dev");
            using var other = new CloudStore(url, "other", [], "token", "dev");
            using var cf = new CloudStore("https://a.workers.dev", "room", [], "token", "dev");
            Assert.DoesNotContain(key, a.SettingsStateName);
            Assert.NotEqual(a.SettingsStateName, other.SettingsStateName);
            Assert.Equal("settings_sync_state_cf.json", cf.SettingsStateName);
            Assert.True(BackupService.IsForbiddenBackupPath(a.SettingsStateName));

            var dir = root.CreateSubdirectory("rime").FullName;
            var file = Path.Combine(dir, LearnLua.CompletionsFile);
            var stateA = Path.Combine(root.FullName, a.SettingsStateName);
            var stateB = Path.Combine(root.FullName, b.SettingsStateName);
            File.WriteAllText(file, "local = 本机\n");
            await SettingsSyncEngine.SyncAllAsync(dir, stateA, new MemoryStore(), "dev");
            var previous = File.ReadAllText(stateA);

            var second = new MemoryStore();
            var path = $"_settings/shared/{LearnLua.CompletionsFile}";
            await second.PutAsync(path, "remote = 远端\n"u8.ToArray(), "text/plain", CancellationToken.None);
            await SettingsSyncEngine.SyncAllAsync(dir, stateB, second, "dev", only: IfboardSync.LightFiles);

            Assert.Equal(new[] { "local = 本机", "remote = 远端" }, File.ReadAllLines(file).Order(StringComparer.Ordinal));
            Assert.Equal(File.ReadAllBytes(file), (await second.GetWithMetaAsync(path, CancellationToken.None))!.Bytes);
            Assert.Equal(previous, File.ReadAllText(stateA));

            IfboardSync.ClearSyncProgress(root.FullName);
            Assert.Empty(root.GetFiles());
        }
        finally { root.Delete(true); }
    }

    [Fact]
    public async Task WordResetsAndRestoresMergeAcrossOfflineDevices()
    {
        var root = Directory.CreateTempSubdirectory("ifb-words");
        try
        {
            var store = new MemoryStore();
            var a = root.CreateSubdirectory("mobile").FullName;
            var b = root.CreateSubdirectory("desktop").FullName;
            string FileOf(string d) => Path.Combine(d, LearnedWordsService.ClearFile);
            Task<SettingsSyncEngine.SyncOutcome> Sync(string d) => SettingsSyncEngine.SyncAllAsync(
                d, Path.Combine(d, "state.json"), store, "test", only: IfboardSync.LightFiles);
            File.WriteAllText(FileOf(a), "ifboard\t11\nkotlin\t15\n");
            File.WriteAllText(FileOf(b), "ifboard\t19\nswift\t16\n");
            await Sync(a);
            await Sync(b);
            await Sync(a);
            const string merged = "ifboard\t19\nkotlin\t15\nswift\t16\n";
            Assert.Equal(merged, File.ReadAllText(FileOf(a)));
            Assert.Equal(merged, File.ReadAllText(FileOf(b)));
            LearnedWordsService.BlockWords(b, ["IFBOARD", "中国"]);
            await Sync(b);
            await Sync(a);
            Assert.True(LearnedWordsService.UnblockWord(a, "ifboard"));
            LearnedWordsService.BlockWords(b, ["别的词"]);
            await Sync(b);
            await Sync(a);
            await Sync(b);
            Assert.Equal(new[] { "中国", "别的词" }, LearnedWordsService.ReadBlocked(b).Order(StringComparer.Ordinal));
            Assert.Equal(0, (await Sync(a)).Uploaded);
            Assert.Equal(0, (await Sync(b)).Uploaded);
        }
        finally { root.Delete(true); }
    }

    [Fact]
    public async Task CandidateOrderMergesOfflineDragAndUnpinAcrossDevices()
    {
        var root = Directory.CreateTempSubdirectory("ifb-candidates");
        try
        {
            var store = new MemoryStore();
            var a = root.CreateSubdirectory("a").FullName;
            var b = root.CreateSubdirectory("b").FullName;
            string FileOf(string d) => Path.Combine(d, CandidateOrder.FileName);
            Task<SettingsSyncEngine.SyncOutcome> Sync(string d) => SettingsSyncEngine.SyncAllAsync(
                d, Path.Combine(d, "state.json"), store, "test", only: IfboardSync.LightFiles);
            const string first = "rime_ice\twx\t微信\t1\t2\t10\n";
            File.WriteAllText(FileOf(a), first + "rime_ice\twx\t无锡\t1\t2\t11\nrime_ice\twx\t无线\t3\t2\t12\n");
            await Sync(a);
            await Sync(b);
            var raw = File.ReadAllText(FileOf(b));
            var rows = CandidateOrder.Visible(CandidateOrder.Parse(raw));
            Assert.Equal(new[] { "无锡", "微信", "无线" }, rows.Select(r => r.Word));
            File.WriteAllText(FileOf(b), CandidateOrder.Edit(raw, rows[2], rows[0], 20));
            File.AppendAllText(FileOf(a), "rime_ice\twx\t微信\t0\t2\t30\ndouble_pinyin_flypy\twx\t微信\t1\t2\t31\n");
            await Sync(a);
            await Sync(b);
            await Sync(a);
            var result = File.ReadAllText(FileOf(a));
            Assert.Equal(result, File.ReadAllText(FileOf(b)));
            Assert.Equal("double_pinyin_flypy\twx\t微信\t1\t2\t31\nrime_ice\twx\t微信\t0\t2\t30\n" +
                "rime_ice\twx\t无线\t1\t2\t20\nrime_ice\twx\t无锡\t2\t2\t20\n", result);
            var final = CandidateOrder.Visible(CandidateOrder.Parse(result));
            Assert.Equal(new[] { "微信", "无线", "无锡" }, final.Select(r => r.Word));
            Assert.Equal("double_pinyin_flypy", final[0].Schema);
            Assert.Equal(0, (await Sync(b)).Uploaded);
            Assert.Equal(result, CandidateOrder.Merge(first, result));
            Assert.Equal(result, CandidateOrder.Merge(result, first));
            Assert.Null(CandidateOrder.Edit(result, rows[1], null, 40));
        }
        finally { root.Delete(true); }
    }

    [Fact]
    public void RestoringHiddenWordWinsOverConcurrentHide()
    {
        const string hidden = "rime_ice\twx\t微信\t-1\t2\t55\n";
        var row = Assert.Single(CandidateOrder.Parse(hidden));
        Assert.True(row.Hidden);
        var restored = CandidateOrder.Edit(hidden, row, null, 56)!;
        var concurrent = hidden.Replace("55", "56");
        Assert.Equal(restored, CandidateOrder.Merge(concurrent, restored));
        Assert.Equal(restored, CandidateOrder.Merge(restored, concurrent));
        Assert.Empty(CandidateOrder.Visible(CandidateOrder.Parse(restored)));
    }

    [Fact]
    public async Task CompletionsEditedOnTwoComputersAreMergedLineByLine()
    {
        var root = Directory.CreateTempSubdirectory("ifb-merge").FullName;
        try
        {
            var store = new MemoryStore();
            string Dir(string n) => Directory.CreateDirectory(Path.Combine(root, n)).FullName;
            var a = Dir("a"); var b = Dir("b");
            var sa = Path.Combine(Dir("sa"), "state.json"); var sb = Path.Combine(Dir("sb"), "state.json");
            var name = LearnLua.CompletionsFile;
            Task Sync(string d, string s, string id) =>
                SettingsSyncEngine.SyncAllAsync(d, s, store, id, only: IfboardSync.LightFiles);
            File.WriteAllText(Path.Combine(a, name), "mail = one@x.com\naddr = 上海\n");
            await Sync(a, sa, "A"); await Sync(b, sb, "B");
            File.WriteAllText(Path.Combine(a, name), "mail = one@x.com\nfroma = aaa\n");
            File.WriteAllText(Path.Combine(b, name), "mail = one@x.com\naddr = 上海\nfromb = bbb\n");
            await Sync(a, sa, "A"); await Sync(b, sb, "B"); await Sync(a, sa, "A");
            var want = new[] { "froma = aaa", "fromb = bbb", "mail = one@x.com" };
            Assert.Equal(want, File.ReadAllLines(Path.Combine(a, name)).Order(StringComparer.Ordinal));
            Assert.Equal(want, File.ReadAllLines(Path.Combine(b, name)).Order(StringComparer.Ordinal));
        }
        finally { Directory.Delete(root, true); }
    }

    [Fact]
    public async Task RestoreThatFailsHalfwayLeavesEverythingAsItWas()
    {
        var root = Directory.CreateTempSubdirectory("ifb-restore").FullName;
        try
        {
            var src = Directory.CreateDirectory(Path.Combine(root, "src")).FullName;
            var dst = Directory.CreateDirectory(Path.Combine(root, "dst")).FullName;
            File.WriteAllText(Path.Combine(src, "default.custom.yaml"), "patch:\n  menu/page_size: 7\n");
            File.WriteAllText(Path.Combine(dst, "default.custom.yaml"), "patch:\n  menu/page_size: 5\n");
            var (zip, _) = BackupService.CreateBackupZipBytes(src, Path.Combine(root, "sync"), "d", new AppSettings { FontPoint = 20 }, "PC", DateTime.Now);
            var calls = 0;
            AppSettings? last = null;
            await Assert.ThrowsAsync<IOException>(() => BackupService.ImportBackupZipBytesAsync(
                zip, dst, Path.Combine(root, "data"), null, new AppSettings { FontPoint = 11 },
                s => { if (calls++ == 0) throw new IOException("磁盘已满"); last = s; }));
            Assert.Contains("page_size: 5", File.ReadAllText(Path.Combine(dst, "default.custom.yaml")));
            Assert.Equal(11, last!.FontPoint);
            Assert.Empty(Directory.GetFiles(dst, "*.ifb*"));
        }
        finally { Directory.Delete(root, true); }
    }
}
