using System.IO;
using IfboardWin.Models;
using IfboardWin.Services;
using Xunit;
using Xunit.Abstractions;
using static IfboardWin.Tests.TestRime;

namespace IfboardWin.Tests;

[Collection("rime engine")]
public class MixedInputEngineTests(ITestOutputHelper log)
{
    [Fact]
    public void MixedInput()
    {
        var engine = EngineDir();
        if (engine == null) { log.WriteLine("未准备 Windows Rime，跳过"); return; }
        var data = Path.Combine(engine, "..", "stage-public", "rime-data");
        if (!Directory.Exists(data)) { log.WriteLine("未准备雾凇词典，跳过"); return; }
        var user = Directory.CreateTempSubdirectory("ifbmixed").FullName;
        WriteScripts(user);
        File.WriteAllText(Path.Combine(user, "ifb_learn_en.txt"), "MyWidget\t3\nmywidget\t5\n");
        File.WriteAllText(Path.Combine(user, LearnLua.BlockFile), "GitLab\n");
        var prefs = new RimePreferences { EnableCorrection = false, AsciiAutoSpace = false, KeepBothSchemas = true };
        prefs.ExtraSchemas = [.. RimeSchemaCatalog.OtherDoublePinyin];
        foreach (var id in prefs.ExtraSchemas)
            File.WriteAllText(Path.Combine(user, id + ".custom.yaml"), RimeConfigService.BuildDoublePinyinCustomYaml(prefs));
        File.WriteAllText(Path.Combine(user, "default.custom.yaml"), RimeConfigService.BuildDefaultCustomYaml(prefs));
        File.WriteAllText(Path.Combine(user, "rime_ice.custom.yaml"), RimeConfigService.BuildRimeIceCustomYaml(prefs));
        prefs.MixedSpace = false;
        File.WriteAllText(Path.Combine(user, "double_pinyin_flypy.custom.yaml"), RimeConfigService.BuildFlypyCustomYaml(prefs));
        using var runtime = new Runtime(engine, data, user, true);
        var s = RimeCreateSession();
        Assert.NotEqual(UIntPtr.Zero, s);
        try
        {
            string[] Type(string code)
            {
                RimeClearComposition(s);
                foreach (var ch in code) RimeProcessKey(s, ch, 0);
                Assert.Empty(TakeCommit(s));
                var page = Page(s);
                log.WriteLine($"{code}: {string.Join(" / ", page)}");
                return page;
            }
            void Pick(int index, string expected)
            {
                Assert.InRange(index, 0, 4);
                RimeProcessKey(s, index == 0 ? ' ' : '1' + index, 0);
                Assert.Equal(expected, Committed(s));
            }
            var rows = File.ReadAllLines(Path.Combine(engine, "..", "..", "ifboard", "testdata", "mixed_input.tsv"))
                .Where(l => l.Length > 0 && !l.StartsWith('#')).Select(l => l.Split('\t')).ToArray();
            foreach (var id in new[] { "rime_ice", "double_pinyin_flypy" }.Concat(prefs.ExtraSchemas))
            {
                log.WriteLine(id);
                Assert.NotEqual(0, RimeSelectSchema(s, id));
                RimeSetOption(s, "ascii_mode", 0);
                var samples = rows.Where(r => r[0] == id).ToArray();
                Assert.NotEmpty(samples);
                foreach (var row in samples)
                {
                    var code = row[1];
                    var want = row[id == "double_pinyin_flypy" ? 2 : 3];
                    var page = Type(code);
                    Assert.Single(page, word => word == want);
                    Assert.Contains(code, page);
                    if (row[4] == "first") Assert.Equal(want, page[0]);
                    else Assert.Equal("我爱你", page[0]);
                    Pick(Array.IndexOf(page, want), want);
                }
                if (id != "rime_ice" && id != "double_pinyin_flypy") continue;
                for (var i = 0; i < 3; i++) Pick(Array.IndexOf(Type("woaini"), "woaini"), "woaini");
                Assert.Equal("我爱你", Type("woaini")[0]);
                Pick(0, "我爱你");
                if (id != "rime_ice") continue;

                Assert.Equal("我 AI 你", Type("wo'ai'ni")[0]);
                Pick(1, "我爱你");
                var partial = Array.IndexOf(Type("woaini"), "我爱");
                Assert.InRange(partial, 1, 4);
                RimeProcessKey(s, '1' + partial, 0);
                Assert.Equal("你", Page(s)[0]);
                Pick(0, "我爱你");

                // 使用频率和大小写共享英文补全规则。被屏蔽的片段不能拼回整句。
                Assert.Equal("我在用 MyWidget 写代码", Type("wozaiyongmywidgetxiedaima")[0]);
                Assert.DoesNotContain("我用 GitLab", Type("woyonggitlab"));
                Assert.DoesNotContain("wozaiyong", Type("wozaiyong"));
                Assert.DoesNotContain("jintianwanshangyiqichifna", Type("jintianwanshangyiqichifna"));
                Assert.Equal("今天晚上一起吃饭", Type("jintianwanshangyiqichifan")[0]);

                Type("woyonggithubx");
                RimeProcessKey(s, 0xff08, 0);
                Pick(0, "我用 GitHub");
                foreach (var code in new[] { "nihao", "nv", "lv", "xi'an" })
                {
                    var word = Type(code)[0];
                    RimeProcessKey(s, '1', 0);
                    Assert.Equal(word, Committed(s));
                }

                // 还原应用能收到的完整文本，包括引擎直接转发的字符以及回车提交的组字。
                foreach (var code in new[] { "chatgpt@example.com", "www.example.com", "https://openai.com", "3.14", "v1.2.3" })
                {
                    RimeClearComposition(s);
                    var text = "";
                    foreach (var ch in code)
                    {
                        if (RimeProcessKey(s, ch, 0) == 0) text += ch;
                        text += TakeCommit(s);
                    }
                    RimeProcessKey(s, 0xff0d, 0);
                    Assert.Equal(code, text + TakeCommit(s));
                }
            }
        }
        finally { RimeDestroySession(s); }
    }
}
