using System.IO;
using System.Text;
using System.Threading.Channels;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using IfboardWin.Models;
using IfboardWin.Services;
using Xunit;

namespace IfboardWin.Tests;

/// <summary>扫码配对。和安卓端 JoinTest.kt 用同样的例子，两边算出来的要一致</summary>
public class JoinTests
{
    private static readonly byte[] Secret = Enumerable.Range(1, 15).Select(i => (byte)i).ToArray();
    /// <summary>安卓端的测试里是同一串</summary>
    internal const string Sample = "ifboard://join?v=1&k=041061050R3GG28A1C60T3GF&r=g&t=29500000&a=192.168.1.20:50123,10.0.0.5:50123&w=ifboard.example.workers.dev";

    private static JoinTicket Make(bool gives = true, string? relay = "https://ifboard.example.workers.dev") =>
        new(Secret, gives, 29500000, [("192.168.1.20", 50123), ("10.0.0.5", 50123)], relay);

    private static ClipMessage Me(string name, string plat = "windows") => ClipMessage.Of("hello", [new("v", 1), new("name", name), new("plat", plat)]);

    [Fact]
    public void TicketTextIsTheSameOnBothPlatforms()
    {
        Assert.Equal(Sample, Make().Text());
        var t = JoinTicket.Parse(Sample, out var problem)!;
        Assert.Equal(JoinTicket.Problem.None, problem);
        Assert.Equal(Secret, t.Secret);
        Assert.True(t.Gives);
        Assert.Equal([("192.168.1.20", 50123), ("10.0.0.5", 50123)], t.Lan);
        Assert.Equal("https://ifboard.example.workers.dev", t.Relay);
        // 聊天软件里转一手可能带上换行和空格
        Assert.NotNull(JoinTicket.Parse(" " + Sample.Insert(40, "\r\n") + "\u200B", out _));
        Assert.False(JoinTicket.Parse(Make(gives: false).Text(), out _)!.Gives);
    }

    [Theory]
    [InlineData("ifboard://join?v=2&zz=1", 1)]
    [InlineData("ifboard://join?v=1&k=041061050R3GG28A1C60T3GF&r=g&t=29500000", 2)]
    [InlineData("ifboard://join?v=1&k=041061050R3GG28A1C60T3GF&r=x&t=29500000&a=192.168.1.20:5", 2)]
    [InlineData("ifboard://join?v=1&k=0410&r=g&t=29500000&a=192.168.1.20:5", 2)]
    [InlineData("ifboard://join?v=1&k=041061050R3GG28A1C60T3GF&r=g&t=29500000&a=8.8.8.8:53,127.0.0.1:80,example.com:80", 2)]
    [InlineData("0410-6105-0R3G-G28A-1C60-T3GF", 2)]
    [InlineData("", 2)]
    public void BadTicketsAreExplained(string text, int problem)
    {
        Assert.Null(JoinTicket.Parse(text, out var p));
        Assert.Equal((JoinTicket.Problem)problem, p);
    }

    [Fact]
    public void SelfHostedRelayNeverGoesIntoATicket()
    {
        var key = new string('a', 64);
        Assert.Null(JoinTicket.Parse($"ifboard://join?v=1&k=041061050R3GG28A1C60T3GF&r=g&t=29500000&w=my.server/ifboard/{key}", out _));
    }

    [Fact]
    public void TicketExpires()
    {
        Assert.False(Make().Expired(29500000L * 60_000 - 1));
        Assert.True(Make().Expired(29500000L * 60_000));
    }

    // ---------------------------------------------------------------- 连接

    private static JoinTicket Local(JoinLink.Host h) => h.Ticket();

    private static async Task<(JoinSession S, JoinSession C)> LanPair(string platS = "windows", string platC = "windows")
    {
        var host = new JoinLink.Host(Secret, true, Me("甲", platS), null, ["127.0.0.1"]);
        var wait = host.WaitAsync(TimeSpan.FromSeconds(20), default);
        var c = await JoinLink.ConnectAsync(Local(host), Me("乙", platC), default);
        return ((await wait)!, c!);
    }

    [Fact]
    public async Task LanHandshakeShowsTheSameNumberOnBothSides()
    {
        var (s, c) = await LanPair();
        Assert.Equal(s.Code, c.Code);
        Assert.Matches(@"\A\d{4}\z", s.Code);
        Assert.Equal("乙", s.PeerName);
        Assert.Equal("甲", c.PeerName);
        await c.SendAsync(ClipMessage.Of("x", [new("n", 5)], new byte[JoinFlow.Part]), default);
        var m = await s.ReceiveAsync(TimeSpan.FromSeconds(5), default);
        Assert.Equal(5, m!.Long("n"));
        Assert.Equal(JoinFlow.Part, m.Body.Length);
        c.Close();
        Assert.Null(await s.ReceiveAsync(TimeSpan.FromSeconds(5), default));
        s.Close();
    }

    [Fact]
    public async Task WrongKeyCannotGetInAndTheRightOneStillCan()
    {
        var host = new JoinLink.Host(Secret, true, Me("甲"), null, ["127.0.0.1"]);
        var wait = host.WaitAsync(TimeSpan.FromSeconds(20), default);
        var bad = Local(host) with { Secret = new byte[15] };
        Assert.Null(await JoinLink.ConnectAsync(bad, Me("坏人"), default));
        Assert.False(wait.IsCompleted);
        using var c = new CancellationTokenSource(10_000);
        Assert.NotNull(await JoinLink.ConnectAsync(Local(host), Me("乙"), c.Token));
        Assert.Equal("乙", (await wait)!.PeerName);
        host.Dispose();
    }

    [Fact]
    public async Task TicketWorksOnlyOnceAndDiesWhenTimeIsUp()
    {
        var host = new JoinLink.Host(Secret, true, Me("甲"), null, ["127.0.0.1"]);
        var t = Local(host);
        var wait = host.WaitAsync(TimeSpan.FromSeconds(20), default);
        Assert.NotNull(await JoinLink.ConnectAsync(t, Me("乙"), default));
        Assert.NotNull(await wait);
        Assert.Null(await JoinLink.ConnectAsync(t, Me("丙"), default));
        host.Dispose();

        var late = new JoinLink.Host(Secret, true, Me("甲"), null, ["127.0.0.1"]);
        var t2 = Local(late);
        Assert.Null(await late.WaitAsync(TimeSpan.FromMilliseconds(200), default));
        Assert.Null(await JoinLink.ConnectAsync(t2, Me("乙"), default));
    }

    /// <summary>假的中转：一个房间，发给别人；新来的先收到每台设备的最后一条，和 cloudflare/relay 一样</summary>
    internal sealed class FakeRelay
    {
        private readonly List<Line> _lines = [];
        private readonly Dictionary<Line, byte[]> _last = [];
        public int Opened;

        private sealed class Line(FakeRelay relay) : IRelayLine
        {
            public readonly Channel<byte[]> In = Channel.CreateUnbounded<byte[]>();
            public async Task<byte[]?> ReceiveAsync(CancellationToken ct) => await In.Reader.NextAsync(ct);
            public Task SendAsync(byte[] frame, CancellationToken ct)
            {
                lock (relay._lines)
                {
                    relay._last[this] = frame;
                    foreach (var l in relay._lines.Where(l => l != this)) l.In.Writer.TryWrite(frame);
                }
                return Task.CompletedTask;
            }
            public void Close()
            {
                In.Writer.TryComplete();
                lock (relay._lines) relay._lines.Remove(this);
            }
        }

        public Task<IRelayLine?> Open(string url, string room, CancellationToken ct)
        {
            Assert.Matches("^[0-9a-f]{64}$", room);
            var l = new Line(this);
            lock (_lines)
            {
                Opened++;
                foreach (var f in _last.Values) l.In.Writer.TryWrite(f);
                _lines.Add(l);
            }
            return Task.FromResult<IRelayLine?>(l);
        }
    }

    [Fact]
    public async Task RelayWorksWhenLanDoesNotAndOldFramesDoNotConfuseIt()
    {
        var relay = new FakeRelay();
        var host = new JoinLink.Host(Secret, false, Me("甲"), "https://r.example.com", [], relay.Open);
        var wait = host.WaitAsync(TimeSpan.FromSeconds(20), default);
        // 上一次没连成留下的内容会被补发
        var old = (await relay.Open("", new string('a', 64), default))!;
        await old.SendAsync([RelayPipe.Data, 9, 9, 9, 9, 9, 9, 9, 9, 1, 2, 3], default);
        old.Close();
        var c = (await JoinLink.ConnectAsync(Local(host), Me("乙"), default, relay.Open))!;
        var s = (await wait)!;
        Assert.True(s.ViaRelay && c.ViaRelay);
        Assert.Equal(s.Code, c.Code);
        await s.SendAsync(ClipMessage.Of("hi"), default);
        Assert.Equal("hi", (await c.ReceiveAsync(TimeSpan.FromSeconds(5), default))!.Op);
        s.Close();
        c.Close();
    }

    // ---------------------------------------------------------------- 流程

    [Fact]
    public async Task InviteAndSettingsArriveWhole()
    {
        var (s, c) = await LanPair();
        var code = PairingCode.Format(new byte[15]);
        var give = Task.Run(async () =>
        {
            Assert.True(await JoinFlow.AllowAsync(s, new JoinFlow.Invite(code, "https://r.example.com", "cloudflare"), default));
            var data = new byte[JoinFlow.Part * 2 + 77];
            new Random(1).NextBytes(data);
            var last = 0;
            Assert.True(await JoinFlow.ServeAsync(s, (kind, _) => { Assert.Equal(JoinFlow.Full, kind); return Task.FromResult(data); }, p => last = p, default));
            Assert.Equal(100, last);
            return data;
        });
        var i = (await JoinFlow.WaitInviteAsync(c, default))!;
        Assert.Equal((code, "https://r.example.com", "cloudflare"), (i.Code, i.Relay, i.Method));
        await JoinFlow.JoinedAsync(c, true, default);
        var got = await JoinFlow.FetchAsync(c, JoinFlow.Full, _ => { }, default);
        await JoinFlow.ByeAsync(c);
        Assert.Equal(await give, got);
    }

    [Fact]
    public async Task PhoneNeverGetsAWholeComputerBackup()
    {
        var (s, c) = await LanPair(platC: "android");
        string? asked = null;
        var give = JoinFlow.ServeAsync(s, (kind, _) => { asked = kind; return Task.FromResult(new byte[] { 1 }); }, _ => { }, default);
        await JoinFlow.FetchAsync(c, JoinFlow.Full, _ => { }, default);
        await JoinFlow.ByeAsync(c);
        Assert.True(await give);
        Assert.Equal(JoinFlow.Shared, asked);
    }

    [Fact]
    public async Task RefusalAndPackingErrorsAreReported()
    {
        var (s, c) = await LanPair();
        await JoinFlow.DenyAsync(s);
        Assert.Null(await JoinFlow.WaitInviteAsync(c, default));
        c.Close();

        (s, c) = await LanPair();
        var give = JoinFlow.ServeAsync(s, (_, _) => throw new InvalidOperationException("词库没有导出成功"), _ => { }, default);
        var e = await Assert.ThrowsAsync<IOException>(() => JoinFlow.FetchAsync(c, JoinFlow.Full, _ => { }, default));
        Assert.Equal("词库没有导出成功", e.Message);
        await JoinFlow.ByeAsync(c);
        Assert.False(await give);
    }

    // ---------------------------------------------------------------- 搬设置

    [Fact]
    public void OnlyKnownPathsAreAccepted()
    {
        Assert.True(MoveSettings.Accepts("ifboard-android-x1/rime_ice.userdb.txt"));
        Assert.True(MoveSettings.Accepts("_settings/shared/custom_phrase.txt"));
        Assert.True(MoveSettings.Accepts("_settings/shared/meta.json"));
        foreach (var bad in new[] { "../x/a.userdb.txt", "a/../b.userdb.txt", "_settings/pc/x.yaml", "a/b.exe", "/a/b.userdb.txt", "a/b.userdb.txt\n", "a\\b.userdb.txt" })
            Assert.False(MoveSettings.Accepts(bad), bad);
    }

    [Fact]
    public void ZipRoundTripDropsEverythingElse()
    {
        var p = new MoveSettings.Prefs { Fuzzy = ["z_zh"], Layout = "rime_ice", AccentId = "coral" };
        var files = new Dictionary<string, SettingsSyncEngine.RemoteBlob>
        {
            ["pc/rime_ice.userdb.txt"] = new("词"u8.ToArray(), 1_700_000_000_000),
            ["_touch_model/touch_model.json"] = new([1], 1)
        };
        var (back, got) = MoveSettings.Unzip(MoveSettings.Zip(p, files));
        Assert.Equal(["z_zh"], back.Fuzzy!);
        Assert.Equal("rime_ice", back.Layout);
        Assert.Null(back.AutoSync);
        Assert.Equal(["pc/rime_ice.userdb.txt"], got.Keys);
        Assert.Equal("词", Encoding.UTF8.GetString(got["pc/rime_ice.userdb.txt"].Bytes));
        Assert.Throws<InvalidDataException>(() => MoveSettings.Unzip([1, 2, 3]));
    }

    [Fact]
    public void PhoneSettingsAreAppliedAndUnknownOnesLeftAlone()
    {
        var s = new AppSettings { Accent = "coral" };
        var rime = new RimePreferences { FuzzyNL = true };
        var left = MoveSettings.Fill(new MoveSettings.Prefs
        {
            Fuzzy = ["z_zh", "以后才有的"], Layout = "double_pinyin_flypy", AccentId = "custom", AccentColor = "#112233",
            AutoSync = new MoveSettings.Auto { On = false, Mode = "times", Interval = 7, Times = "21:00,09:00", Wifi = true }
        }, s, rime, _ => true);
        Assert.Empty(left);
        Assert.True(rime.FuzzyZZh);
        Assert.False(rime.FuzzyNL);
        Assert.Equal("double_pinyin_flypy", rime.PrimarySchema);
        Assert.Equal(("custom", "#112233"), (s.Accent, s.AccentColor));
        Assert.Equal((false, "times", 1440, true), (s.AutoSyncDaily, s.AutoSyncMode, s.AutoSyncIntervalMin, s.AutoSyncWifiOnly));

        left = MoveSettings.Fill(new MoveSettings.Prefs { Layout = "double_pinyin_abc", AccentId = "以后才有的颜色" }, s, rime, _ => false);
        Assert.Single(left);
        Assert.Equal("double_pinyin_flypy", rime.PrimarySchema);
        Assert.Equal("custom", s.Accent);
        Assert.True(rime.FuzzyZZh);

        // 空的什么都不改
        Assert.Empty(MoveSettings.Fill(new MoveSettings.Prefs(), s, rime, _ => true));
        Assert.Equal("double_pinyin_flypy", rime.PrimarySchema);
    }

    /// <summary>搬之前有一个设置、一份词库，搬来以后又多了设置、词库和图标</summary>
    private sealed class Moved : IDisposable
    {
        private readonly string _root = Directory.CreateTempSubdirectory("ifb-undo").FullName;
        public string Rime => Path.Combine(_root, "Rime");
        public string Data => Path.Combine(_root, "Ifboard");
        public List<string> Before { get; }
        public List<string> Created { get; }
        public List<string> Now => [.. MoveSettings.PersonalFiles(Rime, Data).Order(StringComparer.Ordinal)];

        public Moved()
        {
            Put(Rime, "rime_ice.custom.yaml", "旧");
            Put(Data, "dicts/原来的.txt", "旧");
            Before = Now;
            Put(Rime, "default.custom.yaml", "新");
            Put(Rime, "icons/cn.ico", "新");
            Put(Data, "dicts/搬来的.txt", "新");
            Created = [.. Now.Except(Before)];
        }

        public static void Put(string dir, string name, string text)
        {
            var p = Path.Combine(dir, name);
            Directory.CreateDirectory(Path.GetDirectoryName(p)!);
            File.WriteAllText(p, text);
        }

        public Task Undo(byte[] zip, Func<Task> import) =>
            MoveSettings.UndoAsync(zip, [.. Created, "..\\别处.txt", "dicts/../../别处.txt", "没有的.txt"], Rime, Data, import);

        public void Dispose() => Directory.Delete(_root, true);
    }

    private static byte[] ZipOf(string name, string text)
    {
        using var ms = new MemoryStream();
        using (var zip = new System.IO.Compression.ZipArchive(ms, System.IO.Compression.ZipArchiveMode.Create, true))
        using (var w = new StreamWriter(zip.CreateEntry(name).Open())) w.Write(text);
        return ms.ToArray();
    }

    private static readonly byte[] GoodBackup = ZipOf("app/settings.json", "{}");

    /// <summary>换回去时，搬来以后才有的设置、词库和图标要拿掉，原来就有的不动</summary>
    [Fact]
    public async Task UndoPutsNewFilesAside()
    {
        using var m = new Moved();
        Assert.Equal(3, m.Created.Count);
        await m.Undo(GoodBackup, () => Task.CompletedTask);
        Assert.Equal(m.Before, m.Now);
        foreach (var n in m.Created) Assert.Equal("新", File.ReadAllText(Path.Combine(m.Rime, "_backup_before_restore", n)));
    }

    [Fact]
    public async Task UndoFindsADictThatWasSwitchedOffSince()
    {
        using var m = new Moved();
        File.Move(Path.Combine(m.Data, "dicts", "搬来的.txt"), Path.Combine(m.Data, "dicts", "搬来的.txt.off"));
        await m.Undo(GoodBackup, () => Task.CompletedTask);
        Assert.Equal(m.Before, m.Now);
    }

    [Fact]
    public async Task FailedUndoChangesNothing()
    {
        using var m = new Moved();
        var now = m.Now;
        // 存的那份坏了：根本不开始
        var started = false;
        await Assert.ThrowsAsync<InvalidDataException>(() => m.Undo(GoodBackup[..^10], () => { started = true; return Task.CompletedTask; }));
        Assert.False(started);
        Assert.Equal(now, m.Now);
        // 换到一半失败：挪走的放回来，还能再试
        await Assert.ThrowsAsync<IOException>(() => m.Undo(GoodBackup, () =>
        {
            Assert.Equal(m.Before, m.Now);
            throw new IOException("磁盘满了");
        }));
        Assert.Equal(now, m.Now);
        await m.Undo(GoodBackup, () => Task.CompletedTask);
        Assert.Equal(m.Before, m.Now);
    }

    [Fact]
    public void OnlyReadableComputerBackupsAreUsed()
    {
        Assert.True(MoveSettings.IsBackup(GoodBackup));
        Assert.False(MoveSettings.IsBackup([1, 2, 3]));
        Assert.False(MoveSettings.IsBackup(GoodBackup[..^10]));
        Assert.False(MoveSettings.IsBackup(ZipOf("app/settings.json", "{ 半截")));
        Assert.False(MoveSettings.IsBackup(ZipOf("shared_prefs/a.xml", "手机的备份")));
        // 自己打的包一定认得
        var dir = Directory.CreateTempSubdirectory("ifb-pack").FullName;
        try { Assert.True(MoveSettings.IsBackup(BackupService.CreateBackupZipBytes(dir, null, null, new AppSettings()).ZipBytes)); }
        finally { Directory.Delete(dir, true); }
    }

    // ---------------------------------------------------------------- 二维码

    /// <summary>窗口里真正显示的那张图。设了 IFB_QR_OUT 就存下来，给安卓端的测试去认</summary>
    [Fact]
    public void QrOnScreenIsDrawn()
    {
        Exception? error = null;
        var t = new Thread(() =>
        {
            try
            {
                var box = JoinWindow.QrBox(Sample);
                box.Measure(new Size(double.PositiveInfinity, double.PositiveInfinity));
                box.Arrange(new Rect(box.DesiredSize));
                var bmp = new RenderTargetBitmap((int)box.DesiredSize.Width, (int)box.DesiredSize.Height, 96, 96, PixelFormats.Pbgra32);
                bmp.Render(box);
                var px = new byte[bmp.PixelWidth * bmp.PixelHeight * 4];
                bmp.CopyPixels(px, bmp.PixelWidth * 4, 0);
                var dark = Enumerable.Range(0, px.Length / 4).Count(i => px[i * 4 + 3] == 255 && px[i * 4] < 64);
                Assert.InRange(dark / (double)(px.Length / 4), 0.2, 0.5);
                if (Environment.GetEnvironmentVariable("IFB_QR_OUT") is { Length: > 0 } path)
                {
                    var enc = new PngBitmapEncoder();
                    enc.Frames.Add(BitmapFrame.Create(bmp));
                    using var f = File.Create(path);
                    enc.Save(f);
                }
            }
            catch (Exception e) { error = e; }
        });
        t.SetApartmentState(ApartmentState.STA);
        t.Start();
        t.Join();
        Assert.Null(error);
    }
}
