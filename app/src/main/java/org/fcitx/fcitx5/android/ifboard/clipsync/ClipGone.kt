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
        /** 历史记录的时间是各台设备自己的钟，差一点也要删得掉 */
        const val CLOCK_SLACK_MS = 2 * 60_000L
        private const val KEY_LEN = 32
        private val HEX = Regex("[0-9a-f]{$KEY_LEN}")

        fun key(hash: String) = hash.lowercase().take(KEY_LEN)

        fun parse(text: String?): List<Entry> = text.orEmpty().split(',').mapNotNull { part ->
            val hash = part.substringBefore(':')
            val ts = part.substringAfter(':', "").toLongOrNull() ?: return@mapNotNull null
            if (HEX.matches(hash) && ts > 0) Entry(hash, ts) else null
        }.takeLast(MAX)
    }
}
