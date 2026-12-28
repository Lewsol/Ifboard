using System.IO;
using System.Security.Cryptography;

namespace IfboardWin.Services;

/// <summary>
/// 扫码以后两台设备之间说的话，与安卓端 JoinFlow.kt 一致。
///   双方      hello {v, name, plat}
///   给的一方  allow {code, relay, method}  或 deny
///   加入的    joined {ok}
///   加入的    want {kind}                  要不要搬设置；不搬就直接 bye
///   给的一方  pack {size, sha}             或 nopack {why}
///   加入的    get {at}  → 给的一方 part {at} + 内容，直到收完
///   加入的    bye
/// </summary>
internal static class JoinFlow
{
    public const int Version = 1;
    /// <summary>同一种设备之间：整份备份</summary>
    public const string Full = "full";
    /// <summary>手机和电脑之间：两边都有的那些</summary>
    public const string Shared = "shared";

    /// <summary>等用户点「允许」</summary>
    public static readonly TimeSpan Decide = TimeSpan.FromMinutes(3);
    private static readonly TimeSpan Think = TimeSpan.FromMinutes(10);
    private static readonly TimeSpan Pack = TimeSpan.FromMinutes(3);
    private static readonly TimeSpan PartWait = TimeSpan.FromMinutes(1);
    public const int Part = 512 * 1024;
    private const long MaxLan = 64L * 1024 * 1024;
    private const long MaxRelay = 15L * 1024 * 1024;

    public sealed record Invite(string Code, string? Relay, string Method);

    public sealed class LostException() : IOException("连接断开了");

    public static ClipMessage Hello(string name) => ClipMessage.Of("hello", [new("v", Version), new("name", name), new("plat", "windows")]);

    public static long Limit(JoinSession s) => s.ViaRelay ? MaxRelay : MaxLan;

    // ---------------------------------------------------------------- 给配对信息的一方

    public static async Task DenyAsync(JoinSession s)
    {
        try
        {
            using var limit = new CancellationTokenSource(3000);
            await s.SendAsync(ClipMessage.Of("deny"), limit.Token);
        }
        catch (Exception e) when (e is IOException or OperationCanceledException)
        {
            // 已经断了
        }
        s.Close();
    }

    /// <summary>返回对方有没有加入成功</summary>
    public static async Task<bool> AllowAsync(JoinSession s, Invite invite, CancellationToken ct)
    {
        await s.SendAsync(ClipMessage.Of("allow", [new("code", invite.Code), new("relay", invite.Relay), new("method", invite.Method)]), ct);
        var m = await s.ReceiveAsync(Decide, ct) ?? throw new LostException();
        return m.Op == "joined" && m.Long("ok") == 1;
    }

    /// <summary>对方要设置就给，直到它说 bye 或断开。返回搬了没有</summary>
    public static async Task<bool> ServeAsync(JoinSession s, Func<string, long, Task<byte[]>> build, Action<int> onProgress, CancellationToken ct)
    {
        byte[]? data = null;
        var done = false;
        try
        {
            while (await s.ReceiveAsync(Think, ct) is { } m)
            {
                switch (m.Op)
                {
                    case "want":
                        onProgress(0);
                        string? why = null;
                        try
                        {
                            // 整份的只给同一种设备：别的设备读不了
                            data = await build(m.Str("kind") == Full && s.PeerPlat == "windows" ? Full : Shared, Limit(s));
                            if (data.Length == 0 || data.Length > Limit(s))
                                throw new InvalidOperationException($"设置和词库一共 {data.Length / 1_048_576} MB，" + (s.ViaRelay ? "太大了。两台设备连同一个 Wi-Fi 再试" : "太大了，请用「导出到本地文件」搬"));
                        }
                        catch (Exception e) when (e is not OperationCanceledException)
                        {
                            data = null;
                            why = e.Message;
                        }
                        await s.SendAsync(data != null
                            ? ClipMessage.Of("pack", [new("size", (long)data.Length), new("sha", Sha(data))])
                            : ClipMessage.Of("nopack", [new("why", why)]), ct);
                        break;
                    case "get":
                        var at = m.Long("at");
                        if (data == null || at < 0 || at >= data.Length) return done;
                        var n = (int)Math.Min(Part, data.Length - at);
                        await s.SendAsync(ClipMessage.Of("part", [new("at", at)], data.AsSpan((int)at, n).ToArray()), ct);
                        onProgress((int)((at + n) * 100 / data.Length));
                        if (at + n == data.Length) done = true;
                        break;
                    case "bye":
                        return done;
                }
            }
            return done;
        }
        catch (IOException)
        {
            return done;
        }
        finally
        {
            s.Close();
        }
    }

    // ---------------------------------------------------------------- 加入的一方

    /// <summary>等对方点「允许」；对方拒绝时返回 null</summary>
    public static async Task<Invite?> WaitInviteAsync(JoinSession s, CancellationToken ct)
    {
        var m = await s.ReceiveAsync(Decide + TimeSpan.FromSeconds(15), ct) ?? throw new LostException();
        if (m.Op != "allow" || m.Str("code") is not { } code || PairingCode.Parse(code) == null) return null;
        var relay = ClipboardSyncService.NormalizeRelayUrl(m.Str("relay"));
        return new Invite(code, relay == null ? null : "http" + relay[2..], m.Str("method") ?? "");
    }

    public static Task JoinedAsync(JoinSession s, bool ok, CancellationToken ct) => s.SendAsync(ClipMessage.Of("joined", [new("ok", ok ? 1 : 0)]), ct);

    public static async Task<byte[]> FetchAsync(JoinSession s, string kind, Action<int> onProgress, CancellationToken ct)
    {
        await s.SendAsync(ClipMessage.Of("want", [new("kind", kind)]), ct);
        var head = await s.ReceiveAsync(Pack, ct) ?? throw new LostException();
        if (head.Op != "pack") throw new IOException(head.Str("why") ?? "那台设备没有给设置");
        var size = head.Long("size");
        if (size < 1 || size > Limit(s)) throw new IOException("收到的内容不对");
        var data = new byte[size];
        var at = 0;
        while (at < size)
        {
            await s.SendAsync(ClipMessage.Of("get", [new("at", (long)at)]), ct);
            var m = await s.ReceiveAsync(PartWait, ct) ?? throw new LostException();
            if (m.Op != "part" || m.Long("at") != at || m.Body.Length == 0 || at + m.Body.Length > size) throw new IOException("收到的内容不对");
            m.Body.CopyTo(data, at);
            at += m.Body.Length;
            onProgress((int)(at * 100L / size));
        }
        if (Sha(data) != head.Str("sha")) throw new IOException("收到的内容不完整，请再试一次");
        return data;
    }

    public static async Task ByeAsync(JoinSession s)
    {
        try
        {
            using var limit = new CancellationTokenSource(3000);
            await s.SendAsync(ClipMessage.Of("bye"), limit.Token);
            // 马上断开，这句可能还没到
            await Task.Delay(300, limit.Token);
        }
        catch (Exception e) when (e is IOException or OperationCanceledException)
        {
            // 已经断了
        }
        s.Close();
    }

    private static string Sha(byte[] b) => Convert.ToHexString(SHA256.HashData(b)).ToLowerInvariant();
}
