namespace IfboardWin.Services;

/// <summary>
/// 没发出去的最新一条：连上以后补发。三端规则一样（安卓 ClipOutbox.kt、iPhone ClipSyncOutbox.swift）：
/// 只留最新一条；编号和时间不变；太旧的、或者已经有更新内容的不再发，免得盖掉别的设备。
/// </summary>
public sealed class ClipOutbox<T>(Func<T, long> ts, long maxAgeMs = 30 * 60_000) where T : class
{
    /// <summary>15、30、60、120 秒</summary>
    private const long RetryMs = 15_000;

    private readonly object _lock = new();
    private T? _pending;
    private int _fails;
    private long _nextMs;

    public bool IsEmpty { get { lock (_lock) return _pending == null; } }

    /// <summary>
    /// 发送失败时放进来，返回多少毫秒以后再试；没留下时返回 null。
    /// newestTs = 本机剪贴板上最新一条的时间：发送途中又有了更新的内容，这条就不留了
    /// </summary>
    public long? Put(T item, long newestTs, long nowMs)
    {
        lock (_lock)
        {
            if (ts(item) < newestTs) return null;
            if (_pending != null && ts(_pending) > ts(item)) return null;
            _fails = _pending != null && ts(_pending) == ts(item) ? _fails + 1 : 0;
            _pending = item;
            var wait = RetryMs << Math.Min(_fails, 3);
            _nextMs = nowMs + wait;
            return wait;
        }
    }

    /// <summary>现在该补发的那条；due = 只在到了重试时间时才给（刚连上时不用等）</summary>
    public T? Take(long newestTs, long nowMs, bool due = false)
    {
        lock (_lock)
        {
            if (_pending == null) return null;
            if (ts(_pending) < newestTs || nowMs - ts(_pending) > maxAgeMs)
            {
                _pending = null;
                return null;
            }
            // 电脑时间往回调过时，不能一直等下去
            return due && nowMs < _nextMs && _nextMs - nowMs <= RetryMs * 8 ? null : _pending;
        }
    }

    /// <summary>用户删掉了的不再补发</summary>
    public void DropIf(Func<T, bool> gone)
    {
        lock (_lock)
            if (_pending != null && gone(_pending)) _pending = null;
    }

    /// <summary>这条或更新的一条送到了</summary>
    public void Delivered(T item)
    {
        lock (_lock)
            if (_pending != null && ts(_pending) <= ts(item)) _pending = null;
    }
}

/// <summary>按顺序数 ping 和 pong：等到自己那个 ping 的 pong，就说明它前面发的内容也到了</summary>
public sealed class PongWaiter
{
    private readonly object _lock = new();
    private readonly List<(long N, TaskCompletionSource<bool> Done)> _waiting = [];
    private long _pings, _pongs;
    private bool _gone;

    /// <summary>发 ping 之前调用（和发送在同一把锁里，顺序才对得上）</summary>
    public Task<bool> Expect()
    {
        lock (_lock)
        {
            if (_gone) return Task.FromResult(false);
            var done = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            _waiting.Add((++_pings, done));
            return done.Task;
        }
    }

    public void Pong()
    {
        lock (_lock)
        {
            _pongs++;
            foreach (var w in _waiting.Where(w => w.N <= _pongs)) w.Done.TrySetResult(true);
            _waiting.RemoveAll(w => w.N <= _pongs);
        }
    }

    public void Gone()
    {
        lock (_lock)
        {
            _gone = true;
            foreach (var w in _waiting) w.Done.TrySetResult(false);
            _waiting.Clear();
        }
    }
}
