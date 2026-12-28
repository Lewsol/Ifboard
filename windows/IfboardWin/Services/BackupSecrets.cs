using System.Buffers.Binary;
using System.IO;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using IfboardWin.Models;

namespace IfboardWin.Services;

/// <summary>
/// 备份包内加密凭据（secrets.bin）的明文载荷。
/// 绝不包含设备号，避免换机恢复后两台电脑被当成同一台设备。
/// </summary>
public sealed class BackupSecretsPayload
{
    [JsonPropertyName("v")]
    public int Version { get; set; } = 1;

    [JsonPropertyName("platform")]
    public string Platform { get; set; } = BackupService.PlatformTag;

    [JsonPropertyName("pair")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Pair { get; set; }

    [JsonPropertyName("selfHostedRelayUrl")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? SelfHostedRelayUrl { get; set; }

    [JsonPropertyName("webdav")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public WebDavConfig? WebDav { get; set; }

    [JsonPropertyName("onedrive")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? OneDrive { get; set; }

    [JsonPropertyName("syncMethod")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? SyncMethod { get; set; }

    [JsonPropertyName("syncBackup")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? SyncBackup { get; set; }

    [JsonPropertyName("relayUrl")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? RelayUrl { get; set; }

    [JsonPropertyName("oneDriveClientId")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? OneDriveClientId { get; set; }

    /// <summary>没设置过同步，没有什么可带的</summary>
    [JsonIgnore]
    public bool IsEmpty => Pair == null && WebDav == null && OneDrive == null && SelfHostedRelayUrl == null && RelayUrl == null;
}

/// <summary>恢复遇到加密凭据时由界面返回的决策：取消、跳过或携带已解开的凭据继续。</summary>
public sealed record RestoreSecretsDecision(bool Cancel, BackupSecretsPayload? Payload);

/// <summary>
/// 备份凭据加解密（与安卓端共用格式）：
/// "IFBS1"(5) + 迭代次数(4 字节大端) + salt(16) + iv(12) + AES-256-GCM 密文(末尾含 16 字节 tag)。
/// 密钥由 PBKDF2-HMAC-SHA256 派生，AAD 为前 9 字节（魔数 + 迭代次数），防止降级篡改迭代次数。
/// </summary>
public static class BackupSecrets
{
    public const string EntryName = "secrets.bin";
    public const int DefaultIterations = 600_000;
    public const int MinIterations = 1;
    public const int MaxIterations = 5_000_000;
    public const int SaltLength = 16;
    public const int IvLength = 12;
    public const int TagLength = 16;
    public const int KeyLength = 32;
    public const int MinPasswordLength = 6;

    private static readonly byte[] Magic = "IFBS1"u8.ToArray();
    private const int HeaderLength = 5 + 4; // 魔数(5) + 大端迭代次数(4)，同时作为 AAD
    private const int MinBlobLength = HeaderLength + SaltLength + IvLength + TagLength;

    private static readonly JsonSerializerOptions JsonOpts = new()
    {
        PropertyNameCaseInsensitive = true
    };

    /// <summary>使用随机 salt、iv 与默认迭代次数加密明文字节。</summary>
    public static byte[] Seal(byte[] plain, string password)
    {
        var salt = RandomNumberGenerator.GetBytes(SaltLength);
        var iv = RandomNumberGenerator.GetBytes(IvLength);
        return Seal(plain, password, salt, iv, DefaultIterations);
    }

    /// <summary>允许固定 salt、iv 与迭代次数的内部入口，供跨端一致性单测使用。</summary>
    internal static byte[] Seal(byte[] plain, string password, byte[] salt, byte[] iv, int iterations)
    {
        ArgumentNullException.ThrowIfNull(plain);
        ArgumentNullException.ThrowIfNull(password);
        ArgumentNullException.ThrowIfNull(salt);
        ArgumentNullException.ThrowIfNull(iv);
        if (salt.Length != SaltLength)
            throw new ArgumentException("salt 长度必须为 16 字节", nameof(salt));
        if (iv.Length != IvLength)
            throw new ArgumentException("iv 长度必须为 12 字节", nameof(iv));
        if (iterations < MinIterations || iterations > MaxIterations)
            throw new ArgumentOutOfRangeException(nameof(iterations), "迭代次数超出允许范围");

        var output = new byte[HeaderLength + SaltLength + IvLength + plain.Length + TagLength];
        Magic.CopyTo(output, 0);
        BinaryPrimitives.WriteInt32BigEndian(output.AsSpan(Magic.Length, 4), iterations);
        salt.CopyTo(output, HeaderLength);
        iv.CopyTo(output, HeaderLength + SaltLength);

        var aad = output.AsSpan(0, HeaderLength);
        var cipherOffset = HeaderLength + SaltLength + IvLength;
        var pwdBytes = Encoding.UTF8.GetBytes(password);
        byte[]? key = null;
        try
        {
            key = Rfc2898DeriveBytes.Pbkdf2((ReadOnlySpan<byte>)pwdBytes, salt, iterations, HashAlgorithmName.SHA256, KeyLength);
            using var gcm = new AesGcm(key, TagLength);
            gcm.Encrypt(
                iv,
                plain,
                output.AsSpan(cipherOffset, plain.Length),
                output.AsSpan(cipherOffset + plain.Length, TagLength),
                aad);
            return output;
        }
        finally
        {
            CryptographicOperations.ZeroMemory(pwdBytes);
            if (key != null) CryptographicOperations.ZeroMemory(key);
        }
    }

    /// <summary>
    /// 解密 secrets.bin：密码错误或密文/认证标签不匹配返回 null；
    /// 文件截断、魔数不符或迭代次数越界说明格式损坏，抛出 InvalidDataException。
    /// </summary>
    public static byte[]? Open(byte[] blob, string password)
    {
        ArgumentNullException.ThrowIfNull(password);
        if (blob == null || blob.Length < MinBlobLength)
            throw new InvalidDataException("加密凭据数据不完整。");
        if (!blob.AsSpan(0, Magic.Length).SequenceEqual(Magic))
            throw new InvalidDataException("加密凭据格式标识不匹配。");

        var iterations = BinaryPrimitives.ReadInt32BigEndian(blob.AsSpan(Magic.Length, 4));
        if (iterations < MinIterations || iterations > MaxIterations)
            throw new InvalidDataException("加密凭据迭代次数无效。");

        var aad = blob.AsSpan(0, HeaderLength);
        var salt = blob.AsSpan(HeaderLength, SaltLength);
        var iv = blob.AsSpan(HeaderLength + SaltLength, IvLength);
        var cipherOffset = HeaderLength + SaltLength + IvLength;
        var cipherLen = blob.Length - cipherOffset - TagLength;
        var cipher = blob.AsSpan(cipherOffset, cipherLen);
        var tag = blob.AsSpan(cipherOffset + cipherLen, TagLength);

        var pwdBytes = Encoding.UTF8.GetBytes(password);
        byte[]? key = null;
        var plain = new byte[cipherLen];
        try
        {
            key = Rfc2898DeriveBytes.Pbkdf2((ReadOnlySpan<byte>)pwdBytes, salt, iterations, HashAlgorithmName.SHA256, KeyLength);
            using var gcm = new AesGcm(key, TagLength);
            gcm.Decrypt(iv, cipher, tag, plain, aad);
            return plain;
        }
        catch (CryptographicException)
        {
            CryptographicOperations.ZeroMemory(plain);
            return null;
        }
        finally
        {
            CryptographicOperations.ZeroMemory(pwdBytes);
            if (key != null) CryptographicOperations.ZeroMemory(key);
        }
    }

    /// <summary>将载荷序列化为 UTF-8 JSON 字节，方便加密后统一清零明文缓冲区。</summary>
    public static byte[] SerializePayload(BackupSecretsPayload payload) =>
        JsonSerializer.SerializeToUtf8Bytes(payload, JsonOpts);

    /// <summary>解析解密后的明文 JSON；格式无效时抛出 InvalidDataException。</summary>
    public static BackupSecretsPayload ParsePayload(byte[] plainBytes)
    {
        try
        {
            var payload = JsonSerializer.Deserialize<BackupSecretsPayload>(plainBytes, JsonOpts);
            if (payload == null || payload.Version < 1)
                throw new InvalidDataException("加密凭据内容无效。");
            return payload;
        }
        catch (JsonException)
        {
            // 不把明文 JSON 细节带入异常，防止凭据泄漏到日志或界面
            throw new InvalidDataException("加密凭据内容格式损坏。");
        }
    }

    /// <summary>构造明文载荷：缺失项归一化为 null 以便序列化时省略，且绝不带入设备号。</summary>
    public static BackupSecretsPayload BuildPayload(
        AppSettings settings,
        string? pairingCode,
        WebDavConfig? webDav,
        string? oneDriveTokenJson)
    {
        WebDavConfig? davCopy = null;
        if (webDav != null && (!string.IsNullOrWhiteSpace(webDav.User) || !string.IsNullOrWhiteSpace(webDav.Password)))
        {
            davCopy = new WebDavConfig
            {
                Url = webDav.Url,
                User = webDav.User,
                Password = webDav.Password,
                Dir = webDav.Dir,
                LastSyncUnixMs = webDav.LastSyncUnixMs
            };
        }

        return new BackupSecretsPayload
        {
            Version = 1,
            Platform = BackupService.PlatformTag,
            Pair = TrimOrNull(pairingCode),
            SelfHostedRelayUrl = TrimOrNull(settings.SelfHostedRelayUrl),
            WebDav = davCopy,
            OneDrive = string.IsNullOrWhiteSpace(oneDriveTokenJson) ? null : oneDriveTokenJson,
            SyncMethod = TrimOrNull(settings.SyncMethod),
            SyncBackup = TrimOrNull(settings.SyncBackup),
            RelayUrl = TrimOrNull(settings.RelayUrl),
            OneDriveClientId = TrimOrNull(settings.OneDriveClientId)
        };
    }

    /// <summary>从当前电脑收集可跨机迁移的明文凭据（全部先脱掉 DPAPI，避免换机解不开）。</summary>
    public static BackupSecretsPayload CollectFromMachine(AppSettings settings) =>
        BuildPayload(
            settings,
            ClipboardSyncService.CurrentPairingCode(),
            WebDavService.LoadConfig(),
            OneDriveService.ExportTokenJson());

    private static string UndoPath => Path.Combine(Paths.IfboardDataDir, "before_restore_login.dat");

    /// <summary>上次恢复换掉过配对和登录，还能换回去</summary>
    public static bool CanUndo => File.Exists(UndoPath);

    /// <summary>现在的配对和登录，用本机 DPAPI 加密好。真要换的时候再 <see cref="SaveUndo"/>，免得没换成却冲掉上一份</summary>
    public static byte[] CaptureUndo()
    {
        var plain = SerializePayload(CollectFromMachine(AppSettingsService.Load()));
        try { return WebDavService.DpapiProtect(plain); }
        finally { CryptographicOperations.ZeroMemory(plain); }
    }

    /// <summary>留在本机，不进任何备份</summary>
    public static void SaveUndo(byte[] captured) => SettingsSyncEngine.WriteAtomically(UndoPath, captured, 0L);

    /// <summary>把配对和登录换回上次恢复之前的；当时没有的，现在也清掉</summary>
    public static void Undo()
    {
        byte[] plain;
        try { plain = WebDavService.DpapiUnprotect(File.ReadAllBytes(UndoPath)); }
        catch (Exception e) when (e is not IOException)
        {
            File.Delete(UndoPath);
            throw new InvalidOperationException("之前留的那份已经打不开了，只能重新配对和登录。");
        }
        BackupSecretsPayload old;
        try { old = ParsePayload(plain); }
        finally { CryptographicOperations.ZeroMemory(plain); }

        // 最容易写不成的先来：没成就什么都不动，那份也留着，可以再点一次
        if (old.OneDrive == null) OneDriveService.Logout();
        else if (!OneDriveService.ImportTokenJson(old.OneDrive))
            throw new InvalidOperationException("OneDrive 登录没能写回去，请再试一次。");

        var settings = AppSettingsService.Load();
        ApplySyncSettings(settings, old);
        settings.PendingRestoreSyncChoice = true;
        AppSettingsService.Save(settings);
        // 写配对要读改同一份设置，放在后面，不然会被盖掉
        if (old.Pair != null) ClipboardSyncService.SetPairing(old.Pair);
        if (old.WebDav != null) WebDavService.SaveConfig(old.WebDav);
        else File.Delete(Paths.WebDavFile);
        WebDavService.ClearSyncProgress(Paths.IfboardDataDir);
        File.Delete(UndoPath);
    }

    /// <summary>将解开的同步方式设置应用到目标 AppSettings，严格保持本机设备号不变。那份里没有配对的，配对也清掉</summary>
    public static void ApplySyncSettings(AppSettings target, BackupSecretsPayload payload)
    {
        if (TrimOrNull(payload.Pair) == null) target.ClipPairProtected = null;
        target.SyncMethod = TrimOrNull(payload.SyncMethod);
        target.SyncBackup = TrimOrNull(payload.SyncBackup);
        target.RelayUrl = TrimOrNull(payload.RelayUrl);
        target.SelfHostedRelayUrl = TrimOrNull(payload.SelfHostedRelayUrl);
        target.OneDriveClientId = TrimOrNull(payload.OneDriveClientId);
    }

    /// <summary>检查备份 ZIP 中是否包含 secrets.bin，存在则返回其原始密文字节，否则返回 null。</summary>
    public static byte[]? TryReadSecretsBlob(byte[] zipBytes)
    {
        using var ms = new MemoryStream(zipBytes);
        using var zip = new ZipArchive(ms, ZipArchiveMode.Read);
        // 手机的备份，别等输完密码才说不能用
        if (zip.GetEntry("metadata.json") != null && zip.GetEntry("manifest.json") == null)
            throw new InvalidOperationException(BackupService.NotForComputer);
        foreach (var entry in zip.Entries)
        {
            if (string.IsNullOrEmpty(entry.Name)) continue;
            var full = entry.FullName.Replace('\\', '/').TrimStart('/');
            if (!full.Equals(EntryName, StringComparison.OrdinalIgnoreCase)) continue;
            using var es = entry.Open();
            using var buf = new MemoryStream();
            es.CopyTo(buf);
            var data = buf.ToArray();
            return data.Length > 0 ? data : null;
        }
        return null;
    }

    private static string? TrimOrNull(string? value) =>
        string.IsNullOrWhiteSpace(value) ? null : value.Trim();
}
