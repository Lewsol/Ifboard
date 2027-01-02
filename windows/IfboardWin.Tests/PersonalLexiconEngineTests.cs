using System.IO;
using IfboardWin.Models;
using IfboardWin.Services;
using Xunit;
using Xunit.Abstractions;
using static IfboardWin.Tests.TestRime;

namespace IfboardWin.Tests;

[Collection("rime engine")]
public class PersonalLexiconEngineTests(ITestOutputHelper log)
{
    private Runtime? Start(out string user, bool required)
    {
        user = "";
        var engine = EngineDir();
        if (required) Assert.NotNull(engine);
        if (engine == null) { log.WriteLine("未准备 Windows Rime，跳过"); return null; }
        var data = Path.Combine(engine, "..", "stage-public", "rime-data");
        if (required) Assert.True(Directory.Exists(data));
        if (!Directory.Exists(data)) { log.WriteLine("未准备雾凇词典，跳过"); return null; }
        user = Directory.CreateTempSubdirectory("ifblearn").FullName;
        WriteScripts(user);
        var prefs = new RimePreferences { AsciiAutoSpace = false };
        File.WriteAllText(Path.Combine(user, "default.custom.yaml"), RimeConfigService.BuildDefaultCustomYaml(prefs));
        File.WriteAllText(Path.Combine(user, "rime_ice.custom.yaml"), RimeConfigService.BuildRimeIceCustomYaml(prefs));
        return new Runtime(engine, data, user, true);
    }

    private static void Session(Action<UIntPtr> test)
    {
        var s = RimeCreateSession();
        Assert.NotEqual(UIntPtr.Zero, s);
        try
        {
            Assert.NotEqual(0, RimeSelectSchema(s, "rime_ice"));
            RimeSetOption(s, "ascii_mode", 0);
            test(s);
        }
        finally { RimeDestroySession(s); }
    }

    private static void EnterEnglish(UIntPtr s, string text)
    {
        RimeClearComposition(s);
        RimeSetOption(s, "ascii_mode", 1);
        foreach (var ch in text) RimeProcessKey(s, ch, char.IsUpper(ch) ? 1 : 0);
        RimeSetOption(s, "ascii_mode", 0);
    }

    private string[] Type(UIntPtr s, string code)
    {
        RimeClearComposition(s);
        foreach (var ch in code) RimeProcessKey(s, ch, 0);
        var page = Page(s);
        log.WriteLine($"{code} → {string.Join(" / ", page)}");
        return page;
    }

    [Fact]
    public async Task EnglishFromPhysicalKeyboardReachesSharedSnapshot()
    {
        var exportDir = Environment.GetEnvironmentVariable("IFBOARD_TEST_EXPORT");
        using var runtime = Start(out var user, !string.IsNullOrWhiteSpace(exportDir));
        if (runtime == null) return;

        string Export()
        {
            Assert.NotEqual(0, RimeSyncUserData());
            RimeJoinMaintenanceThread();
            var snap = Assert.Single(Directory.EnumerateFiles(user, "ifb_learn.userdb.txt", SearchOption.AllDirectories));
            log.WriteLine(File.ReadAllText(snap));
            return snap;
        }

        Session(s =>
        {
            EnterEnglish(s, "Ifboard Ifboard Ifboard ifboard ");
            Assert.Equal("Ifboard", Type(s, "ifbo")[0]);
            Assert.Equal("Ifboard", Type(s, "ifboard")[0]);
        });
        var snap = Export();
        var initial = new LearnedWordsService.LearnedWordEntry("Ifboard", 4);
        Assert.Equal(initial, Assert.Single(LearnedWordsService.ListLearned(user)));
        // 可选的真机联测只导出临时用户的快照和内存中继收到的屏蔽表。
        void Save(string name, byte[] data)
        {
            if (string.IsNullOrWhiteSpace(exportDir)) return;
            Directory.CreateDirectory(exportDir);
            File.WriteAllBytes(Path.Combine(exportDir, name), data);
        }
        Save(Path.GetFileName(snap), File.ReadAllBytes(snap));
        var relay = new MoveSettings.MemStore();
        async Task SyncBlocks(string destination)
        {
            await SettingsSyncEngine.SyncAllAsync(user, Path.Combine(user, "state.json"), relay, "pc", only: IfboardSync.LightFiles);
            var bytes = relay.Files[$"_settings/shared/{LearnLua.BlockFile}"].Bytes;
            Assert.Equal(File.ReadAllBytes(Path.Combine(user, LearnLua.BlockFile)), bytes);
            Save(destination, bytes);
        }

        // Ctrl+Delete 屏蔽后，常用语和自动学习共用屏蔽表。屏蔽期间不累计次数。
        Session(s =>
        {
            Assert.Equal("Ifboard", Type(s, "ifbo")[0]);
            RimeProcessKey(s, 0xffff, 4);
            Assert.Contains("ifboard", LearnedWordsService.ReadBlocked(user));
            Assert.DoesNotContain("Ifboard", Type(s, "ifbo"));
            EnterEnglish(s, "Ifboard Ifboard ");
        });
        Export();
        Assert.Empty(LearnedWordsService.ListLearned(user));
        File.WriteAllText(Path.Combine(user, LearnLua.CompletionsFile), "ifbq\tIfboard\n");
        LearnedWordsService.BlockWords(user, ["中国"]);
        await SyncBlocks("blocked.txt");
        Session(s =>
        {
            Assert.DoesNotContain("Ifboard", Type(s, "ifbq"));
            Assert.DoesNotContain("中国", Type(s, "zhongguo"));
        });
        Assert.True(LearnedWordsService.UnblockWord(user, "IFBOARD"));
        Assert.True(LearnedWordsService.UnblockWord(user, "中国"));
        await SyncBlocks("restored.txt");
        Assert.Equal(initial, Assert.Single(LearnedWordsService.ListLearned(user)));
        Session(s =>
        {
            Assert.Contains("Ifboard", Type(s, "ifbq"));
            Assert.Equal("中国", Type(s, "zhongguo")[0]);
            RimeProcessKey(s, ' ', 0);
            Assert.Equal("中国", Committed(s));
            Assert.Equal("Ifboard", Type(s, "ifbo")[0]);
            RimeProcessKey(s, ' ', 0);
            Assert.Equal("Ifboard", Committed(s));
        });

        // 清除后保留常用语，自动学习从零开始，旧版本仍在同一个真实快照中。
        Assert.Equal(1, LearnedWordsService.ClearWords(user, ["ifboard"], 1798900000123L));
        Session(s =>
        {
            Assert.Contains("Ifboard", Type(s, "ifbq"));
            Assert.DoesNotContain("Ifboard", Type(s, "ifbo"));
            EnterEnglish(s, "IfBoard ");
            Assert.DoesNotContain("IfBoard", Type(s, "ifbo"));
            EnterEnglish(s, "IfBoard ");
            Assert.Equal("IfBoard", Type(s, "ifbo")[0]);
        });
        Assert.Contains("ifboard~1798900000123 \tIfBoard\tc=2", File.ReadAllText(Export()));
        Assert.Equal(new LearnedWordsService.LearnedWordEntry("IfBoard", 2), Assert.Single(LearnedWordsService.ListLearned(user)));

        // 中文管理页清除词频时仍用 Rime 的负次数快照，不影响基础词典和屏蔽表。
        var ownDir = Path.GetDirectoryName(snap)!;
        Assert.Contains(ChineseUserDictService.List(ownDir), w => w.Text == "中国");
        Assert.True(await ChineseUserDictService.DeleteAsync(Path.GetDirectoryName(ownDir)!, Path.GetFileName(ownDir), "中国", () =>
        {
            Export();
            return Task.FromResult(0);
        }));
        Assert.DoesNotContain(ChineseUserDictService.List(ownDir), w => w.Text == "中国");
        Assert.Empty(LearnedWordsService.ReadBlocked(user));
        Session(s => Assert.Equal("中国", Type(s, "zhongguo")[0]));
    }

    // 默认用测试快照。联测时可传入安卓调试包实际导出的同名文件。
    [Fact]
    public async Task AndroidRelearningReplacesOldWindowsCounts()
    {
        var importDir = Environment.GetEnvironmentVariable("IFBOARD_TEST_IMPORT");
        var onDevice = !string.IsNullOrWhiteSpace(importDir);
        using var runtime = Start(out var user, onDevice);
        if (runtime == null) return;

        Session(s => EnterEnglish(s, "Ifboard Ifboard Ifboard ifboard "));
        Assert.NotEqual(0, RimeSyncUserData());
        RimeJoinMaintenanceThread();
        const string name = "ifb_learn.userdb.txt";
        var own = Assert.Single(Directory.EnumerateFiles(user, name, SearchOption.AllDirectories));
        Assert.Equal(new LearnedWordsService.LearnedWordEntry("Ifboard", 4), Assert.Single(LearnedWordsService.ListLearned(user)));

        var phone = Directory.CreateDirectory(Path.Combine(user, "sync", "Android-turner")).FullName;
        var remote = Path.Combine(phone, name);
        if (onDevice)
            File.Copy(Path.Combine(importDir!, name), remote);
        else
            File.WriteAllText(remote, "# Rime user dictionary\n#@/db_name\tifb_learn\n#@/db_type\tuserdb\n#@/user_id\tAndroid-turner\n" +
                "ifboard \tIfboard\tc=3 d=1 t=1\nifboard \tifboard\tc=1 d=1 t=1\nifboard~1798900000999 \tIfBoard\tc=2 d=1 t=1\n");
        var clears = onDevice ? File.ReadAllBytes(Path.Combine(importDir!, LearnedWordsService.ClearFile))
            : "ifboard\t1798900000999\n"u8.ToArray();
        var relay = new MoveSettings.MemStore();
        await relay.PutAsync($"_settings/shared/{LearnedWordsService.ClearFile}", clears, "text/plain", CancellationToken.None);

        // 顺序与完整同步一致：先合并用户库，再拉取设置。旧快照仍在本机。
        MoveSettings.PrepareDict(user, name);
        Assert.NotEqual(0, RimeSyncUserData());
        RimeJoinMaintenanceThread();
        await SettingsSyncEngine.SyncAllAsync(user, Path.Combine(user, "state.json"), relay, "pc");
        log.WriteLine(onDevice ? "Android 真机快照" : "模拟安卓快照");
        var rows = File.ReadLines(own).Where(l => l.StartsWith("ifboard", StringComparison.Ordinal)).ToArray();
        log.WriteLine(string.Join("\n", rows));
        Assert.Contains(rows, row => row.StartsWith("ifboard~") && row.Contains(" \tIfBoard\tc=2 "));
        var learned = LearnedWordsService.ListLearned(user);
        Assert.Equal(new LearnedWordsService.LearnedWordEntry("IfBoard", 2),
            Assert.Single(learned, w => w.Word.Equals("ifboard", StringComparison.OrdinalIgnoreCase)));
        Session(s =>
        {
            Assert.Equal(["IfBoard"], Type(s, "ifbo"));
            RimeProcessKey(s, ' ', 0);
            Assert.Equal("IfBoard", Committed(s));
        });
    }
}
