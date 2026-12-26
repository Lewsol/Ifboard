namespace IfboardWin.Services;

/// <summary>
/// 给其他设备用的「配对信息」= 配对码@中转地址，一次填好两样；只有配对码也认。
/// 与安卓端 SyncInvite.kt、iOS 端 SyncInvite.swift 保持一致。
/// </summary>
public static class SyncInvite
{
    public sealed record Parsed(string Code, string? Relay);

    public static bool IsSelfHosted(string url) =>
        System.Text.RegularExpressions.Regex.IsMatch(url, "/ifboard/[0-9a-f]{64}/?$");

    public static string? ServerOrigin(string input)
    {
        var raw = input.Trim().TrimEnd('/');
        var scheme = raw.IndexOf("://", StringComparison.Ordinal);
        var host = scheme < 0 ? raw : raw[(scheme + 3)..];
        if (host.Length == 0 || host.Any(c => char.IsWhiteSpace(c) || "/\\@?#".Contains(c))) return null;

        var normalized = ClipboardSyncService.NormalizeRelayUrl(raw);
        if (normalized == null) return null;
        var uri = new Uri("http" + normalized[2..]);
        if (uri.Scheme == "http" && !SyncPolicy.IsLanHost(uri.Host)) return null;
        return uri.GetLeftPart(UriPartial.Authority);
    }

    public static string? SelfHostedUrl(string origin, string key)
    {
        var url = $"{origin}/ifboard/{key}";
        return key.Length == 64 && IsSelfHosted(url) ? url : null;
    }

    public static string Format(string code, string? relay)
    {
        var host = (relay ?? "").Trim().TrimEnd('/');
        if (host.StartsWith("wss://", StringComparison.OrdinalIgnoreCase))
            host = host[6..];
        else if (host.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
            host = host[8..];
        return host.Length == 0 ? code : $"{code}@{host}";
    }

    /// <summary>设备号（一串带横线的 UUID）也能在手机上复制，常被当成配对信息粘过来</summary>
    public static bool IsDeviceId(string? input) => Guid.TryParseExact(input?.Trim(), "D", out _);

    /// <summary>解析配对信息（配对码@中转地址 或 仅配对码）；格式不对返回 null</summary>
    public static Parsed? Parse(string? input)
    {
        if (string.IsNullOrWhiteSpace(input)) return null;
        var s = new string(input.Where(c => !char.IsWhiteSpace(c)).ToArray());
        if (s.Length == 0) return null;

        var at = s.IndexOf('@');
        var code = at >= 0 ? s[..at] : s;
        if (PairingCode.Parse(code) == null) return null;

        if (at < 0) return new Parsed(code, null);

        var relay = s[(at + 1)..].TrimEnd('/');
        if (relay.Length == 0) return new Parsed(code, null);
        // 地址里不应再出现第二个 @
        if (relay.Contains('@')) return null;

        var url = relay.Contains("://", StringComparison.Ordinal) ? relay : $"https://{relay}";
        if (url.EndsWith("/health", StringComparison.Ordinal) && IsSelfHosted(url[..^7]))
            url = url[..^7];
        var normalized = ClipboardSyncService.NormalizeRelayUrl(url);
        if (normalized == null) return null;
        // 不加密的地址只许是局域网里的，和安卓端 ClipRelay.normalize 一致
        var uri = new Uri(normalized);
        if (uri.Scheme == "ws" && !SyncPolicy.IsLanHost(uri.Host)) return null;
        return new Parsed(code, url);
    }
}
