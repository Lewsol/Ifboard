using System.IO;
using System.Runtime.CompilerServices;
using IfboardWin.Models;
using IfboardWin.Services;
using Xunit;

namespace IfboardWin.Tests;

public class SyncPolicyTests
{
    [Fact]
    public void LegacyPrimaryMethodInferenceMatchesSpecOrder()
    {
        var settings = new AppSettings { RelayUrl = "https://relay.example.workers.dev" };
        Assert.Equal(SyncPolicy.MethodCloudflare, SyncPolicy.ResolvePrimaryMethod(settings, true));
        Assert.Equal(SyncPolicy.MethodLan, SyncPolicy.ResolvePrimaryMethod(settings, false));
        Assert.Equal(SyncPolicy.MethodLan, SyncPolicy.ResolvePrimaryMethod(new AppSettings(), true));
    }

    [Theory]
    [InlineData("webdav")]
    [InlineData("onedrive")]
    [InlineData("lan")]
    public void InactiveMethodsNeverReactivateASavedRelay(string method)
    {
        var s = new AppSettings
        {
            SyncMethod = method,
            RelayUrl = "https://relay.example.workers.dev",
            SyncFeatureEnabled = true
        };

        Assert.Equal(SyncPolicy.MethodLan, SyncPolicy.ResolvePrimaryMethod(s, true));
        Assert.False(SyncPolicy.IsRelayActive(s, true));
        Assert.Equal("https://relay.example.workers.dev", s.RelayUrl);

        // 切回 Cloudflare 后立即恢复生效
        s.SyncMethod = SyncPolicy.MethodCloudflare;
        Assert.True(SyncPolicy.IsRelayActive(s, true));

        // 关掉同步总开关后中转立即失效
        s.SyncFeatureEnabled = false;
        Assert.False(SyncPolicy.IsRelayActive(s, true));
    }

    [Fact]
    public void SelfHostedRelayKeepsCloudflareAddressAndStaysOutOfBackups()
    {
        var s = new AppSettings { SyncFeatureEnabled = true, RelayUrl = "https://old.workers.dev" };
        var url = "https://relay.example.org:8443/ifboard/" + new string('a', 64);
        var code = PairingCode.Format(PairingCode.Generate());
        var invite = SyncInvite.Parse(SyncInvite.Format(code, url));
        Assert.Equal(url, invite!.Relay);
        Assert.Null(SyncInvite.Parse($"{code}@{url[..^1]}"));
        Assert.Equal(url, SyncInvite.Parse($"{code}@{url}/health")!.Relay);
        SyncPolicy.SelectRelay(s, invite.Relay!);
        Assert.Equal(SyncPolicy.MethodSelfHosted, SyncPolicy.ResolvePrimaryMethod(s, true));
        Assert.True(SyncPolicy.IsRelayActive(s, true));
        Assert.False(SyncPolicy.IsRelayActive(s, false));
        Assert.Equal(url, SyncPolicy.RelayAddress(s));
        Assert.Null(BackupService.SanitizeSettingsForBackup(s).SelfHostedRelayUrl);

        s.SyncMethod = SyncPolicy.MethodCloudflare;
        Assert.Equal("https://old.workers.dev", SyncPolicy.RelayAddress(s));
        Assert.Equal(url, s.SelfHostedRelayUrl);
    }

    [Fact]
    public void SavingPrimaryMethodStopsOldConnectionBeforeWizardFinishes()
    {
        static string Source(string name, [CallerFilePath] string here = "") =>
            File.ReadAllText(Path.Combine(Path.GetDirectoryName(here)!, "..", "IfboardWin", name));

        var wizard = Source("SyncWizardWindow.cs");
        var commit = wizard[wizard.IndexOf("private void CommitPrimaryMethod(", StringComparison.Ordinal)..
            wizard.IndexOf("private void ShowStep(", StringComparison.Ordinal)];
        Assert.Matches(@"AppSettingsService\.Save\(s\);[\s\S]*ClipboardSyncService\.Stop\(\);", commit);
        Assert.Matches(@"if \(!SyncWizardWindow\.Run\([^;]+return;[^}]*RefreshFeatureEntries\(\);", Source("MainWindow.xaml.cs"));
    }

    [Fact]
    public void AutoSyncIntervalAndMeteredNetworkRules()
    {
        var s = new AppSettings
        {
            SyncFeatureEnabled = true,
            AutoSyncDaily = true,
            AutoSyncMode = SyncPolicy.AutoModeInterval,
            AutoSyncIntervalMin = 60,
            AutoSyncWifiOnly = true,
            LastSyncAppVersion = "1.6.0.0"
        };
        var now = new DateTimeOffset(2026, 12, 20, 12, 0, 0, TimeSpan.FromHours(8));
        var last50Min = now.AddMinutes(-50).ToUnixTimeMilliseconds();
        var last70Min = now.AddMinutes(-70).ToUnixTimeMilliseconds();

        Assert.False(SyncPolicy.ShouldAutoSync(s, last50Min, now, isMeteredNetwork: false, "1.6.0.0"));
        Assert.True(SyncPolicy.ShouldAutoSync(s, last70Min, now, isMeteredNetwork: false, "1.6.0.0"));
        // 按流量计费网络跳过
        Assert.False(SyncPolicy.ShouldAutoSync(s, last70Min, now, isMeteredNetwork: true, "1.6.0.0"));
        // 导入备份后等待用户确认时暂停自动同步
        s.PendingRestoreSyncChoice = true;
        Assert.False(SyncPolicy.ShouldAutoSync(s, last70Min, now, isMeteredNetwork: false, "1.6.0.0"));
        s.PendingRestoreSyncChoice = false;
        // 同步总开关关闭时不同步
        s.SyncFeatureEnabled = false;
        Assert.False(SyncPolicy.ShouldAutoSync(s, last70Min, now, isMeteredNetwork: false, "1.6.0.0"));
    }

    [Fact]
    public void AutoSyncFixedTimesCatchesUpOnceAndNeverRepeats()
    {
        var (ok, _, norm, _) = SyncPolicy.ParseAndValidateTimes("21:00, 9:00, 09:00, 13:30");
        Assert.True(ok);
        Assert.Equal("09:00,13:30,21:00", norm);

        // 超过 6 个时间报错
        Assert.False(SyncPolicy.ParseAndValidateTimes("08:00,09:00,10:00,11:00,12:00,13:00,14:00").Ok);

        var s = new AppSettings
        {
            SyncFeatureEnabled = true,
            AutoSyncDaily = true,
            AutoSyncMode = SyncPolicy.AutoModeTimes,
            AutoSyncTimes = norm,
            LastSyncAppVersion = "1.6.0.0"
        };

        var tz = TimeSpan.FromHours(8);
        var now1500 = new DateTimeOffset(2026, 12, 20, 15, 0, 0, tz);
        // 上次同步在昨天 22:00，错过了今天 09:00 和 13:30 → 应补同步一次
        var lastYesterday = new DateTimeOffset(2026, 12, 19, 22, 0, 0, tz).ToUnixTimeMilliseconds();
        Assert.True(SyncPolicy.ShouldAutoSync(s, lastYesterday, now1500, false, "1.6.0.0"));

        // 15:00 补完一次后，15:05 再次检查不会重复补同步（等待下一个 21:00）
        var lastJustNow = now1500.ToUnixTimeMilliseconds();
        Assert.False(SyncPolicy.ShouldAutoSync(s, lastJustNow, now1500.AddMinutes(5), false, "1.6.0.0"));
        // 到了 21:01 又触发
        Assert.True(SyncPolicy.ShouldAutoSync(s, lastJustNow, new DateTimeOffset(2026, 12, 20, 21, 1, 0, tz), false, "1.6.0.0"));
    }

    [Fact]
    public void FeatureMasterSwitchesGateAllDependentEntries()
    {
        var syncOff = new AppSettings { SyncFeatureEnabled = false, ClipboardFeatureEnabled = true, ClipboardSyncEnabled = true, FileTransferEnabled = true };
        Assert.False(Features.SyncEnabled(syncOff));
        Assert.False(Features.TransferEnabled(syncOff));
        Assert.False(Features.ClipSyncAvailable(syncOff));
        Assert.False(Features.ClipSyncActive(syncOff));
        Assert.False(Features.ClipPanelSyncButtonVisible(syncOff));
        Assert.True(Features.ClipPanelAvailable(syncOff)); // 本地剪贴板仍开着，只是同步按钮消失

        var clipOff = new AppSettings { SyncFeatureEnabled = true, ClipboardFeatureEnabled = false, ClipboardSyncEnabled = true, FileTransferEnabled = true };
        Assert.False(Features.ClipboardEnabled(clipOff));
        Assert.False(Features.ClipPanelAvailable(clipOff));
        Assert.False(Features.ClipSyncAvailable(clipOff));
        Assert.False(Features.ClipSyncActive(clipOff));
        Assert.True(Features.TransferEnabled(clipOff));
    }
}
