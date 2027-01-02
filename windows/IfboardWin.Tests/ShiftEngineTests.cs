using System.IO;
using System.Text;
using System.Text.RegularExpressions;
using IfboardWin.Models;
using IfboardWin.Services;
using Xunit;
using Xunit.Abstractions;
using static IfboardWin.Tests.TestRime;

namespace IfboardWin.Tests;

/// <summary>
/// 用自带的输入引擎真按一遍 Shift：控制中心写出的设定，引擎是不是照办。
/// 引擎不在仓库里（要先跑 fetch），没有时跳过。
/// 设环境变量 IFB_RIME_COPY 为一份 Rime 用户文件夹的副本，就连同里面的方案一起测（会改写副本，别指向真的文件夹）。
/// </summary>
[Collection("rime engine")]
public class ShiftEngineTests(ITestOutputHelper log)
{
    private const int ShiftL = 0xffe1, ShiftR = 0xffe2, ShiftMask = 1, Release = 1 << 30;

    private const string Engine = "engine:\n  processors:\n    - ascii_composer\n    - recognizer\n    - key_binder\n    - speller\n    - selector\n    - express_editor\n" +
        "  segmentors:\n    - abc_segmentor\n    - fallback_segmentor\n  translators:\n    - table_translator\n" +
        "speller:\n  alphabet: abcdefghijklmnopqrstuvwxyz\ntranslator:\n  dictionary: tiny\nkey_binder:\n  import_preset: default\n";

    private static void WriteTinySchemas(string dir)
    {
        void S(string id, string extra) => File.WriteAllText(Path.Combine(dir, id + ".schema.yaml"),
            $"schema:\n  schema_id: {id}\n  name: {id}\n  version: '1'\nswitches:\n  - name: ascii_mode\n    reset: 0\n    states: [ 中, 西 ]\n{Engine}{extra}");
        File.WriteAllText(Path.Combine(dir, "tiny.dict.yaml"), "---\nname: tiny\nversion: '1'\nsort: original\n...\n\n你\tni\n好\thao\n");
        S("plain", "");
        S("preset", "ascii_composer:\n  import_preset: default\n");
        S("own", "ascii_composer:\n  good_old_caps_lock: true\n  switch_key:\n    Shift_L: commit_code\n    Shift_R: inline_ascii\n    Caps_Lock: clear\n");
        S("own_one", "ascii_composer:\r\n  # 只写了左边\r\n  switch_key:\r\n    Shift_L: commit_text\r\n");
    }

    [Theory]
    [InlineData(false, false, "commit_code")]
    [InlineData(true, false, "commit_code")]
    [InlineData(false, true, "commit_code")]
    [InlineData(true, true, "commit_code")]
    [InlineData(true, false, "clear")]
    [InlineData(false, true, "commit_text")]
    public void EngineObeysTheShiftSetting(bool left, bool right, string composing)
    {
        var engine = EngineDir();
        if (engine == null) { log.WriteLine("没有引擎，跳过"); return; }
        var copy = Environment.GetEnvironmentVariable("IFB_RIME_COPY");
        var user = string.IsNullOrEmpty(copy) ? Directory.CreateTempSubdirectory("ifbshift").FullName : copy;
        var prefs = new RimePreferences { ShiftLeftSwitch = left, ShiftRightSwitch = right, ShiftComposing = composing };
        var custom = RimeConfigService.BuildDefaultCustomYaml(prefs);
        List<string> ids;
        if (string.IsNullOrEmpty(copy))
        {
            WriteTinySchemas(user);
            ids = ["plain", "preset", "own", "own_one"];
            custom = Regex.Replace(custom, @"(?m)^    - schema: .*\r?\n", "")
                .Replace("  schema_list:", "  schema_list:" + string.Concat(ids.Select(i => $"\n    - schema: {i}")));
        }
        else ids = Directory.GetFiles(Path.Combine(copy, "build"), "*.schema.yaml")
            // 只给别的方案做反查的零件没有中英切换
            .Where(f => File.ReadAllText(f).Contains("- ascii_composer")).Select(f => Path.GetFileName(f).Replace(".schema.yaml", "")).ToList();
        File.WriteAllText(Path.Combine(user, "default.custom.yaml"), custom, new UTF8Encoding(false));
        RimeConfigService.SyncShiftIntoSchemas(prefs, user);

        using var runtime = new Runtime(engine, Path.Combine(engine, "data"), user, string.IsNullOrEmpty(copy));
        var bad = new List<string>();
        foreach (var id in ids)
        {
            var s = RimeCreateSession();
            Assert.NotEqual(UIntPtr.Zero, s);
            if (RimeSelectSchema(s, id) == 0) { bad.Add($"{id} 打不开"); continue; }
            foreach (var typing in new[] { false, true })
            {
                Check(s, $"{id} 左{(typing ? "·打字中" : "")}", ShiftL, typing, left);
                Check(s, $"{id} 右{(typing ? "·打字中" : "")}", ShiftR, typing, right);
            }
            // Shift+字母是打大写，任何选项下都不切换
            RimeSetOption(s, "ascii_mode", 0);
            RimeProcessKey(s, ShiftL, ShiftMask);
            RimeProcessKey(s, 'A', ShiftMask);
            RimeProcessKey(s, 'A', ShiftMask | Release);
            RimeProcessKey(s, ShiftL, ShiftMask | Release);
            if (RimeGetOption(s, "ascii_mode") != 0) bad.Add($"{id} Shift+A 切换了");
            RimeDestroySession(s);
        }
        log.WriteLine($"{ids.Count} 个方案：{string.Join("、", ids)}");
        Assert.True(bad.Count == 0, string.Join("\n", bad));

        void Check(UIntPtr s, string what, int key, bool typing, bool expected)
        {
            for (var round = 0; round < 3; round++)
            {
                RimeSetOption(s, "ascii_mode", 0);
                RimeClearComposition(s);
                if (typing) { RimeProcessKey(s, 'n', 0); RimeProcessKey(s, 'i', 0); }
                RimeProcessKey(s, key, ShiftMask);
                RimeProcessKey(s, key, ShiftMask | Release);
                var switched = RimeGetOption(s, "ascii_mode") != 0;
                if (switched != expected) { bad.Add($"{what}：应{(expected ? "切换" : "不切换")}，实际{(switched ? "切换了" : "没切换")}"); return; }
                RimeClearComposition(s);
            }
        }
    }
}

[CollectionDefinition("rime engine", DisableParallelization = true)]
public class RimeEngineCollection;
