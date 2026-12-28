using System.IO;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using WinForms = System.Windows.Forms;

namespace IfboardWin.Services;

/// <summary>「粘贴并删除」：本机的记录和剪贴板清掉，连着的其他设备也一起删（消息格式见 <see cref="ClipGone"/>）</summary>
public sealed partial class ClipboardSyncService
{
    private static readonly ClipGone Gone = new(LoadGone(), NowMs(), SaveGone);

    /// <summary>删除的消息还没发给中转，连上再发</summary>
    private volatile bool _gonePending;
    /// <summary>中转替本机留着的最后一条</summary>
    private string? _relayLastHash;
    /// <summary>WebDAV 上本机那份里有哪些内容</summary>
    private volatile string[] _davHashes = [];
    /// <summary>本机传上 OneDrive 的：编号 → 哈希</summary>
    private readonly System.Collections.Concurrent.ConcurrentDictionary<string, string> _cloudPuts = new();

    private static string GonePath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Ifboard", "clip-gone.dat");

    // 验证码这么短的内容，光有哈希也能试出来，所以存盘时加密
    private static string? LoadGone()
    {
        try { return Encoding.UTF8.GetString(WebDavService.DpapiUnprotect(File.ReadAllBytes(GonePath))); }
        catch { return null; }
    }

    private static void SaveGone(string s)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(GonePath)!);
            File.WriteAllBytes(GonePath, WebDavService.DpapiProtect(Encoding.UTF8.GetBytes(s)));
        }
        catch
        {
            // 只影响重启以后还认不认得
        }
    }

    private static string HashOf(ClipItem i) => HashOf(i.File != null ? "file" : i.Mime, i.Data);

    private static bool IsGone(ClipItem i) => Gone.Covers(HashOf(i), i.Ts);

    private static string? GoneHeader() => Gone.Encode() is { Length: > 0 } s ? s : null;

    /// <summary>对方收到 Ctrl+V 以后才来读剪贴板，等它读完再清</summary>
    private const int PasteOnceClearDelayMs = 1200;

    /// <summary>放进剪贴板，只用一次：不进 Win+V 的历史，也不上传微软的云剪贴板。返回写完时的剪贴板序号，失败返回 null</summary>
    internal static uint? CopyOnce(string text) => CopySensitiveText(text) ? _ownSequence : null;

    /// <summary>粘贴 <see cref="CopyOnce"/> 放进去的那条，然后在所有设备上删掉</summary>
    internal static Task PasteOnceAsync(ClipEntry e, uint wrote, Func<Task> keysUp, Func<bool> atTarget, Action paste) =>
        PasteOnceAsync(wrote, keysUp, atTarget, paste, () => EraseEverywhere(e),
            () => Task.Delay(PasteOnceClearDelayMs), GetClipboardSequenceNumber, ClearClipboard);

    internal static async Task PasteOnceAsync(uint wrote, Func<Task> keysUp, Func<bool> atTarget, Action paste, Func<bool> erase,
        Func<Task> settle, Func<uint> sequence, Action clear)
    {
        await keysUp();
        // 等松手的时候可能有别的窗口弹到前面：不能把密码贴给它
        if (!atTarget()) return;
        paste();
        // 没回到原来的窗口就是没贴上，留着
        if (!atTarget() || !erase()) return;
        await settle();
        // 序号变了，就是这期间又粘贴了一条，或者收到、复制了别的
        if (sequence() == wrote) clear();
    }

    /// <summary>用户在面板里「粘贴并删除」了这条。刚被别的设备固定的不删，返回 false</summary>
    private static bool EraseEverywhere(ClipEntry e)
    {
        if (!ClipHistory.RemoveUnpinned(e)) return false;
        if (!IsPaired) return true;
        var now = NowMs();
        // 内容可能是钟比较快的设备发来的，删除的时间不能比它早
        var fresh = Gone.Add([e.Hash], new[] { now, e.Ts, e.SentTs, LoadLastClipTs() }.Max(), now);
        if (fresh.Count == 0 || Current is not { } svc) return true;
        svc.ForgetGone();
        _ = Task.Run(() => svc.SendGoneAsync(fresh, except: null, relay: true));
        return true;
    }

    private static void ClearClipboard()
    {
        for (var attempt = 0; attempt < 4; attempt++)
        {
            try
            {
                WinForms.Clipboard.Clear();
                MarkOwnWrite(null);
                return;
            }
            catch (ExternalException)
            {
                Thread.Sleep(50);
            }
        }
    }

    /// <summary>删掉的内容不再补发</summary>
    private void ForgetGone()
    {
        lock (_historyLock) _history.RemoveAll(IsGone);
        _outbox.DropIf(IsGone);
        if (_latest is { } l && IsGone(l)) _latest = null;
    }

    /// <summary>剪贴板里的内容要不要跟着清空。先删历史再问：还留在历史里的，是固定的或者删除以后又复制的</summary>
    internal static bool ClearsClipboard(string hash, IEnumerable<ClipGone.Entry> gone) =>
        gone.Any(g => g.Hash == ClipGone.Key(hash)) && !ClipHistory.Contains(hash);

    /// <summary>别的设备说有内容删掉了：本机照着删，再转给没连在一起的设备</summary>
    private void NoteGone(ClipMessage m, Session? from = null, bool viaRelay = false)
    {
        var fresh = Gone.Merge(m.Str("gone"), NowMs());
        if (fresh.Count == 0) return;
        ForgetGone();
        ClipHistory.Erase(fresh);
        _ui.BeginInvoke(() =>
        {
            try
            {
                if (!WinForms.Clipboard.ContainsText()) return;
                var hash = HashOf("text/plain", Encoding.UTF8.GetBytes(WinForms.Clipboard.GetText()));
                if (ClearsClipboard(hash, fresh)) ClearClipboard();
            }
            catch
            {
                // 剪贴板正被别的程序占用
            }
        });
        var mine = _relayLastHash is { } last && fresh.Any(g => g.Hash == ClipGone.Key(last));
        _ = Task.Run(() => SendGoneAsync(fresh, from, relay: !viaRelay || mine));
    }

    private async Task SendGoneAsync(List<ClipGone.Entry> list, Session? except, bool relay)
    {
        try
        {
            foreach (var s in _sessions.Keys.Where(s => !ReferenceEquals(s, except)))
            {
                try { await SendAsync(s, SessionMsg(s, "gone", [new("from", _deviceId), new("gone", Gone.Encode())]), _cts.Token); }
                catch (Exception e) when (e is not OperationCanceledException) { Log("gone send failed " + e.GetType().Name); }
            }
            var relayed = !relay || await RelaySendGoneAsync();
            bool Hit(string h) => list.Any(g => g.Hash == ClipGone.Key(h));
            if (CloudReady)
            {
                await CloudEraseAsync(_cloudPuts.Where(kv => Hit(kv.Value)).Select(kv => kv.Key).ToHashSet());
                if (OfflineWithoutRelay(relayed, except?.DeviceId)) await CloudPutGoneAsync();
            }
            if (_http != null && (_davHashes.Any(Hit) || PhoneAwayWithoutRelay(relayed))) ScheduleDavPut(null);
            Log($"erased {list.Count}, relay={relayed}");
        }
        catch (Exception e)
        {
            Log("gone failed " + Err(e));
        }
    }

    /// <summary>发给中转，顺便盖掉它替本机留着的那条</summary>
    private async Task<bool> RelaySendGoneAsync()
    {
        _gonePending = _relayWanted;
        if (_relayWs is not { } ws) return false;
        var pongs = _relayPongs;
        var m = ClipMessage.Of("gone", [new("ts", NowMs()), new("from", _deviceId), new("name", DeviceName), new("gone", Gone.Encode())]);
        var pong = await RelaySendRawAsync(ws, pongs, ClipSyncCrypto.Seal(_keys.Enc, m.Encode()), _cts.Token);
        if (pong == null) return false;
        try
        {
            if (!await pong.WaitAsync(TimeSpan.FromSeconds(8), _cts.Token)) return false;
        }
        catch (TimeoutException)
        {
            ws.Abort();
            return false;
        }
        _gonePending = false;
        _relayLastHash = null;
        // 中转只留最后一条：正在用的文字补回去，晚上线的设备才拿得到（里面也带着删除的消息）
        if (_latest is { Hist: false } text && text.Data.Length <= 64 * 1024 && NowMs() - text.Ts < (long)CatchUpWindow.TotalMilliseconds)
            await RelaySendOneAsync(ws, pongs, text);
        return true;
    }

    private async Task CloudPutGoneAsync()
    {
        if (OneDriveService.Current is not { } od) return;
        try
        {
            var m = ClipMessage.Of("gone", [new("ts", NowMs()), new("from", _deviceId), new("name", DeviceName), new("gone", Gone.Encode())]);
            await od.UploadAsync("ev/" + EventName(NowMs(), _deviceId, NewId()), ClipSyncCrypto.Seal(_keys.Enc, m.Encode()), _cts.Token);
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            Log("cloud gone failed " + Err(e));
        }
    }

    /// <summary>本机传上 OneDrive 的那份也删掉，不等它过期</summary>
    private async Task CloudEraseAsync(HashSet<string> ids)
    {
        if (ids.Count == 0 || OneDriveService.Current is not { } od) return;
        try
        {
            foreach (var ev in await od.ListAsync("ev", _cts.Token))
                if (ev.Name.EndsWith(".ifb", StringComparison.Ordinal) && ids.Contains(ev.Name[..^4][(ev.Name[..^4].LastIndexOf('_') + 1)..]))
                    await od.DeleteAsync(ev.Id, _cts.Token);
            foreach (var id in ids) _cloudPuts.TryRemove(id, out _);
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            Log("cloud erase failed " + Err(e));
        }
    }
}
