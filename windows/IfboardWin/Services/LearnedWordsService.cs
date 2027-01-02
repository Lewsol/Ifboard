using System.Globalization;
using System.IO;
using System.Text;
using System.Text.RegularExpressions;

namespace IfboardWin.Services;

/// <summary>
/// 管理自动学到的英文/字母数字词：从 Rime 同步快照（sync/*/ifb_learn.userdb.txt）读取词条与次数，
/// 同一个词的多种大小写按 PreferredForm 选择（与安卓 WordLearner.preferredForm 一致）；
/// 清除学习记录时更换词条版本，屏蔽时只隐藏，恢复后仍保留原次数。
/// </summary>
public static partial class LearnedWordsService
{
    public const int CaseWeight = 4;
    internal const string ClearFile = "ifb_learn_clear.txt";
    private const long RevisionLimit = 9007199254740991L;

    [GeneratedRegex(@"\A[a-z][a-z0-9'_-]{2,31}\z", RegexOptions.CultureInvariant)]
    private static partial Regex WordKey();

    public sealed record LearnedWordEntry(string Word, int Count);

    [GeneratedRegex(@"c=(-?\d+)", RegexOptions.CultureInvariant)]
    private static partial Regex CountRegex();

    /// <summary>
    /// 同一个词的几种大小写里该显示哪一种（与安卓 WordLearner.preferredForm 一致）：
    /// 大写写法的最大次数 × 4 ≥ 小写写法次数时用大写，否则用小写。
    /// 例如 Ifboard 2 次、ifboard 7 次 → 2×4 = 8 ≥ 7 → 返回 "Ifboard"。
    /// </summary>
    public static string PreferredForm(IReadOnlyDictionary<string, int> forms)
    {
        if (forms == null || forms.Count == 0)
            throw new ArgumentException("forms 不能为空", nameof(forms));

        string? bestUpper = null;
        var bestUpperCount = int.MinValue;
        string? bestLower = null;
        var bestLowerCount = int.MinValue;

        foreach (var (form, count) in forms)
        {
            if (form.Any(char.IsUpper))
            {
                if (bestUpper == null || count > bestUpperCount ||
                    count == bestUpperCount && string.CompareOrdinal(form, bestUpper) < 0)
                {
                    bestUpper = form;
                    bestUpperCount = count;
                }
            }
            else
            {
                if (bestLower == null || count > bestLowerCount)
                {
                    bestLower = form;
                    bestLowerCount = count;
                }
            }
        }

        if (bestUpper == null) return bestLower!;
        if (bestLower == null) return bestUpper;
        return (long)bestUpperCount * CaseWeight >= bestLowerCount ? bestUpper : bestLower;
    }

    public static HashSet<string> ParseBlocked(string? text)
    {
        var set = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        if (string.IsNullOrEmpty(text)) return set;
        foreach (var raw in text.TrimStart('\uFEFF').Split('\n'))
        {
            var s = raw.Trim();
            if (s.Length == 0 || s.StartsWith('#')) continue;
            set.Add(s.ToLowerInvariant());
        }
        return set;
    }

    public static HashSet<string> ReadBlocked(string rimeUserDir)
    {
        var path = Path.Combine(rimeUserDir, LearnLua.BlockFile);
        // 读失败时中止写入，不能用空表覆盖已有屏蔽项。
        return File.Exists(path) ? ParseBlocked(File.ReadAllText(path, Encoding.UTF8)) : new(StringComparer.OrdinalIgnoreCase);
    }

    public static void WriteBlocked(string rimeUserDir, IEnumerable<string> words)
    {
        Directory.CreateDirectory(rimeUserDir);
        var sorted = words
            .Select(w => w.Trim().ToLowerInvariant())
            .Where(w => w.Length > 0)
            .Distinct(StringComparer.Ordinal)
            .OrderBy(w => w, StringComparer.Ordinal)
            .ToList();

        var sb = new StringBuilder(LearnLua.BlockHeader);
        foreach (var w in sorted)
        {
            sb.Append(w).Append('\n');
        }
        // 这里只在用户改动时写：恢复了最后一个词也要让别的设备知道
        if (sorted.Count == 0) sb.Append(LearnLua.ClearedMark).Append('\n');

        var path = Path.Combine(rimeUserDir, LearnLua.BlockFile);
        SettingsSyncEngine.WriteAtomically(path, new UTF8Encoding(false).GetBytes(sb.ToString()), 0L);
    }

    // 版本 0 沿用旧格式。每次清除都生成新版本，旧快照即使又被同步回来也不会恢复词频。
    private static Dictionary<string, long> ParseClears(string text)
    {
        var result = new Dictionary<string, long>(StringComparer.Ordinal);
        foreach (var line in text.TrimStart('\uFEFF').Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries))
        {
            var parts = line.Split('\t');
            if (parts.Length != 2 || !WordKey().IsMatch(parts[0]) ||
                !long.TryParse(parts[1], NumberStyles.None, CultureInfo.InvariantCulture, out var revision) ||
                revision is <= 0 or >= RevisionLimit) continue;
            result[parts[0]] = Math.Max(result.GetValueOrDefault(parts[0]), revision);
        }
        return result;
    }

    private static Dictionary<string, long> ReadClears(string rimeUserDir)
    {
        var path = Path.Combine(rimeUserDir, ClearFile);
        return File.Exists(path) ? ParseClears(File.ReadAllText(path, Encoding.UTF8)) : new(StringComparer.Ordinal);
    }

    private static string EncodeClears(Dictionary<string, long> clears) => string.Concat(
        clears.OrderBy(kv => kv.Key, StringComparer.Ordinal)
            .Select(kv => FormattableString.Invariant($"{kv.Key}\t{kv.Value}\n")));

    internal static string MergeClears(string a, string b) =>
        EncodeClears(ParseClears(a + "\n" + b.TrimStart('\uFEFF')));

    internal static int ClearWords(string rimeUserDir, IEnumerable<string> words, long? now = null)
    {
        var clears = ReadClears(rimeUserDir);
        var revision = now ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var count = 0;
        foreach (var key in words.Select(w => w.Trim().ToLowerInvariant()).Distinct(StringComparer.Ordinal))
        {
            if (!WordKey().IsMatch(key)) continue;
            var next = Math.Max(revision, clears.GetValueOrDefault(key) + 1);
            if (next >= RevisionLimit) throw new InvalidDataException($"「{key}」的词条版本超出范围");
            clears[key] = next;
            count++;
        }
        if (count == 0) return 0;
        Directory.CreateDirectory(rimeUserDir);
        SettingsSyncEngine.WriteAtomically(Path.Combine(rimeUserDir, ClearFile), Encoding.UTF8.GetBytes(EncodeClears(clears)), 0L);
        return count;
    }

    /// <summary>
    /// 解析 Rime 同步目录中各设备快照（*/ifb_learn.userdb.txt）里未被屏蔽的英文学词条目（按使用次数降序）。
    /// 同一种大小写跨设备取最大值（避免合并后的快照重复相加），不同大小写计数合并并按 PreferredForm 选显示写法。
    /// </summary>
    public static IReadOnlyList<LearnedWordEntry> ListLearned(string rimeUserDir, string? syncRoot = null)
    {
        var blocked = ReadBlocked(rimeUserDir);
        var syncDir = string.IsNullOrWhiteSpace(syncRoot) ? Path.Combine(rimeUserDir, "sync") : syncRoot;
        if (!Directory.Exists(syncDir)) return [];

        var clears = ReadClears(rimeUserDir);
        var grouped = new Dictionary<string, Dictionary<string, int>>(StringComparer.OrdinalIgnoreCase);
        foreach (var devDir in Directory.EnumerateDirectories(syncDir))
        {
            var file = Path.Combine(devDir, "ifb_learn.userdb.txt");
            if (!File.Exists(file)) continue;
            try
            {
                foreach (var line in File.ReadLines(file, Encoding.UTF8))
                {
                    if (line.Length == 0 || line[0] == '#') continue;
                    var parts = line.Split('\t');
                    if (parts.Length < 3) continue;
                    var word = parts[1].Trim();
                    if (word.Length == 0) continue;
                    var m = CountRegex().Match(parts[2]);
                    if (!m.Success || !int.TryParse(m.Groups[1].Value, out var count) || count <= 0) continue;
                    var key = word.ToLowerInvariant();
                    if (blocked.Contains(key) || !WordKey().IsMatch(key)) continue;
                    var code = clears.TryGetValue(key, out var rev) ? FormattableString.Invariant($"{key}~{rev}") : key;
                    if (parts[0].TrimEnd() != code) continue;

                    if (!grouped.TryGetValue(key, out var forms))
                    {
                        forms = new Dictionary<string, int>(StringComparer.Ordinal);
                        grouped[key] = forms;
                    }
                    if (!forms.TryGetValue(word, out var prev) || count > prev)
                        forms[word] = count;
                }
            }
            catch
            {
                // 单个快照文件可读失败时跳过，不影响其他设备快照
            }
        }

        return grouped.Values
            .Select(forms => new LearnedWordEntry(PreferredForm(forms), (int)Math.Min(int.MaxValue, forms.Values.Sum(c => (long)c))))
            .OrderByDescending(x => x.Count)
            .ThenBy(x => x.Word, StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    public static int BlockWords(string rimeUserDir, IEnumerable<string> words)
    {
        var toAdd = words
            .Select(w => w.Trim().ToLowerInvariant())
            .Where(w => w.Length > 0)
            .Distinct(StringComparer.Ordinal)
            .ToList();
        if (toAdd.Count == 0) return 0;

        var existing = ReadBlocked(rimeUserDir);
        var added = 0;
        foreach (var w in toAdd)
        {
            if (existing.Add(w)) added++;
        }
        WriteBlocked(rimeUserDir, existing);
        return added;
    }

    /// <summary>把词从屏蔽表里拿出来，以后照常出现和学习；返回是否真的有这个词</summary>
    public static bool UnblockWord(string rimeUserDir, string word)
    {
        var existing = ReadBlocked(rimeUserDir);
        if (!existing.Remove(word.Trim().ToLowerInvariant())) return false;
        WriteBlocked(rimeUserDir, existing);
        return true;
    }

    public static int ClearAllLearned(string rimeUserDir, string? syncRoot = null)
    {
        var all = ListLearned(rimeUserDir, syncRoot);
        return ClearWords(rimeUserDir, all.Select(e => e.Word));
    }
}
