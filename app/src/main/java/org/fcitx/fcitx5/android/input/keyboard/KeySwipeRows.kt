/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 一整排键的滑动内容写成一行字，用空格隔开，一次填完
 */
package org.fcitx.fcitx5.android.input.keyboard

/**
 * 「1 2 3 {复制} 5」：直接写的就是滑出来的文字，花括号里是动作的名字。
 * 和键上原来的符号一样的，就当没改过。
 */
object KeySwipeRows {
    /** 这个键上现在的内容写不进一行（带空格、换行） */
    private const val KEEP = "{保留}"
    private const val NONE = "{无}"

    private fun original(letter: Char, symbols: Map<Char, String>, silent: Boolean) =
        if (silent) NONE else symbols[letter]?.takeIf { it.isNotEmpty() } ?: NONE

    private fun nameOf(command: KeySwipeCommand) = when (command) {
        KeySwipeCommand.None -> NONE
        KeySwipeCommand.Letter -> "{字母}"
        else -> "{${command.short}}"
    }

    fun format(
        row: String, bindings: Map<Char, KeySwipeBinding>, symbols: Map<Char, String>, silent: Boolean
    ): String = row.map { word(it, bindings[it], symbols, silent) }.joinToString(" ")

    private fun word(c: Char, b: KeySwipeBinding?, symbols: Map<Char, String>, silent: Boolean) = when (b) {
        null -> original(c, symbols, silent)
        is KeySwipeBinding.Command -> nameOf(b.command)
        is KeySwipeBinding.Symbol -> b.text
        is KeySwipeBinding.Text -> if (b.text.any(Char::isWhitespace) || b.text.startsWith("{") && b.text.length > 1) KEEP else b.text
    }

    sealed class Result {
        data class Ok(val bindings: Map<Char, KeySwipeBinding>) : Result()

        /** 填的个数和这一排的键对不上：哪个键该是哪个就说不准了，不存 */
        data class WrongCount(val want: Int, val got: Int) : Result()
        data class Unknown(val name: String) : Result()
    }

    /** @param bindings 原来的设置；这一排以外的键原样留着 */
    fun parse(
        text: String, row: String, bindings: Map<Char, KeySwipeBinding>, symbols: Map<Char, String>, silent: Boolean
    ): Result {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size != row.length) return Result.WrongCount(row.length, words.size)
        val out = LinkedHashMap(bindings)
        for ((c, word) in row.toList().zip(words)) {
            // 没动过的键原样留着
            if (word == word(c, bindings[c], symbols, silent)) continue
            if (word == original(c, symbols, silent)) {
                out.remove(c)
                continue
            }
            out[c] = if (word.length > 2 && word.startsWith("{") && word.endsWith("}")) {
                KeySwipeBinding.Command(KeySwipeCommand.entries.firstOrNull { nameOf(it) == word } ?: return Result.Unknown(word))
            } else KeySwipeBinding.Text(word, (bindings[c] as? KeySwipeBinding.Text)?.en)
        }
        return Result.Ok(out)
    }
}
