using System.Diagnostics;
using System.Net.Http;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using IfboardWin.Models;
using IfboardWin.Services;

namespace IfboardWin;

/// <summary>
/// 同步设置向导（规格 A）：
/// · 支持 Cloudflare 云中转、自建中继服务器和仅局域网。
/// · 换方式绝不删除其他方式已经填好的配置；点进去看一眼直接关闭什么都不变；
/// · 只有「测试并保存成功 / 部署成功 / 确认保存」时才写入 ifb_sync_method；
/// · Cloudflare 令牌仅留存内存，部署结束或关窗立即清空。
/// </summary>
public sealed class SyncWizardWindow : Window
{
    private enum Step { Role, JoinInvite, ChooseMethod, ConfigCloudflare, ConfigSelfHosted, SelfHostedKey, Done }

    /// <summary>打开同步设置向导；如果用户实际保存了改动返回 true</summary>
    public static bool Run(Window? owner, bool startAtMethodSelect = false, string? directMethod = null)
    {
        var w = new SyncWizardWindow(owner, startAtMethodSelect, directMethod);
        w.ShowDialog();
        return w._changed;
    }

    private readonly StackPanel _body = new();
    private readonly TextBlock _stepBadge = new();
    private readonly TextBlock _titleText = new();
    private readonly TextBlock _subtitleText = new();
    private readonly StackPanel _footer = new() { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right };

    private CancellationTokenSource? _opCts;
    private PasswordBox? _activeTokenBox;
    private string? _verifiedServer;
    private bool _changed;
    private IReadOnlyList<RelayDeployer.Account>? _pendingAccounts;
    private ComboBox? _accountCombo;

    private SyncWizardWindow(Window? owner, bool startAtMethodSelect, string? directMethod)
    {
        Title = "同步设置向导";
        Owner = owner;
        Width = 600;
        SizeToContent = SizeToContent.Height;
        MaxHeight = 780;
        ResizeMode = ResizeMode.NoResize;
        Theme.WindowReveal.Attach(this);
        WindowStartupLocation = owner != null ? WindowStartupLocation.CenterOwner : WindowStartupLocation.CenterScreen;
        Background = (Brush)FindResource("WpCanvasBrush");
        Foreground = (Brush)FindResource("WpTextBrush");
        FontFamily = (FontFamily)FindResource("WpUiFont");

        _stepBadge.FontSize = 12;
        _stepBadge.Foreground = (Brush)FindResource("WpBrandInkBrush");
        _stepBadge.Margin = new Thickness(0, 0, 0, 4);

        _titleText.FontFamily = (FontFamily)FindResource("WpSerifFont");
        _titleText.FontSize = 22;
        _titleText.FontWeight = FontWeights.Medium;
        _titleText.Margin = new Thickness(0, 0, 0, 4);

        _subtitleText.FontSize = 13;
        _subtitleText.Foreground = (Brush)FindResource("WpMutedBrush");
        _subtitleText.TextWrapping = TextWrapping.Wrap;
        _subtitleText.Margin = new Thickness(0, 0, 0, 16);

        var scroll = new ScrollViewer
        {
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
            MaxHeight = 540,
            Content = _body
        };

        var root = new DockPanel { Margin = new Thickness(26, 22, 26, 22) };
        var header = new StackPanel();
        header.Children.Add(_stepBadge);
        header.Children.Add(_titleText);
        header.Children.Add(_subtitleText);
        DockPanel.SetDock(header, Dock.Top);
        DockPanel.SetDock(_footer, Dock.Bottom);
        _footer.Margin = new Thickness(0, 18, 0, 0);

        root.Children.Add(header);
        root.Children.Add(_footer);
        root.Children.Add(scroll);
        Content = root;

        Closed += (_, _) =>
        {
            _opCts?.Cancel();
            ClearTokenBox();
        };

        if (directMethod == SyncPolicy.MethodCloudflare)
            ShowStep(Step.ConfigCloudflare);
        else if (directMethod == SyncPolicy.MethodSelfHosted)
            ShowStep(Step.ConfigSelfHosted);
        else if (startAtMethodSelect)
            ShowStep(Step.ChooseMethod);
        else
            ShowStep(Step.Role);
    }

    private void ClearTokenBox()
    {
        if (_activeTokenBox != null)
        {
            _activeTokenBox.Clear();
            _activeTokenBox = null;
        }
        _pendingAccounts = null;
        _accountCombo = null;
    }

    private void EnsurePairedOnCommit()
    {
        if (!ClipboardSyncService.IsPaired)
            ClipboardSyncService.GeneratePairing();
    }

    private void CommitPrimaryMethod(string method, Action<AppSettings>? extraMutate = null)
    {
        var s = AppSettingsService.Load();
        s.SyncMethod = method;
        extraMutate?.Invoke(s);
        AppSettingsService.Save(s);

        // 保存后立即断开旧连接，主窗口会按新配置启动同步。
        ClipboardSyncService.Stop();
        _changed = true;
    }

    private void ShowStep(Step step)
    {
        _opCts?.Cancel();
        ClearTokenBox();
        _body.Children.Clear();
        _footer.Children.Clear();

        switch (step)
        {
            case Step.Role: BuildRoleStep(); break;
            case Step.JoinInvite: BuildJoinInviteStep(); break;
            case Step.ChooseMethod: BuildChooseMethodStep(); break;
            case Step.ConfigCloudflare: BuildCloudflareStep(); break;
            case Step.ConfigSelfHosted:
                _stepBadge.Text = "同步方式 · 自建中继服务器";
                _titleText.Text = "连接自建中继服务器";
                _subtitleText.Text = "只填服务器域名，例如 relay.example.com。默认使用 HTTPS，验证通过后再填写访问密钥。";
                AddRelayAddress(selfHosted: true);
                AddFooterButton("上一步", primary: false, isCancel: false, onClick: () => ShowStep(Step.ChooseMethod));
                AddFooterButton("取消", primary: false, isCancel: true, onClick: Close);
                break;
            case Step.SelfHostedKey: BuildSelfHostedKeyStep(_verifiedServer!); break;
            case Step.Done: BuildDoneStep(); break;
        }
    }

    // ---------------------------------------------------------------- 第 1 步：开始

    private void BuildRoleStep()
    {
        _stepBadge.Text = "第 1 步 · 开始";
        _titleText.Text = "配置多设备同步";
        _subtitleText.Text = "词库、个人设置、剪贴板和文件都会先在本机加密，再在你的电脑和手机之间同步。点进去看看再退出不会改掉任何已有设置。";

        _body.Children.Add(MakeChoiceCard(
            "选择或更换同步方式",
            "在 Cloudflare 云中转、自建中继服务器 或仅局域网之间选择。换方式不会删除其他方式已经填好的地址。",
            "选择方式",
            primary: true,
            onClick: () => ShowStep(Step.ChooseMethod)));

        _body.Children.Add(MakeChoiceCard(
            "加入已有设备",
            "手机或其他电脑已经配好同步了，用手机扫一下二维码，或者粘贴配对信息就能连上。",
            "加入",
            primary: false,
            onClick: () => ShowStep(Step.JoinInvite)));

        AddFooterButton("关闭", primary: false, isCancel: true, onClick: Close);
    }

    private void BuildJoinInviteStep()
    {
        _stepBadge.Text = "第 1 步 · 加入已有设备";
        _titleText.Text = "加入已有的设备";
        _subtitleText.Text = "在手机或另一台电脑的「Ifboard → 同步 → 查看配对信息」里复制内容粘贴进来。带地址时会自动选择对应的中继。只有配对码也认。";

        _body.Children.Add(MakeChoiceCard(
            "让手机来扫",
            "在这里显示二维码，用已经设置好的手机扫一下，再在手机上点「允许」。",
            "显示二维码",
            primary: true,
            onClick: () => { if (JoinWindow.ShowCode(this, gives: false)) FinishJoined(); }));

        var box = MakeTextBox("", mono: true);
        InputMethod.SetIsInputMethodEnabled(box, false);
        var err = MakeHint("", isError: true);
        err.Visibility = Visibility.Collapsed;

        var card = MakeCard();
        var col = new StackPanel();
        col.Children.Add(MakeFieldLabel("配对信息（配对码@中转地址 或 24 位配对码）"));
        col.Children.Add(box);
        col.Children.Add(err);
        card.Child = col;
        _body.Children.Add(card);

        AddFooterButton("上一步", primary: false, isCancel: false, onClick: () => ShowStep(Step.Role));
        AddFooterButton("保存并继续", primary: true, isCancel: false, onClick: async () =>
        {
            if (JoinTicket.LooksLike(box.Text))
            {
                if (JoinWindow.UseTicket(this, box.Text)) FinishJoined();
                return;
            }
            var parsed = SyncInvite.Parse(box.Text);
            if (parsed == null)
            {
                err.Text = "格式不对：应为 24 位配对码，或「配对码@中转地址」。";
                err.Visibility = Visibility.Visible;
                return;
            }
            if (parsed.Relay != null && SyncInvite.IsSelfHosted(parsed.Relay))
            {
                _opCts?.Cancel();
                _opCts = new CancellationTokenSource();
                try
                {
                    if (!await RelayDeployer.CheckAddressAsync(parsed.Relay, _opCts.Token))
                    {
                        err.Text = "无法连接自建中继，请检查地址和访问密钥。原配置未更改。";
                        err.Visibility = Visibility.Visible;
                        return;
                    }
                }
                catch (OperationCanceledException) { return; }
            }

            ClipboardSyncService.SetPairing(parsed.Code);
            if (!string.IsNullOrWhiteSpace(parsed.Relay))
            {
                var method = SyncInvite.IsSelfHosted(parsed.Relay) ? SyncPolicy.MethodSelfHosted : SyncPolicy.MethodCloudflare;
                CommitPrimaryMethod(method, s => SyncPolicy.SelectRelay(s, parsed.Relay));
                ShowStep(Step.Done);
            }
            else
            {
                _changed = true;
                ShowStep(Step.ChooseMethod);
            }
        });

        Dispatcher.BeginInvoke(() => box.Focus());
    }

    /// <summary>扫码加入时已经全部设好，向导不用再往下走</summary>
    private void FinishJoined()
    {
        _changed = true;
        Close();
    }

    // ---------------------------------------------------------------- 第 2 步：同步方式

    private void BuildChooseMethodStep()
    {
        var current = SyncPolicy.ResolvePrimaryMethod();
        var s = AppSettingsService.Load();
        var isPaired = ClipboardSyncService.IsPaired;

        _stepBadge.Text = "第 2 步 · 选择同步方式";
        _titleText.Text = "选择一种同步方式";
        _subtitleText.Text = $"当前使用：{SyncPolicy.MethodDisplayName(current)}。更换方式会保留其他方式已经填好的地址，随时可以切回。";

        string StatusTag(string method)
        {
            var isCur = method == current;
            var configured = isPaired && (method == SyncPolicy.MethodLan ||
                ClipboardSyncService.NormalizeRelayUrl(method == SyncPolicy.MethodSelfHosted ? s.SelfHostedRelayUrl : s.RelayUrl) != null);
            if (isCur && configured) return "（当前使用 · 已配好）";
            if (isCur) return "（当前使用）";
            if (configured) return "（已有配置，可直接切换）";
            return "";
        }

        _body.Children.Add(MakeChoiceCard(
            "Cloudflare 云中转" + StatusTag(SyncPolicy.MethodCloudflare),
            "免费部署到自己的 Cloudflare 账号，支持实时同步剪贴板、词库、设置与文件，跨网络最省心。",
            "配置 Cloudflare",
            primary: current == SyncPolicy.MethodCloudflare,
            onClick: () => ShowStep(Step.ConfigCloudflare)));

        _body.Children.Add(MakeChoiceCard(
            "自建中继服务器" + StatusTag(SyncPolicy.MethodSelfHosted),
            "使用自己部署的 Ifboard 中继，跨网络同步剪贴板、词库、设置和文件。",
            "填写中继地址",
            primary: current == SyncPolicy.MethodSelfHosted,
            onClick: () => ShowStep(Step.ConfigSelfHosted)));

        _body.Children.Add(MakeChoiceCard(
            "仅局域网" + StatusTag(SyncPolicy.MethodLan),
            "不上传任何数据到云端，只在同一个 Wi-Fi / 局域网内加密互通剪贴板与文件。",
            "使用仅局域网",
            primary: current == SyncPolicy.MethodLan,
            onClick: () =>
            {
                EnsurePairedOnCommit();
                CommitPrimaryMethod(SyncPolicy.MethodLan);
                ShowStep(Step.Done);
            }));

        AddFooterButton("上一步", primary: false, isCancel: false, onClick: () => ShowStep(Step.Role));
        AddFooterButton("取消", primary: false, isCancel: true, onClick: Close);
    }

    // ---------------------------------------------------------------- 配置：Cloudflare

    private void BuildCloudflareStep()
    {
        _stepBadge.Text = "同步方式 · Cloudflare 云中转";
        _titleText.Text = "配置 Cloudflare 云中转";
        _subtitleText.Text = "部署成功或确认使用已有地址后才会切换到 Cloudflare。现在取消不会改变任何设置。";

        var deployCard = MakeCard();
        var dCol = new StackPanel();
        dCol.Children.Add(MakeSectionHeading("方式一：一键自动部署"));
        dCol.Children.Add(MakeHint("1. 没有 Cloudflare 账号可先免费注册。\n2. 点「打开令牌页面」，权限已帮你勾好，直接拉到底部创建并复制令牌。\n3. 把令牌粘贴到下面，点「开始部署」。令牌只在这一次部署里用，用完立刻清空。"));

        var linkRow = new WrapPanel { Margin = new Thickness(0, 8, 0, 10) };
        var signUpBtn = MakeButton("注册 Cloudflare", primary: false);
        signUpBtn.Margin = new Thickness(0, 0, 8, 0);
        signUpBtn.Click += (_, _) => OpenUrl(RelayDeployer.SignUpUrl);
        var tokenPageBtn = MakeButton("打开令牌页面", primary: false);
        tokenPageBtn.Click += (_, _) => OpenUrl(RelayDeployer.TokenUrl);
        linkRow.Children.Add(signUpBtn);
        linkRow.Children.Add(tokenPageBtn);
        dCol.Children.Add(linkRow);

        dCol.Children.Add(MakeFieldLabel("Cloudflare 令牌（仅本次部署使用，用完立即清空）"));
        var tokenBox = new PasswordBox { Margin = new Thickness(0, 0, 0, 8) };
        if (TryFindResource("WarmPasswordBoxStyle") is Style pbs) tokenBox.Style = pbs;
        InputMethod.SetIsInputMethodEnabled(tokenBox, false);
        _activeTokenBox = tokenBox;
        dCol.Children.Add(tokenBox);

        var accountPanel = new StackPanel { Visibility = Visibility.Collapsed, Margin = new Thickness(0, 2, 0, 8) };
        accountPanel.Children.Add(MakeFieldLabel("检测到多个账号，请选择要部署到哪一个"));
        var accountCombo = new ComboBox { DisplayMemberPath = "Name", Padding = new Thickness(8, 6, 8, 6) };
        _accountCombo = accountCombo;
        accountPanel.Children.Add(accountCombo);
        dCol.Children.Add(accountPanel);

        var statusText = MakeHint("");
        statusText.Visibility = Visibility.Collapsed;
        var deployBtnRow = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 4, 0, 4) };
        var deployBtn = MakeButton("开始部署", primary: true);
        var skipWaitBtn = MakeButton("先继续，稍后会自动连上", primary: false);
        skipWaitBtn.Margin = new Thickness(8, 0, 0, 0);
        skipWaitBtn.Visibility = Visibility.Collapsed;
        deployBtnRow.Children.Add(deployBtn);
        deployBtnRow.Children.Add(skipWaitBtn);
        dCol.Children.Add(deployBtnRow);
        dCol.Children.Add(statusText);
        deployCard.Child = dCol;
        _body.Children.Add(deployCard);

        var useUrlBtn = AddRelayAddress(selfHosted: false, deployBtn);

        deployBtn.Click += async (_, _) =>
        {
            var token = tokenBox.Password.Trim();
            if (token.Length == 0)
            {
                statusText.Text = "请先粘贴 Cloudflare 令牌。";
                statusText.Foreground = (Brush)FindResource("WpErrorBrush");
                statusText.Visibility = Visibility.Visible;
                return;
            }

            deployBtn.IsEnabled = false;
            useUrlBtn.IsEnabled = false;
            statusText.Foreground = (Brush)FindResource("WpTextSecondaryBrush");
            statusText.Visibility = Visibility.Visible;

            _opCts?.Cancel();
            _opCts = new CancellationTokenSource();
            var ct = _opCts.Token;

            using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(30) };
            var script = RelayDeployer.LoadEmbeddedScript();
            var deployer = new RelayDeployer(token, script, http);
            token = "";
            var keepTokenForAccountPick = false;

            try
            {
                RelayDeployer.Account chosen;
                if (_pendingAccounts != null && accountCombo.SelectedItem is RelayDeployer.Account picked)
                {
                    chosen = picked;
                }
                else
                {
                    statusText.Text = "正在验证令牌…";
                    var accounts = await deployer.GetAccountsAsync(ct);
                    if (accounts.Count > 1)
                    {
                        _pendingAccounts = accounts;
                        accountCombo.ItemsSource = accounts;
                        accountCombo.SelectedIndex = 0;
                        accountPanel.Visibility = Visibility.Visible;
                        statusText.Text = "选好账号后，再点一次「开始部署」。";
                        keepTokenForAccountPick = true;
                        return;
                    }
                    chosen = accounts[0];
                }

                var deployedUrl = await deployer.DeployAsync(
                    chosen,
                    msg => Dispatcher.BeginInvoke(() => statusText.Text = msg),
                    ct);

                deployer.ClearToken();
                tokenBox.Clear();
                _pendingAccounts = null;

                EnsurePairedOnCommit();
                CommitPrimaryMethod(SyncPolicy.MethodCloudflare, s => s.RelayUrl = deployedUrl);

                statusText.Text = "部署成功！正在等待新地址生效（通常几秒到半分钟）…";
                skipWaitBtn.Visibility = Visibility.Visible;
                var skipWait = false;
                RoutedEventHandler onSkip = (_, _) =>
                {
                    skipWait = true;
                    _opCts?.Cancel();
                };
                skipWaitBtn.Click += onSkip;
                try
                {
                    var up = false;
                    for (var i = 0; i < 30 && !ct.IsCancellationRequested; i++)
                    {
                        if (await deployer.IsUpAsync(deployedUrl, ct))
                        {
                            up = true;
                            break;
                        }
                        await Task.Delay(1000, ct);
                    }
                    if (up)
                    {
                        statusText.Text = "云中转已生效！";
                        statusText.Foreground = (Brush)FindResource("WpSageBrush");
                        await Task.Delay(400, CancellationToken.None);
                    }
                }
                catch (OperationCanceledException) when (skipWait)
                {
                }
                finally
                {
                    skipWaitBtn.Click -= onSkip;
                }

                ShowStep(Step.Done);
            }
            catch (OperationCanceledException)
            {
                statusText.Text = "已取消部署。";
            }
            catch (Exception ex)
            {
                statusText.Text = ex.Message;
                statusText.Foreground = (Brush)FindResource("WpErrorBrush");
            }
            finally
            {
                deployer.ClearToken();
                if (!keepTokenForAccountPick)
                    tokenBox.Clear();
                deployBtn.IsEnabled = true;
                useUrlBtn.IsEnabled = true;
                skipWaitBtn.Visibility = Visibility.Collapsed;
            }
        };

        AddFooterButton("上一步", primary: false, isCancel: false, onClick: () => ShowStep(Step.ChooseMethod));
        AddFooterButton("取消", primary: false, isCancel: true, onClick: Close);
    }

    private Button AddRelayAddress(bool selfHosted, Button? deployBtn = null)
    {
        var manualCard = MakeCard();
        var mCol = new StackPanel();
        mCol.Children.Add(MakeSectionHeading(selfHosted ? "服务器域名" : "方式二：使用已有的中转地址"));
        if (!selfHosted) mCol.Children.Add(MakeHint("如果你之前已经部署过中转，直接填网址并测试保存（例如 https://ifboard-relay.xxx.workers.dev）。"));
        var settings = AppSettingsService.Load();
        var existingUrl = selfHosted
            ? _verifiedServer ?? (settings.SelfHostedRelayUrl ?? "").Split("/ifboard/")[0]
            : settings.RelayUrl ?? "";
        var urlRow = new Grid { Margin = new Thickness(0, 8, 0, 0) };
        urlRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        urlRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var urlBox = MakeTextBox(existingUrl, mono: true);
        InputMethod.SetIsInputMethodEnabled(urlBox, false);
        var useUrlBtn = MakeButton(selfHosted ? "验证服务器" : "测试并保存", primary: selfHosted);
        useUrlBtn.IsDefault = selfHosted;
        useUrlBtn.Margin = new Thickness(8, 0, 0, 0);
        Grid.SetColumn(urlBox, 0);
        Grid.SetColumn(useUrlBtn, 1);
        urlRow.Children.Add(urlBox);
        urlRow.Children.Add(useUrlBtn);
        var urlStatus = MakeHint("");
        urlStatus.Visibility = Visibility.Collapsed;
        urlStatus.Margin = new Thickness(0, 8, 0, 0);
        mCol.Children.Add(urlRow);
        mCol.Children.Add(urlStatus);
        manualCard.Child = mCol;
        _body.Children.Add(manualCard);

        useUrlBtn.Click += async (_, _) =>
        {
            var raw = urlBox.Text.Trim().TrimEnd('/');
            var url = selfHosted ? SyncInvite.ServerOrigin(raw) : ClipboardSyncService.NormalizeRelayUrl(raw);
            if (url == null || SyncInvite.IsSelfHosted(url))
            {
                urlStatus.Text = selfHosted ? "请只填写服务器域名，可带端口，不要附加路径或密钥。公网服务器必须用 HTTPS。" : "请检查中继地址和所选同步方式。";
                urlStatus.Foreground = (Brush)FindResource("WpErrorBrush");
                urlStatus.Visibility = Visibility.Visible;
                return;
            }
            var normalizedHttps = selfHosted ? url : "http" + url[2..];
            useUrlBtn.IsEnabled = false;
            urlBox.IsReadOnly = true;
            if (deployBtn != null) deployBtn.IsEnabled = false;
            urlStatus.Text = selfHosted ? "正在验证服务器…" : "正在测试云中转连接…";
            urlStatus.Foreground = (Brush)FindResource("WpTextSecondaryBrush");
            urlStatus.Visibility = Visibility.Visible;
            _opCts?.Cancel();
            _opCts = new CancellationTokenSource();
            try
            {
                var ct = _opCts.Token;
                var ok = await RelayDeployer.CheckAddressAsync(normalizedHttps, ct, serverOnly: selfHosted);
                ct.ThrowIfCancellationRequested();
                if (!ok)
                {
                    urlStatus.Text = selfHosted ? "未能验证 Ifboard 中继，请检查域名、网络和服务器版本。" : "连不上这个地址。请检查网址有没有写错，或者等部署完成再试。";
                    urlStatus.Foreground = (Brush)FindResource("WpErrorBrush");
                    return;
                }
                if (selfHosted)
                {
                    _verifiedServer = normalizedHttps;
                    ShowStep(Step.SelfHostedKey);
                    return;
                }

                EnsurePairedOnCommit();
                CommitPrimaryMethod(SyncPolicy.MethodCloudflare, s => SyncPolicy.SelectRelay(s, normalizedHttps));
                ShowStep(Step.Done);
            }
            catch (OperationCanceledException)
            {
                urlStatus.Text = "已取消测试。";
            }
            catch (Exception ex)
            {
                urlStatus.Text = "连接失败：" + ex.Message;
                urlStatus.Foreground = (Brush)FindResource("WpErrorBrush");
            }
            finally
            {
                useUrlBtn.IsEnabled = true;
                urlBox.IsReadOnly = false;
                if (deployBtn != null) deployBtn.IsEnabled = true;
            }
        };

        return useUrlBtn;
    }

    private void BuildSelfHostedKeyStep(string server)
    {
        _stepBadge.Text = "同步方式 · 自建中继服务器";
        _titleText.Text = "填写访问密钥";
        _subtitleText.Text = $"已验证 {server}。请输入服务器上的 IFBOARD_KEY 值，密钥验证通过后才会保存。";

        var saved = (AppSettingsService.Load().SelfHostedRelayUrl ?? "").TrimEnd('/');
        var prefix = server + "/ifboard/";
        var savedKey = saved.StartsWith(prefix, StringComparison.Ordinal) ? saved[prefix.Length..] : "";
        var box = new PasswordBox { Margin = new Thickness(0, 0, 0, 8) };
        if (TryFindResource("WarmPasswordBoxStyle") is Style style) box.Style = style;
        InputMethod.SetIsInputMethodEnabled(box, false);
        _activeTokenBox = box;
        _body.Children.Add(MakeFieldLabel(savedKey.Length == 0 ? "访问密钥" : "访问密钥（留空使用此服务器已保存的密钥）"));
        _body.Children.Add(box);
        var status = MakeHint("", isError: true);
        _body.Children.Add(status);

        AddFooterButton("上一步", primary: false, isCancel: false, onClick: () => ShowStep(Step.ConfigSelfHosted));
        AddFooterButton("取消", primary: false, isCancel: true, onClick: Close);
        var save = AddFooterButton("验证密钥并保存", primary: true, isCancel: false, onClick: () => { });
        save.Click += async (_, _) =>
        {
            var key = box.Password.Trim();
            var url = SyncInvite.SelfHostedUrl(server, key.Length == 0 ? savedKey : key);
            if (url == null)
            {
                status.Text = "请输入 64 位访问密钥，只包含数字和小写字母 a 到 f。";
                return;
            }

            save.IsEnabled = box.IsEnabled = false;
            status.Text = "正在验证密钥…";
            status.Foreground = (Brush)FindResource("WpTextSecondaryBrush");
            _opCts = new CancellationTokenSource();
            var ct = _opCts.Token;
            try
            {
                var ok = await RelayDeployer.CheckAddressAsync(url, ct);
                ct.ThrowIfCancellationRequested();
                if (!ok)
                {
                    status.Text = "密钥验证失败，请检查密钥和网络。原配置未更改。";
                    status.Foreground = (Brush)FindResource("WpErrorBrush");
                    return;
                }

                EnsurePairedOnCommit();
                CommitPrimaryMethod(SyncPolicy.MethodSelfHosted, s => SyncPolicy.SelectRelay(s, url));
                ShowStep(Step.Done);
            }
            catch (OperationCanceledException) { }
            finally
            {
                save.IsEnabled = box.IsEnabled = true;
            }
        };
        Dispatcher.BeginInvoke(() => box.Focus());
    }

    private void BuildDoneStep()
    {
        _stepBadge.Text = "第 3 步 · 完成";
        _titleText.Text = "同步已准备就绪";

        var settings = AppSettingsService.Load();
        var primary = SyncPolicy.ResolvePrimaryMethod(settings);
        _subtitleText.Text = $"当前使用{SyncPolicy.MethodDisplayName(primary)}。";

        var code = ClipboardSyncService.CurrentPairingCode();
        var fp = ClipboardSyncService.PairingFingerprint();
        if (code != null)
        {
            var relayForInvite = SyncPolicy.IsRelay(primary) ? SyncPolicy.RelayAddress(settings) : null;
            var invite = SyncInvite.Format(code, relayForInvite);
            var hasRelay = invite.Contains('@');
            var card = MakeCard();
            var col = new StackPanel();
            col.Children.Add(MakeSectionHeading(hasRelay ? "给其他设备的配对信息" : "给其他设备的配对码"));
            col.Children.Add(MakeHint(hasRelay
                ? "在手机或其他电脑的同步向导里选「加入已有设备」，粘贴下面这串内容即可一次填好配对码和中转地址。"
                : "在手机或其他电脑里输入下面的配对码即可建立加密连接。"));

            var box = MakeTextBox(invite, mono: true);
            box.IsReadOnly = true;
            box.FontSize = hasRelay ? 14 : 19;
            box.HorizontalContentAlignment = HorizontalAlignment.Center;
            box.Margin = new Thickness(0, 8, 0, 8);
            InputMethod.SetIsInputMethodEnabled(box, false);

            var copyHint = MakeHint($"钥匙指纹：{fp}（切勿公开分享或截图给他人）");
            void DoCopy()
            {
                if (ClipboardSyncService.CopySensitiveText(invite))
                {
                    copyHint.Text = $"已复制（不会记入剪贴板历史，也不会同步） · 钥匙指纹：{fp}";
                    copyHint.Foreground = (Brush)FindResource("WpSageBrush");
                }
            }
            box.CommandBindings.Add(new CommandBinding(
                ApplicationCommands.Copy,
                (_, e) => { DoCopy(); e.Handled = true; },
                (_, e) => { e.CanExecute = true; e.Handled = true; }));

            var copyBtn = MakeButton(hasRelay ? "复制配对信息" : "复制配对码", primary: false);
            copyBtn.Margin = new Thickness(10, 0, 0, 0);
            var qrBtn = MakeButton("显示二维码", primary: false);
            qrBtn.Click += (_, _) => JoinWindow.ShowCode(this, gives: true);
            var btns = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 6, 0, 0) };
            btns.Children.Add(qrBtn);
            btns.Children.Add(copyBtn);
            copyBtn.Click += (_, _) => DoCopy();

            col.Children.Add(box);
            col.Children.Add(copyHint);
            col.Children.Add(btns);
            card.Child = col;
            _body.Children.Add(card);
        }

        CheckBox? enableClipCheck = null;
        if (ClipboardSyncService.IsPaired && settings.ClipboardFeatureEnabled)
        {
            var optCard = MakeCard();
            var row = new DockPanel();
            enableClipCheck = new CheckBox { IsChecked = true, VerticalAlignment = VerticalAlignment.Center };
            if (TryFindResource("PillSwitchStyle") is Style sw) enableClipCheck.Style = sw;
            DockPanel.SetDock(enableClipCheck, Dock.Right);
            var txt = new StackPanel { Margin = new Thickness(0, 0, 14, 0) };
            txt.Children.Add(new TextBlock { Text = "开启剪贴板同步（手机 ⇄ 电脑）", FontSize = 14 });
            txt.Children.Add(MakeHint("完成后立刻启动剪贴板和文件传输的加密连接。"));
            row.Children.Add(enableClipCheck);
            row.Children.Add(txt);
            optCard.Child = row;
            _body.Children.Add(optCard);
        }

        AddFooterButton("完成", primary: true, isCancel: false, onClick: async () =>
        {
            var s = AppSettingsService.Load();
            s.SyncWizardPrompted = true;
            if (enableClipCheck?.IsChecked == true && !s.ClipboardSyncEnabled)
            {
                s.ClipboardSyncEnabled = true;
                _changed = true;
            }
            AppSettingsService.Save(s);
            if (Features.ConnectionNeeded(s))
                await ClipboardSyncService.StartAsync(Dispatcher);
            DialogResult = true;
        });
    }

    // ---------------------------------------------------------------- UI 构造辅助

    private Border MakeCard() => new()
    {
        Background = (Brush)FindResource("WpCardBgBrush"),
        BorderBrush = (Brush)FindResource("WpGlassBorderBrush"),
        BorderThickness = new Thickness(1),
        CornerRadius = new CornerRadius(16),
        Padding = new Thickness(16, 14, 16, 14),
        Margin = new Thickness(0, 0, 0, 12)
    };

    private Border MakeChoiceCard(string title, string desc, string btnText, bool primary, Action onClick)
    {
        var card = MakeCard();
        var grid = new Grid();
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var left = new StackPanel { Margin = new Thickness(0, 0, 14, 0), VerticalAlignment = VerticalAlignment.Center };
        left.Children.Add(new TextBlock { Text = title, FontSize = 15, FontWeight = FontWeights.SemiBold, Margin = new Thickness(0, 0, 0, 4) });
        left.Children.Add(MakeHint(desc));

        var btn = MakeButton(btnText, primary);
        btn.VerticalAlignment = VerticalAlignment.Center;
        btn.Click += (_, _) => onClick();

        Grid.SetColumn(left, 0);
        Grid.SetColumn(btn, 1);
        grid.Children.Add(left);
        grid.Children.Add(btn);
        card.Child = grid;
        return card;
    }

    private TextBlock MakeSectionHeading(string text) => new()
    {
        Text = text,
        FontSize = 14.5,
        FontWeight = FontWeights.SemiBold,
        Margin = new Thickness(0, 0, 0, 6)
    };

    private TextBlock MakeFieldLabel(string text) => new()
    {
        Text = text,
        FontSize = 12.5,
        Foreground = (Brush)FindResource("WpTextSecondaryBrush"),
        Margin = new Thickness(2, 0, 0, 4)
    };

    private TextBlock MakeHint(string text, bool isError = false) => new()
    {
        Text = text,
        FontSize = 12.5,
        TextWrapping = TextWrapping.Wrap,
        LineHeight = 18,
        Foreground = (Brush)FindResource(isError ? "WpErrorBrush" : "WpMutedBrush")
    };

    private TextBox MakeTextBox(string text, bool mono)
    {
        var box = new TextBox { Text = text };
        if (TryFindResource("WarmTextBoxStyle") is Style s) box.Style = s;
        if (mono)
        {
            box.FontFamily = (FontFamily)FindResource("WpMonoFont");
            box.FontSize = 12.5;
        }
        return box;
    }

    private Button MakeButton(string text, bool primary)
    {
        var b = new Button { Content = text };
        if (TryFindResource(primary ? "BrandButtonStyle" : "GhostButtonStyle") is Style s) b.Style = s;
        return b;
    }

    private Button AddFooterButton(string text, bool primary, bool isCancel, Action onClick)
    {
        var b = MakeButton(text, primary);
        b.Margin = new Thickness(10, 0, 0, 0);
        b.IsDefault = primary;
        b.IsCancel = isCancel;
        b.Click += (_, _) => onClick();
        _footer.Children.Add(b);
        return b;
    }

    private static void OpenUrl(string url)
    {
        try { Process.Start(new ProcessStartInfo(url) { UseShellExecute = true }); }
        catch { }
    }
}
