package org.fcitx.fcitx5.android.ifboard.clipsync

/**
 * 没发出去的最新一条：连上以后补发。三端规则一样（电脑 ClipOutbox.cs、iPhone ClipSyncOutbox.swift）：
 * 只留最新一条；编号和时间不变；太旧的、或者已经有更新内容的不再发，免得盖掉别的设备。
 */
internal class ClipOutbox<T>(
    private val ts: (T) -> Long,
    private val maxAgeMs: Long = 30 * 60_000L
) {
    private var pending: T? = null
    private var fails = 0
    private var nextMs = 0L

    val isEmpty: Boolean @Synchronized get() = pending == null

    /**
     * 发送失败时放进来，返回多久以后再试；没留下时返回 null。
     * [newestTs] = 本机剪贴板上最新一条的时间：发送途中又有了更新的内容，这条就不留了
     */
    @Synchronized
    fun put(item: T, newestTs: Long, nowMs: Long): Long? {
        if (ts(item) < newestTs) return null
        val old = pending
        if (old != null && ts(old) > ts(item)) return null
        fails = if (old != null && ts(old) == ts(item)) fails + 1 else 0
        pending = item
        val wait = RETRY_MS shl fails.coerceAtMost(3)
        nextMs = nowMs + wait
        return wait
    }

    /** 现在该补发的那条；[due] = 只在到了重试时间时才给（刚连上时不用等） */
    @Synchronized
    fun take(newestTs: Long, nowMs: Long, due: Boolean = false): T? {
        val p = pending ?: return null
        if (ts(p) < newestTs || nowMs - ts(p) > maxAgeMs) {
            pending = null
            return null
        }
        // 手机时间往回调过时，不能一直等下去
        return if (due && nowMs < nextMs && nextMs - nowMs <= RETRY_MS * 8) null else p
    }

    /** 这条或更新的一条送到了 */
    @Synchronized
    fun delivered(item: T) {
        if (pending?.let { ts(it) <= ts(item) } == true) pending = null
    }

    /** 用户删掉了的不再补发 */
    @Synchronized
    fun dropIf(gone: (T) -> Boolean) {
        if (pending?.let(gone) == true) pending = null
    }

    @Synchronized
    fun clear() {
        pending = null
    }

    private companion object {
        /** 15、30、60、120 秒 */
        const val RETRY_MS = 15_000L
    }
}
