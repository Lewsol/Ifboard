using System.IO;
using System.Text;
using IfboardWin.Models;
using IfboardWin.Services;
using Xunit;

namespace IfboardWin.Tests;

/// <summary>用例和安卓端 UserDictTextTest.kt 对应，两边认出来的结果要一样</summary>
public class UserDictTests : IDisposable
{
    private readonly string _dir = Directory.CreateTempSubdirectory("ifbdict").FullName;
    private static readonly UserDictText T = UserDictText.From(
        ["你\tni\t100", "好\thao\t90", "好\thao4\t1", "西\txi\t5", "安\tan\t5", "先\txian\t9", "绿\tlv\t3", "略\tlve\t3", "嗯\tng\t3"]);

    public void Dispose() => Directory.Delete(_dir, true);

    private static string? Read(string line) => T.ParseLine(line) is { } e ? e.Word + "|" + string.Join(' ', e.Syllables) : null;

    [Fact]
    public void SharedCodeTables()
    {
        static string Data(string name) => Path.Combine(AppContext.BaseDirectory, "user_dict", name);
        var numbers = CodeTable.FromFiles([Data("numbers.codes")], "auto");
        Assert.Equal(8, numbers.Count);
        Assert.Equal(File.ReadAllBytes(Data("windows.txt")), numbers.Bytes);

        foreach (var row in File.ReadLines(Data("cases.tsv")).Skip(1))
        {
            var fields = row.Split('\t');
            var files = fields[3].Split(',').Select(Data).ToArray();
            var table = CodeTable.FromFiles(files, fields[0]);
            Assert.Equal(int.Parse(fields[1]), table.Count);
            Assert.Equal(fields[2] == "-" ? [] : File.ReadAllBytes(Data(fields[2])), table.Bytes);

            var store = Directory.CreateDirectory(Path.Combine(_dir, Guid.NewGuid().ToString())).FullName;
            for (int i = 0; i < files.Length; i++)
                File.Copy(files[i], Path.Combine(store, $"{i}.codes"));
            var target = Path.Combine(_dir, "ifb_codes.txt");
            File.WriteAllText(target, "旧码表");
            UserDictService.Rebuild(store, _dir, fields[0]);
            if (fields[2] == "-") Assert.False(File.Exists(target));
            else Assert.Equal(File.ReadAllBytes(Data(fields[2])), File.ReadAllBytes(target));
        }
    }

    [Fact]
    public void InvalidUtf8IsNotAnEmptyTable()
    {
        using var input = new MemoryStream();
        input.WriteByte(0xff);
        Assert.Throws<InvalidDataException>(() => CodeTable.Generate(input, "auto"));
        Assert.Empty(CodeTable.FromFiles([], "auto").Bytes);
    }

    [Fact]
    public void NativeTableMatchesExistingOrder()
    {
        var random = new Random(41);
        var files = new List<string>();
        var entries = new List<UserDictText.Coded>();
        for (int i = 0; i < 5; i++)
        {
            var file = Path.Combine(_dir, $"{i}.codes");
            var lines = Enumerable.Range(0, 1000).Select(_ =>
                new UserDictText.Coded($"c{random.Next(20)}", $"词{random.Next(80)}", random.Next(4), random.Next(10))).ToList();
            entries.AddRange(lines);
            File.WriteAllText(file, string.Join("\r\n", lines.Select(UserDictText.CodeLine)));
            files.Add(file);
        }

        // 以旧版排序和去重规则作对照，正式包只保留 Rust 实现。
        var rows = entries.OrderBy(c => c.Code, StringComparer.Ordinal)
            .ThenBy(c => c.Position == 0 ? 2 : c.Position).ThenByDescending(c => c.Weight)
            .DistinctBy(c => (c.Code, c.Text)).Select(c => $"{c.Code}\t{c.Position}\t{c.Text}\n");
        var body = string.Concat(rows);
        foreach (var place in UserDictService.Places)
        {
            var table = CodeTable.FromFiles(files, place);
            Assert.Equal(entries.Count, table.Count);
            Assert.Equal(Encoding.UTF8.GetBytes($"#\t{place}\n{body}"), table.Bytes);
        }
    }

    [Fact]
    public async Task RebuildAfterPartialImportAndRestorePreservesPlacement()
    {
        var store = Path.Combine(_dir, "dicts");
        var rime = Path.Combine(_dir, "rime");
        var file = Path.Combine(_dir, "test.txt");
        File.WriteAllText(file, "你好 ni hao\naaod=1,腌\naaod=2,测试短语");
        UserDictService.Import(file, store, T);
        File.WriteAllText(file, "");
        Assert.Throws<InvalidDataException>(() => UserDictService.Import(file, store, T));
        UserDictService.Rebuild(store, rime, "auto");
        var target = Path.Combine(rime, "ifb_codes.txt");
        Assert.Equal("#\tauto\naaod\t1\t腌\naaod\t2\t测试短语\n", File.ReadAllText(target));

        File.WriteAllText(Path.Combine(store, "code_place"), "second");
        UserDictService.Rebuild(store, rime, "second");
        var (zip, _) = BackupService.CreateBackupZipBytes(rime, null, null, new AppSettings(), dictsDir: store);
        var restored = Path.Combine(_dir, "restored");
        var data = Path.Combine(_dir, "data");
        var dicts = Path.Combine(data, "dicts");
        await BackupService.ImportBackupZipBytesAsync(zip, restored, data, null, new AppSettings(), _ => { }, _ =>
        {
            UserDictService.Rebuild(dicts, restored, File.ReadAllText(Path.Combine(dicts, "code_place")));
            return Task.CompletedTask;
        });

        Assert.Equal(File.ReadAllBytes(target), File.ReadAllBytes(Path.Combine(restored, "ifb_codes.txt")));
    }

    [Theory]
    [InlineData("你好 ni'hao 1000")]
    [InlineData("你好\tni hao\t5")]
    [InlineData("'ni'hao 你好")]
    [InlineData("你好 nihao")]
    [InlineData("你好,ni hao,3")]
    [InlineData("你好")]
    [InlineData("你好\tNi Hao\t1e-05")]
    [InlineData("你好 ni3 hao3")]
    public void ReadsTheUsualFormats(string line) => Assert.Equal("你好|ni hao", Read(line));

    [Fact]
    public void FixesSpelling()
    {
        Assert.Equal("西安|xi an", Read("西安 xian 1"));
        Assert.Equal("绿|lv", Read("绿 lü"));
        Assert.Equal("略|lve", Read("略 lue"));
    }

    [Fact]
    public void ShapeCodesKeepTheirCode()
    {
        var words = new List<UserDictText.Entry>();
        var codes = new List<UserDictText.Coded>();
        var r = T.Convert(["你 nirx", "好\thcnz\t20", "xifk 西 先", "你 ni'xx'y"], codes.Add, words.Add);
        Assert.Empty(words);
        Assert.Equal((4, 1), (r.Codes, r.Bad));
        Assert.Equal(["nirx你", "hcnz好", "xifk西", "xifk先"], codes.Select(c => c.Code + c.Text));
        Assert.Equal(20, codes[1].Weight);
    }

    [Fact]
    public void ImportsUtf16PhrasesAndSwitchesThem()
    {
        var file = Path.Combine(_dir, "小鹤音形单字.ini");
        File.WriteAllText(file, "[小鹤音形单字]\r\naaod=1,腌\r\naao=1,腌\r\nni=2,你\r\nyx,1=me@example.com\r\n; 注释\r\nsj=1,#$datetime\r\n", Encoding.Unicode);
        var (store, rime) = (Path.Combine(_dir, "store"), Path.Combine(_dir, "rime"));
        var (name, r) = UserDictService.Import(file, store, T);
        Assert.Equal((0, 4), (r.Words, r.Codes));
        UserDictService.Rebuild(store, rime, "auto");
        var codes = Path.Combine(rime, "ifb_codes.txt");
        Assert.Equal("#\tauto\naao\t1\t腌\naaod\t1\t腌\nni\t2\t你\nyx\t1\tme@example.com\n", File.ReadAllText(codes));
        Assert.False(File.Exists(Path.Combine(rime, "ifb_user.dict.yaml")));

        UserDictService.SetEnabled(name, false, store);
        Assert.False(UserDictService.List(store).Single().Enabled);
        UserDictService.Rebuild(store, rime, "auto");
        Assert.False(File.Exists(codes));
        UserDictService.SetEnabled(name, true, store);
        Assert.Equal(new UserDictService.Dict(name, true, 0, 4), UserDictService.List(store).Single());
    }

    [Fact]
    public void PinyinWordsGoIntoThePack()
    {
        var file = Path.Combine(_dir, "a.dict.yaml");
        File.WriteAllBytes(file, Encoding.UTF8.GetBytes("# 说明\n---\nname: 你好\n...\n你好\tni hao\t1\nabc 1\n"));
        var (name, r) = UserDictService.Import(file, Path.Combine(_dir, "s"), T);
        Assert.Equal(("a", 1, 0), (name, r.Words, r.Codes));
        UserDictService.Rebuild(Path.Combine(_dir, "s"), Path.Combine(_dir, "r"), "auto");
        var pack = File.ReadAllText(Path.Combine(_dir, "r", "ifb_user.dict.yaml"));
        Assert.Contains("name: ifb_user\n", pack);
        Assert.EndsWith("...\n你好\tni hao\t1000\n", pack);
    }

    [Fact]
    public void ReadsScel()
    {
        static byte[] U(int v) => [(byte)v, (byte)(v >> 8)];
        static byte[] S(string s) => [.. U(s.Length * 2), .. Encoding.Unicode.GetBytes(s)];
        var d = new byte[0x1540];
        new byte[] { 0x40, 0x15, 0, 0, 0x44, 0x43, 0x53, 1 }.CopyTo(d, 0);
        d[0x120] = 1;
        byte[] all = [.. d, 2, 0, 0, 0, .. U(0), .. S("ni"), .. U(1), .. S("hao"),
            .. U(1), .. U(4), .. U(0), .. U(1), .. S("你好"), .. U(2), 9, 9];
        Assert.Equal(["你好\tni hao"], UserDictText.ReadScel(all));
        Assert.Throws<InvalidDataException>(() => UserDictText.ReadScel(all[..^4]));
    }

    [Fact]
    public void DecodesOldEncodings()
    {
        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        Assert.Equal("你好", UserDictText.Decode(Encoding.GetEncoding("GBK").GetBytes("你好")));
        Assert.Equal("你好", UserDictText.Decode(Encoding.UTF8.GetBytes("你好")));
    }

    [Fact]
    public void SchemasLoadThePackOnce()
    {
        var yaml = RimeConfigService.BuildRimeIceCustomYaml(new RimePreferences());
        Assert.Single(System.Text.RegularExpressions.Regex.Matches(yaml, "translator/packs/"));
        Assert.Contains("engine/filters/@before 7: lua_filter@*ifb_codes", yaml);
        Assert.Contains("engine/filters/@before 5: lua_filter@*ifb_codes", RimeConfigService.BuildFlypyCustomYaml(new RimePreferences()));
    }
}
