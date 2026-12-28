using System.Buffers.Binary;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading.Channels;

namespace IfboardWin.Services;

/// <summary>一条能收发整帧的线路</summary>
internal interface IJoinPipe
{
    bool ViaRelay { get; }
    Task SendAsync(byte[] frame, CancellationToken ct);
    /// <summary>断开时返回 null</summary>
    Task<byte[]?> ReceiveAsync(CancellationToken ct);
    void Close();
}

/// <summary>连到中转临时房间的一条 WebSocket；测试里换成假的</summary>
internal interface IRelayLine
{
    Task<byte[]?> ReceiveAsync(CancellationToken ct);
    Task SendAsync(byte[] frame, CancellationToken ct);
    void Close();
}

internal static class FrameQueue
{
    public static async Task<byte[]?> NextAsync(this ChannelReader<byte[]> r, CancellationToken ct)
    {
        while (await r.WaitToReadAsync(ct))
            if (r.TryRead(out var f)) return f;
        return null;
    }
}

internal sealed class SocketPipe : IJoinPipe
{
    private readonly TcpClient _client;
    private readonly NetworkStream _stream;
    private readonly SemaphoreSlim _writing = new(1, 1);
    private readonly Channel<byte[]> _frames = Channel.CreateBounded<byte[]>(4);

    public bool ViaRelay => false;

    public SocketPipe(TcpClient client)
    {
        _client = client;
        _client.NoDelay = true;
        _stream = client.GetStream();
        _ = Task.Run(ReadLoopAsync);
    }

    private async Task ReadLoopAsync()
    {
        try
        {
            var len = new byte[4];
            while (true)
            {
                await _stream.ReadExactlyAsync(len);
                var n = BinaryPrimitives.ReadInt32BigEndian(len);
                if (n is < 4 or > JoinLink.MaxFrame) break;
                var buf = new byte[n];
                await _stream.ReadExactlyAsync(buf);
                await _frames.Writer.WriteAsync(buf);
            }
        }
        catch (Exception e) when (e is IOException or ObjectDisposedException or ChannelClosedException or SocketException)
        {
            // 对方断开或这边关掉了
        }
        Close();
    }

    public async Task SendAsync(byte[] frame, CancellationToken ct)
    {
        await _writing.WaitAsync(ct);
        try
        {
            var len = new byte[4];
            BinaryPrimitives.WriteInt32BigEndian(len, frame.Length);
            await _stream.WriteAsync(len, ct);
            await _stream.WriteAsync(frame, ct);
        }
        catch (ObjectDisposedException e)
        {
            throw new IOException("closed", e);
        }
        finally
        {
            _writing.Release();
        }
    }

    public Task<byte[]?> ReceiveAsync(CancellationToken ct) => _frames.Reader.NextAsync(ct);

    public void Close()
    {
        _frames.Writer.TryComplete();
        _client.Dispose();
    }
}

internal sealed class WebSocketLine : IRelayLine
{
    private readonly ClientWebSocket _ws;
    private readonly SemaphoreSlim _writing = new(1, 1);

    private WebSocketLine(ClientWebSocket ws) => _ws = ws;

    public static async Task<IRelayLine?> OpenAsync(string relay, string room, CancellationToken ct)
    {
        var ws = new ClientWebSocket();
        ws.Options.KeepAliveInterval = TimeSpan.FromSeconds(20);
        try
        {
            // 设备号也是临时的，中转看不出是哪台设备
            var dev = "j" + Convert.ToHexString(ClipSyncCrypto.RandomBytes(8)).ToLowerInvariant();
            using var limit = CancellationTokenSource.CreateLinkedTokenSource(ct);
            limit.CancelAfter(TimeSpan.FromSeconds(10));
            await ws.ConnectAsync(new Uri($"{ClipboardSyncService.NormalizeRelayUrl(relay)}/v1/{room}?dev={dev}"), limit.Token);
            return new WebSocketLine(ws);
        }
        catch (Exception e) when (e is WebSocketException or UriFormatException or OperationCanceledException && !ct.IsCancellationRequested)
        {
            ws.Dispose();
            return null;
        }
        catch
        {
            ws.Dispose();
            throw;
        }
    }

    public async Task<byte[]?> ReceiveAsync(CancellationToken ct)
    {
        var buf = new byte[32 * 1024];
        try
        {
            while (true)
            {
                using var ms = new MemoryStream();
                WebSocketReceiveResult r;
                do
                {
                    r = await _ws.ReceiveAsync(buf, ct);
                    if (r.MessageType == WebSocketMessageType.Close) return null;
                    ms.Write(buf, 0, r.Count);
                    if (ms.Length > JoinLink.MaxFrame) return null;
                } while (!r.EndOfMessage);
                if (r.MessageType == WebSocketMessageType.Binary) return ms.ToArray();
            }
        }
        catch (Exception e) when (e is WebSocketException or ObjectDisposedException or InvalidOperationException)
        {
            return null;
        }
    }

    public async Task SendAsync(byte[] frame, CancellationToken ct)
    {
        await _writing.WaitAsync(ct);
        try { await _ws.SendAsync(frame, WebSocketMessageType.Binary, true, ct); }
        catch (Exception e) when (e is WebSocketException or ObjectDisposedException or InvalidOperationException) { throw new IOException("relay closed", e); }
        finally { _writing.Release(); }
    }

    public void Close() => _ws.Dispose();
}

/// <summary>房间里的一次连接：类型(1) + 连接号(8) + 内容</summary>
internal sealed class RelayPipe(IRelayLine line, byte[] id) : IJoinPipe
{
    public const byte Open = 0;
    public const byte Data = 1;
    public const int Head = 9;

    private readonly Channel<byte[]> _frames = Channel.CreateUnbounded<byte[]>();

    public bool ViaRelay => true;

    public void Accept(byte[] f)
    {
        if (f.Length > Head && f[0] == Data && f.AsSpan(1, 8).SequenceEqual(id)) _frames.Writer.TryWrite(f[Head..]);
    }

    public Task SendAsync(byte[] frame, CancellationToken ct) => line.SendAsync([Data, .. id, .. frame], ct);

    public Task<byte[]?> ReceiveAsync(CancellationToken ct) => _frames.Reader.NextAsync(ct);

    /// <summary>只结束这一次；线路由开它的人关</summary>
    public void Close() => _frames.Writer.TryComplete();
}

/// <summary>握手完成的通道，之后每条都是加密的 <see cref="ClipMessage"/></summary>
internal sealed class JoinSession(IJoinPipe pipe, SecureChannel channel, string code, Action onClose)
{
    private readonly SemaphoreSlim _sending = new(1, 1);
    private int _closed;

    public bool ViaRelay => pipe.ViaRelay;
    /// <summary>两边显示同一个 4 位数字，用来核对连上的是不是眼前这台</summary>
    public string Code => code;
    public ClipMessage Peer { get; internal set; } = null!;
    public string PeerName
    {
        get
        {
            var s = new string((Peer.Str("name") ?? "").Where(c => !char.IsControl(c)).ToArray()).Trim();
            return s.Length == 0 ? "另一台设备" : s.Length > 40 ? s[..40] : s;
        }
    }
    public string PeerPlat => Peer.Str("plat") ?? "";

    public async Task SendAsync(ClipMessage m, CancellationToken ct)
    {
        await _sending.WaitAsync(ct);
        try { await pipe.SendAsync(channel.Seal(m.Encode()), ct); }
        finally { _sending.Release(); }
    }

    /// <summary>断开、超时或解不开时返回 null，通道不能再用</summary>
    public async Task<ClipMessage?> ReceiveAsync(TimeSpan timeout, CancellationToken ct)
    {
        using var limit = CancellationTokenSource.CreateLinkedTokenSource(ct);
        limit.CancelAfter(timeout);
        byte[]? frame;
        try { frame = await pipe.ReceiveAsync(limit.Token); }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { return null; }
        if (frame == null) return null;
        if (channel.Open(frame) is { } plain && ClipMessage.Decode(plain) is { } m) return m;
        Close();
        return null;
    }

    public void Close()
    {
        if (Interlocked.Exchange(ref _closed, 1) != 0) return;
        pipe.Close();
        onClose();
    }
}

/// <summary>
/// 扫码配对用的临时加密通道，与安卓端 JoinLink.kt 一致。显示通行证的是服务端 S，扫它（或粘贴它）的是客户端 C，
/// 用通行证里的临时钥匙走和剪贴板同步一样的握手（<see cref="ClipHandshake"/>）。
///  · 局域网：TCP，每帧 4 字节大端长度 + 内容，端口临时开、用完就关。
///  · 中转：临时钥匙派生的房间，每帧一条二进制消息，格式见 <see cref="RelayPipe"/>。
///    中转会补发每台设备的最后一条，靠连接号认出不是这一次的。
/// </summary>
internal static class JoinLink
{
    /// <summary>中转单条上限 1 MiB，两条路用一样的大小</summary>
    public const int MaxFrame = 1024 * 1024;
    private static readonly TimeSpan Step = TimeSpan.FromSeconds(10);

    public delegate Task<IRelayLine?> LineOpener(string relay, string room, CancellationToken ct);

    private sealed record Shaken(SecureChannel Channel, string Code);

    private static Shaken Finish(byte[] auth, byte[] z, byte[] a, byte[] b, bool server)
    {
        var (c2s, s2c) = ClipHandshake.SessionKeys(auth, z, a, b);
        CryptographicOperations.ZeroMemory(z);
        var n = BinaryPrimitives.ReadUInt32BigEndian(ClipSyncKeys.Hmac(c2s, "code"u8.ToArray()));
        var ch = server ? new SecureChannel(s2c, c2s) : new SecureChannel(c2s, s2c);
        CryptographicOperations.ZeroMemory(c2s);
        CryptographicOperations.ZeroMemory(s2c);
        return new Shaken(ch, (n % 10_000).ToString("D4", System.Globalization.CultureInfo.InvariantCulture));
    }

    private static async Task<byte[]?> NextAsync(IJoinPipe pipe, CancellationToken ct)
    {
        using var limit = CancellationTokenSource.CreateLinkedTokenSource(ct);
        limit.CancelAfter(Step);
        try { return await pipe.ReceiveAsync(limit.Token); }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { return null; }
    }

    private static byte[] Hello(byte[] magic, ECDiffieHellman ec) =>
        [.. magic, .. ClipHandshake.EncodePub(ec), .. ClipSyncCrypto.RandomBytes(16)];

    /// <summary>S：先发 A。对方没有同一张通行证时返回 null</summary>
    private static async Task<Shaken?> ServeAsync(IJoinPipe pipe, byte[] auth, CancellationToken ct)
    {
        using var ec = ClipHandshake.NewKey();
        var a = Hello(ClipHandshake.MagicS, ec);
        await pipe.SendAsync(a, ct);
        var b = await NextAsync(pipe, ct);
        if (b is not { Length: ClipHandshake.BLen } || !b.AsSpan(0, 4).SequenceEqual(ClipHandshake.MagicC)) return null;
        if (!CryptographicOperations.FixedTimeEquals(ClipHandshake.MacC(auth, a, b[..^32]), b.AsSpan(b.Length - 32))) return null;
        byte[] z;
        try { z = ClipHandshake.Agree(ec, b[4..(4 + ClipHandshake.PubLen)]); }
        catch (CryptographicException) { return null; }
        await pipe.SendAsync([.. ClipHandshake.MagicK, .. ClipHandshake.MacS(auth, a, b)], ct);
        return Finish(auth, z, a, b, server: true);
    }

    /// <summary>C：a 是对方发来的第一帧</summary>
    private static async Task<Shaken?> AnswerAsync(IJoinPipe pipe, byte[] a, byte[] auth, CancellationToken ct)
    {
        if (a.Length != ClipHandshake.ALen || !a.AsSpan(0, 4).SequenceEqual(ClipHandshake.MagicS)) return null;
        using var ec = ClipHandshake.NewKey();
        var head = Hello(ClipHandshake.MagicC, ec);
        byte[] b = [.. head, .. ClipHandshake.MacC(auth, a, head)];
        await pipe.SendAsync(b, ct);
        var k = await NextAsync(pipe, ct);
        if (k is not { Length: ClipHandshake.KLen } || !k.AsSpan(0, 4).SequenceEqual(ClipHandshake.MagicK) ||
            !CryptographicOperations.FixedTimeEquals(k.AsSpan(4), ClipHandshake.MacS(auth, a, b))) return null;
        byte[] z;
        try { z = ClipHandshake.Agree(ec, a[4..(4 + ClipHandshake.PubLen)]); }
        catch (CryptographicException) { return null; }
        return Finish(auth, z, a, b, server: false);
    }

    /// <summary>这台电脑在局域网里的地址；能上网的网卡排前面，虚拟机之类的排后面</summary>
    public static List<string> LocalAddresses()
    {
        var list = new List<(int Rank, string Ip)>();
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel or NetworkInterfaceType.Ppp) continue;
            var ip = ni.GetIPProperties();
            var rank = ip.GatewayAddresses.Any(g => g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any)) ? 0 : 1;
            foreach (var ua in ip.UnicastAddresses)
                if (ua.Address.AddressFamily == AddressFamily.InterNetwork && ua.Address.ToString() is var s && !s.StartsWith("169.254.", StringComparison.Ordinal) && JoinTicket.IsPrivateIp(s))
                    list.Add((rank, s));
        }
        return list.OrderBy(x => x.Rank).Select(x => x.Ip).Distinct().ToList();
    }

    /// <summary>显示通行证的一方：开门等对方来，只接待第一个握手成功的</summary>
    public sealed class Host : IDisposable
    {
        private const int MaxBusy = 8;
        private readonly byte[] _secret;
        private readonly bool _gives;
        private readonly ClipMessage _me;
        private readonly string? _relay;
        private readonly IReadOnlyList<string> _addresses;
        private readonly LineOpener _openLine;
        private readonly ClipSyncKeys _keys;
        private readonly TcpListener _listener = new(IPAddress.Any, 0);
        private readonly CancellationTokenSource _cts = new();
        private readonly CancellationTokenSource _relayCts;
        private readonly TaskCompletionSource<JoinSession?> _arrived = new(TaskCreationOptions.RunContinuationsAsynchronously);
        private int _busy;

        public Host(byte[] secret, bool gives, ClipMessage me, string? relay, IReadOnlyList<string>? addresses = null, LineOpener? openLine = null)
        {
            _secret = secret;
            _gives = gives;
            _me = me;
            _relay = relay;
            _addresses = addresses ?? LocalAddresses();
            _openLine = openLine ?? WebSocketLine.OpenAsync;
            _keys = ClipSyncKeys.FromSecret(secret);
            _relayCts = CancellationTokenSource.CreateLinkedTokenSource(_cts.Token);
            _listener.Start(16);
        }

        public JoinTicket Ticket() => new(_secret, _gives, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() / 60_000 + JoinTicket.ValidMinutes,
            _addresses.Take(JoinTicket.MaxLan).Select(a => (a, ((IPEndPoint)_listener.LocalEndpoint).Port)).ToList(), _relay);

        /// <summary>等人来，过了 valid 通行证就作废。没人来返回 null</summary>
        public async Task<JoinSession?> WaitAsync(TimeSpan valid, CancellationToken ct)
        {
            _ = Task.Run(AcceptLoopAsync, CancellationToken.None);
            if (_relay != null) _ = Task.Run(() => RelayLoopAsync(_relay), CancellationToken.None);
            JoinSession? s = null;
            try
            {
                s = await _arrived.Task.WaitAsync(valid, ct);
            }
            catch (TimeoutException)
            {
                // 时间到的同时刚好有人进来：按过期算
                if (!_arrived.TrySetResult(null)) (await _arrived.Task)?.Close();
            }
            catch (OperationCanceledException)
            {
                Dispose();
                throw;
            }
            _listener.Stop();
            if (s is not { ViaRelay: true }) _relayCts.Cancel();
            if (s == null) Dispose();
            return s;
        }

        private async Task AcceptLoopAsync()
        {
            while (!_cts.IsCancellationRequested)
            {
                TcpClient c;
                try { c = await _listener.AcceptTcpClientAsync(_cts.Token); }
                catch (Exception e) when (e is SocketException or ObjectDisposedException or OperationCanceledException or InvalidOperationException) { return; }
                if (Interlocked.Increment(ref _busy) > MaxBusy)
                {
                    Interlocked.Decrement(ref _busy);
                    c.Dispose();
                    continue;
                }
                _ = Task.Run(async () =>
                {
                    try { await WelcomeAsync(new SocketPipe(c)); }
                    finally { Interlocked.Decrement(ref _busy); }
                });
            }
        }

        private async Task RelayLoopAsync(string relay)
        {
            var ct = _relayCts.Token;
            try
            {
                while (!_arrived.Task.IsCompleted)
                {
                    var line = await _openLine(relay, _keys.Room, ct);
                    if (line == null)
                    {
                        await Task.Delay(3000, ct);
                        continue;
                    }
                    RelayPipe? pipe = null;
                    try
                    {
                        byte[] id = [];
                        while (await line.ReceiveAsync(ct) is { } f)
                        {
                            if (f.Length == RelayPipe.Head && f[0] == RelayPipe.Open)
                            {
                                if (f.AsSpan(1).SequenceEqual(id) || _arrived.Task.IsCompleted) continue;
                                id = f[1..];
                                pipe?.Close();
                                var p = pipe = new RelayPipe(line, id);
                                _ = Task.Run(() => WelcomeAsync(p), CancellationToken.None);
                            }
                            else pipe?.Accept(f);
                        }
                    }
                    finally
                    {
                        pipe?.Close();
                        line.Close();
                    }
                    await Task.Delay(1000, ct);
                }
            }
            catch (OperationCanceledException)
            {
                // 不用了
            }
        }

        private async Task WelcomeAsync(IJoinPipe pipe)
        {
            var ok = false;
            try
            {
                if (await ServeAsync(pipe, _keys.Auth, _cts.Token) is not { } shaken) return;
                var s = new JoinSession(pipe, shaken.Channel, shaken.Code, _cts.Cancel);
                if (await s.ReceiveAsync(Step, _cts.Token) is not { Op: "hello" } hello || _arrived.Task.IsCompleted) return;
                s.Peer = hello;
                await s.SendAsync(_me, _cts.Token);
                ok = _arrived.TrySetResult(s);
            }
            catch (Exception e) when (e is IOException or OperationCanceledException or SocketException)
            {
                // 这一个没谈成，继续等下一个
            }
            finally
            {
                if (!ok) pipe.Close();
            }
        }

        public void Dispose()
        {
            _arrived.TrySetResult(null);
            _listener.Stop();
            _cts.Cancel();
        }
    }

    /// <summary>拿到通行证的一方：先试局域网，再试中转。都连不上返回 null</summary>
    public static async Task<JoinSession?> ConnectAsync(JoinTicket ticket, ClipMessage me, CancellationToken ct, LineOpener? openLine = null)
    {
        var keys = ClipSyncKeys.FromSecret(ticket.Secret);
        return await LanAsync(ticket, keys, me, ct) ?? await RelayAsync(ticket, keys, me, openLine ?? WebSocketLine.OpenAsync, ct);
    }

    private static async Task<JoinSession?> GreetAsync(IJoinPipe pipe, byte[] a, ClipSyncKeys keys, ClipMessage me, Action onClose, CancellationToken ct)
    {
        try
        {
            if (await AnswerAsync(pipe, a, keys.Auth, ct) is not { } shaken) return null;
            var s = new JoinSession(pipe, shaken.Channel, shaken.Code, onClose);
            await s.SendAsync(me, ct);
            if (await s.ReceiveAsync(Step, ct) is not { Op: "hello" } hello) return null;
            s.Peer = hello;
            return s;
        }
        catch (Exception e) when (e is IOException or SocketException)
        {
            return null;
        }
    }

    private static async Task<JoinSession?> LanAsync(JoinTicket ticket, ClipSyncKeys keys, ClipMessage me, CancellationToken ct)
    {
        async Task<(SocketPipe Pipe, byte[] A)?> TryAsync(string host, int port, CancellationToken token)
        {
            var c = new TcpClient(AddressFamily.InterNetwork);
            SocketPipe? pipe = null;
            try
            {
                await c.ConnectAsync(host, port, token);
                pipe = new SocketPipe(c);
                if (await pipe.ReceiveAsync(token) is { } a) return (pipe, a);
            }
            catch (Exception e) when (e is SocketException or OperationCanceledException or IOException or ObjectDisposedException)
            {
                // 这个地址连不上
            }
            pipe?.Close();
            c.Dispose();
            return null;
        }

        if (ticket.Lan.Count == 0) return null;
        using var limit = CancellationTokenSource.CreateLinkedTokenSource(ct);
        limit.CancelAfter(4000);
        var tries = ticket.Lan.Select(a => TryAsync(a.Host, a.Port, limit.Token)).ToList();
        (SocketPipe Pipe, byte[] A)? won = null;
        while (tries.Count > 0)
        {
            var t = await Task.WhenAny(tries);
            tries.Remove(t);
            if (await t is not { } hit) continue;
            // 别的地址多半是同一台设备的另一张网卡，留一条就够
            if (won == null)
            {
                won = hit;
                limit.Cancel();
            }
            else hit.Pipe.Close();
        }
        ct.ThrowIfCancellationRequested();
        if (won is not { } w) return null;
        var s = await GreetAsync(w.Pipe, w.A, keys, me, () => { }, ct);
        if (s == null) w.Pipe.Close();
        return s;
    }

    private static async Task<JoinSession?> RelayAsync(JoinTicket ticket, ClipSyncKeys keys, ClipMessage me, LineOpener openLine, CancellationToken ct)
    {
        if (ticket.Relay == null || await openLine(ticket.Relay, keys.Room, ct) is not { } line) return null;
        var id = ClipSyncCrypto.RandomBytes(8);
        var pipe = new RelayPipe(line, id);
        _ = Task.Run(async () =>
        {
            while (await line.ReceiveAsync(CancellationToken.None) is { } f) pipe.Accept(f);
            pipe.Close();
        }, CancellationToken.None);
        JoinSession? s = null;
        try
        {
            await line.SendAsync([RelayPipe.Open, .. id], ct);
            if (await NextAsync(pipe, ct) is { } a) s = await GreetAsync(pipe, a, keys, me, line.Close, ct);
        }
        catch (IOException)
        {
            // 中转断了
        }
        finally
        {
            if (s == null) line.Close();
        }
        return s;
    }
}
