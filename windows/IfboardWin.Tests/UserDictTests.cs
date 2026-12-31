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
    private static string Data(string name) => Path.Combine(AppContext.BaseDirectory, "user_dict", name);
    private readonly UserDictText T = UserDictText.From(File.ReadLines(Data("characters.tsv")));

    public void Dispose()
    {
        T.Dispose();
        Directory.Delete(_dir, true);
    }

    [Fact]
    public void SharedCodeTables()
    {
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
    [InlineData(1)]
    [InlineData(40)]
    [InlineData(65536)]
    public void SharedImportKeepsRowsAndCounts(int batchChars)
    {
        using var words = new StringWriter();
        using var codes = new StringWriter();
        var report = T.Convert(File.ReadLines(Data("import.txt")), words, codes, batchChars);
        Assert.Equal(new UserDictText.Report(12, 1, 6), report);
        Assert.Equal(File.ReadAllText(Data("words.tsv")), words.ToString());
        Assert.Equal(File.ReadAllText(Data("parsed.codes")), codes.ToString());
    }

    [Fact]
    public void FailedReplacementLeavesDisabledFilesAlone()
    {
        var file = Path.Combine(_dir, "词库.txt");
        var store = Path.Combine(_dir, "store");
        File.WriteAllText(file, "你好\nx=1,短语");
        var (name, _) = UserDictService.Import(file, store, T);
        UserDictService.SetEnabled(name, false, store);

        foreach (var (text, message) in new[] { ("", "文件里没有找到词"), ("你 ni'xx'y", "认不出这份词库的编码") })
        {
            File.WriteAllText(file, text);
            Assert.Equal(message, Assert.Throws<InvalidDataException>(() => UserDictService.Import(file, store, T)).Message);
            Assert.Equal(new UserDictService.Dict(name, false, 1, 1), UserDictService.List(store).Single());
            Assert.Empty(Directory.GetFiles(store, "*.part"));
        }

        File.WriteAllText(file, "好 hcnz 5.5");
        UserDictService.Import(file, store, T);
        Assert.Equal(["词库.codes"], Directory.GetFiles(store).Select(Path.GetFileName));
        Assert.Equal("hcnz\t0\t5.5\t好\n", File.ReadAllText(Path.Combine(store, "词库.codes")));
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public void LockedCodesKeepBothFilesAndEnabledState(bool enabled)
    {
        var file = Path.Combine(_dir, "词库.txt");
        var store = Path.Combine(_dir, "store");
        File.WriteAllText(file, "你\nx=1,旧短语");
        var (name, _) = UserDictService.Import(file, store, T);
        if (!enabled) UserDictService.SetEnabled(name, false, store);

        var suffix = enabled ? "" : ".off";
        var codes = Path.Combine(store, "词库.codes" + suffix);
        File.WriteAllText(file, enabled ? "好" : "好\nx=1,新短语");
        using (File.OpenRead(codes))
            Assert.Throws<IOException>(() => UserDictService.Import(file, store, T));

        Assert.Equal(new UserDictService.Dict(name, enabled, 1, 1), UserDictService.List(store).Single());
        Assert.Equal("你\tni\n", File.ReadAllText(Path.Combine(store, "词库.txt" + suffix)));
        Assert.Equal("x\t1\t0\t旧短语\n", File.ReadAllText(codes));
        Assert.Equal(2, Directory.GetFiles(store).Length);

        UserDictService.Rebuild(store, _dir, "auto");
        Assert.Equal(enabled, File.Exists(Path.Combine(_dir, "ifb_user.dict.yaml")));
        Assert.Equal(enabled, File.Exists(Path.Combine(_dir, "ifb_codes.txt")));
    }

    [Fact]
    public void ReadOnlyDisabledFileCannotBeReplacedByRenaming()
    {
        var file = Path.Combine(_dir, "词库.txt");
        var store = Directory.CreateDirectory(Path.Combine(_dir, "store")).FullName;
        var old = new FileInfo(Path.Combine(store, "词库.txt.off"));
        File.WriteAllText(old.FullName, "你\tni\n");
        File.WriteAllText(file, "好");

        old.IsReadOnly = true;
        try
        {
            Assert.Throws<UnauthorizedAccessException>(() => UserDictService.Import(file, store, T));
            Assert.Equal([old.FullName], Directory.GetFiles(store));
        }
        finally
        {
            old.IsReadOnly = false;
        }
    }

    [Fact]
    public void NativeErrorsAreNotEmptyImports()
    {
        var session = new IfboardCore.Session();
        Assert.NotEqual(0, IfboardCore.ConvertDictionary(T, ref session, [0xff], 1, out _, out _));
        Assert.Equal(0u, session.Lines);
        using var words = new StringWriter();
        Assert.Throws<OperationCanceledException>(() => T.Convert(Interrupted(), words, TextWriter.Null, 1));
        Assert.Equal(1, T.Convert(["你好"], words, TextWriter.Null).Words);

        static IEnumerable<string> Interrupted()
        {
            yield return "---";
            throw new OperationCanceledException();
        }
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

        // 词和音节里的换行都是字段分隔符，不能让它们在批次中开启新记录或 YAML 头。
        byte[] embedded = [.. d, 0, 0, 0, 0, .. U(3), .. U(0),
            .. S("你\n好"), .. U(0), .. S("好\n---"), .. U(0), .. S("西安"), .. U(0)];
        byte[] splitPinyin = [.. d, 1, 0, 0, 0, .. U(0), .. S("ni\nhao"),
            .. U(1), .. U(2), .. U(0), .. S("你好"), .. U(0)];
        using var words = new StringWriter();
        var rows = UserDictText.ReadScel(embedded).Concat(UserDictText.ReadScel(splitPinyin));
        Assert.Equal(new UserDictText.Report(4, 0, 0), T.Convert(rows, words, TextWriter.Null, 1));
        Assert.Equal("你\tni\n好\thao\n西安\txi an\n你好\tni hao\n", words.ToString());

        byte[] noTable = [.. d, 0, 0, 0, 0, .. U(1), .. U(0), .. S("你好"), .. U(0)];
        Assert.Equal(["你好"], UserDictText.ReadScel(noTable));
        var file = Path.Combine(_dir, "词库.scel");
        var store = Path.Combine(_dir, "store");
        File.WriteAllBytes(file, noTable);
        using (var f = File.OpenWrite(file)) f.SetLength(200L << 20);
        Assert.Equal(1, UserDictService.Import(file, store, T).Report.Words);
        Assert.Equal("你好\tni hao\n", File.ReadAllText(Path.Combine(store, "词库.txt")));
        using (var f = File.OpenWrite(file)) f.SetLength((200L << 20) + 1);
        Assert.Equal("文件太大了，不像是词库", Assert.Throws<InvalidDataException>(() => UserDictService.Import(file, store, T)).Message);
    }

    [Fact]
    public void DecodesOldEncodings()
    {
        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        Assert.Equal("你好", UserDictText.Decode(Encoding.GetEncoding("GBK").GetBytes("你好")));
        Assert.Equal("你好", UserDictText.Decode(Encoding.UTF8.GetBytes("你好")));
        Assert.Equal("𠀀", UserDictText.Decode(Encoding.GetEncoding("GB18030").GetBytes("𠀀")));
        Assert.Equal("你好", UserDictText.Decode([0xfe, 0xff, .. Encoding.BigEndianUnicode.GetBytes("你好")]));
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
