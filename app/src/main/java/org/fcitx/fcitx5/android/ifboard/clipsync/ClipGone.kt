package org.fcitx.fcitx5.android.ifboard.clipsync

/**
 * 「粘贴并删除」删掉的内容：记着它们的哈希，别的设备也跟着删，晚到的补发也不再收。
 * 电脑端 ClipGone.cs 规则一样。只记哈希和时间，不记内容；一天后忘掉。
 *
 * 传输写法：`哈希前 32 位:删除时间`，多条用逗号隔开，放在 op 为 gone 的消息头里，
 * 也顺带放进握手和其他剪贴板消息，这样当时没联网的设备连上以后也会删。旧版不认，会忽略。
 */
internal class ClipGone(
    saved: String? = null,
    now: Long = System.currentTimeMillis(),
    private val onChanged: (String) -> Unit = {}
) {
    class Entry(val hash: String, val ts: Long)

    private val items = LinkedHashMap<String, Long>()

    init {
        parse(saved).forEach { items[it.hash] = it.ts }
        prune(now)
    }

    /** 本机删的；[ts] 要不早于内容自己的时间。返回记下的时间 */
    fun add(hashes: Collection<String>, ts: Long, now: Long): List<Entry> =
        merge(hashes.map { Entry(key(it), ts) }, now)

    /** 别的设备删的；返回里面以前没见过的（要照着删、照着转发的） */
    fun merge(text: String?, now: Long): List<Entry> = merge(parse(text), now)

    @Synchronized
    private fun merge(list: List<Entry>, now: Long): List<Entry> {
        val fresh = list.filter { it.ts > now - KEEP_MS && it.ts > (items[it.hash] ?: 0L) }
        if (fresh.isEmpty()) return fresh
        fresh.forEach {
            items.remove(it.hash)
            items[it.hash] = it.ts
        }
        prune(now)
        onChanged(encode())
        return fresh
    }

    /** 这条内容是不是删掉之前的那次复制：是就不收、不补发 */
    @Synchronized
    fun covers(hash: String, ts: Long): Boolean = ts <= (items[key(hash)] ?: return false)

    /** 删掉以后又复制了同样的内容：时间要比删除的时间晚，别的设备才会收 */
    @Synchronized
    fun tsForCopy(hash: String, now: Long): Long = maxOf(now, (items[key(hash)] ?: 0L) + 1)

    @Synchronized
    fun encode(): String = items.entries.joinToString(",") { "${it.key}:${it.value}" }

    private fun prune(now: Long) {
        items.entries.removeAll { it.value <= now - KEEP_MS }
        while (items.size > MAX) items.remove(items.keys.first())
    }

    companion object {
        const val KEEP_MS = 24 * 60 * 60_000L
        const val MAX = 40
        private const val KEY_LEN = 32
        private val HEX = Regex("[0-9a-f]{$KEY_LEN}")

        fun key(hash: String) = hash.lowercase().take(KEY_LEN)

        fun parse(text: String?, max: Int = MAX): List<Entry> = text.orEmpty().split(',').mapNotNull { part ->
            val hash = part.substringBefore(':')
            val ts = part.substringAfter(':', "").toLongOrNull() ?: return@mapNotNull null
            if (HEX.matches(hash) && ts > 0) Entry(hash, ts) else null
        }.takeLast(max)
    }
}

/**
 * 每条文字最近一次在设备之间传的时间（发送方的钟）。判断「是不是删除以前复制的」要用它：
 * 历史里记的是这台设备自己的钟，各台的钟差几分钟，就会删不掉，或者把刚复制的也删了。
 * 只记哈希和时间，不记内容
 */
internal class ClipStamps(saved: String? = null, private val onChanged: (String) -> Unit = {}) {
    private val items = LinkedHashMap<String, Long>()

    init {
        ClipGone.parse(saved, MAX).forEach { items[it.hash] = it.ts }
    }

    /** 发出或收到了一条；[hashes] 是同一条内容的几种写法。晚到的旧消息不会把时间改早 */
    @Synchronized
    fun note(hashes: Collection<String>, ts: Long) {
        if (ts <= 0) return
        hashes.map { ClipGone.key(it) }.forEach { k -> items[k] = maxOf(ts, items.remove(k) ?: 0L) }
        while (items.size > MAX) items.remove(items.keys.first())
        save()
    }

    /** 又复制了一次，但没有发给别的设备（同步关着）：以本机的时间为准 */
    @Synchronized
    fun forget(hashes: Collection<String>) {
        if (items.keys.removeAll(hashes.map { ClipGone.key(it) }.toSet())) save()
    }

    /** 没传过返回 null */
    @Synchronized
    fun of(hashes: Collection<String>): Long? = hashes.mapNotNull { items[ClipGone.key(it)] }.maxOrNull()

    /** [gone] 说的删除管不管这条；[copiedAt] 是本机记的复制时间，没传过的内容才看它 */
    fun erased(hashes: Collection<String>, copiedAt: Long, gone: List<ClipGone.Entry>): Boolean {
        val keys = hashes.map { ClipGone.key(it) }
        val at = gone.filter { it.hash in keys }.maxOfOrNull { it.ts } ?: return false
        return (of(hashes) ?: copiedAt) <= at
    }

    private fun save() = onChanged(items.entries.joinToString(",") { "${it.key}:${it.value}" })

    companion object {
        /** 更早的内容，本机记的时间已经差得够远，不会认错 */
        const val MAX = 80
    }
}
