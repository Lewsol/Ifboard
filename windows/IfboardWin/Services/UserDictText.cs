using System.Buffers.Binary;
using System.Globalization;
using System.IO;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace IfboardWin.Services;

/// <summary>字表索引由 Rust 持有，按文件分批转换文本。文件解码、搜狗格式和落盘仍由 Windows 处理。</summary>
public sealed class UserDictText : SafeHandleZeroOrMinusOneIsInvalid
{
    public sealed record Coded(string Code, string Text, int Position, double Weight = 0);
    public sealed record Report(int Words, int Bad, int Codes);

    private UserDictText(IntPtr dict) : base(true) => SetHandle(dict);

    public static UserDictText From(IEnumerable<string> charTable)
    {
        var table = Encoding.UTF8.GetBytes(string.Join('\n', charTable));
        if (IfboardCore.NewDictionary(table, (nuint)table.Length, out var dict) != 0)
            throw new InvalidDataException("无法读取雾凇字表");

        return new UserDictText(dict);
    }

    protected override bool ReleaseHandle()
    {
        IfboardCore.FreeDictionary(handle);
        return true;
    }

    internal Report Convert(IEnumerable<string> lines, TextWriter words, TextWriter codes, int batchChars = 65536)
    {
        var state = new IfboardCore.Session();
        var batch = new StringBuilder();

        void Flush()
        {
            var input = Encoding.UTF8.GetBytes(batch.ToString());
            batch.Clear();
            if (IfboardCore.ConvertDictionary(this, ref state, input, (nuint)input.Length, out var w, out var c) != 0)
                throw new InvalidDataException("无法解析词库");

            try
            {
                words.Write(w.Text());
                foreach (var line in c.Text().Split('\n', StringSplitOptions.RemoveEmptyEntries))
                {
                    var fields = line.Split('\t');
                    var position = int.Parse(fields[1], CultureInfo.InvariantCulture);
                    var weight = double.TryParse(fields[2], NumberStyles.Float, CultureInfo.InvariantCulture, out var value) ? value : 0;
                    for (var i = 3; i < fields.Length; i++)
                    {
                        codes.Write(CodeLine(new Coded(fields[0], fields[i], position, weight)));
                        codes.Write('\n');
                    }
                }
            }
            finally
            {
                IfboardCore.Free(ref w);
                IfboardCore.Free(ref c);
            }
        }

        foreach (var line in lines)
        {
            batch.Append(line).Append('\n');
            if (batch.Length >= batchChars) Flush();
        }
        if (batch.Length != 0) Flush();

        return new Report(checked((int)state.Words), checked((int)state.Bad), checked((int)state.Codes));
    }

    public static string CodeLine(Coded c) => string.Create(CultureInfo.InvariantCulture, $"{c.Code}\t{c.Position}\t{c.Weight}\t{c.Text}");

    /// <summary>老词库常是 GBK 或 UTF-16，按内容认编码</summary>
    public static string Decode(byte[] bytes)
    {
        if (bytes is [0xFF, 0xFE, ..]) return Encoding.Unicode.GetString(bytes, 2, bytes.Length - 2);
        if (bytes is [0xFE, 0xFF, ..]) return Encoding.BigEndianUnicode.GetString(bytes, 2, bytes.Length - 2);
        try
        {
            return new UTF8Encoding(false, true).GetString(bytes);
        }
        catch (DecoderFallbackException)
        {
            Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
            return Encoding.GetEncoding("GB18030").GetString(bytes);
        }
    }

    // ---------------------------------------------------------------- 搜狗细胞词库 .scel

    private const int ScelGroups = 0x120, ScelPinyin = 0x1540;

    public static bool IsScel(ReadOnlySpan<byte> d) =>
        d.Length > ScelPinyin + 4 && d[0] == 0x40 && d[1] == 0x15 && d[4] is 0x44 or 0x45 && d[5] == 0x43 && d[6] == 0x53;

    /// <summary>把 .scel 读成「词&lt;Tab&gt;pin yin」一行行。文件是别人给的，长度全部核对，坏了就报错，不会读过头</summary>
    public static List<string> ReadScel(byte[] data)
    {
        if (!IsScel(data)) throw new InvalidDataException("不是搜狗的细胞词库");
        var at = ScelPinyin;
        int U16()
        {
            if (at + 2 > data.Length) throw new InvalidDataException("词库文件不完整");
            var v = BinaryPrimitives.ReadUInt16LittleEndian(data.AsSpan(at));
            at += 2;
            return v;
        }
        string Text(int bytes)
        {
            if ((bytes & 1) != 0 || at + bytes > data.Length) throw new InvalidDataException("词库文件不完整");
            var s = Encoding.Unicode.GetString(data, at, bytes);
            at += bytes;

            // SCEL 字段内的换行只分隔词和音节，批次中的 LF 留给记录边界。
            return s.Replace('\n', '\t');
        }
        var groups = BinaryPrimitives.ReadInt32LittleEndian(data.AsSpan(ScelGroups));
        var syllableCount = BinaryPrimitives.ReadInt32LittleEndian(data.AsSpan(at));
        at += 4;
        var syllables = new Dictionary<int, string>();
        for (var i = 0; i < syllableCount; i++)
        {
            var index = U16();
            syllables[index] = Text(U16());
        }
        var lines = new List<string>();
        for (var g = 0; g < groups; g++)
        {
            var words = U16();
            var indexes = U16() / 2;
            var code = new string[indexes];
            for (var i = 0; i < indexes; i++)
            {
                var index = U16();
                // 表外的编号是单个字母：编号减去表长就是第几个字母
                code[i] = syllables.TryGetValue(index, out var s) ? s
                    : index - syllableCount is >= 0 and < 26 and var letter ? ((char)('a' + letter)).ToString() : "?";
            }
            for (var i = 0; i < words; i++)
            {
                var word = Text(U16());
                var extra = U16();
                if (at + extra > data.Length) throw new InvalidDataException("词库文件不完整");
                at += extra;
                // 有的词库不带拼音表：只留词，注音交给字表
                lines.Add(syllables.Count == 0 ? word : word + "\t" + string.Join(' ', code));
            }
        }
        return lines;
    }
}
