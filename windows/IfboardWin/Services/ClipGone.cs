using System.Globalization;

namespace IfboardWin.Services;

/// <summary>
/// 「粘贴并删除」删掉的内容：记着它们的哈希，别的设备也跟着删，晚到的补发也不再收。
/// 安卓端 ClipGone.kt 规则一样。只记哈希和时间，不记内容；一天后忘掉。
///
/// 传输写法：「哈希前 32 位:删除时间」，多条用逗号隔开，放在 op 为 gone 的消息头里，
/// 也顺带放进握手和其他剪贴板消息，这样当时没联网的设备连上以后也会删。旧版不认，会忽略。
/// </summary>
public sealed class ClipGone
{
    public const long KeepMs = 24 * 60 * 60_000L;
    public const int Max = 40;
    /// <summary>历史记录的时间是各台设备自己的钟，差一点也要删得掉</summary>
    public const long ClockSlackMs = 2 * 60_000L;
    private const int KeyLen = 32;

    public readonly record struct Entry(string Hash, long Ts);

    private readonly object _lock = new();
    private readonly List<Entry> _items;
    private readonly Action<string>? _onChanged;

    public ClipGone(string? saved, long now, Action<string>? onChanged = null)
    {
        _items = Parse(saved);
        _onChanged = onChanged;
        Prune(now);
    }

    /// <summary>本机删的；ts 要不早于内容自己的时间</summary>
    public List<Entry> Add(IEnumerable<string> hashes, long ts, long now) =>
        Merge(hashes.Select(h => new Entry(Key(h), ts)).ToList(), now);

    /// <summary>别的设备删的；返回里面以前没见过的（要照着删、照着转发的）</summary>
    public List<Entry> Merge(string? text, long now) => Merge(Parse(text), now);

    private List<Entry> Merge(List<Entry> list, long now)
    {
        lock (_lock)
        {
            var fresh = list.Where(e => e.Ts > now - KeepMs && e.Ts > TsOf(e.Hash)).ToList();
            if (fresh.Count == 0) return fresh;
            foreach (var e in fresh)
            {
                _items.RemoveAll(i => i.Hash == e.Hash);
                _items.Add(e);
            }
            Prune(now);
            _onChanged?.Invoke(Encode());
            return fresh;
        }
    }

    private long TsOf(string key) => _items.FirstOrDefault(i => i.Hash == key).Ts;

    /// <summary>这条内容是不是删掉之前的那次复制：是就不收、不补发</summary>
    public bool Covers(string hash, long ts)
    {
        lock (_lock) return TsOf(Key(hash)) is > 0 and var t && ts <= t;
    }

    /// <summary>删掉以后又复制了同样的内容：时间要比删除的时间晚，别的设备才会收</summary>
    public long TsForCopy(string hash, long now)
    {
        lock (_lock) return Math.Max(now, TsOf(Key(hash)) + 1);
    }

    public string Encode()
    {
        lock (_lock) return string.Join(',', _items.Select(i => $"{i.Hash}:{i.Ts.ToString(CultureInfo.InvariantCulture)}"));
    }

    private void Prune(long now)
    {
        _items.RemoveAll(i => i.Ts <= now - KeepMs);
        if (_items.Count > Max) _items.RemoveRange(0, _items.Count - Max);
    }

    public static string Key(string hash) => hash.Length > KeyLen ? hash[..KeyLen].ToLowerInvariant() : hash.ToLowerInvariant();

    public static List<Entry> Parse(string? text)
    {
        var list = new List<Entry>();
        foreach (var part in (text ?? "").Split(','))
        {
            var at = part.IndexOf(':');
            if (at != KeyLen || !part.AsSpan(0, at).ToString().All(c => c is >= '0' and <= '9' or >= 'a' and <= 'f')) continue;
            if (long.TryParse(part.AsSpan(at + 1), NumberStyles.None, CultureInfo.InvariantCulture, out var ts) && ts > 0)
                list.Add(new Entry(part[..at], ts));
        }
        return list.Count > Max ? list[^Max..] : list;
    }
}
