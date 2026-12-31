using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using IfboardWin.Models;

namespace IfboardWin.Services;

/// <summary>同步方式选择、自动同步调度与按流量计费网络检测。</summary>
public static class SyncPolicy
{
    public const string MethodCloudflare = "cloudflare";
    public const string MethodSelfHosted = "selfhosted";
    public const string MethodLan = "lan";

    public const string AutoModeInterval = "interval";
    public const string AutoModeTimes = "times";

    public static readonly int[] AllowedIntervalMinutes = [30, 60, 180, 360, 720, 1440, 4320, 10080];

    public static string MethodDisplayName(string method) => method switch
    {
        MethodCloudflare => "Cloudflare 云中转",
        MethodSelfHosted => "自建中继服务器",
        _ => "仅局域网"
    };

    public static string IntervalDisplayName(int minutes) => minutes switch
    {
        30 => "每 30 分钟",
        60 => "每 1 小时",
        180 => "每 3 小时",
        360 => "每 6 小时",
        720 => "每 12 小时",
        1440 => "每天（默认）",
        4320 => "每 3 天",
        10080 => "每周",
        _ => $"每 {minutes} 分钟"
    };

    // 只有从未选过方式的旧版本才推断中继，已停用的网盘配置不能自动切到旧地址。
    public static string ResolvePrimaryMethod(AppSettings settings, bool isPaired)
    {
        if (!string.IsNullOrEmpty(settings.SyncMethod))
            return IsRelay(settings.SyncMethod) ? settings.SyncMethod : MethodLan;

        return isPaired && ClipboardSyncService.NormalizeRelayUrl(settings.RelayUrl) != null
            ? MethodCloudflare : MethodLan;
    }

    public static string ResolvePrimaryMethod(AppSettings? settings = null)
    {
        settings ??= AppSettingsService.Load();
        return ResolvePrimaryMethod(settings, ClipboardSyncService.IsPairedIn(settings));
    }

    public static bool IsRelay(string method) => method is MethodCloudflare or MethodSelfHosted;

    public static string? RelayAddress(AppSettings settings) =>
        settings.SyncMethod == MethodSelfHosted ? settings.SelfHostedRelayUrl : settings.RelayUrl;

    public static void SelectRelay(AppSettings settings, string url)
    {
        if (SyncInvite.IsSelfHosted(url))
        {
            settings.SyncMethod = MethodSelfHosted;
            settings.SelfHostedRelayUrl = url;
        }
        else
        {
            settings.SyncMethod = MethodCloudflare;
            settings.RelayUrl = url;
        }
    }

    /// <summary>只启用当前主同步方式对应的中继。</summary>
    public static bool IsRelayActive(AppSettings settings, bool isPaired) =>
        settings.SyncFeatureEnabled && isPaired && IsRelay(ResolvePrimaryMethod(settings, isPaired)) &&
        ClipboardSyncService.NormalizeRelayUrl(RelayAddress(settings)) != null;

    public static bool IsRelayActive(AppSettings? settings = null)
    {
        settings ??= AppSettingsService.Load();
        return IsRelayActive(settings, ClipboardSyncService.IsPairedIn(settings));
    }

    public static bool IsLanHost(string host)
    {
        var h = host.Trim().Trim('[', ']');
        if (string.IsNullOrEmpty(h)) return false;

        if (h.Equals("localhost", StringComparison.OrdinalIgnoreCase) ||
            h.EndsWith(".local", StringComparison.OrdinalIgnoreCase) ||
            h.EndsWith(".lan", StringComparison.OrdinalIgnoreCase) ||
            h.EndsWith(".home", StringComparison.OrdinalIgnoreCase) ||
            h.EndsWith(".internal", StringComparison.OrdinalIgnoreCase) ||
            h.EndsWith(".home.arpa", StringComparison.OrdinalIgnoreCase) ||
            (char.IsLetter(h[0]) && h.All(c => char.IsLetterOrDigit(c) || c == '-'))) // 不带点的本地主机名，安卓端同
        {
            return true;
        }

        if (!IPAddress.TryParse(h, out var ip))
            return false;

        if (IPAddress.IsLoopback(ip))
            return true;

        if (ip.IsIPv4MappedToIPv6)
            ip = ip.MapToIPv4();

        if (ip.AddressFamily == AddressFamily.InterNetwork)
        {
            var b = ip.GetAddressBytes();
            if (b[0] == 10) return true;                                  // 10.0.0.0/8
            if (b[0] == 172 && b[1] >= 16 && b[1] <= 31) return true;     // 172.16.0.0/12
            if (b[0] == 192 && b[1] == 168) return true;                  // 192.168.0.0/16
            if (b[0] == 169 && b[1] == 254) return true;                  // 169.254.0.0/16 链路本地
            if (b[0] == 100 && b[1] >= 64 && b[1] <= 127) return true;    // 100.64.0.0/10 内网/Tailscale
            return false;
        }

        if (ip.AddressFamily == AddressFamily.InterNetworkV6)
        {
            if (ip.IsIPv6LinkLocal || ip.IsIPv6SiteLocal) return true;
            var b = ip.GetAddressBytes();
            return (b[0] & 0xFE) == 0xFC; // fc00::/7 ULA
        }

        return false;
    }

    // ---------------------------------------------------------------- 自动同步调度（规格 C）

    public static int NormalizeIntervalMin(int raw)
    {
        if (AllowedIntervalMinutes.Contains(raw)) return raw;
        return 1440;
    }

    public static (bool Ok, List<TimeOnly> Times, string Normalized, string? Error) ParseAndValidateTimes(string? raw)
    {
        var list = new List<TimeOnly>();
        if (string.IsNullOrWhiteSpace(raw))
            return (false, list, "", "请至少填写 1 个固定时间（例如 09:00,21:00）。");

        var tokens = raw.Split([',', '，', ';', '；', ' '], StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        if (tokens.Length == 0)
            return (false, list, "", "请至少填写 1 个固定时间（例如 09:00,21:00）。");

        var seen = new HashSet<TimeOnly>();
        foreach (var tok in tokens)
        {
            if (!TimeOnly.TryParseExact(tok, ["HH:mm", "H:mm"], CultureInfo.InvariantCulture, DateTimeStyles.None, out var t))
                return (false, [], "", $"时间格式不对：「{tok}」（请用 24 小时制 HH:mm，例如 08:30）。");
            if (seen.Add(t))
                list.Add(t);
        }

        if (list.Count > 6)
            return (false, [], "", "每天最多设置 6 个固定时间。");

        list.Sort();
        var norm = string.Join(",", list.Select(t => t.ToString("HH:mm", CultureInfo.InvariantCulture)));
        return (true, list, norm, null);
    }

    /// <summary>
    /// 判断此刻是否应触发自动同步（纯函数，便于测试）：
    /// · 同步总开关关闭、自动同步关闭或正等待导入恢复后的首次同步确认 → false；
    /// · 开启「只在非按流量计费网络」且当前为按流量计费网络 → false；
    /// · 升级后首次 → true；
    /// · interval 模式 → 距上次同步 ≥ intervalMin 分钟；
    /// · times 模式 → 找今天或昨天不晚于此刻的最近一个计划时间点，若上次同步早于该时间点则补一次（错过多次也只补一次）。
    /// </summary>
    public static bool ShouldAutoSync(
        AppSettings settings,
        long lastSyncUnixMs,
        DateTimeOffset nowLocal,
        bool isMeteredNetwork,
        string currentAppVersion)
    {
        if (!settings.SyncFeatureEnabled || !settings.AutoSyncDaily)
            return false;
        if (settings.PendingRestoreSyncChoice)
            return false;
        if (settings.AutoSyncWifiOnly && isMeteredNetwork)
            return false;

        var upgraded = !string.IsNullOrEmpty(currentAppVersion) &&
                       !string.Equals(settings.LastSyncAppVersion, currentAppVersion, StringComparison.Ordinal);
        if (upgraded)
            return true;

        var mode = string.Equals(settings.AutoSyncMode, AutoModeTimes, StringComparison.OrdinalIgnoreCase)
            ? AutoModeTimes
            : AutoModeInterval;

        // 系统时间被往回调过，上次同步落在「未来」：按到点处理，否则要等时间追上才会再同步
        if (lastSyncUnixMs > nowLocal.ToUnixTimeMilliseconds() + 5 * 60_000L)
            return true;

        if (mode == AutoModeTimes)
        {
            var (ok, times, _, _) = ParseAndValidateTimes(settings.AutoSyncTimes);
            if (!ok || times.Count == 0)
                return false;

            DateTimeOffset? latestDue = null;
            var today = DateOnly.FromDateTime(nowLocal.DateTime);
            foreach (var day in new[] { today, today.AddDays(-1) })
            {
                foreach (var t in times)
                {
                    var dt = day.ToDateTime(t);
                    var candidate = new DateTimeOffset(dt, nowLocal.Offset);
                    if (candidate <= nowLocal && (latestDue == null || candidate > latestDue.Value))
                        latestDue = candidate;
                }
            }

            if (latestDue == null)
                return false;
            if (lastSyncUnixMs <= 0)
                return true;

            return lastSyncUnixMs < latestDue.Value.ToUnixTimeMilliseconds();
        }
        else
        {
            var intervalMs = NormalizeIntervalMin(settings.AutoSyncIntervalMin) * 60_000L;
            if (lastSyncUnixMs <= 0)
                return true;
            return nowLocal.ToUnixTimeMilliseconds() - lastSyncUnixMs >= intervalMs;
        }
    }

    // ---------------------------------------------------------------- 按流量计费网络检测（Windows NLM COM）

    private const uint NlmConnectionCostFixed = 0x2;
    private const uint NlmConnectionCostVariable = 0x4;
    private const uint NlmConnectionCostOverDataLimit = 0x10000;
    private const uint NlmConnectionCostApproachingDataLimit = 0x80000;
    private const uint NlmConnectionCostRoaming = 0x40000;

    [ComImport]
    [Guid("DCB00008-570F-4A9B-8D69-199FDBA5723B")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface INetworkCostManager
    {
        void GetCost(out uint pCost, IntPtr pDestIPAddr);
    }

    /// <summary>检测当前 Windows 网络是否为按流量计费（如手机热点 / 蜂窝网络 / 手动标记为按流量计费）</summary>
    public static bool IsMeteredNetwork()
    {
        try
        {
            var t = Type.GetTypeFromCLSID(new Guid("DCB00C01-570F-4A9B-8D69-199FDBA5723B"));
            if (t == null) return false;
            var obj = Activator.CreateInstance(t);
            try
            {
                if (obj is INetworkCostManager costMgr)
                {
                    costMgr.GetCost(out var cost, IntPtr.Zero);
                    const uint meteredMask =
                        NlmConnectionCostFixed |
                        NlmConnectionCostVariable |
                        NlmConnectionCostOverDataLimit |
                        NlmConnectionCostApproachingDataLimit |
                        NlmConnectionCostRoaming;
                    return (cost & meteredMask) != 0;
                }
            }
            finally
            {
                if (obj != null && Marshal.IsComObject(obj))
                    Marshal.ReleaseComObject(obj);
            }
        }
        catch
        {
            // 精简系统或无网络服务时默认视为非按流量计费，不阻塞正常同步
        }
        return false;
    }
}
