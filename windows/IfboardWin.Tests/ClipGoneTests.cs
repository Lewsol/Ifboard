using System.Text;
using IfboardWin.Services;
using Xunit;

namespace IfboardWin.Tests;

public class ClipGoneTests
{
    private const long T0 = 1_765_000_000_000;
    private static readonly string A = new('a', 64), B = new('b', 64);

    [Fact]
    public void DeletedCopyIsNotTakenBack()
    {
        var g = new ClipGone(null, T0);
        g.Add([A], T0, T0);
        Assert.True(g.Covers(A, T0 - 5_000));
        Assert.True(g.Covers(A.ToUpperInvariant(), T0)); // 电脑的哈希是大写，手机是小写
        Assert.False(g.Covers(B, T0 - 5_000));
        Assert.False(g.Covers(B, 0));
    }

    [Fact]
    public void CopyingItAgainWorksEvenInTheSameMoment()
    {
        var g = new ClipGone(null, T0);
        g.Add([A], T0, T0);
        Assert.False(g.Covers(A, g.TsForCopy(A, T0 - 30_000)));
        Assert.Equal(T0, g.TsForCopy(B, T0));
    }

    [Fact]
    public void OnlyNewsIsPassedOn()
    {
        var phone = new ClipGone(null, T0);
        phone.Add([A, B], T0, T0);
        var pc = new ClipGone(null, T0);
        Assert.Equal(2, pc.Merge(phone.Encode(), T0).Count);
        Assert.Empty(pc.Merge(phone.Encode(), T0));
        Assert.Single(pc.Merge($"{ClipGone.Key(A)}:{T0 + 1}", T0 + 1));
    }

    [Fact]
    public void SurvivesRestartAndIsForgottenAfterADay()
    {
        var saved = "";
        new ClipGone(null, T0, s => saved = s).Add([A], T0, T0);
        Assert.True(new ClipGone(saved, T0 + 60_000).Covers(A, T0));
        Assert.False(new ClipGone(saved, T0 + ClipGone.KeepMs + 1).Covers(A, T0));
        Assert.Empty(new ClipGone(null, T0 + ClipGone.KeepMs + 1).Merge(saved, T0 + ClipGone.KeepMs + 1));
    }

    [Fact]
    public void WireFormatIsTheSameOnAndroid()
    {
        var g = new ClipGone(null, T0);
        g.Add([string.Concat(Enumerable.Repeat("AB", 32))], T0, T0);
        Assert.Equal("abababababababababababababababab:1765000000000", g.Encode());
        Assert.Empty(ClipGone.Parse($"x:1,:5,{ClipGone.Key(A)}:-3,{ClipGone.Key(A)}"));
        Assert.Empty(ClipGone.Parse(null));
    }

    [Fact]
    public void KeepsOnlyTheLatestFew()
    {
        var g = new ClipGone(null, T0);
        string Hash(int i) => i.ToString("x32").PadRight(64, '0');
        for (var i = 0; i < 60; i++) g.Add([Hash(i)], T0 + i, T0 + i);
        Assert.Equal(ClipGone.Max, ClipGone.Parse(g.Encode()).Count);
        Assert.True(g.Covers(Hash(59), T0));
        Assert.False(g.Covers(Hash(0), T0));
    }

    [Fact]
    public void ErasingKeepsPinnedAndNewerCopies()
    {
        static ClipEntry E(string t, long ts, bool pinned = false, long sent = 0) => new()
        {
            Id = t, Mime = "text/plain", Data = Encoding.UTF8.GetBytes(t), FromId = "", FromName = "电脑", Ts = ts, SentTs = sent, Pinned = pinned,
            Hash = ClipHistory.HashOf("text/plain", Encoding.UTF8.GetBytes(t))
        };
        ClipEntry[] items =
        [
            E("482913", T0), E("固定的", T0, pinned: true), E("后来又复制的", T0 + 30_000),
            E("在面板里用过", T0 + 60 * 60_000, sent: T0), E("晚一点又收到", T0, sent: T0 + 30_000)
        ];
        var gone = items.Select(e => new ClipGone.Entry(ClipGone.Key(e.Hash), T0 + 1)).ToList();
        Assert.Equal(["482913", "在面板里用过"], items.Where(e => ClipHistory.IsErased(e, gone)).Select(e => e.Text));
    }
}
