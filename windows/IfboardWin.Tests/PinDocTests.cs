using System.IO;
using IfboardWin.Services;
using Xunit;

namespace IfboardWin.Tests;

public class PinDocTests
{
    /// <summary>和安卓、iOS 测试里的向量一样</summary>
    [Fact]
    public void SameFormatOnEveryPlatform()
    {
        Assert.Equal("670d9743542cae3ea7ebe36af56bd536", PinDoc.Key("你好"));
        var doc = new PinDoc(new Dictionary<string, PinDoc.Record>
        {
            [PinDoc.Key("你好")] = new("你好", true, false, 1000),
            [PinDoc.Key("abc")] = new(null, false, true, 2000)
        });
        Assert.Equal("f30b90f743c7ea3b", doc.Digest);
        Assert.Equal(doc.Digest, PinDoc.Decode(doc.Encode())!.Digest);
    }

    [Fact]
    public void FailedDigestKeepsOtherHelloFields()
    {
        var pins = new PinSync.LanPins();
        Assert.False(pins.TryCompute<string>(() => throw new DllNotFoundException(), out var digest));
        var hello = ClipMessage.Of("hello", [new("pins", digest), new("hist", 1), new("ver", 2)]);
        var received = ClipMessage.Decode(hello.Encode())!;
        Assert.Null(received.Str("pins"));
        Assert.Equal(1, received.Long("hist"));
        Assert.Equal(2, received.Long("ver"));

        pins.PeerDigest = "peer";
        Assert.False(pins.CanSend);
        Assert.False(pins.TryCompute<bool>(() => throw new Exception("本次连接不应再合并"), out _));
    }

    [Fact]
    public void FailedMergeOnlyStopsPinsUntilReconnect()
    {
        var pins = new PinSync.LanPins { PeerDigest = "peer" };
        Assert.True(pins.TryCompute(() => false, out var changed));
        Assert.False(changed);
        Assert.True(pins.CanSend);

        Assert.False(pins.TryCompute<bool>(() => throw new InvalidDataException(), out _));
        Assert.False(pins.CanSend);
        var next = new PinSync.LanPins { PeerDigest = "peer" };
        Assert.Throws<OperationCanceledException>(() => next.TryCompute<bool>(() => throw new OperationCanceledException(), out _));
        Assert.True(next.CanSend);
    }

    [Fact]
    public void NewerChangeWinsBothWays()
    {
        var a = new PinDoc().Pin("x", 100);
        var b = a.Unpin("x", true, 150);
        Assert.Empty(PinDoc.Merge(a, b, 200).Live);
        Assert.Empty(PinDoc.Merge(b, a, 200).Live);
        Assert.Equal("x", Assert.Single(PinDoc.Merge(b, b.Pin("x", 10), 200).Live).Text);
        Assert.Empty(PinDoc.Merge(b, new PinDoc(), 150 + PinDoc.TombstoneMs).Items);
    }

    [Fact]
    public void OfflineReplayAndEncryptedRestart()
    {
        static PinDoc Doc(string name) => PinDoc.Decode(File.ReadAllBytes(Path.Combine(AppContext.BaseDirectory, "pins", name + ".json")))!;
        var before = Doc("v1");
        var offline = Doc("offline");
        var expected = Doc("merged");
        Assert.Equal("f30b90f743c7ea3b", before.Digest);
        Assert.Equal("e3b0c44298fc1c14", new PinDoc().Digest);

        var packet = ClipMessage.Of("pins", body: offline.Encode()).Encode();
        var received = PinDoc.Decode(ClipMessage.Decode(packet)!.Body)!;
        var merged = PinDoc.Merge(before, received, 5000);
        Assert.Equal(expected.Items, merged.Items);
        Assert.Equal(expected.Items, PinDoc.Merge(received, before, 5000).Items);

        var dir = Directory.CreateTempSubdirectory("ifb-pins");
        try
        {
            var path = Path.Combine(dir.CreateSubdirectory("_pins").FullName, "pins.dat");
            var key = Enumerable.Range(0, 32).Select(i => (byte)i).ToArray();
            File.WriteAllBytes(path, ClipSyncCrypto.Seal(key, merged.Encode()));
            var restored = PinDoc.Decode(ClipSyncCrypto.Open(key, File.ReadAllBytes(path)))!;
            Assert.Equal(expected.Items, PinDoc.Merge(restored, offline, 6000).Items);
            Assert.Equal(expected.Digest, restored.Digest);
            Assert.Equal(2001L, PinDoc.Merge(before, restored.Pin("abc", 1), 6000).Items[PinDoc.Key("abc")].Ts);
        }
        finally
        {
            dir.Delete(true);
        }
    }

    [Fact]
    public void TiedTombstonesKeepLeftAndExpireAfterConflictResolution()
    {
        var old = new PinDoc().Pin("x", 10);
        var a = old.Unpin("x", false, 20);
        var b = old.Unpin("x", true, 20);
        var tied = new PinDoc().Pin("x", 20);
        foreach (var (left, right) in new[] { (a, b), (b, a) })
        {
            Assert.Equal(left.Items, PinDoc.Merge(left, right, 30).Items);
            Assert.Equal(tied.Items, PinDoc.Merge(left, tied, 30).Items);
            Assert.Equal(tied.Items, PinDoc.Merge(tied, left, 30).Items);
            Assert.Equal(left.Items, PinDoc.Merge(left, old, PinDoc.TombstoneMs + 19).Items);
            Assert.Empty(PinDoc.Merge(left, old, PinDoc.TombstoneMs + 20).Items);
        }
    }

    [Fact]
    public void LimitsApplyOnlyToNewLocalRecords()
    {
        var text = string.Concat(Enumerable.Repeat("🙂", PinDoc.MaxTextBytes / 4));
        Assert.True(PinDoc.Syncable(text));
        Assert.False(PinDoc.Syncable(text + "a"));

        var entries = Enumerable.Range(0, 499).ToDictionary(i => i.ToString(), _ => new PinDoc.Record("x", true, false, 1));
        var full = new PinDoc(entries).Pin("第 500 条", 2);
        Assert.Equal(500, full.Live.Count());
        Assert.Same(full, full.Pin("第 501 条", 3));

        var extended = new Dictionary<string, PinDoc.Record>(full.Items) { ["extra"] = new(text + "a", true, false, 1) };
        var decoded = PinDoc.Decode(new PinDoc(extended).Encode())!;
        var result = PinDoc.Merge(decoded, new PinDoc(), 5);
        Assert.Equal(extended, result.Items);
        Assert.Same(decoded.Items["extra"], result.Items["extra"]);
    }

    [Fact]
    public void BadDataIsRefused()
    {
        Assert.Null(PinDoc.Decode("oops"u8.ToArray()));
        Assert.Empty(PinDoc.Decode(new PinDoc().Encode())!.Items);
        Assert.NotEqual(0, IfboardCore.MergePins([1], 1, 0, out _));
        Assert.NotEqual(0, IfboardCore.PinsDigest([1], 1, out _));
        Assert.Empty(PinDoc.Decode("""{"v":1,"items":{"k":{"p":true,"ts":1}}}"""u8.ToArray())!.Items);
    }
}
