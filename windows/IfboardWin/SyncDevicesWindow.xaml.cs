using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using IfboardWin.Services;

namespace IfboardWin;

public partial class SyncDevicesWindow : Window
{
    private readonly CancellationTokenSource _closed = new();
    private readonly string _space;
    internal string? Summary { get; private set; }

    internal SyncDevicesWindow(CloudStore store)
    {
        InitializeComponent();
        _space = store.Space;
        GroupText.Text = $"{store.Label}  ·  配对指纹 {ClipboardSyncService.PairingFingerprint()}";
        Loaded += async (_, _) => await ReloadAsync();
        Closed += (_, _) => _closed.Cancel();
    }

    private async Task ReloadAsync(Func<CloudStore, CancellationToken, Task>? change = null)
    {
        Actions.IsEnabled = DeviceList.IsEnabled = false;
        CountText.Text = change == null ? "正在读取设备…" : "正在保存…";
        try
        {
            using var store = CloudStore.TryCreate();
            if (store == null || store.Space != _space)
                throw new InvalidOperationException("同步空间已切换，请重新打开设备管理。");

            if (change != null) await change(store, _closed.Token);

            var devices = await SyncDevices.ListAsync(store, store.DeviceId, ClipboardSyncService.SelfName, _closed.Token);
            DeviceList.ItemsSource = devices;
            Summary = CountText.Text = SyncDevices.Summary(devices);
        }
        catch (OperationCanceledException) when (_closed.IsCancellationRequested) { }
        catch (Exception e)
        {
            CountText.Text = "操作未完成，请刷新后确认。" + e.Message;
        }
        finally
        {
            Actions.IsEnabled = DeviceList.IsEnabled = true;
        }
    }

    private async void Refresh_Click(object sender, RoutedEventArgs e) => await ReloadAsync();

    private async void Rename_Click(object sender, RoutedEventArgs e)
    {
        var device = (SyncDevice)((Button)sender).DataContext;
        var name = PromptDeviceName(this, "所有设备都能看到这个同步名称。留空恢复默认名称。", device.Name);
        if (name != null) await ReloadAsync((store, ct) => SyncDevices.RenameAsync(store, device.Id, name, ct));
    }

    private async void Remove_Click(object sender, RoutedEventArgs e)
    {
        var device = (SyncDevice)((Button)sender).DataContext;
        if (MessageBox.Show(this, $"清理「{device.Name}」的设备记录和别名？\n\n词库、设置和文件都会保留。设备仍有同步权限，下次同步后会重新出现。",
                "清理旧设备", MessageBoxButton.OKCancel, MessageBoxImage.Question, MessageBoxResult.Cancel) == MessageBoxResult.OK)
            await ReloadAsync((store, ct) => SyncDevices.RemoveAsync(store, device, ct));
    }

    /// <summary>简单的单行输入框；取消返回 null</summary>
    internal static string? PromptDeviceName(Window owner, string hint, string initial)
    {
        var box = new TextBox { Text = initial, MaxLength = 40, Margin = new Thickness(0, 10, 0, 14), MinWidth = 300, Padding = new Thickness(8, 6, 8, 6) };
        if (owner.TryFindResource("WarmTextBoxStyle") is Style tbStyle) box.Style = tbStyle;
        var ok = new Button { Content = "确定", IsDefault = true, MinWidth = 80 };
        var cancel = new Button { Content = "取消", IsCancel = true, MinWidth = 80, Margin = new Thickness(10, 0, 0, 0) };
        if (owner.TryFindResource("BrandButtonStyle") is Style b1) ok.Style = b1;
        if (owner.TryFindResource("GhostButtonStyle") is Style b2) cancel.Style = b2;
        var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right };
        buttons.Children.Add(ok);
        buttons.Children.Add(cancel);
        var panel = new StackPanel { Margin = new Thickness(20) };
        panel.Children.Add(new TextBlock { Text = hint, TextWrapping = TextWrapping.Wrap, Foreground = (Brush)owner.FindResource("WpTextSecondaryBrush") });
        panel.Children.Add(box);
        panel.Children.Add(buttons);
        var dlg = new Window
        {
            Title = "给设备改名", Owner = owner, Content = panel, SizeToContent = SizeToContent.WidthAndHeight,
            ResizeMode = ResizeMode.NoResize, WindowStartupLocation = WindowStartupLocation.CenterOwner,
            Background = (Brush)owner.FindResource("WpCanvasBrush"), Foreground = (Brush)owner.FindResource("WpTextBrush"), ShowInTaskbar = false
        };
        ok.Click += (_, _) => dlg.DialogResult = true;
        dlg.Loaded += (_, _) => { box.Focus(); box.SelectAll(); };
        return dlg.ShowDialog() == true ? box.Text : null;
    }
}
