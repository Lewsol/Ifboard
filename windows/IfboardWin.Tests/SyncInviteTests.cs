using IfboardWin.Services;
using Xunit;

namespace IfboardWin.Tests;

public class SyncInviteTests
{
    [Fact]
    public void FormatAndParseRoundTrip()
    {
        var code = PairingCode.Format(PairingCode.Generate());

        var formatted = SyncInvite.Format(code, "wss://ifboard-relay.someone.workers.dev/");
        Assert.Equal($"{code}@ifboard-relay.someone.workers.dev", formatted);

        var parsed = SyncInvite.Parse($"  {formatted}\r\n ");
        Assert.NotNull(parsed);
        Assert.Equal(code, parsed.Code);
        Assert.Equal("https://ifboard-relay.someone.workers.dev", parsed.Relay);

        // https:// 也能去掉前缀
        Assert.Equal($"{code}@relay.example.com", SyncInvite.Format(code, "https://relay.example.com/"));
        // 没有中转地址时只返回配对码
        Assert.Equal(code, SyncInvite.Format(code, null));
        Assert.Equal(code, SyncInvite.Format(code, "   "));
    }

    [Fact]
    public void ParseCodeOnlyAndCaseInsensitive()
    {
        var secret = new byte[15];
        for (var i = 0; i < secret.Length; i++) secret[i] = (byte)(i * 17 + 3);
        var code = PairingCode.Format(secret);

        var onlyCode = SyncInvite.Parse(code);
        Assert.NotNull(onlyCode);
        Assert.Equal(code, onlyCode.Code);
        Assert.Null(onlyCode.Relay);

        // 小写、缺横线、带空格也能认
        var relaxed = SyncInvite.Parse(" " + code.Replace("-", " ").ToLowerInvariant() + " ");
        Assert.NotNull(relaxed);
        Assert.Null(relaxed.Relay);

        // 末尾只有 @ 没有地址时当成仅配对码
        var trailingAt = SyncInvite.Parse(code + "@");
        Assert.NotNull(trailingAt);
        Assert.Equal(code, trailingAt.Code);
        Assert.Null(trailingAt.Relay);
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("   ")]
    [InlineData("hello@example.com")]
    [InlineData("0CA2-ADJ7-B1MQ-N2WW-NPZC")] // 少一组
    [InlineData("0CA2-ADJ7-B1MQ-N2WW-NPZC-ZR7U")] // 非法 Base32 字符 U
    [InlineData("0CA2-ADJ7-B1MQ-N2WW-NPZC-ZR7H@ftp://bad.example.com")]
    [InlineData("0CA2-ADJ7-B1MQ-N2WW-NPZC-ZR7H@a@b.com")]
    [InlineData("0CA2-ADJ7-B1MQ-N2WW-NPZC-ZR7H@://")]
    [InlineData("0CA2-ADJ7-B1MQ-N2WW-NPZC-ZR7H@http://:80")]
    public void ParseRejectsInvalidInputs(string? input)
    {
        Assert.Null(SyncInvite.Parse(input));
    }

    [Fact]
    public void ParsePreservesExplicitScheme()
    {
        var code = PairingCode.Format(PairingCode.Generate());
        var parsed = SyncInvite.Parse($"{code}@wss://ifboard-relay.test.workers.dev/");
        Assert.NotNull(parsed);
        Assert.Equal("wss://ifboard-relay.test.workers.dev", parsed.Relay);
    }

    [Theory]
    [InlineData("http://relay.example.com", false)]
    [InlineData("HTTP://relay.example.com:8080", false)]
    [InlineData("ws://relay.example.com", false)]
    [InlineData("http://203.0.113.5:9854", false)]
    [InlineData("http://192.168.1.20:9854", true)]
    [InlineData("ws://10.0.0.8:9854", true)]
    [InlineData("http://nas.local:9854", true)]
    [InlineData("http://nas:9854", true)]
    [InlineData("http://100.100.1.2:9854", true)]
    [InlineData("http://3405803781:9854", false)]
    [InlineData("http://[fd00::8]:9854", true)]
    [InlineData("https://relay.example.com", true)]
    [InlineData("relay.example.com", true)]
    public void PlainAddressesAreOnlyAcceptedOnTheLan(string relay, bool accepted)
    {
        const string code = "0CA2-ADJ7-B1MQ-N2WW-NPZC-ZR7H";
        Assert.NotNull(SyncInvite.Parse(code));
        Assert.Equal(accepted, SyncInvite.Parse($"{code}@{relay}") != null);
        var selfHosted = $"{relay}/ifboard/{new string('a', 64)}";
        Assert.Equal(accepted, SyncInvite.Parse($"{code}@{selfHosted}") != null);
    }

    [Theory]
    [InlineData("296d8a6a-0000-4cb8-839d-000000000000", true)]
    [InlineData(" 296D8A6A-0000-4CB8-839D-000000000000 ", true)]
    [InlineData("ABCD-EFGH-JKMN-PQRS-TVWX-YZ01", false)]
    [InlineData("", false)]
    [InlineData(null, false)]
    public void DeviceIdIsRecognized(string? input, bool expected)
    {
        Assert.Equal(expected, SyncInvite.IsDeviceId(input));
        if (expected) Assert.Null(SyncInvite.Parse(input));
    }
}
