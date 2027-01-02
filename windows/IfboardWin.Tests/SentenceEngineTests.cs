using System.Diagnostics;
using System.IO;
using IfboardWin.Models;
using IfboardWin.Services;
using Xunit;
using Xunit.Abstractions;
using static IfboardWin.Tests.TestRime;

namespace IfboardWin.Tests;

[Collection("rime engine")]
public class SentenceEngineTests(ITestOutputHelper log)
{
    [Fact]
    public void LongSentenceCorrections()
    {
        var engine = EngineDir();
        if (engine == null) { log.WriteLine("未准备 Windows Rime，跳过"); return; }
        var data = Path.Combine(engine, "..", "stage-public", "rime-data");
        if (!Directory.Exists(data)) { log.WriteLine("未准备雾凇词典，跳过"); return; }
        var rows = File.ReadAllLines(Path.Combine(engine, "..", "..", "ifboard", "testdata", "long_sentence.tsv"))
            .Where(l => l.Length > 0 && !l.StartsWith('#')).Select(l => l.Split('\t')).ToArray();
        var user = Directory.CreateTempSubdirectory("ifbsentence").FullName;
        // 仅测试目录加对照开关。两轮均开启 Rime 自带拼写纠错，共用词库与进程。
        WriteScripts(user, "local fix = (function()\n" + LearnLua.SentenceSource +
            "\nend)()\nreturn function(env, ...) if not env.engine.context:get_option('_baseline') then return fix(env, ...) end end\n");
        var prefs = new RimePreferences { EnableCorrection = true, AsciiAutoSpace = false, KeepBothSchemas = true };
        prefs.ExtraSchemas = [.. RimeSchemaCatalog.OtherDoublePinyin, "luna_pinyin"];
        foreach (var id in RimeSchemaCatalog.OtherDoublePinyin)
            File.WriteAllText(Path.Combine(user, id + ".custom.yaml"), RimeConfigService.BuildDoublePinyinCustomYaml(prefs));
        foreach (var file in new[] { "luna_pinyin.schema.yaml", "luna_pinyin.dict.yaml", "pinyin.yaml", "stroke.dict.yaml", "essay.txt", "symbols.yaml" })
            File.Copy(Path.Combine(engine, "data", file), Path.Combine(user, file));
        RimeConfigService.SyncLunaCorrection(user, true);
        File.WriteAllText(Path.Combine(user, "default.custom.yaml"), RimeConfigService.BuildDefaultCustomYaml(prefs));
        File.WriteAllText(Path.Combine(user, "rime_ice.custom.yaml"), RimeConfigService.BuildRimeIceCustomYaml(prefs));
        File.WriteAllText(Path.Combine(user, "double_pinyin_flypy.custom.yaml"), RimeConfigService.BuildFlypyCustomYaml(prefs));
        using var runtime = new Runtime(engine, data, user, true);
        var s = RimeCreateSession();
        Assert.NotEqual(UIntPtr.Zero, s);
        try
        {
            string[] Type(string code, bool baseline, List<double>? times = null)
            {
                RimeClearComposition(s);
                RimeSetOption(s, "_baseline", baseline ? 1 : 0);
                foreach (var ch in code[..^1]) RimeProcessKey(s, ch, 0);
                var t = Stopwatch.GetTimestamp();
                RimeProcessKey(s, code[^1], 0);
                var page = Page(s);
                times?.Add(Stopwatch.GetElapsedTime(t).TotalMicroseconds);
                Assert.NotEmpty(page);
                return page;
            }
            void CommitFirst(string expected)
            {
                RimeProcessKey(s, ' ', 0);
                Assert.Equal(expected, Committed(s));
            }

            var layouts = File.ReadAllLines(Path.Combine(engine, "..", "..", "ifboard", "testdata", "sentence_layouts.tsv"))
                .Where(l => l.Length > 0 && !l.StartsWith('#')).Select(l => l.Split('\t'))
                .Where(r => prefs.ExtraSchemas.Contains(r[0])).ToArray();
            foreach (var id in prefs.ExtraSchemas) Assert.Contains(layouts, row => row[0] == id);
            foreach (var row in layouts)
            {
                var id = row[0];
                Assert.NotEqual(0, RimeSelectSchema(s, id));
                RimeSetOption(s, "ascii_mode", 0);
                var clean = Type(row[2], false);
                var original = Type(row[3], true);
                var choices = Type(row[3], false);
                log.WriteLine($"{id} {row[3]} clean={clean[0]} {original[0]} -> {string.Join(" / ", choices.Take(3))}");
                Assert.Equal(row[4], clean[0]);
                Assert.NotEqual(row[4], original[0]);
                Assert.Equal(row[4], choices[0]);
                Assert.Contains(original[0], choices);
                CommitFirst(row[4]);
            }
            foreach (var (mode, id) in new[] { ("Pinyin", "rime_ice"), ("Flypy", "double_pinyin_flypy") })
            {
                Assert.NotEqual(0, RimeSelectSchema(s, id));
                RimeSetOption(s, "ascii_mode", 0);
                var samples = rows.Where(r => r[0] == mode).ToArray();
                var before = new List<double>();
                var after = new List<double>();
                int errors = 0, hits = 0, oldHits = 0, wrong = 0, oldWrong = 0;
                for (var round = 0; round < 4; round++)
                foreach (var row in samples)
                {
                    var code = row[2];
                    var want = row[3];
                    var old = Type(code, true, round > 0 ? before : null);
                    var page = Type(code, false, round > 0 ? after : null);
                    if (round != 1) continue;
                    log.WriteLine($"{code} {want} {old[0]} -> {string.Join(" / ", page.Take(2))}");
                    Assert.Contains(old[0], page);
                    if (row[1] == "clean")
                    {
                        if (old[0] != want) oldWrong++;
                        if (page[0] != want) wrong++;
                        Assert.Equal(old[0], page[0]);
                    }
                    else
                    {
                        errors++;
                        if (old[0] == want) oldHits++;
                        if (page[0] == want) hits++;
                    }
                }
                static string Stats(List<double> times)
                {
                    times.Sort();
                    return $"{times[times.Count/2]:F0}/{times[times.Count*95/100]:F0}us";
                }
                log.WriteLine($"{mode} errors={errors} first={oldHits}->{hits} clean={samples.Length-errors} wrong={oldWrong}->{wrong} p50/p95={Stats(before)}->{Stats(after)}");
                Assert.True(hits > oldHits);
                var example = mode == "Pinyin" ? "jintianwanshangyiqichifna" : "jbtmwjuhyiqiiijf";
                var original = Type(example, true, null)[0];
                var choices = Type(example, false, null);
                Assert.Equal("今天晚上一起吃饭", choices[0]);
                Assert.Equal(original, choices[1]);
                CommitFirst(choices[0]);
            }
        }
        finally { RimeDestroySession(s); }
    }
}
