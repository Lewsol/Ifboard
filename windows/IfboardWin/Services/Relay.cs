using System.Collections.Concurrent;
using System.IO;
using System.Net.WebSockets;
using System.Text;

namespace IfboardWin.Services;

/// <summary>
/// Cloudflare 中转（仓库 cloudflare/relay）：电脑常驻一条 WebSocket，按配对码派生的房间号与其他设备互通。
/// 只收发密文（ClipSyncCrypto.Seal(Enc, …)，与 WebDAV 中转同一个信封），中转看不到内容。
///   wss://&lt;中转地址&gt;/v1/&lt;room&gt;?dev=&lt;设备号&gt;
///   二进制帧 = 一条加密消息；连上后先补发各设备的最后一条，然后发文本 "replayed"；文本 "ping" → "pong" 保活。
/// 与局域网同时发送，各设备按 id 去重。
/// </summary>
public sealed partial class ClipboardSyncService
{
    private const int RelayMaxMsg = 1024 * 1024;
    private static readonly TimeSpan RelayPing = TimeSpan.FromSeconds(45);
    private static readonly TimeSpan RelayDead = TimeSpan.FromSeconds(120);

    private ClientWebSocket? _relayWs;
    private string? _relayBase;
    private PongWaiter _relayPongs = new();
    /// <summary>设置了云中转：发不出去的要留着补发</summary>
    private bool _relayWanted;
    /// <summary>连上而且别的设备留下的内容都收完了：可以补发</summary>
    private volatile bool _relayReady;
    private readonly SemaphoreSlim _relaySendLock = new(1, 1);
    /// <summary>本机剪贴板上最新一条的时间：中转补发的旧内容不能盖掉它</summary>
    private long _lastClipTs = LoadLastClipTs();

    private static string LastClipTsPath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Ifboard", "clip-last-ts.txt");

    private static long LoadLastClipTs()
    {
        try { return long.TryParse(File.ReadAllText(LastClipTsPath).Trim(), out var v) ? v : 0; }
        catch { return 0; }
    }

    public static bool RelayConnected => Current?._relayWs?.State == WebSocketState.Open;

    /// <summary>经中转发来过内容的设备（说明它装了支持中转的版本并填了地址）：中转送达时不必再为它写网盘</summary>
    private readonly ConcurrentDictionary<string, byte> _relayDevices = new(LoadRelayDevices().Select(d => new KeyValuePair<string, byte>(d, 0)));

    private static string RelayDevicesPath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Ifboard", "relay-devices.txt");

    private static IEnumerable<string> LoadRelayDevices()
    {
        try { return File.ReadAllLines(RelayDevicesPath).Where(l => l.Length > 0).ToArray(); }
        catch { return []; }
    }

    private static long _lastCardReadMs;

    private static string CardStampPath => Path.Combine(Paths.IfboardDataDir, "device-card.txt");

    /// <summary>
    /// 在 Cloudflare 文件存储里放一张本机的「设备名片」（和其他文件一样加密）：
    /// 只走云中转、从没在局域网连上过电脑的手机靠它知道电脑的设备号，才能跨网络把文件发过来。
    /// 内容没变时一周才重写一次。名片目录以下划线开头，词库同步会跳过它。
    /// </summary>
    private async Task PublishDeviceCardAsync(string baseUrl)
    {
        var learned = false;
        try
        {
            using var store = CloudStore.TryCreate();
            if (store == null) return;
            var json = System.Text.Json.JsonSerializer.Serialize(new { id = _deviceId, name = DeviceName, plat = "windows", hub = true });
            var stamp = CloudStore.Sha256Hex(Encoding.UTF8.GetBytes(baseUrl + _keys.Room + json));
            var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            var lines = File.Exists(CardStampPath) ? File.ReadAllLines(CardStampPath) : [];
            var fresh = lines.Length >= 2 && lines[0] == stamp && long.TryParse(lines[1], out var t) && now - t < 7L * 24 * 3600 * 1000;
            if (!fresh)
            {
                await store.PutAsync($"_devices/{_deviceId}.json", Encoding.UTF8.GetBytes(json), "application/json", _cts.Token);
                Directory.CreateDirectory(Paths.IfboardDataDir);
                File.WriteAllLines(CardStampPath, [stamp, now.ToString()]);
                Log("device card published");
            }
            // 读回只走云中转的手机的名片：传输窗口里才能选到它们
            if (fresh && now - Interlocked.Read(ref _lastCardReadMs) < 30L * 60 * 1000) return;
            Interlocked.Exchange(ref _lastCardReadMs, now);
            foreach (var name in await store.ListNamesAsync("_devices", _cts.Token))
            {
                if (!name.EndsWith(".json", StringComparison.Ordinal)) continue;
                var id = name[..^5];
                if (id == _deviceId || DeviceRegistry.NameOf(id) != null) continue;
                var blob = await store.GetWithMetaAsync($"_devices/{name}", _cts.Token);
                if (blob == null) continue;
                using var doc = System.Text.Json.JsonDocument.Parse(blob.Bytes);
                var r = doc.RootElement;
                if (!r.TryGetProperty("id", out var idEl) || idEl.GetString() != id) continue;
                var plat = r.TryGetProperty("plat", out var p) ? p.GetString() ?? "android" : "android";
                if (plat == "windows") continue; // 电脑之间不互传
                var devName = r.TryGetProperty("name", out var n) ? n.GetString() ?? "手机" : "手机";
                DeviceRegistry.Upsert(id, devName, plat);
                learned = true;
                Log($"device card: learned {plat} device");
            }
        }
        catch (Exception e)
        {
            Log("device card: " + e.Message);
        }
        if (learned) OnDevicesChanged();
    }

    private static long _lastCardRefreshMs;

    /// <summary>打开传输窗口时马上读一次名片：刚经中转加入的手机不用等到下次定时读取才选得到</summary>
    public static void RefreshDeviceCards()
    {
        if (Current is not { _relayBase: { } baseUrl, _relayWs.State: WebSocketState.Open } svc) return;
        var now = NowMs();
        if (now - Interlocked.Exchange(ref _lastCardRefreshMs, now) < 5_000) return;
        Interlocked.Exchange(ref _lastCardReadMs, 0);
        _ = Task.Run(() => svc.PublishDeviceCardAsync(baseUrl));
    }

    private void MarkRelayDevice(string? dev)
    {
        if (string.IsNullOrEmpty(dev) || dev == _deviceId || !_relayDevices.TryAdd(dev, 0)) return;
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(RelayDevicesPath)!);
            File.WriteAllLines(RelayDevicesPath, _relayDevices.Keys);
        }
        catch
        {
            // 只影响是否多写一份网盘
        }
    }

    /// <summary>这台设备能经中转收到（中转连着、它用过中转）：relayed = 这条刚经中转发出成功</summary>
    private bool CoveredByRelay(string dev, bool relayed) => relayed && _relayDevices.ContainsKey(dev);

    /// <summary>有「不在局域网」且收不到中转的手机：需要经 WebDAV 送过去</summary>
    private bool PhoneAwayWithoutRelay(bool relayed) => _awayMarkUtc.Any(kv =>
        !CoveredByRelay(kv.Key, relayed) &&
        kv.Value.UtcDateTime > (_lanContactUtc.TryGetValue(kv.Key, out var t) ? t : DateTime.MinValue));

    /// <summary>名册里 3 天内出现过、此刻不在局域网、也收不到中转的设备：需要经 OneDrive 送过去</summary>
    private bool OfflineWithoutRelay(bool relayed, string? exclude = null)
    {
        var cutoff = NowMs() - (long)TimeSpan.FromDays(3).TotalMilliseconds;
        return DeviceRegistry.All().Any(d => d.Id != _deviceId && d.Id != exclude && !IsOnline(d.Id) &&
                                             d.LastSeenMs >= cutoff && !CoveredByRelay(d.Id, relayed));
    }

    /// <summary>用户填的地址（https://… 或 wss://…，可省略协议）→ 规范化的 wss 基址；不合法返回 null</summary>
    public static string? NormalizeRelayUrl(string? raw)
    {
        var s = raw?.Trim().TrimEnd('/');
        if (string.IsNullOrEmpty(s)) return null;
        if (s.StartsWith("https://", StringComparison.OrdinalIgnoreCase)) s = "wss://" + s[8..];
        else if (s.StartsWith("http://", StringComparison.OrdinalIgnoreCase)) s = "ws://" + s[7..];
        else if (!s.StartsWith("wss://", StringComparison.OrdinalIgnoreCase) && !s.StartsWith("ws://", StringComparison.OrdinalIgnoreCase))
        {
            if (s.Contains("://", StringComparison.Ordinal)) return null;
            s = "wss://" + s;
        }
        if (!Uri.TryCreate(s, UriKind.Absolute, out var u)) return null;
        if (u.Scheme is not ("wss" or "ws")) return null;
        if (string.IsNullOrEmpty(u.Host) || !string.IsNullOrEmpty(u.UserInfo)) return null;
        if (Uri.CheckHostName(u.Host) == UriHostNameType.Unknown) return null;
        // 自建地址的密钥不完整时不能把它当作 Cloudflare 地址保存。
        if (u.AbsolutePath.Contains("/ifboard/") && !SyncInvite.IsSelfHosted(s)) return null;
        return s;
    }

    private void StartRelay()
    {
        var settings = AppSettingsService.Load();
        if (!SyncPolicy.IsRelayActive(settings)) return;
        var b = NormalizeRelayUrl(SyncPolicy.RelayAddress(settings));
        if (b == null) return;
        _relayWanted = true;
        _ = Task.Run(() => RelayLoopAsync(b));
    }

    private async Task RelayLoopAsync(string baseUrl)
    {
        var backoff = TimeSpan.FromSeconds(2);
        var uri = new Uri($"{baseUrl}/v1/{_keys.Room}?dev={Uri.EscapeDataString(_deviceId)}");
        while (!_cts.IsCancellationRequested)
        {
            using var ws = new ClientWebSocket();
            ws.Options.KeepAliveInterval = TimeSpan.Zero; // 用文本 ping 保活：由中转运行时应答，不唤醒房间
            using var life = CancellationTokenSource.CreateLinkedTokenSource(_cts.Token);
            var pongs = new PongWaiter();
            try
            {
                using (var connectCts = CancellationTokenSource.CreateLinkedTokenSource(_cts.Token))
                {
                    connectCts.CancelAfter(TimeSpan.FromSeconds(15));
                    await ws.ConnectAsync(uri, connectCts.Token);
                }
                _relayReady = false;
                _relayPongs = pongs;
                _relayWs = ws;
                _relayBase = baseUrl;
                backoff = TimeSpan.FromSeconds(2);
                Log("relay connected");
                KickCf(force: true);
                _ = Task.Run(() => PublishDeviceCardAsync(baseUrl));
                if (_sessions.IsEmpty) SetStatus($"已连接云中转（钥匙 {_keys.Fingerprint}）");
                var lastRecv = DateTime.UtcNow;
                _ = Task.Run(async () =>
                {
                    try
                    {
                        while (!life.IsCancellationRequested)
                        {
                            await Task.Delay(RelayPing, life.Token);
                            if (DateTime.UtcNow - lastRecv > RelayDead)
                            {
                                Log("relay: no pong, reconnect");
                                ws.Abort();
                                return;
                            }
                            await RelaySendRawAsync(ws, pongs, null, life.Token);
                        }
                    }
                    catch
                    {
                        // 连接结束
                    }
                });
                var replaying = true;
                var buf = new byte[64 * 1024];
                using var msg = new MemoryStream();
                while (ws.State == WebSocketState.Open && !life.IsCancellationRequested)
                {
                    var r = await ws.ReceiveAsync(buf, life.Token);
                    if (r.MessageType == WebSocketMessageType.Close) break;
                    lastRecv = DateTime.UtcNow;
                    msg.Write(buf, 0, r.Count);
                    if (msg.Length > RelayMaxMsg + 1024) throw new InvalidDataException("relay message too big");
                    if (!r.EndOfMessage) continue;
                    var data = msg.ToArray();
                    msg.SetLength(0);
                    if (r.MessageType == WebSocketMessageType.Text)
                    {
                        var text = Encoding.UTF8.GetString(data);
                        if (text == "pong") pongs.Pong();
                        else if (text == "replayed")
                        {
                            replaying = false;
                            _relayReady = true;
                            if (_gonePending) _ = Task.Run(RelaySendGoneAsync);
                            _ = Task.Run(() => FlushOutboxAsync()); // 不能在这里等：送达的应答要靠这个循环读
                        }
                        else if (text == "files")
                        {
                            RaiseCloudFilesChanged();
                            PinSync.Check(TimeSpan.FromMinutes(1)); // 旧版中转不分类别，固定条目变了也只说 "files"
                        }
                        else if (text == "pins") PinSync.Check(TimeSpan.Zero);
                        else if (text.StartsWith("xfer ", StringComparison.Ordinal)) KickCf(force: true);
                        continue;
                    }
                    try { OnRelayMessage(data, replaying); }
                    catch (Exception e) { Log("relay message failed " + Err(e)); }
                }
                Log($"relay closed {ws.CloseStatus}");
            }
            catch (OperationCanceledException) when (_cts.IsCancellationRequested)
            {
                break;
            }
            catch (Exception e)
            {
                Log("relay " + Err(e));
            }
            finally
            {
                life.Cancel();
                if (ReferenceEquals(_relayWs, ws)) _relayWs = null;
                pongs.Gone();
            }
            if (!_disposed && _sessions.IsEmpty) UpdateIdleStatus();
            bool woken;
            try { woken = await _relayWake.WaitAsync(backoff, _cts.Token); }
            catch { break; }
            backoff = woken ? TimeSpan.FromSeconds(2) : TimeSpan.FromSeconds(Math.Min(backoff.TotalSeconds * 2, 60));
        }
    }

    private readonly SemaphoreSlim _relayWake = new(0, 1);
    private int _nudging;

    /// <summary>网络变了（换 Wi-Fi、从休眠醒来）：断着的马上重连，看着连着的问一声，没应答就重连</summary>
    private async Task NudgeRelayAsync()
    {
        if (!_relayWanted || Interlocked.Exchange(ref _nudging, 1) == 1) return;
        try
        {
            await Task.Delay(TimeSpan.FromSeconds(2), _cts.Token); // 网络变化常常一连来好几次
            if (_relayWs is not { } ws)
            {
                if (_relayWake.CurrentCount == 0) _relayWake.Release();
                return;
            }
            var pong = await RelaySendRawAsync(ws, _relayPongs, null, _cts.Token);
            if (pong != null) await pong.WaitAsync(TimeSpan.FromSeconds(8), _cts.Token);
        }
        catch (TimeoutException)
        {
            Log("relay: dead after network change, reconnect");
            _relayWs?.Abort();
        }
        catch
        {
            // 正在退出
        }
        finally
        {
            Interlocked.Exchange(ref _nudging, 0);
        }
    }

    /// <summary>
    /// 发一条内容（null = 只保活），后面跟一个 ping，返回的等到它的 pong 才算送达；没发出去返回 null。
    /// 只看写入成不成功不行：电脑刚从休眠醒来、刚换网络时连接早断了，写进去也不报错，内容就悄悄丢了。
    /// </summary>
    private async Task<Task<bool>?> RelaySendRawAsync(ClientWebSocket ws, PongWaiter pongs, byte[]? data, CancellationToken ct)
    {
        await _relaySendLock.WaitAsync(ct);
        try
        {
            if (ws.State != WebSocketState.Open) return null;
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(10));
            if (data != null) await ws.SendAsync(data, WebSocketMessageType.Binary, true, timeout.Token);
            var pong = pongs.Expect();
            await ws.SendAsync("ping"u8.ToArray(), WebSocketMessageType.Text, true, timeout.Token);
            return pong;
        }
        catch (Exception e) when (e is not OperationCanceledException || !ct.IsCancellationRequested)
        {
            Log("relay send failed " + Err(e));
            ws.Abort();
            return null;
        }
        finally
        {
            _relaySendLock.Release();
        }
    }

    /// <summary>经中转发出一条（保留原编号、时间、来源与设备名）；没连上或超过上限返回 false</summary>
    private async Task<bool> RelaySendAsync(ClipItem item)
    {
        var ws = _relayWs;
        var pongs = _relayPongs;
        if (ws == null || item.Data.Length > RelayMaxMsg - 4096) return false;
        var ok = await RelaySendOneAsync(ws, pongs, item);
        // 中转替每台设备只留最后一条：截图发完把文字补回去，晚上线的设备才拿得到
        if (ok && item.Hist && _latest is { } text && text.Data.Length <= 64 * 1024 && NowMs() - text.Ts < (long)CatchUpWindow.TotalMilliseconds)
            await RelaySendOneAsync(ws, pongs, text);
        return ok;
    }

    private async Task<bool> RelaySendOneAsync(ClientWebSocket ws, PongWaiter pongs, ClipItem item)
    {
        var m = ClipMessage.Of(item.Op,
            [.. ItemHead(item), new("gone", GoneHeader())],
            item.Data);
        var pong = await RelaySendRawAsync(ws, pongs, ClipSyncCrypto.Seal(_keys.Enc, m.Encode()), _cts.Token);
        if (pong == null) return false;
        try
        {
            var ok = await pong.WaitAsync(TimeSpan.FromMilliseconds(8_000 + item.Data.Length / 50), _cts.Token);
            if (ok) _relayLastHash = HashOf(item);
            if (ok) Log($"sent via relay {item.Mime} {item.Data.Length}B");
            return ok;
        }
        catch (TimeoutException)
        {
            Log("relay: no answer after send, reconnect");
            ws.Abort();
            return false;
        }
    }

    // ---------------------------------------------------------------- 没发出去的，连上以后补发

    private readonly ClipOutbox<ClipItem> _outbox = new(i => i.Ts);
    private readonly SemaphoreSlim _flushLock = new(1, 1);

    /// <summary>最近一条传上 OneDrive 的编号：补发时不重复上传</summary>
    private string? _cloudPutId;

    /// <summary>留着，过一会儿再试</summary>
    private void KeepForRetry(ClipItem item)
    {
        if (item.Hist || _outbox.Put(item, Interlocked.Read(ref _lastClipTs), NowMs()) is not { } wait) return;
        _ = Task.Delay(TimeSpan.FromMilliseconds(wait), _cts.Token)
            .ContinueWith(_ => FlushOutboxAsync(due: true), TaskContinuationOptions.OnlyOnRanToCompletion);
    }

    /// <summary>经云中转发，发不出去就留着。局域网的手机连上时会自己来要，不用管</summary>
    private async Task<bool> RelayOrKeepAsync(ClipItem item)
    {
        if (await RelaySendAsync(item))
        {
            if (!item.Hist) _outbox.Delivered(item);
            return true;
        }
        if (_relayWanted && item.Data.Length <= RelayMaxMsg - 4096) KeepForRetry(item);
        return false;
    }

    /// <summary>
    /// 补发没发出去的最新一条。只在收完别处的内容之后调用：别的设备有更新的，旧的就不能盖过去。
    /// due = 只在到了重试时间时才试（刚连上时不用等）
    /// </summary>
    private async Task FlushOutboxAsync(bool due = false)
    {
        // 连上了但还没收完别处的内容：收完时会再来
        if (_relayWs != null && !_relayReady) return;
        if (_outbox.IsEmpty || !Features.ClipSyncActive() || !await _flushLock.WaitAsync(0)) return;
        try
        {
            if (_outbox.Take(Interlocked.Read(ref _lastClipTs), NowMs(), due) == null) return;
            if (CloudReady) await CloudPollAsync();
            if (_outbox.Take(Interlocked.Read(ref _lastClipTs), NowMs()) is not { } item) return;
            Log($"resend pending {item.Mime} {item.Data.Length}B");
            var relayed = await RelayOrKeepAsync(item);
            if (CloudReady && _cloudPutId != item.Id && OfflineWithoutRelay(relayed) && !await CloudPutClipAsync(item))
                KeepForRetry(item);
            else if (!_relayWanted) _outbox.Delivered(item);
            if (relayed) SetStatus("刚才没发出去的，已通过云中转补发");
        }
        catch (Exception e)
        {
            Log("resend failed " + Err(e));
        }
        finally
        {
            _flushLock.Release();
        }
    }

    private void OnRelayMessage(byte[] sealedData, bool replay)
    {
        var plain = ClipSyncCrypto.Open(_keys.Enc, sealedData);
        var m = plain == null ? null : ClipMessage.Decode(plain);
        if (m == null || m.Str("from") == _deviceId) return;
        NoteGone(m, viaRelay: true);
        if (m.Op is not ("clip" or "hist")) return;
        MarkRelayDevice(m.Str("from"));
        var ts = m.Long("ts");
        if (NowMs() - ts > (long)CatchUpWindow.TotalMilliseconds) return;
        // 刚连上时补发的是各设备的「最后一条」：比本机剪贴板旧就不要盖掉
        if (replay && m.Op == "clip" && ts <= Interlocked.Read(ref _lastClipTs))
        {
            if (m.Str("id") is { } id) _seenIds.TryAdd(id, NowMs());
            return;
        }
        ApplyRemoteClip(m, (m.Str("name") ?? "手机") + "（云中转）", viaRelay: true);
    }

    private void NoteClipTs(long ts)
    {
        long cur;
        do
        {
            cur = Interlocked.Read(ref _lastClipTs);
            if (ts <= cur) return;
        } while (Interlocked.CompareExchange(ref _lastClipTs, ts, cur) != cur);
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(LastClipTsPath)!);
            File.WriteAllText(LastClipTsPath, ts.ToString());
        }
        catch
        {
            // 只影响补发判断
        }
    }
}
