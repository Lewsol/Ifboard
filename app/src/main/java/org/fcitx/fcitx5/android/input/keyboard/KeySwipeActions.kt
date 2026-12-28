/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 按键上滑 / 下滑的自定义动作。没有设置的字母键照旧输入符号。
 * 保存为一段文本：每行「字母=动作」；上下都能滑时，上滑单独记成「字母^=动作」（旧版本不认识就跳过）。
 * 打英文时另有写法的，多记一行「字母~=text:…」，上滑是「字母^~=」（旧版本同样跳过，两种语言都出前一个）。
 * 字母以外的键用大写代号，见 [SwipeKey]，上滑和下滑总是分开记。
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.data.prefs.AppPrefs

/** [short] 显示在按键气泡里，[label] 显示在设置页 */
enum class KeySwipeCommand(val id: String, val short: String, val label: String) {
    SelectAll("select_all", "全选", "全选"),
    Copy("copy", "复制", "复制"),
    Cut("cut", "剪切", "剪切"),
    Paste("paste", "粘贴", "粘贴"),
    Undo("undo", "撤销", "撤销"),
    Redo("redo", "重做", "重做"),
    LineStart("line_start", "行首", "光标移到行首"),
    LineEnd("line_end", "行尾", "光标移到行尾"),
    DeleteAll("delete_all", "清空", "清空输入框"),
    Clipboard("clipboard", "剪贴", "打开剪贴板"),
    Emoji("emoji", "表情", "打开表情"),
    TextEditing("text_editing", "编辑", "打开文本编辑"),
    Handwriting("handwriting", "手写", "打开手写"),
    Voice("voice", "语音", "开始语音输入"),
    Translate("translate", "翻译", "打开翻译"),
    OneHanded("one_handed", "单手", "开关单手模式"),
    Floating("floating", "悬浮", "开关悬浮键盘"),
    SwitchInputMethod("switch_im", "切换", "切换输入法面板"),
    HideKeyboard("hide", "收起", "收起键盘"),
    Settings("settings", "设置", "打开 Ifboard 设置"),
    /** 字母键专用：直接打出键上这个字母，不进拼音；按过大写键就出大写 */
    Letter("letter", "", "直接打出这个字母"),
    /** 这个方向不起作用：不出符号，手指划过去归滑行输入 */
    None("none", "", "无动作");

    companion object {
        fun of(id: String) = entries.firstOrNull { it.id == id }
    }
}

sealed class KeySwipeBinding {
    data class Command(val command: KeySwipeCommand) : KeySwipeBinding()
    /** @param en 打英文时出的；null 是和 [text] 一样 */
    data class Text(val text: String, val en: String? = null) : KeySwipeBinding()

    /**
     * 整套换上来的符号，标得和键上自带的一样大
     * @param exact 写什么出什么；否则和自带的一样，打中文时是「！」，打英文时是「!」
     */
    data class Symbol(val text: String, val exact: Boolean = false) : KeySwipeBinding()

    val short: String
        get() = when (this) {
            is Command -> command.short
            is Symbol -> text
            is Text -> text.lineSequence().first().let { if (it.length <= 4) it else it.take(3) + "…" }
        }

    val label: String
        get() = when (this) {
            is Command -> command.label
            is Symbol -> "输入 $text"
            is Text -> "输入文字：" + text.replace('\n', ' ') + en?.let { "，打英文时：" + it.replace('\n', ' ') }.orEmpty()
        }
}

object KeySwipeActions {
    private const val TEXT_PREFIX = "text:"
    private const val SYMBOL_PREFIX = "symbol:"
    private const val MARK_PREFIX = "mark:"

    /** 一键套用的推荐配置：和电脑上的 Ctrl+A/Z/X/C/V 位置一致 */
    val Recommended: Map<Char, KeySwipeBinding> = linkedMapOf(
        'a' to KeySwipeBinding.Command(KeySwipeCommand.SelectAll),
        'z' to KeySwipeBinding.Command(KeySwipeCommand.Undo),
        'x' to KeySwipeBinding.Command(KeySwipeCommand.Cut),
        'c' to KeySwipeBinding.Command(KeySwipeCommand.Copy),
        'v' to KeySwipeBinding.Command(KeySwipeCommand.Paste)
    )

    /** 「上滑出字母，下滑出符号」：下滑什么都不设，就是键上原来的符号 */
    val LetterUp: Map<Char, KeySwipeBinding> = ('a'..'z').associateWith { KeySwipeBinding.Command(KeySwipeCommand.Letter) }

    /** 搜狗安卓版 26 键的符号位置，往上滑。第一排数字和自带的一样，不用设 */
    val Sogou: Map<Char, KeySwipeBinding> =
        "a~ s! l? z( x) b: n;".split(' ').associate { it[0] to KeySwipeBinding.Symbol(it.substring(1)) } +
            "d@ f# g% h“ j” k* c- v_ m/".split(' ').associate { it[0] to KeySwipeBinding.Symbol(it.substring(1), exact = true) }

    private val pref by lazy { AppPrefs.getInstance().internal.keySwipeActions }
    private val enabledPref by lazy { AppPrefs.getInstance().internal.keySwipeEnabled }

    var enabled: Boolean
        get() = enabledPref.getValue()
        set(value) = enabledPref.setValue(value)

    /** 指定动作打开后，没指定动作的键什么都不做，而不是照旧输入符号 */
    var restSilent: Boolean
        get() = restPref.getValue()
        set(value) = restPref.setValue(value)

    private val restPref by lazy { AppPrefs.getInstance().internal.keySwipeRestSilent }

    /** 实际要做的动作；null 是照旧输入符号 */
    internal fun resolve(set: KeySwipeBinding?, silent: Boolean): KeySwipeBinding? =
        set ?: if (silent) KeySwipeBinding.Command(KeySwipeCommand.None) else null

    /** 现在打的是英文；键盘换语言时更新。只影响键盘上实际出的字，设置页看到的是全部 */
    @Volatile
    var english = false

    internal fun inLanguage(binding: KeySwipeBinding?, english: Boolean): KeySwipeBinding? =
        if (binding is KeySwipeBinding.Text && binding.en != null) KeySwipeBinding.Text(if (english) binding.en else binding.text)
        else binding

    @Volatile
    private var cache: Pair<String, Map<Char, KeySwipeBinding>> = "" to emptyMap()

    /** 已设置的动作，不管总开关 */
    fun all(): Map<Char, KeySwipeBinding> {
        val raw = pref.getValue()
        cache.let { if (it.first == raw) return it.second }
        return parse(raw).also { cache = raw to it }
    }

    @Volatile
    private var upCache: Pair<String, Map<Char, KeySwipeBinding>> = "" to emptyMap()

    /** 「上下都可以」时单独给上滑设的动作 */
    fun allUp(): Map<Char, KeySwipeBinding> {
        val raw = pref.getValue()
        upCache.let { if (it.first == raw) return it.second }
        return parse(raw, up = true).also { upCache = raw to it }
    }

    /**
     * 键盘上实际生效的动作；总开关关着时一律没有，字母键照旧输入符号。
     * 只能往一边滑时只有一份动作，[up] 不起作用
     */
    fun get(letter: Char, up: Boolean, direction: SwipeSymbolDirection): KeySwipeBinding? = when {
        !enabled -> null
        up && direction == SwipeSymbolDirection.Both -> resolve(inLanguage(allUp()[letter], english), restSilent)
        else -> resolve(inLanguage(all()[letter], english), restSilent)
    }

    /** 字母以外的键；null 是没设过，照旧 */
    fun get(key: SwipeKey, up: Boolean): KeySwipeBinding? =
        if (!enabled) null else inLanguage((if (up) allUp() else all())[key.code], english)

    fun set(letter: Char, binding: KeySwipeBinding?, up: Boolean = false) {
        val map = LinkedHashMap(if (up) allUp() else all())
        if (binding == null) map.remove(letter) else map[letter] = binding
        if (up) save(all(), map) else save(map)
    }

    fun save(map: Map<Char, KeySwipeBinding>, up: Map<Char, KeySwipeBinding> = allUp()) =
        pref.setValue(serialize(map, up))

    internal fun serialize(map: Map<Char, KeySwipeBinding>, up: Map<Char, KeySwipeBinding> = emptyMap()): String =
        (lines(map, "=") + lines(up, "^=") + englishLines(map, "~=") + englishLines(up, "^~=")).joinToString("\n")

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\n", "\\n")

    private fun englishLines(map: Map<Char, KeySwipeBinding>, sep: String) = map.entries.sortedBy { it.key }.mapNotNull { (c, b) ->
        (b as? KeySwipeBinding.Text)?.en?.let { "$c$sep$TEXT_PREFIX" + escape(it) }
    }

    private fun lines(map: Map<Char, KeySwipeBinding>, sep: String) =
        map.entries.sortedBy { it.key }.map { (c, b) ->
            "$c$sep" + when (b) {
                is KeySwipeBinding.Command -> b.command.id
                is KeySwipeBinding.Symbol -> (if (b.exact) MARK_PREFIX else SYMBOL_PREFIX) + b.text
                is KeySwipeBinding.Text -> TEXT_PREFIX + escape(b.text)
            }
        }

    internal fun parse(raw: String, up: Boolean = false): Map<Char, KeySwipeBinding> {
        val out = LinkedHashMap<Char, KeySwipeBinding>()
        val sep = if (up) "^=" else "="
        for (line in raw.lineSequence()) {
            // 不认识的动作（例如更新版本写的）直接跳过，这个键回到默认的符号
            if (line.length < sep.length + 2 || !known(line[0]) || !line.startsWith(sep, 1)) continue
            val value = line.substring(1 + sep.length)
            out[line[0]] = if (value.startsWith(TEXT_PREFIX)) {
                val text = unescape(value.substring(TEXT_PREFIX.length))
                if (text.isEmpty()) continue
                KeySwipeBinding.Text(text)
            } else if (value.startsWith(MARK_PREFIX)) {
                KeySwipeBinding.Symbol(value.substring(MARK_PREFIX.length).takeIf { it.length == 1 } ?: continue, exact = true)
            } else if (value.startsWith(SYMBOL_PREFIX)) {
                KeySwipeBinding.Symbol(value.substring(SYMBOL_PREFIX.length).takeIf { it.length == 1 } ?: continue)
            } else {
                KeySwipeBinding.Command(KeySwipeCommand.of(value) ?: continue)
            }
        }
        val enSep = if (up) "^~=" else "~="
        for (line in raw.lineSequence()) {
            if (line.isEmpty() || !line.startsWith(enSep + TEXT_PREFIX, 1)) continue
            val base = out[line[0]] as? KeySwipeBinding.Text ?: continue
            val en = unescape(line.substring(1 + enSep.length + TEXT_PREFIX.length))
            if (en.isNotEmpty()) out[line[0]] = base.copy(en = en)
        }
        return out
    }

    private fun known(c: Char) = c in 'a'..'z' || SwipeKey.ofCode(c) != null

    private fun unescape(s: String): String = buildString {
        var i = 0
        while (i < s.length) {
            val c = s[i++]
            if (c == '\\' && i < s.length) {
                val n = s[i++]
                append(if (n == 'n') '\n' else n)
            } else append(c)
        }
    }
}
