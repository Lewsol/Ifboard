using System.Text;
using System.Text.Json;
using static IfboardWin.Services.SettingsSyncEngine;

namespace IfboardWin.Services;

internal sealed record SyncDevice(string Id, string Name, string Platform, long SyncedMs, bool IsSelf)
{
    public string Title => IsSelf ? $"{Name}（本机）" : Name;
    public string LastSync => SyncedMs is > 0 and <= 253402300799999L
        ? $"最近同步  {DateTimeOffset.FromUnixTimeMilliseconds(SyncedMs).LocalDateTime:yyyy-MM-dd HH:mm}"
        : "最近同步  暂无记录";

    public string Kind => Platform switch
    {
        "android" => "Android",
        "windows" => "Windows",
        "ios" => "iOS",
        _ => Platform
    };
}

internal static class SyncDevices
{
    // 名片只由设备自己更新。别名单独保存，改名不会改变同步时间，也不会被下次同步覆盖。
    private const string Cards = "_devices";
    private static string AliasPath(string id) => $"_device_names/{id}.txt";

    internal static string Summary(List<SyncDevice> devices)
    {
        var cutoff = DateTimeOffset.UtcNow.AddDays(-7).ToUnixTimeMilliseconds();
        return $"已知 {devices.Count} 台（含本机） · 近 7 天同步过 {devices.Count(d => d.SyncedMs >= cutoff)} 台";
    }

    internal static async Task<bool> RecordAsync(CloudStore store, CancellationToken ct)
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(TimeSpan.FromSeconds(5));
        try
        {
            var id = store.DeviceId;
            var name = DeviceRegistry.AliasOf(id) ?? Environment.MachineName;
            using var quiet = CloudStore.Quiet();
            var bytes = JsonSerializer.SerializeToUtf8Bytes(new { id, name, plat = "windows", hub = true, synced = true });
            await store.PutAsync($"{Cards}/{id}.json", bytes, "application/json", timeout.Token);
            return true;
        }
        catch (Exception e)
        {
            // 名片上传失败不能把已经完成的同步变成失败。
            ClipboardSyncService.Log($"更新设备名片失败 {e.GetType().Name}");
            return false;
        }
    }

    internal static async Task<List<SyncDevice>> ListAsync(
        IRemoteStore store, string self, string name, CancellationToken ct, bool discoverOnly = false)
    {
        var devices = new Dictionary<string, SyncDevice>
        {
            [self] = new(self, name, "windows", 0, true)
        };

        foreach (var file in await store.ListNamesAsync(Cards, ct))
        {
            if (!file.EndsWith(".json", StringComparison.Ordinal)) continue;
            var id = file[..^5];
            if (id.Length is < 1 or > 64 || !id.All(c => char.IsAsciiLetterOrDigit(c) || c is '_' or '-')) continue;
            if (discoverOnly && (id == self || DeviceRegistry.NameOf(id) != null)) continue;

            var blob = await store.GetWithMetaAsync($"{Cards}/{file}", ct);
            if (blob == null) continue;
            try
            {
                using var doc = JsonDocument.Parse(blob.Bytes);
                var card = doc.RootElement;
                string? Text(string key) => card.TryGetProperty(key, out var value) && value.ValueKind == JsonValueKind.String
                    ? value.GetString() : null;
                if (card.ValueKind != JsonValueKind.Object || Text("id") != id) continue;

                // 老版本会定期重发名片，无法用它的文件时间推断同步时间。
                var synced = card.TryGetProperty("synced", out var ok) && ok.ValueKind == JsonValueKind.True;
                devices[id] = new(id, Text("name") ?? id, Text("plat") ?? "设备",
                    synced ? blob.LastModifiedMs : 0, id == self);
            }
            catch (JsonException)
            {
                // 跳过单张损坏的名片，继续显示其他设备。
            }
        }

        // 传输页只补齐未知设备，不读取或缓存同步组里的别名。
        if (discoverOnly) return devices.Values.ToList();

        foreach (var device in devices.Values.ToList())
        {
            if (await store.GetWithMetaAsync(AliasPath(device.Id), ct) is not { } alias) continue;
            var text = Encoding.UTF8.GetString(alias.Bytes).Trim();
            if (text.Length is > 0 and <= 40) devices[device.Id] = device with { Name = text };
        }

        return devices.Values.OrderByDescending(d => d.IsSelf).ThenByDescending(d => d.SyncedMs).ThenBy(d => d.Id).ToList();
    }

    internal static async Task RenameAsync(IRemoteStore store, string id, string name, CancellationToken ct)
    {
        using var quiet = CloudStore.Quiet();
        var text = name.Trim();
        if (text.Length == 0) await store.DeleteAsync(AliasPath(id), ct);
        else await store.PutAsync(AliasPath(id), Encoding.UTF8.GetBytes(text), "text/plain", ct);
    }

    internal static async Task RemoveAsync(IRemoteStore store, SyncDevice device, CancellationToken ct)
    {
        if (device.IsSelf) throw new InvalidOperationException("不能清理本机。");

        using var quiet = CloudStore.Quiet();
        await store.DeleteAsync(AliasPath(device.Id), ct);
        await store.DeleteAsync($"{Cards}/{device.Id}.json", ct);
    }
}
