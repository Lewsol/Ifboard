/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 邮箱后缀的排序、记忆和「刚打完一个邮箱」的判断。不碰系统，方便测试。
 */
package org.fcitx.fcitx5.android.ifboard

import kotlin.math.pow

class EmailSuffixBook {

    private class Item(
        val domain: String,
        var weight: Double = 0.0,
        var last: Long = 0L,
        /** 手打过几次；够 [TYPED_TO_SHOW] 次才显示 */
        var typed: Int = 0,
        /** 自带的、手动加的、从常用语里认出来的，不用攒次数 */
        var listed: Boolean = false,
        var removed: Boolean = false
    )

    private val items = LinkedHashMap<String, Item>()
    private val pins = ArrayList<String>()

    /** 固定的几个，按用户排的先后 */
    val pinned: List<String> get() = pins.toList()

    init {
        BUILT_IN.forEach { items[it] = Item(it, listed = true) }
    }

    private fun shown(it: Item) = !it.removed && (it.listed || it.typed >= TYPED_TO_SHOW)

    /** 用得多的在前；很久没用的次数会慢慢变淡，每 [HALF_LIFE] 减半 */
    private fun score(it: Item, now: Long) =
        if (it.weight == 0.0) 0.0 else it.weight * 0.5.pow((now - it.last).coerceAtLeast(0L).toDouble() / HALF_LIFE)

    fun ranked(now: Long): List<String> =
        pins + items.values.filter { shown(it) && it.domain !in pins }.sortedByDescending { score(it, now) }.map { it.domain }

    fun suggest(partial: String, now: Long, limit: Int = MAX_SHOWN): List<String> {
        val p = partial.lowercase()
        return ranked(now).filter { it.length > p.length && it.startsWith(p) }.take(limit)
    }

    private fun bump(it: Item, now: Long) {
        it.weight = score(it, now) + 1.0
        it.last = now
    }

    /** 从候选里点了这个 */
    fun onPicked(domain: String, now: Long) {
        items[domain]?.let { bump(it, now) }
    }

    /** 自己把整个邮箱打完了。删掉过的不再加回来 */
    fun onTyped(domain: String, now: Long) {
        val it = items.getOrPut(domain) { Item(domain) }
        if (it.removed) return
        it.typed++
        bump(it, now)
        trim(now)
    }

    /** 只打过一次的（多半是打错的）别越攒越多 */
    private fun trim(now: Long) {
        val once = items.values.filter { !shown(it) && !it.removed }
        if (once.size > MAX_UNSEEN) once.sortedBy { score(it, now) }.take(once.size - MAX_UNSEEN).forEach { items.remove(it.domain) }
    }

    /** 第一次用时，常用语里存过的邮箱算用过一次 */
    fun seed(domains: List<String>, now: Long) = domains.forEach { d ->
        val it = items.getOrPut(d) { Item(d) }
        it.listed = true
        bump(it, now)
    }

    enum class Added { Ok, Invalid, Exists }

    fun add(input: String): Added {
        val d = normalize(input) ?: return Added.Invalid
        val old = items[d]
        if (old != null && shown(old)) return Added.Exists
        val it = old ?: Item(d).also { items[d] = it }
        it.removed = false
        it.listed = true
        return Added.Ok
    }

    fun remove(domain: String) {
        pins.remove(domain)
        items[domain]?.let { it.removed = true; it.weight = 0.0; it.typed = 0; it.listed = false }
    }

    fun pin(domain: String, on: Boolean) {
        pins.remove(domain)
        if (on && items[domain]?.let(::shown) == true) pins += domain
    }

    /** 拖动固定的几个 */
    fun reorderPins(order: List<String>) {
        val next = order.filter { it in pins }.distinct()
        val rest = pins.filter { it !in next }
        pins.clear()
        pins += next + rest
    }

    fun serialize(): String = buildString {
        append(HEADER).append('\n')
        items.values.forEach {
            append(listOf(it.domain, it.weight, it.last, it.typed, if (it.listed) 1 else 0, if (it.removed) 1 else 0, pins.indexOf(it.domain)).joinToString("|"))
            append('\n')
        }
    }

    companion object {
        val BUILT_IN = listOf(
            "qq.com", "163.com", "gmail.com", "126.com", "outlook.com", "foxmail.com",
            "icloud.com", "hotmail.com", "sina.com", "139.com", "yahoo.com"
        )
        const val TYPED_TO_SHOW = 2
        const val HALF_LIFE = 30L * 24 * 3600 * 1000
        private const val MAX_SHOWN = 8
        private const val MAX_UNSEEN = 30
        private const val HEADER = "ifb-email-suffix 1"

        fun parse(text: String): EmailSuffixBook {
            val book = EmailSuffixBook()
            val pins = ArrayList<Pair<Int, String>>()
            text.lineSequence().drop(1).forEach { line ->
                val f = line.split('|')
                if (f.size != 7 || normalize(f[0]) != f[0]) return@forEach
                book.items[f[0]] = Item(
                    f[0], f[1].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: 0.0, f[2].toLongOrNull() ?: 0L,
                    f[3].toIntOrNull() ?: 0, f[4] == "1", f[5] == "1"
                )
                f[6].toIntOrNull()?.takeIf { it >= 0 && f[5] != "1" }?.let { pins += it to f[0] }
            }
            book.pins += pins.sortedBy { it.first }.map { it.second }
            return book
        }

        private const val LABEL = """[\p{L}\p{N}](?:[\p{L}\p{N}-]*[\p{L}\p{N}])?"""
        private val DOMAIN = Regex("""(?:$LABEL\.)+\p{L}{2,}""")

        /** 「@公司.com」「公司.com」都认；不像后缀的返回 null */
        fun normalize(input: String): String? {
            val d = input.trim().removePrefix("@").removePrefix("＠").lowercase()
            return d.takeIf { it.length <= 64 && DOMAIN.matches(it) }
        }

        private val OPEN = Regex("""(?<![A-Za-z0-9._%+@-])([A-Za-z0-9][A-Za-z0-9._%+-]*)@([A-Za-z0-9.-]*)$""")
        private val FULL = Regex("""^(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+[A-Za-z]{2,}$""")

        /** 光标前正在打的邮箱：@ 前面的名字、@ 后面已经打了的 */
        fun partialAt(before: CharSequence): Pair<String, String>? =
            OPEN.find(before)?.let { it.groupValues[1] to it.groupValues[2] }

        fun domainsIn(values: List<String>): List<String> = values.mapNotNull { v ->
            partialAt(v.trim())?.second?.takeIf(FULL::matches)?.lowercase()
        }
    }

    /**
     * 看光标前的字，判断用户是不是刚自己打完一个邮箱：从 @ 开始看着打出来的，后面又打了别的字，
     * 或者发出去了、离开了输入框。粘贴的、本来就在那里的、正在往回删的都不算。
     */
    class Watcher {
        private var watching: String? = null
        private var ready = false

        /** 返回要记下的后缀 */
        fun onText(before: CharSequence): String? {
            val now = partialAt(before)
            if (now != null) {
                val whole = now.first + "@" + now.second
                val old = watching
                when {
                    now.second.isEmpty() -> { watching = whole; ready = false }
                    old == null -> return null
                    whole.startsWith(old) -> {
                        watching = whole
                        ready = FULL.matches(now.second)
                    }
                    old.startsWith(whole) -> { watching = whole; ready = false }
                    else -> cancel()
                }
                return null
            }
            val old = watching ?: return null
            if (before.isEmpty()) return onLeave()
            // 最后几个字母可能和空格一起到的（英文键盘按空格才上屏）
            val done = partialAt(before.dropLast(1))
            if (done != null && FULL.matches(done.second) && (done.first + "@" + done.second).startsWith(old)) ready = true
            else return null.also { cancel() }
            watching = done.first + "@" + done.second
            return onLeave()
        }

        fun onLeave(): String? {
            val done = watching?.takeIf { ready }?.substringAfter('@')?.lowercase()
            cancel()
            return done
        }

        fun cancel() {
            watching = null
            ready = false
        }
    }
}
