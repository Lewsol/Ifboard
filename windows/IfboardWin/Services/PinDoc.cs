using System.Buffers.Binary;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace IfboardWin.Services;

/// <summary>
/// 剪贴板固定条目的同步文档。必须与安卓 PinDoc.kt、iOS PinDoc.swift 一致：
/// {"v":1,"items":{"&lt;键&gt;":{"t":"文字","p":true,"ts":毫秒},"&lt;键&gt;":{"p":false,"d":true,"ts":毫秒}}}，
/// 键 = SHA-256(文字 UTF-8) 的前 32 位小写十六进制。逐条取较新的一方，取消固定和删除也留下记号。
/// </summary>
public sealed class PinDoc
{
    /// <summary>Text：取消固定后不再保留；Deleted：不只是取消固定，而是删掉了</summary>
    public sealed record Record(string? Text, bool Pinned, bool Deleted, long Ts);

    /// <summary>太长的不同步（一般是整篇文章），只留在本机</summary>
    public const int MaxTextBytes = 64 * 1024;
    public const int MaxLive = 500;
    /// <summary>取消 / 删除的记号保留多久</summary>
    public const long TombstoneMs = 180L * 24 * 60 * 60 * 1000;

    public IReadOnlyDictionary<string, Record> Items { get; }

    public PinDoc(IReadOnlyDictionary<string, Record>? items = null) => Items = items ?? new Dictionary<string, Record>();

    private static string Sha(string s) => Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(s))).ToLowerInvariant();

    public static string Key(string text) => Sha(text)[..32];

    public static bool Syncable(string text) => text.Length > 0 && Encoding.UTF8.GetByteCount(text) <= MaxTextBytes;

    public IEnumerable<Record> Live => Items.Values.Where(r => r.Pinned);

    private PinDoc With(string key, Record r) => new(new Dictionary<string, Record>(Items) { [key] = r });

    public PinDoc Pin(string text, long nowMs)
    {
        if (!Syncable(text) || Live.Count() >= MaxLive) return this;
        var k = Key(text);
        return With(k, new Record(text, true, false, Math.Max(nowMs, (Items.GetValueOrDefault(k)?.Ts ?? 0) + 1)));
    }

    /// <summary>没固定过的不用记</summary>
    public PinDoc Unpin(string text, bool deleted, long nowMs)
    {
        var k = Key(text);
        return Items.GetValueOrDefault(k) is { Pinned: true } old
            ? With(k, new Record(null, false, deleted, Math.Max(nowMs, old.Ts + 1)))
            : this;
    }

    // 正文始终留在原记录中，只跨语言传递合并和摘要需要的字段。
    private static byte[] Metadata(IReadOnlyCollection<KeyValuePair<string, Record>> entries)
    {
        var data = new byte[entries.Sum(e => 14 + Encoding.UTF8.GetByteCount(e.Key))];
        var dest = data.AsSpan();
        foreach (var (key, record) in entries)
        {
            var length = Encoding.UTF8.GetBytes(key, dest[4..]);
            BinaryPrimitives.WriteInt32LittleEndian(dest, length);
            dest = dest[(4 + length)..];
            BinaryPrimitives.WriteInt64LittleEndian(dest, record.Ts);
            dest[8] = (byte)(record.Pinned ? 1 : 0);
            dest[9] = (byte)(record.Deleted ? 1 : 0);
            dest = dest[10..];
        }

        return data;
    }

    public static PinDoc Merge(PinDoc a, PinDoc b, long nowMs)
    {
        var entries = a.Items.Concat(b.Items).ToArray();
        var input = Metadata(entries);
        if (IfboardCore.MergePins(input, (nuint)input.Length, nowMs, out var indices) != 0)
            throw new InvalidDataException("无法合并固定条目");

        try
        {
            var count = checked((int)indices.Count);
            var items = new Dictionary<string, Record>(count);
            for (int i = 0; i < count; i++)
            {
                var (key, record) = entries[Marshal.ReadInt32(indices.Data, i * 4)];
                items.Add(key, record);
            }
            return new PinDoc(items);
        }
        finally
        {
            IfboardCore.Free(ref indices);
        }
    }

    private string? _digest;

    /// <summary>两台设备连上时先比这个，一样就不用再发整份</summary>
    public string Digest
    {
        get
        {
            if (_digest != null) return _digest;
            var input = Metadata(Items);
            if (IfboardCore.PinsDigest(input, (nuint)input.Length, out var result) != 0)
                throw new InvalidDataException("无法计算固定条目摘要");

            try
            {
                return _digest = result.Text();
            }
            finally
            {
                IfboardCore.Free(ref result);
            }
        }
    }

    private static readonly JsonSerializerOptions Plain = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    public byte[] Encode()
    {
        var items = new JsonObject();
        foreach (var (k, r) in Items)
        {
            var o = new JsonObject();
            if (r.Text != null) o["t"] = r.Text;
            o["p"] = r.Pinned;
            if (r.Deleted) o["d"] = true;
            o["ts"] = r.Ts;
            items[k] = o;
        }
        return Encoding.UTF8.GetBytes(new JsonObject { ["v"] = 1, ["items"] = items }.ToJsonString(Plain));
    }

    public static PinDoc? Decode(byte[]? bytes)
    {
        if (bytes == null) return null;
        try
        {
            if (JsonNode.Parse(bytes)?["items"] is not JsonObject items) return null;
            var o = new Dictionary<string, Record>();
            foreach (var (k, v) in items)
            {
                if (v is not JsonObject r || r["p"] is not JsonValue p || !p.TryGetValue<bool>(out var pinned) ||
                    r["ts"] is not JsonValue t || !t.TryGetValue<long>(out var ts)) continue;
                var text = r["t"] is JsonValue tv && tv.TryGetValue<string>(out var s) ? s : null;
                // 固定着却没有文字的是坏数据
                if (pinned && string.IsNullOrEmpty(text)) continue;
                o[k] = new Record(text, pinned, r["d"] is JsonValue d && d.TryGetValue<bool>(out var del) && del, ts);
            }
            return new PinDoc(o);
        }
        catch (Exception e) when (e is JsonException or InvalidOperationException)
        {
            return null;
        }
    }
}
