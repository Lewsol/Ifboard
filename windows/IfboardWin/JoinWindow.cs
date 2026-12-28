using System.Collections;
using System.IO;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Threading;
using IfboardWin.Services;
using IfboardWin.Theme;
using QRCoder;

namespace IfboardWin;

/// <summary>
/// 扫码配对：显示二维码给手机扫，或者用上粘贴来的二维码内容。连上以后由有配对信息的那台点「允许」，再问要不要把设置搬过来。
/// 与安卓端 JoinActivity.kt 一致。
/// </summary>
internal sealed class JoinWindow : Window
{
    /// <summary>显示二维码。gives：这台给配对信息；false 是这台想加入。这台的配对或设置变了时返回 true</summary>
    public static bool ShowCode(Window? owner, bool gives) => Open(owner, w =>
    {
        if (!gives && ClipboardSyncService.IsPaired) w.ConfirmReplace(() => w.ShowPage(false));
        else w.ShowPage(gives && ClipboardSyncService.IsPaired);
    });

    /// <summary>粘贴来的二维码内容，和手机扫到一样处理</summary>
    public static bool UseTicket(Window? owner, string text) => Open(owner, w => w.OnTicket(text));

    private static bool Open(Window? owner, Action<JoinWindow> start)
    {
        var w = new JoinWindow(owner);
        w.Loaded += (_, _) => start(w);
        w.ShowDialog();
        if (w._login != null) SyncWizardWindow.Run(owner, directMethod: w._login);
        return w._changed;
    }

    private const string Expired = "这个二维码已经过期。请在那台设备上点「换一个码」。";
    private const string Unreachable = "连不上那台设备。可能是二维码已经用过或过期，也可能两台设备不在同一个 Wi-Fi。" +
        "有的 Wi-Fi（酒店、公司、访客网络）不让设备互相连接，这时请改用粘贴配对信息。";

    private readonly StackPanel _panel = new() { Margin = new Thickness(28, 24, 28, 24) };
    private readonly CancellationTokenSource _cts = new();
    private JoinSession? _session;
    private bool _changed;
    private bool _locked;
    private string? _login;

    private JoinWindow(Window? owner)
    {
        Title = "扫码配对";
        Owner = owner;
        Width = 480;
        SizeToContent = SizeToContent.Height;
        ResizeMode = ResizeMode.NoResize;
        WindowReveal.Attach(this);
        WindowStartupLocation = owner != null ? WindowStartupLocation.CenterOwner : WindowStartupLocation.CenterScreen;
        SetResourceReference(BackgroundProperty, "WpCanvasBrush");
        SetResourceReference(ForegroundProperty, "WpTextBrush");
        SetResourceReference(FontFamilyProperty, "WpUiFont");
        Content = _panel;
        // 换到一半关掉会留下半套设置
        Closing += (_, e) => e.Cancel = _locked;
        Closed += (_, _) =>
        {
            _cts.Cancel();
            _session?.Close();
        };
    }

    // ---------------------------------------------------------------- 页面

    private void Page(string title, string note)
    {
        _panel.Children.Clear();
        var t = new TextBlock { Text = title, FontSize = 22, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 0, 0, 8) };
        if (TryFindResource("WpSerifFont") is FontFamily f) t.FontFamily = f;
        _panel.Children.Add(t);
        if (note.Length > 0) Note(note);
    }

    private TextBlock Note(string text, bool error = false)
    {
        var t = new TextBlock { Text = text, FontSize = 13, LineHeight = 20, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 0, 0, 12) };
        t.SetResourceReference(TextBlock.ForegroundProperty, error ? "WpErrorBrush" : "WpTextSecondaryBrush");
        _panel.Children.Add(t);
        return t;
    }

    private void Card(string title, string text)
    {
        var col = new StackPanel();
        col.Children.Add(new TextBlock { Text = title, FontSize = 16, FontWeight = FontWeights.SemiBold, Margin = new Thickness(0, 0, 0, 4) });
        var d = new TextBlock { Text = text, FontSize = 13, LineHeight = 20, TextWrapping = TextWrapping.Wrap };
        d.SetResourceReference(TextBlock.ForegroundProperty, "WpTextSecondaryBrush");
        col.Children.Add(d);
        var b = new Border { Child = col, CornerRadius = new CornerRadius(24), BorderThickness = new Thickness(1), Padding = new Thickness(20, 16, 20, 16), Margin = new Thickness(0, 0, 0, 14) };
        b.SetResourceReference(Border.BackgroundProperty, "WpCardBgBrush");
        b.SetResourceReference(Border.BorderBrushProperty, "WpGlassBorderBrush");
        _panel.Children.Add(b);
    }

    private StackPanel Buttons(params (string Text, bool Primary, Action OnClick)[] buttons)
    {
        var row = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 6, 0, 0) };
        foreach (var (text, primary, onClick) in buttons)
        {
            var b = new Button { Content = text, Margin = new Thickness(10, 0, 0, 0) };
            if (TryFindResource(primary ? "BrandButtonStyle" : "GhostButtonStyle") is Style s) b.Style = s;
            b.Click += (_, _) => onClick();
            row.Children.Add(b);
        }
        _panel.Children.Add(row);
        return row;
    }

    private void Failed(string why)
    {
        Page("没有连上", why);
        Buttons(("关闭", true, Close));
    }

    private async void Go(Func<CancellationToken, Task> work)
    {
        try
        {
            await work(_cts.Token);
        }
        catch (OperationCanceledException)
        {
            // 窗口关了
        }
        catch (Exception e) when (!_cts.IsCancellationRequested)
        {
            _session?.Close();
            Failed(e is JoinFlow.LostException ? "和那台设备的连接断开了，请重新来一次。" : "连接出错了，请重新来一次。");
        }
        catch (Exception)
        {
            // 窗口已经关了，没有地方显示
        }
    }

    // ---------------------------------------------------------------- 连接

    private void OnTicket(string text)
    {
        var t = JoinTicket.Parse(text, out var problem);
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (t == null) Failed(problem == JoinTicket.Problem.TooNew ? "那台设备的 Ifboard 版本更新，这台要先升级。" : "内容不完整，请重新复制一次。");
        // 差十分钟以上才不试：两台设备的钟可能不一样准
        else if (t.Expired(now - 10 * 60_000)) Failed(Expired);
        else if (!t.Gives && !ClipboardSyncService.IsPaired) Failed("两台设备都还没有设置过同步。先在其中一台上选「这是第一台设备」，设置好再来。");
        else if (t.Gives && ClipboardSyncService.IsPaired) ConfirmReplace(() => Connect(t));
        else Connect(t);
    }

    private void ConfirmReplace(Action onYes)
    {
        Page("换成那台设备的配对？", "这台已经配对过了。继续的话，会改用那台设备的配对信息，和原来那些设备的同步会断开。");
        Buttons(("取消", false, Close), ("继续", true, onYes));
    }

    private void Connect(JoinTicket t)
    {
        Page("正在连接…", "两台设备要在同一个 Wi-Fi 里，或者已经在用 Cloudflare 中转。");
        Go(async ct =>
        {
            var s = await JoinLink.ConnectAsync(t, JoinFlow.Hello(ClipboardSyncService.SelfName), ct);
            if (s == null)
            {
                Failed(t.Expired(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()) ? Expired : Unreachable);
                return;
            }
            _session = s;
            await (t.Gives ? JoinPeerAsync(s, ct) : GivePeerAsync(s, ct));
        });
    }

    private void ShowPage(bool gives)
    {
        Page(gives ? "用新手机扫这个码" : "用设置好的手机扫这个码",
            gives ? "在新手机上打开 Ifboard 的「同步设置向导」，选「我已经在别的设备上设置过」，再点「扫一扫」。"
                : "在已经设置好的手机上打开 Ifboard 的「同步设置向导」，选「再加一台设备」，再点「扫一扫」。");
        var settings = AppSettingsService.Load();
        // 只有免费中转的地址能放进二维码；自建中继的地址里有访问密钥
        var relay = gives && SyncPolicy.ResolvePrimaryMethod(settings) == SyncPolicy.MethodCloudflare &&
                    ClipboardSyncService.NormalizeRelayUrl(settings.RelayUrl) is { } u && u.StartsWith("wss://", StringComparison.Ordinal) && !SyncInvite.IsSelfHosted(u)
            ? "https://" + u[6..] : null;
        Go(async ct =>
        {
            using var host = new JoinLink.Host(ClipSyncCrypto.RandomBytes(15), gives, JoinFlow.Hello(ClipboardSyncService.SelfName), relay);
            var ticket = host.Ticket();
            if (ticket.Lan.Count == 0 && relay == null)
            {
                Failed("这台电脑没有连上网络。连到和另一台设备同一个网络再试。");
                return;
            }
            var text = ticket.Text();
            _panel.Children.Add(QrBox(text));
            var left = Note("");
            left.TextAlignment = TextAlignment.Center;
            left.FontSize = 15;
            Note("这个码能让别的设备加入你的同步，别截图发给别人。用过一次、过了 5 分钟或关掉窗口，它就作废。");
            var copied = Note("另一台设备不能扫码（比如也是电脑）：点「复制」，粘贴到那台的「输入配对信息」里。");
            Buttons(
                ("复制", false, () => copied.Text = ClipboardSyncService.CopySensitiveText(text)
                    ? "已复制，粘贴到另一台设备的「输入配对信息」里。这串字不会进剪贴板历史，也不会同步出去。"
                    : "复制失败，请再点一次。"),
                ("关闭", true, Close));

            var end = DateTime.UtcNow.AddMinutes(JoinTicket.ValidMinutes);
            void Tick() => left.Text = $"还有 {(end - DateTime.UtcNow is { Ticks: > 0 } r ? r : TimeSpan.Zero):m\\:ss}";
            Tick();
            var clock = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(500) };
            clock.Tick += (_, _) => Tick();
            clock.Start();
            JoinSession? s;
            try { s = await host.WaitAsync(TimeSpan.FromMinutes(JoinTicket.ValidMinutes), ct); }
            finally { clock.Stop(); }
            if (s == null)
            {
                Page("这个码已经作废", "为了安全，二维码只在 5 分钟里有效。");
                Buttons(("关闭", false, Close), ("换一个码", true, () => ShowPage(gives)));
                return;
            }
            _session = s;
            Activate();
            await (gives ? GivePeerAsync(s, ct) : JoinPeerAsync(s, ct));
        });
    }

    // ---------------------------------------------------------------- 给配对信息

    private async Task GivePeerAsync(JoinSession s, CancellationToken ct)
    {
        var answer = new TaskCompletionSource<bool>();
        Page($"让「{s.PeerName}」加入？", "允许以后，它能看到你同步的剪贴板、词库和文件。");
        Card($"核对数字  {s.Code}", "那台设备上显示的数字应该一样。不一样，或者不是你自己的设备，就不要允许。");
        Buttons(("不允许", false, () => answer.TrySetResult(false)), ("允许", true, () => answer.TrySetResult(true)));
        bool ok;
        try { ok = await answer.Task.WaitAsync(JoinFlow.Decide, ct); }
        catch (TimeoutException) { ok = false; }
        var code = ClipboardSyncService.CurrentPairingCode();
        if (!ok || code == null)
        {
            await JoinFlow.DenyAsync(s);
            Close();
            return;
        }
        Page("正在加入…", "");
        var settings = AppSettingsService.Load();
        var method = SyncPolicy.ResolvePrimaryMethod(settings);
        var relay = SyncPolicy.IsRelay(method) && ClipboardSyncService.NormalizeRelayUrl(SyncPolicy.RelayAddress(settings)) is { } u ? "http" + u[2..] : null;
        bool joined;
        try
        {
            joined = await JoinFlow.AllowAsync(s, new JoinFlow.Invite(code, relay, method), ct);
        }
        catch (IOException)
        {
            s.Close();
            // 配对信息可能已经送到，只是回话没收到
            Page("连接断开了", $"「{s.PeerName}」可能已经加入，看那台设备上的提示。没有加入的话，再来一次。");
            Buttons(("关闭", true, Close));
            return;
        }
        if (!joined)
        {
            s.Close();
            Failed($"「{s.PeerName}」没有加入成功，原因看那台设备上的提示。");
            return;
        }
        Page($"「{s.PeerName}」已经加入", "它会问要不要把这台的设置搬过去。选好之前，先别关掉这个窗口。");
        var st = Note("");
        var moved = await JoinFlow.ServeAsync(s,
            (kind, _) => MoveSettings.PackAsync(kind == JoinFlow.Full, ct),
            p => st.Text = p == 0 ? "正在整理设置和词库…" : $"正在搬过去 {p}%", ct);
        ct.ThrowIfCancellationRequested();
        Page("好了", moved ? $"设置已经搬到「{s.PeerName}」。" : $"「{s.PeerName}」已经加入同步。");
        Buttons(("完成", true, Close));
    }

    // ---------------------------------------------------------------- 加入

    private async Task JoinPeerAsync(JoinSession s, CancellationToken ct)
    {
        Page($"等「{s.PeerName}」点「允许」", "请看那台设备的屏幕。");
        Card($"核对数字  {s.Code}", "两边显示的数字应该一样。");
        if (await JoinFlow.WaitInviteAsync(s, ct) is not { } invite)
        {
            s.Close();
            Failed("那台设备没有允许加入。");
            return;
        }
        Page("正在加入…", "");
        string? login;
        try
        {
            login = await AcceptAsync(invite, ct);
        }
        catch (InvalidOperationException e)
        {
            await JoinFlow.JoinedAsync(s, false, ct);
            s.Close();
            Failed(e.Message);
            return;
        }
        _changed = true;
        try
        {
            await JoinFlow.JoinedAsync(s, true, ct);
        }
        catch (IOException)
        {
            s.Close();
            Done(login, $"这台电脑已经加入同步，但和「{s.PeerName}」的连接断开了，设置没有搬过来。", "想搬设置的话，可以在那台设备上备份，再到这台恢复。");
            return;
        }
        await AskMoveAsync(s, login, ct);
    }

    /// <summary>换上配对信息。返回还要在这台上登录的同步方式</summary>
    private async Task<string?> AcceptAsync(JoinFlow.Invite i, CancellationToken ct)
    {
        var method = i.Method is SyncPolicy.MethodCloudflare or SyncPolicy.MethodSelfHosted or SyncPolicy.MethodWebDav or SyncPolicy.MethodOneDrive ? i.Method : SyncPolicy.MethodLan;
        if (SyncPolicy.IsRelay(method))
        {
            if (i.Relay == null) throw new InvalidOperationException("那台设备没有给中转地址，什么都没有改。");
            if (!await RelayDeployer.CheckAddressAsync(i.Relay, ct)) throw new InvalidOperationException("这台电脑连不上中转地址，什么都没有改。检查网络后再试一次。");
        }
        if (ClipboardSyncService.CurrentPairingCode() != i.Code) ClipboardSyncService.SetPairing(i.Code);
        var s = AppSettingsService.Load();
        string? login = null;
        if (SyncPolicy.IsRelay(method))
        {
            if (method == SyncPolicy.MethodSelfHosted) s.SelfHostedRelayUrl = i.Relay;
            else s.RelayUrl = i.Relay;
        }
        else if (method != SyncPolicy.MethodLan && !SyncPolicy.IsMethodConfigured(method, s, WebDavService.LoadConfig(), true, OneDriveService.Current != null))
        {
            login = method;
            method = SyncPolicy.MethodLan;
        }
        s.SyncMethod = method;
        if (s.SyncBackup == method) s.SyncBackup = SyncPolicy.BackupNone;
        s.SyncFeatureEnabled = true;
        s.ClipboardSyncEnabled = true;
        s.SyncWizardPrompted = true;
        AppSettingsService.Save(s);
        ClipboardSyncService.Stop();
        if (Features.ConnectionNeeded(s)) await ClipboardSyncService.StartAsync(Dispatcher);
        return login;
    }

    private async Task AskMoveAsync(JoinSession s, string? login, CancellationToken ct)
    {
        var full = s.PeerPlat == "windows";
        var answer = new TaskCompletionSource<bool>();
        Page("已经加入", $"要把「{s.PeerName}」上的设置也搬过来吗？只搬这一次，以后各用各的。");
        Card("会搬过来", full
            ? "输入方案、模糊音、皮肤、主色、短语、自己导入的词库和学过的词。会换掉这台现在的设置，换之前自动存一份，不满意可以换回来。"
            : "模糊音、全拼还是双拼、主色、自动同步的时间，还有学过的词、短语和个人补全词条。词是加进来的，这台原来的词还在。搬之前自动存一份，不满意可以换回来。");
        var row = Buttons(("不用", false, () => answer.TrySetResult(false)), ("搬过来", true, () => answer.TrySetResult(true)));
        if (!await answer.Task.WaitAsync(ct))
        {
            await JoinFlow.ByeAsync(s);
            Done(login, "这台电脑已经加入同步。");
            return;
        }
        _panel.Children.Remove(row);
        var st = Note("那台设备正在整理设置和词库，可能要一会儿…");
        try
        {
            var data = await JoinFlow.FetchAsync(s, full ? JoinFlow.Full : JoinFlow.Shared, p => st.Text = $"正在搬过来 {p}%", ct);
            await JoinFlow.ByeAsync(s);
            st.Text = "正在换上，请不要关掉窗口…";
            _locked = true;
            var left = await MoveSettings.ApplyAsync(full, data, CancellationToken.None);
            WarmPaperPalette.ApplyToResources(System.Windows.Application.Current.Resources, AppSettingsService.Load());
            _locked = false;
            Done(login, left.Count == 0 ? "设置已经搬过来了。" : $"设置已经搬过来，除了：{string.Join("、", left)}。",
                "不满意的话，在「备份与恢复」里点「换回去」。");
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            _locked = false;
            s.Close();
            if (e is MoveSettings.HalfwayException)
                Done(login, $"这台电脑已经加入同步，但设置只搬了一部分：{e.Message}", "想回到搬之前的样子，在「备份与恢复」里点「换回去」。");
            else
                Done(login, $"这台电脑已经加入同步，但设置没有搬过来：{e.Message}", "可以在那台设备上备份，再到这台恢复。");
        }
        finally
        {
            _locked = false;
        }
    }

    private void Done(string? login, string text, string more = "")
    {
        Page("好了", more.Length == 0 ? text : text + "\n" + more);
        if (login == null)
        {
            Buttons(("完成", true, Close));
            return;
        }
        var name = SyncPolicy.MethodDisplayName(login);
        Note($"那台设备用的是 {name}。在这台上也登录同一个账号，不在同一个 Wi-Fi 时才能同步。");
        Buttons(("以后再说", false, Close), ($"登录 {name}", true, () =>
        {
            _login = login;
            Close();
        }));
    }

    // ---------------------------------------------------------------- 二维码

    /// <summary>白底黑码，深色模式也一样，不然有的相机认不出</summary>
    internal static FrameworkElement QrBox(string text)
    {
        List<BitArray> m;
        using (var gen = new QRCodeGenerator())
        using (var data = gen.CreateQrCode(text, QRCodeGenerator.ECCLevel.M)) m = data.ModuleMatrix;
        // 四周已经带 4 格白边；每行连着的黑格画成一条，不留接缝
        var g = new StreamGeometry();
        using (var c = g.Open())
            for (var y = 0; y < m.Count; y++)
                for (var x = 0; x < m[y].Length; x++)
                {
                    if (!m[y][x]) continue;
                    var from = x;
                    while (x + 1 < m[y].Length && m[y][x + 1]) x++;
                    c.BeginFigure(new Point(from, y), true, true);
                    c.PolyLineTo([new(x + 1, y), new(x + 1, y + 1), new(from, y + 1)], false, false);
                }
        g.Freeze();
        var cell = Math.Max(4, 280 / m.Count);
        var path = new System.Windows.Shapes.Path
        {
            Data = Scaled(g, cell), Fill = Brushes.Black, Width = m.Count * cell, Height = m.Count * cell, SnapsToDevicePixels = true
        };
        RenderOptions.SetEdgeMode(path, EdgeMode.Aliased);
        var box = new Border
        {
            Child = path, Background = Brushes.White, CornerRadius = new CornerRadius(24),
            HorizontalAlignment = HorizontalAlignment.Center, Margin = new Thickness(0, 4, 0, 12)
        };
        AutomationProperties.SetName(box, "配对二维码");
        return box;
    }

    private static Geometry Scaled(Geometry g, double cell)
    {
        var c = g.Clone();
        c.Transform = new ScaleTransform(cell, cell);
        c.Freeze();
        return c;
    }
}
