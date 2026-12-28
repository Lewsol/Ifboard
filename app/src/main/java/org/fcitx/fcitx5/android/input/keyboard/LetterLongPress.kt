/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 长按字母弹出的小窗里放什么。
 * 默认和键帽上标的、滑出来的一样；也可以给每个键自己填，存成一段文本，每行「字母=符号 符号」，等号后面空着就是不带。
 * 打英文时另有一套的，多记一行「字母~=符号 符号」（旧版本不认识就跳过）。
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.data.prefs.AppPrefs

object LetterLongPress {

    /** @param exact 写什么出什么；否则和键上自带的一样，打中文时是「？」，打英文时是「?」 */
    data class Mark(val text: String, val exact: Boolean = false)

    /** 小窗里的一格。[self] 是这个键自己：选它和点一下这个键完全一样 */
    data class Cell(val text: String, val exact: Boolean = false, val self: Boolean = false)

    /**
     * 小窗里要放的，排之前
     * @param self 键上现在的字，按过大写就是大写
     * @param digitFirst 第一排的键，默认选中的是数字
     * @param letters 同一个键的别的写法：另一种大小写、韩语的紧音
     * @param accents 声调、重音
     */
    data class Parts(
        val self: String, val digit: String? = null, val digitFirst: Boolean = false,
        val letters: List<String> = emptyList(), val marks: List<Mark> = emptyList(), val accents: List<String> = emptyList()
    )

    /** 一排最多几个 */
    private const val ROW = 5

    /** 一个键最多填几个，再多小窗就挡住键盘了 */
    const val MAX_COUNT = 8

    private val popupPref by lazy { AppPrefs.getInstance().keyboard.longPressPopup }

    /** 长按字母弹不弹小窗 */
    val enabled: Boolean get() = popupPref.getValue()

    /** 是不是字母键的小窗；逗号、句号、符号页上的那些不归总开关管 */
    fun isLetterMenu(menu: KeyDef.Popup.Keyboard): Boolean {
        fun letter(s: String) = s.length == 1 && s[0].isLetter()
        return when (menu) {
            is KeyDef.Popup.Keyboard.Preset -> letter(menu.label)
            is KeyDef.Popup.Keyboard.Explicit -> menu.letter != null
            is KeyDef.Popup.Keyboard.Letters -> true
        }
    }

    private val pref by lazy { AppPrefs.getInstance().internal.longPressCustom }

    fun isDigit(s: String) = s.length == 1 && s[0].isDigit()

    fun isSymbol(s: String) = s.isNotBlank() && s.none(Char::isLetterOrDigit)

    /**
     * 小窗里的符号这一块；键上自带的数字另算
     * @param symbol 键上自带的符号
     * @param custom 用户给这个键填的；null 是没填过
     * @param show 没填过的键带不带符号
     */
    fun marks(
        symbol: String, up: KeySwipeBinding?, down: KeySwipeBinding?, dir: SwipeSymbolDirection,
        custom: List<String>?, show: Boolean
    ): List<Mark> {
        val builtIn = symbol.takeIf(::isSymbol)?.let { Mark(it) }
        return when {
            custom != null -> custom.map { Mark(it, exact = true) }
            !show -> emptyList()
            else -> (if (dir == SwipeSymbolDirection.Both) listOf(up, down) else listOf(down)).mapNotNull {
                when (it) {
                    null -> builtIn
                    // 滑一下是「复制」这类动作的，原来的符号只剩长按能打出来
                    is KeySwipeBinding.Command -> builtIn.takeIf { _ -> it.command != KeySwipeCommand.None }
                    is KeySwipeBinding.Symbol -> Mark(it.text, it.exact)
                    is KeySwipeBinding.Text -> Mark(it.text, exact = true)
                }
            }
        }.distinctBy { it.text }
    }

    /** 按现在的设置来 */
    fun marksOf(letter: Char, symbol: String, custom: List<String>? = customNow(letter)): List<Mark> {
        val kb = AppPrefs.getInstance().keyboard
        val dir = kb.swipeSymbolDirection.getValue()
        // 上滑、下滑只能给 26 个字母设
        fun swipe(up: Boolean) = letter.lowercaseChar().takeIf { it in 'a'..'z' }?.let { KeySwipeActions.get(it, up, dir) }
        return marks(symbol, swipe(true), swipe(false), dir, custom, kb.longPressSymbols.getValue())
    }

    /**
     * 排好位置：默认的在手指正上方，右边是另一种大小写，左边是符号；再往上是声调，最后是放不下的符号。
     * null 是除了这个键自己没别的可选，不用弹
     */
    fun arrange(p: Parts): KeyDef.Popup.Keyboard.Letters? {
        val self = Cell(p.self, self = true)
        val digit = p.digit?.let { Cell(it) }
        val all = listOfNotNull(digit.takeIf { p.digitFirst }, self) + p.letters.map { Cell(it) } +
            listOfNotNull(digit.takeIf { !p.digitFirst }) + p.marks.map { Cell(it.text, it.exact) }
        val cells = all.distinctBy { it.text }
        val accents = p.accents.distinct().filter { a -> cells.none { it.text == a } }.map { Cell(it) }
        if (cells.size + accents.size == 1) return null
        return KeyDef.Popup.Keyboard.Letters(cells.take(ROW), accents.chunked(ROW) + cells.drop(ROW).chunked(ROW))
    }

    // ------------------------------------------------------------ 每个键自己填的

    @Volatile
    private var cache: Pair<String, Map<Char, List<String>>> = "" to emptyMap()

    fun custom(): Map<Char, List<String>> {
        val raw = pref.getValue()
        cache.let { if (it.first == raw) return it.second }
        return parse(raw).also { cache = raw to it }
    }

    fun customOf(letter: Char): List<String>? = custom()[letter.lowercaseChar()]

    @Volatile
    private var englishCache: Pair<String, Map<Char, List<String>>> = "" to emptyMap()

    private fun english(): Map<Char, List<String>> {
        val raw = pref.getValue()
        englishCache.let { if (it.first == raw) return it.second }
        return parse(raw, "~=").also { englishCache = raw to it }
    }

    /** 打英文时另外填的；null 是和平时一样 */
    fun englishOf(letter: Char): List<String>? = english()[letter.lowercaseChar()]

    private fun customNow(letter: Char): List<String>? =
        customOf(letter)?.let { own -> if (KeySwipeActions.english) englishOf(letter) ?: own else own }

    /** @param items 空的是什么都不带；null 是改回默认 */
    fun setCustom(letter: Char, items: List<String>?, inEnglish: List<String>? = null) {
        val map = LinkedHashMap(custom())
        val en = LinkedHashMap(english())
        if (items == null) map.remove(letter) else map[letter] = items
        if (items == null || inEnglish.isNullOrEmpty() || inEnglish == items) en.remove(letter) else en[letter] = inEnglish
        pref.setValue(serialize(map, en))
    }

    fun clearCustom() = pref.setValue("")

    /** 用空格或换行隔开；重复的只留一个 */
    fun split(text: String): List<String> =
        text.split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct().take(MAX_COUNT)

    internal fun serialize(map: Map<Char, List<String>>, english: Map<Char, List<String>> = emptyMap()): String {
        fun lines(m: Map<Char, List<String>>, sep: String) =
            m.entries.sortedBy { it.key }.map { (c, items) -> "$c$sep" + items.joinToString(" ") }
        return (lines(map, "=") + lines(english, "~=")).joinToString("\n")
    }

    internal fun parse(raw: String, sep: String = "="): Map<Char, List<String>> = raw.lineSequence()
        .filter { it.length > sep.length && it[0] in 'a'..'z' && it.startsWith(sep, 1) }
        .associate { it[0] to split(it.substring(1 + sep.length)) }
}
