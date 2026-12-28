using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace IfboardWin.Services;

/// <summary>
/// 二维码里的「通行证」，与安卓端 JoinTicket.kt 一致。里面没有配对码，只有一把用一次就作废的临时钥匙，和显示它的那台设备的地址：
///   ifboard://join?v=1&amp;k=&lt;24 位临时钥匙&gt;&amp;r=g&amp;t=&lt;过期时间，unix 分钟&gt;&amp;a=&lt;ip:端口,…&gt;&amp;w=&lt;中转域名&gt;
/// r=g：显示的那台给配对信息；r=j：显示的那台想加入。
/// 过期、用过一次或关掉窗口，显示的那台就不再应答，截图留着也没用；t 只用来给出准确的提示。
/// </summary>
/// <param name="Relay">中转的网页地址；只在用 Cloudflare 时有。自建中继的地址里有访问密钥，不放进来</param>
public sealed record JoinTicket(byte[] Secret, bool Gives, long ExpiresMin, IReadOnlyList<(string Host, int Port)> Lan, string? Relay)
{
    public const string Prefix = "ifboard://join?";
    public const int Version = 1;
    public const int ValidMinutes = 5;
    public const int MaxLan = 4;

    public enum Problem { None, TooNew, Broken }

    public bool Expired(long nowMs) => nowMs / 60_000 >= ExpiresMin;

    public string Text()
    {
        var sb = new StringBuilder(Prefix).Append("v=").Append(Version)
            .Append("&k=").Append(PairingCode.Format(Secret).Replace("-", ""))
            .Append("&r=").Append(Gives ? 'g' : 'j')
            .Append("&t=").Append(ExpiresMin.ToString(CultureInfo.InvariantCulture));
        if (Lan.Count > 0) sb.Append("&a=").AppendJoin(',', Lan.Select(a => $"{a.Host}:{a.Port}"));
        if (Relay != null) sb.Append("&w=").Append(Relay.StartsWith("https://", StringComparison.Ordinal) ? Relay[8..] : Relay);
        return sb.ToString();
    }

    private static string Clean(string? text) => new((text ?? "").Where(c => !char.IsWhiteSpace(c) && c is not ('\u200B' or '\u2060' or '\uFEFF')).ToArray());

    public static bool LooksLike(string? text) => Clean(text).StartsWith(Prefix, StringComparison.OrdinalIgnoreCase);

    public static JoinTicket? Parse(string? text, out Problem problem)
    {
        problem = Problem.Broken;
        var s = Clean(text);
        if (!s.StartsWith(Prefix, StringComparison.OrdinalIgnoreCase)) return null;
        var q = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var part in s[Prefix.Length..].Split('&'))
        {
            var eq = part.IndexOf('=');
            if (eq > 0) q[part[..eq]] = part[(eq + 1)..];
        }
        if (!int.TryParse(q.GetValueOrDefault("v"), NumberStyles.None, CultureInfo.InvariantCulture, out var v)) return null;
        if (v > Version)
        {
            problem = Problem.TooNew;
            return null;
        }
        if (PairingCode.Parse(q.GetValueOrDefault("k") ?? "") is not { } secret) return null;
        if (q.GetValueOrDefault("r") is not ("g" or "j")) return null;
        if (!long.TryParse(q.GetValueOrDefault("t"), NumberStyles.None, CultureInfo.InvariantCulture, out var t)) return null;
        // 只连局域网里的地址，别人造的码不能让电脑去连外面的机器
        var lan = new List<(string, int)>();
        foreach (var a in (q.GetValueOrDefault("a") ?? "").Split(',', StringSplitOptions.RemoveEmptyEntries))
        {
            var at = a.LastIndexOf(':');
            if (at > 0 && int.TryParse(a.AsSpan(at + 1), NumberStyles.None, CultureInfo.InvariantCulture, out var port) && port is > 0 and < 65536 && IsPrivateIp(a[..at]))
                lan.Add((a[..at], port));
        }
        string? relay = null;
        if (q.GetValueOrDefault("w") is { Length: > 0 } w && ClipboardSyncService.NormalizeRelayUrl("https://" + w) is { } n && n.StartsWith("wss://", StringComparison.Ordinal) && !SyncInvite.IsSelfHosted(n))
            relay = "https://" + n[6..];
        if (lan.Count == 0 && relay == null) return null;
        problem = Problem.None;
        return new JoinTicket(secret, q["r"] == "g", t, lan.Take(MaxLan).ToList(), relay);
    }

    internal static bool IsPrivateIp(string host) =>
        host.Count(c => c == '.') == 3 && IPAddress.TryParse(host, out var ip) && ip.AddressFamily == AddressFamily.InterNetwork &&
        ip.GetAddressBytes()[0] is not (0 or 127) && SyncPolicy.IsLanHost(host);
}
