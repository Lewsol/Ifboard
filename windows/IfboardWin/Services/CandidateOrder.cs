using System.Globalization;
using System.Text;

namespace IfboardWin.Services;

/// <summary>与 ifb_candidates.lua、安卓 CandidateOrder.kt 共用。位置 0 撤销，-1 隐藏。</summary>
internal static class CandidateOrder
{
    public const string FileName = "ifb_candidates.txt";
    public sealed record Row(string Schema, string Code, string Word, int Position, int Span, long Revision)
    {
        public string Key => $"{Schema}\t{Code}\t{Word}";
        public bool Hidden => Position == -1;
        public bool SameGroup(Row other) => Schema == other.Schema && Code == other.Code;
    }

    public static List<Row> Parse(string text)
    {
        var rows = new List<Row>();
        foreach (var line in text.TrimStart('\uFEFF').Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries))
        {
            var f = line.Split('\t');
            if (f.Length != 6 || f.Any(string.IsNullOrEmpty) ||
                !int.TryParse(f[3], CultureInfo.InvariantCulture, out var pos) || pos is < -1 or > 65536 ||
                !int.TryParse(f[4], CultureInfo.InvariantCulture, out var span) || span <= 0 || span > Encoding.UTF8.GetByteCount(f[1]) ||
                !long.TryParse(f[5], CultureInfo.InvariantCulture, out var rev) || rev is <= 0 or >= 9007199254740991L) continue;
            rows.Add(new(f[0], f[1], f[2], pos, span, rev));
        }
        // 同版本时撤销优先，其次隐藏。
        return rows.GroupBy(r => r.Key).Select(g => g.OrderByDescending(r => r.Revision)
            .ThenByDescending(r => r.Position == 0).ThenBy(r => r.Position).ThenBy(r => r.Span).First()).ToList();
    }

    private static string Encode(IEnumerable<Row> rows) => string.Concat(rows.OrderBy(r => r.Key, StringComparer.Ordinal)
        .Select(r => FormattableString.Invariant($"{r.Key}\t{r.Position}\t{r.Span}\t{r.Revision}\n")));

    public static string Merge(string local, string remote) => Encode(Parse(local + "\n" + remote.TrimStart('\uFEFF')));

    public static List<Row> Visible(IEnumerable<Row> rows) => rows.Where(r => r.Position != 0)
        .OrderBy(r => r.Schema, StringComparer.Ordinal).ThenBy(r => r.Code, StringComparer.Ordinal)
        .ThenBy(r => r.Hidden).ThenBy(r => r.Position).ThenByDescending(r => r.Revision)
        .ThenBy(r => r.Word, StringComparer.Ordinal).ToList();

    public static string? Edit(string text, Row from, Row? to, long now)
    {
        var rows = Parse(text);
        if (!rows.Contains(from) || from.Position == 0) return null;
        var group = Visible(rows.Where(from.SameGroup));
        var rev = Math.Max(now, group.Max(r => r.Revision) + 1);
        if (to == null) return Encode(rows.Select(r => r == from ? r with { Position = 0, Revision = rev } : r));
        var order = group.Where(r => !r.Hidden).ToList();
        if (!order.Contains(from) || !order.Contains(to) || from == to) return null;
        int slot = 0;
        var slots = order.Select(r => slot = Math.Max(slot + 1, r.Position)).ToArray();
        var target = order.IndexOf(to);
        order.Remove(from);
        order.Insert(target, from);
        var positions = order.Zip(slots).ToDictionary(p => p.First, p => p.Second);
        return Encode(rows.Select(r => positions.TryGetValue(r, out var pos) && pos != r.Position
            ? r with { Position = pos, Revision = rev } : r));
    }
}
