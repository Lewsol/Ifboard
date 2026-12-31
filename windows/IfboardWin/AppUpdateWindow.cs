using System.ComponentModel;
using System.Diagnostics;
using System.Net.Http;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using IfboardWin.Services;

namespace IfboardWin;

internal sealed class AppUpdateWindow : Window
{
    private readonly WindowsRelease _release;
    private readonly Button _update = new() { Content = "立即更新" };
    private readonly Button _cancel = new() { Content = "稍后再说", IsCancel = true };
    private readonly TextBlock _status = new() { TextWrapping = TextWrapping.Wrap };
    private readonly ProgressBar _progress = new() { Height = 6, Visibility = Visibility.Collapsed };
    private CancellationTokenSource? _download;

    internal AppUpdateWindow(Window owner, WindowsRelease release)
    {
        _release = release;
        Owner = owner;
        Title = "Ifboard 软件更新";
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        Width = 480;
        SizeToContent = SizeToContent.Height;
        ResizeMode = ResizeMode.NoResize;
        Theme.WindowReveal.Attach(this);
        Background = (Brush)FindResource("WpCanvasBrush");
        Foreground = (Brush)FindResource("WpTextBrush");
        FontFamily = (FontFamily)FindResource("WpUiFont");

        var panel = new StackPanel { Margin = new Thickness(24) };
        Content = panel;
        panel.Children.Add(new TextBlock
        {
            Text = $"更新到 Ifboard v{release.Version}",
            FontFamily = (FontFamily)FindResource("WpSerifFont"),
            FontSize = 22
        });
        panel.Children.Add(new TextBlock
        {
            Text = $"当前版本 v{Paths.AppVersion}" + (release.Size > 0 ? $"   ·   {release.Size / 1048576d:F1} MB" : ""),
            Foreground = (Brush)FindResource("WpMutedBrush"),
            Margin = new Thickness(0, 6, 0, 16)
        });
        if (!string.IsNullOrWhiteSpace(release.Notes))
            panel.Children.Add(new ScrollViewer
            {
                MaxHeight = 220,
                VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                Content = new TextBlock { Text = release.Notes.Trim(), TextWrapping = TextWrapping.Wrap },
                Margin = new Thickness(0, 0, 0, 16)
            });

        _status.Text = release.CanDownload
            ? (SyncPolicy.IsMeteredNetwork() ? "正在使用计费网络，下载将消耗流量。\n" : "") +
              "下载并校验后将启动安装向导。安装时输入法会短暂中断，请先保存工作。"
            : "缺少安装包大小或有效的 SHA-256，无法在应用内安装。请查看发布页。";
        panel.Children.Add(_progress);
        _status.Margin = new Thickness(0, 8, 0, 18);
        panel.Children.Add(_status);

        var buttons = new DockPanel();
        var page = new Button { Content = "发布页", Style = (Style)FindResource("GhostButtonStyle") };
        page.Click += (_, _) =>
        {
            try { Process.Start(new ProcessStartInfo(release.Page) { UseShellExecute = true }); }
            catch (Win32Exception) { _status.Text = "无法打开浏览器，请检查默认浏览器设置。"; }
        };
        buttons.Children.Add(page);
        _update.Style = (Style)FindResource("BrandButtonStyle");
        _update.Visibility = release.CanDownload ? Visibility.Visible : Visibility.Collapsed;
        _update.Click += Download_Click;
        DockPanel.SetDock(_update, Dock.Right);
        buttons.Children.Add(_update);
        _cancel.HorizontalAlignment = HorizontalAlignment.Right;
        _cancel.Margin = new Thickness(0, 0, 8, 0);
        _cancel.Style = (Style)FindResource("GhostButtonStyle");
        _cancel.Click += (_, _) => Close();
        buttons.Children.Add(_cancel);
        panel.Children.Add(buttons);
        Closed += (_, _) => _download?.Cancel();
    }

    private async void Download_Click(object sender, RoutedEventArgs e)
    {
        if (!App.OperationGate.Wait(0))
        {
            _status.Text = "当前任务还未结束，请稍后再试。";
            return;
        }

        _update.IsEnabled = false;
        _cancel.Content = "取消下载";
        _progress.Visibility = Visibility.Visible;
        _progress.Value = 0;
        _status.Text = "正在连接 GitHub…";
        using var cts = new CancellationTokenSource(TimeSpan.FromMinutes(20));
        _download = cts;
        try
        {
            using var http = new HttpClient();
            http.DefaultRequestHeaders.UserAgent.ParseAdd(Paths.UserAgent);
            var progress = new Progress<long>(done =>
            {
                if (_download != cts) return;
                _progress.Value = 100d * done / _release.Size;
                _status.Text = done == _release.Size ? "正在校验安装包…" :
                    $"正在下载 {_progress.Value:F0}%   ·   {done / 1048576d:F1} / {_release.Size / 1048576d:F1} MB";
            });

            await _release.DownloadAndLaunchAsync(http, WindowsRelease.DownloadDir, progress, path =>
            {
                using var installer = Process.Start(new ProcessStartInfo(path) { UseShellExecute = true });
                if (installer == null) throw new InvalidOperationException("无法启动安装程序。");
            }, cts.Token);
            ((App)Application.Current).ExitApplication();
        }
        catch (Exception ex)
        {
            _status.Text = ex switch
            {
                Win32Exception { NativeErrorCode: 1223 } => "已取消安装。",
                Win32Exception => "无法启动安装程序，请重试或查看发布页。",
                OperationCanceledException => "下载超时，请重试。",
                _ => NetErrors.Describe(ex)
            };
            _progress.Visibility = Visibility.Collapsed;
            _update.Content = "重试";
            _update.IsEnabled = true;
            _cancel.Content = "关闭";
        }
        finally
        {
            _download = null;
            App.OperationGate.Release();
        }
    }
}
