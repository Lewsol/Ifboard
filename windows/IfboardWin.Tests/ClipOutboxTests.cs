using IfboardWin.Services;
using Xunit;

namespace IfboardWin.Tests;

public class ClipOutboxTests
{
    private sealed record Item(string Id, long Ts);

    private const long T0 = 1_765_000_000_000;
    private readonly ClipOutbox<Item> _box = new(i => i.Ts);

    [Fact]
    public void FailedCopyIsStillThereAfterReconnect()
    {
        var a = new Item("a", T0);
        _box.Put(a, T0, T0 + 100);
        Assert.Same(a, _box.Take(T0, T0 + 60_000)); // 同一个对象：编号和时间都不变
        _box.Delivered(a);
        Assert.Null(_box.Take(T0, T0 + 60_000));
    }

    [Fact]
    public void OnlyTheNewestCopyIsKept()
    {
        var a = new Item("a", T0);
        var b = new Item("b", T0 + 1_000);
        _box.Put(a, T0, T0);
        _box.Put(b, b.Ts, b.Ts);
        _box.Put(a, b.Ts, T0 + 5_000); // 旧的那条很晚才报失败
        Assert.Same(b, _box.Take(b.Ts, T0 + 5_000));
        _box.Delivered(a); // 旧的那条很晚才送到，新的还要接着发
        Assert.Same(b, _box.Take(b.Ts, T0 + 5_000));
    }

    [Fact]
    public void NothingNewerGetsOverwritten()
    {
        var a = new Item("a", T0);
        _box.Put(a, T0, T0);
        Assert.Null(_box.Take(T0 + 1, T0 + 1_000));
        Assert.True(_box.IsEmpty);
        _box.Put(a, T0 + 1, T0 + 1_000);
        Assert.True(_box.IsEmpty);
    }

    [Fact]
    public void TooOldIsDropped()
    {
        var a = new Item("a", T0);
        _box.Put(a, T0, T0);
        Assert.Same(a, _box.Take(T0, T0 + 30 * 60_000));
        Assert.Null(_box.Take(T0, T0 + 30 * 60_000 + 1));
    }

    [Fact]
    public void RetriesSlowDown()
    {
        var a = new Item("a", T0);
        var now = T0;
        foreach (var wait in new long[] { 15_000, 30_000, 60_000, 120_000, 120_000 })
        {
            _box.Put(a, T0, now);
            Assert.Null(_box.Take(T0, now + wait - 1, due: true));
            Assert.Same(a, _box.Take(T0, now + wait, due: true));
            Assert.Same(a, _box.Take(T0, now)); // 刚连上时不用等
            now += wait;
        }
        Assert.Same(a, _box.Take(T0, T0 - 3_600_000, due: true)); // 时间往回调过
    }

    [Fact]
    public async Task EachPingWaitsForItsOwnPong()
    {
        var w = new PongWaiter();
        var keepAlive = w.Expect();
        var clip = w.Expect();
        w.Pong();
        Assert.True(await keepAlive);
        Assert.False(clip.IsCompleted); // 前一个 ping 的 pong 不算数
        w.Pong();
        Assert.True(await clip);
        var lost = w.Expect();
        w.Gone();
        Assert.False(await lost);
        Assert.False(await w.Expect());
    }
}
