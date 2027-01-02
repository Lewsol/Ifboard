/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 英文键盘的自学习新词与个人补全词条。
 *
 *  · 英文键盘打出的词（词典里没有的也算，比如 Ifboard）记进 <Rime 用户目录>/ifb_learn_en.txt；
 *    打过两次以上，下次打出前几个字母就出现在候选里，也不再被自动纠错改掉。
 *  · Rime 的 ifb_learn.lua 会把这个文件并进它的用户库 ifb_learn.userdb，跟着词库同步到别的设备；
 *    反过来，别的设备学到的词随同步快照（sync/<设备>/ifb_learn.userdb.txt）回来，这里一起拿来补全。
 *  · 个人补全词条 ifb_completions.txt（和 Rime 共用，随设置同步）：每行一条，或「缩写<Tab>内容」。
 */
package org.fcitx.fcitx5.android.ifboard

import android.content.Context
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

object WordLearner {

    const val LEARN_FILE = "ifb_learn_en.txt"
    const val CLEAR_FILE = "ifb_learn_clear.txt"
    private const val SNAPSHOT = "ifb_learn.userdb.txt"
    const val MANUAL_FILE = "ifb_completions.txt"
    const val BLOCK_FILE = "ifb_learn_block.txt"
    private const val MIN_SHOW = 2
    private const val MIN_PREFIX = 2
    private const val MIN_PREFIX_MANUAL = 4
    private const val CASE_WEIGHT = 4
    private const val MAX_WORDS = 3000
    private const val TRIM_HYSTERESIS = 200
    private const val MAX_REMOTE_WORDS = 10_000
    private const val RELOAD_COOLDOWN_MS = 30_000L
    private val COUNT_REGEX = Regex("c=(-?\\d+)")

    const val MANUAL_HEADER =
        "# Ifboard 个人补全词条（安卓与电脑共用，随设置同步）\n" +
            "# 每行一条，打到前 4 个字母就会出现在候选里，例如邮箱地址。\n" +
            "# 也可以写「缩写 = 内容」（或用 Tab 隔开），打出缩写就提示内容，例如：\n" +
            "# mail = someone@example.com\n"

    const val BLOCK_HEADER =
        "# Ifboard 已屏蔽的词（安卓与电脑共用，随设置同步）\n" +
            "# 每行一个词（不区分大小写），列入后不再出现在候选里，也不会再重新学习。\n"

    /**
     * 用户把词表删空时写上的一行。没有它就分不清「故意清空」和「新装、还没有词」：
     * 前者要同步给别的设备，后者要从云端拿回来。电脑端 LearnLua.ClearedMark 与此一致。
     */
    const val CLEARED_MARK = "# （已清空）"

    /** 读改写补全词条和屏蔽表时都要拿着它：页面上的编辑和后台同步不能互相盖掉 */
    internal val fileLock = Any()

    data class LearnedWord(
        val word: String,
        val count: Int,
        val fromLocal: Boolean,
        val fromSync: Boolean
    )

    private class Entry(var word: String, var count: Int, var last: Long, val version: Long)
    private const val MAX_VERSION = 9007199254740991L

    /** 清除只淘汰这个版本以前的计数。手动词条、屏蔽和重新学到的词都不受影响。 */
    private fun parseClears(text: String): Map<String, Long> {
        val out = HashMap<String, Long>()
        for (line in text.removePrefix("\uFEFF").lineSequence()) {
            val key = line.substringBefore('\t')
            if (!learnable(key) || key != key.lowercase()) continue
            val value = line.substringAfter('\t', "")
            if (value.any { it !in '0'..'9' }) continue
            val version = value.toLongOrNull() ?: continue
            if (version in 1 until MAX_VERSION) out.merge(key, version, ::maxOf)
        }
        return out
    }

    private fun encodeClears(data: Map<String, Long>) =
        data.toSortedMap().entries.joinToString("") { "${it.key}\t${it.value}\n" }

    internal fun mergeClears(a: String, b: String) =
        encodeClears(parseClears(a + "\n" + b.removePrefix("\uFEFF")))

    private fun readClears(d: File): Map<String, Long> =
        File(d, CLEAR_FILE).takeIf { it.isFile }?.let { parseClears(it.readText()) }.orEmpty()

    private class Manual(val trigger: String, val value: String, val alias: Boolean)
    internal class Cand(val key: String, val word: String, val count: Int)

    private val local = HashMap<String, Entry>()        // 键：小写
    @Volatile private var known = ConcurrentHashMap<String, Cand>()
    @Volatile internal var clears: Map<String, Long> = emptyMap()
        private set
    @Volatile private var chinese: Map<String, Float> = emptyMap()
    private val revision = AtomicLong()
    internal val personalRevision get() = revision.get()
    @Volatile private var prefixBuckets = ConcurrentHashMap<String, List<Cand>>()
    @Volatile private var remote: Map<String, Pair<String, Int>> = emptyMap()
    @Volatile private var manual: List<Manual> = emptyList()
    @Volatile private var blocked: Set<String> = emptySet()
    @Volatile private var adjusted: Set<String> = emptySet()
    private var blockObserver: FileObserver? = null
    @Volatile private var loaded = false
    private var dir: File? = null
    private var manualStamp = 0L
    private var remoteStamp = 0L
    private var blockStamp = 0L
    @Volatile private var lastAsyncReloadMs = 0L
    private val asyncReloadPending = AtomicBoolean(false)

    private val thread by lazy { HandlerThread("ifb-learn").apply { start() } }
    private val handlerLazy = lazy { Handler(thread.looper) }
    private val handler by handlerLazy
    private var dirty = false
    private val saveTask = Runnable { save() }

    fun rimeDir(ctx: Context) = File(ctx.getExternalFilesDir(null), "data/rime")

    fun prepare(ctx: Context) {
        if (loaded) return
        val d = rimeDir(ctx)
        val app = ctx.applicationContext
        handler.post {
            if (loaded) return@post
            dir = d
            // 长按忘记和 Ctrl+Delete 由 Rime 的 Lua 直接写文件，中文输入不会触发英文补全的定期重读。
            runCatching { watchBlocked(d) }.onFailure { Timber.w(it, "Cannot watch blocked words") }
            runCatching { load(d) }.onFailure { Timber.w(it, "WordLearner load failed") }
            loaded = true
            runCatching { ChineseUserDict.ownDir(app)?.let(::reloadChinese) }
        }
    }

    private fun load(d: File) = synchronized(fileLock) {
        clears = readClears(d)
        val parsedLocal = readLocalEntriesFromDisk(d, clears)
        reloadManual(d, force = true)
        reloadBlocked(d, force = true)
        reloadOrder(d)
        reloadRemoteNoRebuild(d, force = true)
        synchronized(local) {
            local.clear()
            local.putAll(parsedLocal)
            dirty = false
            rebuildPrefixBucketsLocked()
        }
        lastAsyncReloadMs = System.currentTimeMillis()
    }

    private fun rebuildPrefixBucketsLocked() {
        val merged = HashMap<String, Cand>(local.size + remote.size)
        local.forEach { (k, e) ->
            merged[k] = Cand(k, e.word, e.count)
        }
        remote.forEach { (k, v) ->
            merged[k] = mergeRemote(k, merged[k], v)
        }
        known = ConcurrentHashMap(merged)
        val grouped = HashMap<String, ArrayList<Cand>>()
        merged.values.forEach { cand ->
            if (cand.count >= MIN_SHOW && cand.key.length >= 4) {
                grouped.getOrPut(cand.key.substring(0, 3)) { ArrayList() }.add(cand)
            }
        }
        val next = ConcurrentHashMap<String, List<Cand>>(grouped.size)
        grouped.forEach { (prefix, list) ->
            if (list.size > 1) list.sortByDescending { it.count }
            next[prefix] = list
        }
        prefixBuckets = next
        revision.incrementAndGet()
    }

    private fun updateSingleBucketLocked(key: String) {
        val entry = local.getValue(key)
        val here = Cand(key, entry.word, entry.count)
        val cand = remote[key]?.let { mergeRemote(key, here, it) } ?: here
        val old = known.put(key, cand)
        if (cand.count < MIN_SHOW) return
        if (key.length >= 4) {
            val prefix = key.substring(0, 3)
            val list = prefixBuckets[prefix].orEmpty().filterNot { it.key == key } + cand
            prefixBuckets[prefix] = list.sortedByDescending { it.count }
        }
        if (old?.word != cand.word || old.count != cand.count) revision.incrementAndGet()
    }

    private fun mergeRemote(key: String, local: Cand?, remote: Pair<String, Int>): Cand =
        if (local == null) Cand(key, remote.first, remote.second)
        else Cand(key, preferredForm(mapOf(local.word to local.count, remote.first to remote.second)), maxOf(local.count, remote.second))

    /**
     * 同一个词的几种大小写里该显示哪一种。特意打出来的大写（Ifboard、iPhone）更能说明它本来的写法，
     * 随手打的小写再多也常常只是图快，所以大写的次数只要有小写的四分之一就用大写。
     */
    internal fun preferredForm(forms: Map<String, Int>): String {
        val (upper, lower) = forms.entries.partition { e -> e.key.any { it.isUpperCase() } }
        val best = compareBy<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key }
        val u = upper.maxWithOrNull(best)
        val l = lower.maxWithOrNull(best)
        return when {
            u == null -> l!!.key
            l == null -> u.key
            u.value.toLong() * CASE_WEIGHT >= l.value -> u.key
            else -> l.key
        }
    }

    internal fun parseBlocked(text: String): Set<String> = text.removePrefix("\uFEFF").lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { it.lowercase() }
        .toHashSet()

    @Suppress("DEPRECATION") // File 构造函数从 API 29 才有
    private fun watchBlocked(d: File) {
        val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.DELETE
        blockObserver = object : FileObserver(d.path, mask) {
            override fun onEvent(event: Int, path: String?) {
                if (path == CLEAR_FILE) handler.post { reloadClears(d) }
                if (path == BLOCK_FILE) handler.post { reloadBlocked(d, force = true) }
                if (path == CandidateOrder.FILE) handler.post { reloadOrder(d) }
                if (path == MANUAL_FILE) handler.post { reloadManual(d, force = true) }
            }
        }.also { it.startWatching() }
    }

    /** 纠错和滑行每次按键都可能查表，只读内存。 */
    internal fun isBlocked(word: String): Boolean {
        val words = blocked
        return words.isNotEmpty() && word.lowercase() in words
    }

    /** 与英文补全、滑行、触点纠错、联想共用，始终先应用用户的屏蔽选择。 */
    internal fun preferred(word: String): String? {
        if (!loaded || word.isEmpty()) return null
        val key = word.lowercase()
        if (key in blocked) return null
        manual.firstOrNull { !it.alias && it.trigger == key }?.let { return it.value }
        return known[key]?.takeIf { it.count >= MIN_SHOW }?.word
    }

    /** 只把能按字母输入的单词交给滑行和逐键纠错，不拆邮箱、数字串、长短语或多行模板。 */
    internal fun letterWords(): Collection<Cand> {
        val words = HashMap<String, Cand>()
        for (m in manual) {
            if (m.alias) continue
            val key = m.trigger
            if (key.length in 3..32 && key.all { it in 'a'..'z' } && key !in blocked)
                words.putIfAbsent(key, Cand(key, m.value, 8))
        }
        for ((key, c) in known) {
            if (c.count >= MIN_SHOW && key.all { it in 'a'..'z' } && key !in blocked)
                words.putIfAbsent(key, c)
        }
        return words.values
    }

    internal fun clearVersion(word: String): Long = clears[word.lowercase()] ?: 0L

    // 只读本机合并后的快照，避免在其他设备旧快照里重新捞到已清除的中文词。
    private fun reloadChinese(own: File) {
        val words = ChineseUserDict.list(own).filter { it.count >= MIN_SHOW }
        chinese = words.associate { it.text to (0.25f * it.count.coerceAtMost(8)) }
        revision.incrementAndGet()
    }

    internal fun chineseBoost(word: String): Float = chinese[word] ?: 0f

    // 有手动位置的词由引擎提供，不能被同名的纠错或滑行备选顶掉；隐藏也仅限对应方案和编码。
    internal fun adjusted(schema: String, code: String, word: String) =
        adjusted.isNotEmpty() && "$schema\t$code\t$word" in adjusted

    internal fun reloadOrder(d: File) {
        val file = File(d, CandidateOrder.FILE)
        val text = if (file.isFile) runCatching { file.readText() }.getOrNull() ?: return else ""
        adjusted = CandidateOrder.parse(text).filter { it.position != 0 }.mapTo(HashSet()) { it.key }
    }

    private fun reloadBlocked(d: File, force: Boolean) {
        val f = File(d, BLOCK_FILE)
        val stamp = if (f.isFile) (f.lastModified() xor f.length()) else 0L
        if (!force && stamp == blockStamp) return
        blockStamp = stamp
        blocked = if (f.isFile) parseBlocked(runCatching { f.readText() }.getOrDefault("")) else emptySet()
        revision.incrementAndGet()
    }

    // 混进文件长度：同一秒里改了两次时，只看修改时间会漏掉第二次
    private fun manualStampOf(f: File) = if (f.isFile) f.lastModified() xor f.length() else 0L

    /** 同步把词表换成新内容后马上重读，不等 30 秒一次的检查 */
    internal fun onSynced(file: File) {
        val d = dir ?: return
        val parent = file.parentFile ?: return
        val snapshot = file.name == SNAPSHOT && parent.parentFile?.let { sameDir(it, File(d, "sync")) } == true
        if (!loaded || (!snapshot && !sameDir(d, parent))) return
        val refresh = Runnable {
            if (d != dir) return@Runnable
            when (file.name) {
                MANUAL_FILE -> reloadManual(d, force = true)
                BLOCK_FILE -> reloadBlocked(d, force = true)
                CLEAR_FILE -> reloadClears(d)
                SNAPSHOT -> {
                    reloadRemote(d, force = true)
                    reloadChinese(parent)
                }
                CandidateOrder.FILE -> reloadOrder(d)
            }
        }
        if (handlerLazy.isInitialized()) handler.post(refresh) else refresh.run()
    }

    private fun reloadClears(d: File) = synchronized(fileLock) {
        if (d != dir && dir?.let { sameDir(it, d) } != true) return@synchronized
        val updated = readClears(d)
        if (updated == clears) return@synchronized
        clears = updated
        val remaining = synchronized(local) {
            val changed = local.entries.removeAll { (key, e) -> e.version != (updated[key] ?: 0L) }
            if (changed) local.values.toList() else null
        }
        if (remaining != null) writeLocalEntriesToDisk(d, remaining)
        reloadRemote(d, force = true)
    }

    private fun reloadManual(d: File, force: Boolean) {
        val f = File(d, MANUAL_FILE)
        val stamp = manualStampOf(f)
        if (!force && stamp == manualStamp) return
        manualStamp = stamp
        manual = parseManual(if (f.isFile) f.readText() else "")
        revision.incrementAndGet()
    }

    private fun parseManual(text: String): List<Manual> = text.removePrefix("\uFEFF").lineSequence().mapNotNull { raw ->
        val s = raw.trim()
        if (s.isEmpty() || s.startsWith("#")) return@mapNotNull null
        // 「缩写<Tab>内容」或「缩写 = 内容」（手机上不好打 Tab）
        val tab = s.indexOf('\t').takeIf { it > 0 }
        val eq = if (tab == null) s.indexOf(" = ").takeIf { it > 0 } else null
        val cut = tab ?: eq
        if (cut != null) {
            val trig = s.substring(0, cut).trim()
            val value = s.substring(cut + (if (tab != null) 1 else 3)).trim()
            if (trig.isEmpty() || value.isEmpty()) null
            else Manual(trig.lowercase(), CompletionsStore.decodeValue(value), true)
        } else CompletionsStore.decodeValue(s).let { Manual(it.lowercase(), it, false) }
    }.toList()

    /** 其他设备学到的词：Rime 同步快照里的 ifb_learn.userdb.txt（格式：编码 \t词\tc=次数 …） */
    private fun reloadRemoteNoRebuild(d: File, force: Boolean): Boolean {
        val syncDir = File(d, "sync")
        val files = syncDir.listFiles()?.mapNotNull { sub ->
            File(sub, SNAPSHOT).takeIf { it.isFile }
        }.orEmpty()
        val stamp = files.sumOf { it.lastModified() xor it.length() }
        if (!force && stamp == remoteStamp) return false
        remoteStamp = stamp
        remote = parseSyncSnapshots(files, clears)
        return true
    }

    private fun reloadRemote(d: File, force: Boolean) = synchronized(fileLock) {
        if (reloadRemoteNoRebuild(d, force)) {
            synchronized(local) { rebuildPrefixBucketsLocked() }
        }
    }

    private fun parseSyncSnapshots(files: List<File>, versions: Map<String, Long>): HashMap<String, Pair<String, Int>> {
        val forms = HashMap<String, HashMap<String, Int>>()
        files.forEach { f ->
            runCatching {
                f.forEachLine { line ->
                    if (line.startsWith("#")) return@forEachLine
                    val p = line.split('\t')
                    if (p.size < 3) return@forEachLine
                    val word = p[1]
                    if (!learnable(word)) return@forEachLine
                    val key = word.lowercase()
                    val code = p[0].trimEnd()
                    val version = versions[key] ?: 0L
                    if (code != (if (version == 0L) key else "$key~$version")) return@forEachLine
                    val c = COUNT_REGEX.find(p[2])?.groupValues?.get(1)?.toIntOrNull() ?: return@forEachLine
                    if (c <= 0) return@forEachLine
                    // 各设备的快照互相合并过，同一种写法取最大值，不能相加
                    forms.getOrPut(key) { HashMap(2) }.merge(word, c, ::maxOf)
                }
            }
        }
        val map = HashMap<String, Pair<String, Int>>(forms.size)
        forms.forEach { (key, f) ->
            val total = f.values.sumOf { it.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            map[key] = preferredForm(f) to total
        }
        if (map.size > MAX_REMOTE_WORDS) {
            val trimmed = HashMap<String, Pair<String, Int>>(MAX_REMOTE_WORDS)
            map.entries.sortedByDescending { it.value.second }.take(MAX_REMOTE_WORDS).forEach {
                trimmed[it.key] = it.value
            }
            return trimmed
        }
        return map
    }

    /**
     * 英文键盘上屏了一个词（空格 / 标点之前的那个词）。
     * @param sentenceStart 在句首：首字母大写多半是自动加的，不能当成这个词本来的写法
     */
    fun learn(word: String, sentenceStart: Boolean = false) {
        if (!learnable(word)) return
        if (word.lowercase() in blocked) return
        val version = clearVersion(word)
        handler.post {
            if (!loaded) return@post
            val added = synchronized(local) { version == clearVersion(word) && learnLocked(word, sentenceStart) }
            if (added) {
                handler.removeCallbacks(saveTask)
                handler.postDelayed(saveTask, 3000)
            }
        }
    }

    internal fun learnLocked(typed: String, sentenceStart: Boolean = false): Boolean {
        if (!learnable(typed)) return false
        val key = typed.lowercase()
        if (key in blocked) return false
        dirty = true
        val e = local[key]
        val autoCapped = sentenceStart && typed.drop(1).none { it.isUpperCase() }
        val word = if (autoCapped) e?.word ?: remote[key]?.first ?: key else typed
        if (e == null) {
            local[key] = Entry(word, 1, System.currentTimeMillis(), clearVersion(key))
        } else {
            e.count = (e.count + 1).coerceAtMost(9999)
            e.last = System.currentTimeMillis()
            // 用最近一次的写法（打成 Ifboard 后就一直显示 Ifboard）
            if (word != e.word && (word.any { it.isUpperCase() } || e.count <= 2)) e.word = word
        }
        if (local.size > MAX_WORDS + TRIM_HYSTERESIS) {
            local.entries.sortedBy { it.value.count * 1_000_000_000_000L + it.value.last / 1000 }
                .take(local.size - MAX_WORDS).forEach { local.remove(it.key) }
            rebuildPrefixBucketsLocked()
        } else {
            updateSingleBucketLocked(key)
        }
        return true
    }

    /** 输入框允许学习 / 补全吗：密码、网址、关掉了联想的输入框都不碰 */
    fun allowedFor(info: android.view.inputmethod.EditorInfo?): Boolean {
        val type = info?.inputType ?: return false
        if (info.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return false
        if (type and android.text.InputType.TYPE_MASK_CLASS != android.text.InputType.TYPE_CLASS_TEXT) return false
        if (type and android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0) return false
        return when (type and android.text.InputType.TYPE_MASK_VARIATION) {
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> false
            else -> true
        }
    }

    /** 自动纠错前问一句：这个词是不是用户自己常打的 */
    private val tokenRegex = Regex("[A-Za-z0-9][A-Za-z0-9'_@.+-]{2,63}$")

    /** 光标前这一串里有没有数字或符号：引擎不会为它组字，要靠 [completeToken] 来补全 */
    fun tokenBeforeCursor(before: CharSequence): String? =
        tokenRegex.find(before)?.value?.takeIf { t -> t.any { !it.isLetter() } }

    /** 已经上屏、含数字或符号的半个词（wang03、someone@ex）还能补全成什么 */
    fun completeToken(before: CharSequence): Pair<String, List<String>>? {
        val token = tokenBeforeCursor(before) ?: return null
        val words = complete(token)
        return if (words.isEmpty()) null else token to words
    }

    fun isKnown(word: String): Boolean = preferred(word) != null

    /** Rime 上屏后立即让英文键盘识别专名。纯小写可能是未选字的拼音，由 Lua 判断。 */
    internal fun rimeWord(text: String): String? =
        text.trim().takeIf { learnable(it) && it.any { c -> c in 'A'..'Z' } && !isBlocked(it) }

    private fun learnable(word: String): Boolean {
        if (word.length !in 3..32) return false
        if (!word[0].isLetter() || word[0].code > 0x7f) return false
        return word.all { (it.code < 0x80 && it.isLetterOrDigit()) || it == '\'' || it == '-' || it == '_' }
    }

    /** 前缀补全：个人词条在前，学到的词按次数排；不含正在打的这个词本身 */
    fun complete(prefix: String, limit: Int = 3, asyncReload: Boolean = true): List<String> {
        if (!loaded || prefix.length < MIN_PREFIX || limit <= 0) return emptyList()
        val d = dir
        if (asyncReload && d != null) {
            val now = System.currentTimeMillis()
            if (now - lastAsyncReloadMs >= RELOAD_COOLDOWN_MS && asyncReloadPending.compareAndSet(false, true)) {
                handler.post {
                    try {
                        reloadManual(d, false)
                        reloadBlocked(d, false)
                        reloadRemote(d, false)
                        lastAsyncReloadMs = System.currentTimeMillis()
                    } finally {
                        asyncReloadPending.set(false)
                    }
                }
            }
        }
        val p = prefix.lowercase()
        val out = ArrayList<String>(limit)
        val seen = HashSet<String>()
        for (m in manual) {
            val hit = if (m.alias) m.trigger == p || (p.length >= 3 && m.trigger.startsWith(p))
            else p.length >= MIN_PREFIX_MANUAL && m.trigger.length > p.length && m.trigger.startsWith(p)
            if (hit && !isBlocked(m.value) && seen.add(m.value.lowercase())) out.add(m.value)
            if (out.size >= limit) return out
        }
        if (p.length < 3) return out
        val bucket = prefixBuckets[p.substring(0, 3)] ?: return out
        val blockedNow = blocked
        for (cand in bucket) {
            if (cand.key !in blockedNow && cand.key.length > p.length && cand.key.startsWith(p)) {
                if (seen.add(cand.word.lowercase())) {
                    out.add(preferred(cand.word) ?: continue)
                    if (out.size >= limit) break
                }
            }
        }
        return out
    }

    /** 先等已排队的上屏记录处理完，再让 Rime 导出这次同步的快照。 */
    internal suspend fun flush() {
        if (!handlerLazy.isInitialized()) {
            save()
            return
        }
        suspendCancellableCoroutine<Unit> { continuation ->
            handler.post {
                handler.removeCallbacks(saveTask)
                save()
                continuation.resume(Unit)
            }
        }
    }

    private fun save() {
        synchronized(fileLock) {
            val d = dir ?: return
            if (!dirty) return
            runCatching {
                val entries = synchronized(local) { local.values.toList() }
                writeLocalEntriesToDisk(d, entries)
                dirty = false
            }.onFailure { Timber.w(it, "WordLearner save failed") }
        }
    }

    // ---------------------------------------------------------------- 个人补全词条文件

    fun manualFile(ctx: Context) = File(rimeDir(ctx), MANUAL_FILE)

    fun readManual(ctx: Context): String {
        val f = manualFile(ctx)
        return if (f.isFile) f.readText() else MANUAL_HEADER
    }

    fun writeManual(ctx: Context, text: String) {
        val f = manualFile(ctx)
        val body = text.replace("\r\n", "\n").let { if (it.endsWith("\n")) it else "$it\n" }
        SettingsSync.writeAtomically(f, body.toByteArray(Charsets.UTF_8), 0L)
        manual = parseManual(body)
        revision.incrementAndGet()
        manualStamp = manualStampOf(f)
    }

    /**
     * 把从 [before] 到 [after] 的改动并进磁盘上现在的内容：页面开着时云端同步下来的词不会被盖掉。
     * 返回写好的全文。
     */
    fun applyManualEdit(ctx: Context, before: String, after: String): String = synchronized(fileLock) {
        var merged = CompletionsStore.merge(before, after, readManual(ctx))
        // 本来有词（或早就清空过）而现在一条不剩，才算用户清空；打开页面又返回不算
        if (parseManual(before).isNotEmpty() || CompletionsStore.isCleared(before)) {
            merged = CompletionsStore.withClearedMark(merged)
        }
        writeManual(ctx, merged)
        merged
    }

    fun ensureManualPlaceholder(rimeDir: File) {
        val f = File(rimeDir, MANUAL_FILE)
        if (!f.exists()) runCatching { rimeDir.mkdirs(); f.writeText(MANUAL_HEADER) }
    }

    // ---------------------------------------------------------------- 学到的词管理 & 共享屏蔽表

    fun blockFile(ctx: Context) = File(rimeDir(ctx), BLOCK_FILE)

    fun readBlocked(rimeDir: File): Set<String> {
        val f = File(rimeDir, BLOCK_FILE)
        return if (f.isFile) parseBlocked(runCatching { f.readText() }.getOrDefault("")) else emptySet()
    }

    fun writeBlocked(rimeDir: File, words: Set<String>) {
        rimeDir.mkdirs()
        val sorted = words.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSortedSet()
        val body = buildString {
            append(BLOCK_HEADER)
            sorted.forEach { append(it).append('\n') }
            // 这里只在用户改动时写：恢复了最后一个词也要让别的设备知道
            if (sorted.isEmpty()) append(CLEARED_MARK).append('\n')
        }
        val target = File(rimeDir, BLOCK_FILE)
        SettingsSync.writeAtomically(target, body.toByteArray(Charsets.UTF_8), 0L)
        if (dir == null || sameDir(dir!!, rimeDir)) {
            blocked = sorted
            revision.incrementAndGet()
            blockStamp = target.lastModified() xor target.length()
        }
    }

    private fun sameDir(a: File, b: File): Boolean =
        runCatching { a.canonicalPath == b.canonicalPath }.getOrDefault(a.absolutePath == b.absolutePath)

    private fun readLocalEntriesFromDisk(rimeDir: File, versions: Map<String, Long>): HashMap<String, Entry> {
        val map = HashMap<String, Entry>()
        File(rimeDir, LEARN_FILE).takeIf { it.isFile }?.readLines()?.forEach { line ->
            val p = line.split('\t')
            if (p.size >= 2) {
                val w = p[0].trim()
                val c = p[1].trim().toIntOrNull() ?: return@forEach
                val key = w.lowercase()
                val version = if (p.size < 4) 0L else p[3].toLongOrNull() ?: return@forEach
                if (learnable(w) && c > 0 && version == (versions[key] ?: 0L)) {
                    map[key] = Entry(w, c, p.getOrNull(2)?.toLongOrNull() ?: 0L, version)
                }
            }
        }
        return map
    }

    private fun writeLocalEntriesToDisk(rimeDir: File, entries: Collection<Entry>) {
        rimeDir.mkdirs()
        val body = buildString {
            entries.sortedByDescending { it.count }.forEach {
                append(it.word).append('\t').append(it.count).append('\t').append(it.last)
                if (it.version > 0L) append('\t').append(it.version)
                append('\n')
            }
        }
        SettingsSync.writeAtomically(File(rimeDir, LEARN_FILE), body.toByteArray(Charsets.UTF_8), 0L)
    }

    /** 英文键盘不经过 Rime 时也能直接同步。与 Lua 导入使用同一编码、写法和绝对次数。 */
    internal fun localSnapshot(rimeDir: File): String? = synchronized(fileLock) {
        val blocked = readBlocked(rimeDir)
        val entries = readLocalEntriesFromDisk(rimeDir, readClears(rimeDir)).filterKeys { it !in blocked }
        if (entries.isEmpty()) return null
        buildString {
            append("# Rime user dictionary\n#@/db_name\tifb_learn\n#@/db_type\tuserdb\n")
            for ((key, e) in entries.toSortedMap()) {
                append(key)
                if (e.version > 0L) append('~').append(e.version)
                append(" \t").append(e.word).append("\tc=").append(e.count).append(" d=1 t=1\n")
            }
        }
    }

    fun listLearned(ctx: Context): List<LearnedWord> = listLearned(rimeDir(ctx))

    fun listLearned(rimeDir: File): List<LearnedWord> = synchronized(fileLock) {
        val active = loaded && dir != null && sameDir(dir!!, rimeDir)
        if (active) reloadClears(rimeDir)
        val versions = if (active) clears else readClears(rimeDir)
        val blockedSet = readBlocked(rimeDir)
        if (dir == null || sameDir(dir!!, rimeDir)) {
            if (blocked != blockedSet) revision.incrementAndGet()
            blocked = blockedSet
            val f = File(rimeDir, BLOCK_FILE)
            blockStamp = if (f.isFile) (f.lastModified() xor f.length()) else 0L
        }

        val localMap: Map<String, Pair<String, Int>> = if (active) {
            synchronized(local) { local.mapValues { (_, e) -> e.word to e.count } }
        } else {
            readLocalEntriesFromDisk(rimeDir, versions).mapValues { (_, e) -> e.word to e.count }
        }

        val syncFiles = File(rimeDir, "sync").listFiles()?.mapNotNull { sub ->
            File(sub, SNAPSHOT).takeIf { it.isFile }
        }.orEmpty()
        val syncMap = parseSyncSnapshots(syncFiles, versions)
        if (active && remote != syncMap) {
            remote = syncMap
            remoteStamp = syncFiles.sumOf { it.lastModified() xor it.length() }
            synchronized(local) { rebuildPrefixBucketsLocked() }
        }

        val keys = (localMap.keys + syncMap.keys).filter { it !in blockedSet }
        return keys.map { key ->
            val l = localMap[key]
            val s = syncMap[key]
            val count = maxOf(l?.second ?: 0, s?.second ?: 0)
            val word = when {
                l != null && s != null -> preferredForm(mapOf(l.first to l.second, s.first to s.second))
                l != null -> l.first
                else -> s!!.first
            }
            LearnedWord(word = word, count = count, fromLocal = l != null, fromSync = s != null)
        }.sortedWith(compareByDescending<LearnedWord> { it.count }.thenBy { it.word.lowercase() })
    }

    /** 只禁止推荐和学习，恢复时仍能用回原来的大小写与词频。 */
    fun blockWords(rimeDir: File, words: Collection<String>): Int = synchronized(fileLock) {
        val now = readBlocked(rimeDir)
        val keys = words.map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && '\n' !in it && '\r' !in it }.toSet() - now
        if (keys.isNotEmpty()) writeBlocked(rimeDir, now + keys)
        keys.size
    }

    fun clearLearned(rimeDir: File, words: Collection<String>): Int = synchronized(fileLock) {
        val keys = words.map { it.trim().lowercase() }.filter(::learnable).toSet()
        if (keys.isEmpty()) return 0
        val versions = readClears(rimeDir).toMutableMap()
        val now = System.currentTimeMillis()
        for (key in keys) {
            val version = maxOf(now, (versions[key] ?: 0L) + 1L)
            require(version < MAX_VERSION)
            versions[key] = version
        }
        rimeDir.mkdirs()
        SettingsSync.writeAtomically(File(rimeDir, CLEAR_FILE), encodeClears(versions).toByteArray(), 0L)
        if (loaded && dir != null && sameDir(dir!!, rimeDir)) {
            reloadClears(rimeDir)
        } else {
            val disk = readLocalEntriesFromDisk(rimeDir, versions)
            writeLocalEntriesToDisk(rimeDir, disk.values)
        }
        keys.size
    }

    /** 让忘记过的词重新可以出现、可以再学 */
    fun unblock(rimeDir: File, word: String): Boolean = synchronized(fileLock) {
        val now = readBlocked(rimeDir)
        val key = word.trim().lowercase()
        if (key !in now) return false
        writeBlocked(rimeDir, now - key)
        true
    }

    fun clearAllLearned(ctx: Context): Int = clearAllLearned(rimeDir(ctx))

    fun clearAllLearned(rimeDir: File): Int {
        return clearLearned(rimeDir, listLearned(rimeDir).map { it.word })
    }

    internal fun loadForTest(rimeDir: File) {
        dir = rimeDir
        chinese = emptyMap()
        manualStamp = 0L
        remoteStamp = 0L
        blockStamp = 0L
        load(rimeDir)
        loaded = true
    }
}
