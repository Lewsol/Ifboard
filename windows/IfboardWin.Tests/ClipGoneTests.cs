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
    public void OldArchiveKeepsDuplicatesAndChecksFirstTimestamp()
    {
        var saved = $"{ClipGone.Key(A)}:100,{ClipGone.Key(B)}:150,{ClipGone.Key(A)}:200";
        var gone = new ClipGone(saved, 300);
        Assert.Equal(saved, gone.Encode());
        Assert.False(gone.Covers(A, 150));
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

    // ---------------------------------------------------------------- 粘贴并删除

    /// <summary>假的剪贴板和窗口：每写一次序号加一</summary>
    private sealed class Desk
    {
        public uint Sequence = 7;
        public bool AtTarget = true, Pinned;
        public Action DuringKeys = () => { }, DuringSettle = () => { };
        public readonly List<string> Did = [];

        public async Task<string> PasteOnce()
        {
            await ClipboardSyncService.PasteOnceAsync(Sequence,
                () => { DuringKeys(); return Task.CompletedTask; }, () => AtTarget, () => Did.Add("贴"),
                () => { if (!Pinned) Did.Add("删"); return !Pinned; },
                () => { DuringSettle(); return Task.CompletedTask; }, () => Sequence, () => Did.Add("清"));
            return string.Join(' ', Did);
        }
    }

    [Fact]
    public async Task PasteOnceClearsOnlyItsOwnClipboard()
    {
        Assert.Equal("贴 删 清", await new Desk().PasteOnce());
        // 等的 1.2 秒里又粘贴了一条，或者收到了别的设备的内容
        var d = new Desk();
        d.DuringSettle = () => d.Sequence++;
        Assert.Equal("贴 删", await d.PasteOnce());
    }

    [Fact]
    public async Task PasteOnceNeverGoesToAnotherWindow()
    {
        var d = new Desk();
        d.DuringKeys = () => d.AtTarget = false; // 等松手时弹出了别的窗口
        Assert.Equal("", await d.PasteOnce());
    }

    [Fact]
    public async Task PasteOnceKeepsWhatWasJustPinned() => Assert.Equal("贴", await new Desk { Pinned = true }.PasteOnce());

    [Fact]
    public void PinnedTextStaysInHistoryAndClipboard()
    {
        // 历史是全局的，用不会重复的内容；固定走同步来的文档，不写真的固定文件
        string pinned = "固定 " + Guid.NewGuid(), plain = "普通 " + Guid.NewGuid();
        static string Hash(string t) => ClipHistory.HashOf("text/plain", Encoding.UTF8.GetBytes(t));
        static ClipEntry Of(string t) => ClipHistory.Snapshot().Single(e => e.Text == t);
        foreach (var t in new[] { pinned, plain }) ClipHistory.Add(t, "text/plain", Encoding.UTF8.GetBytes(t), null, "", "电脑", T0);
        var stale = Of(pinned);
        var doc = new PinDoc().Pin(pinned, T0);
        ClipHistory.ApplyPins(doc);
        try
        {
            var gone = new[] { pinned, plain }.Select(t => new ClipGone.Entry(ClipGone.Key(Hash(t)), T0 + 1)).ToList();
            ClipHistory.Erase(gone);
            Assert.False(ClipboardSyncService.ClearsClipboard(Hash(pinned), gone));
            Assert.True(ClipboardSyncService.ClearsClipboard(Hash(plain), gone));
            Assert.False(ClipboardSyncService.ClearsClipboard(Hash("没删过的"), gone));

            Assert.False(ClipHistory.RemoveUnpinned(stale));
            Assert.True(Of(pinned).Pinned);
        }
        finally
        {
            ClipHistory.ApplyPins(doc.Unpin(pinned, deleted: true, T0 + 2));
        }
        Assert.False(ClipHistory.Contains(Hash(pinned)));
    }
}
