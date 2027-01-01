/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input

/** [before] 和 [after] 是本次输入将要替换的区域两侧的文字，不含选区和组字。 */
internal class MixedSpacing(val before: CharSequence? = null, val after: CharSequence? = null) {
    private val left = if (before.isNullOrEmpty()) -1 else Character.codePointBefore(before, before.length)
    private val right = if (after.isNullOrEmpty()) -1 else Character.codePointAt(after, 0)

    fun needsPrefix(text: CharSequence) = text.isNotEmpty() && needsSpace(left, Character.codePointAt(text, 0))

    fun needsSuffix(text: CharSequence) = text.isNotEmpty() && needsSpace(Character.codePointBefore(text, text.length), right)

    /** 光标按 UTF-16 偏移计，-1 表示沿用输入法默认的末尾位置。 */
    data class Insertion(
        val text: String,
        val cursor: Int,
        val hasAutoSuffix: Boolean = false,
        val removeOldSuffix: Boolean = false
    )

    fun format(text: String, cursor: Int = -1, atAutoSuffix: Boolean = false): Insertion {
        if (text.isEmpty()) return Insertion(text, cursor)
        val out = StringBuilder(text.length + 2)
        var position = cursor
        var previous = left
        var i = 0
        while (i < text.length) {
            val current = text.codePointAt(i)
            if (needsSpace(previous, current)) {
                out.append(' ')
                if (i <= cursor) position++
            }
            out.appendCodePoint(current)
            previous = current
            i += Character.charCount(current)
        }
        // 「买 2| 吧」继续输入 0 时保留右空格，输入「个」或手动按空格时收回它。
        // 即使光标位置吻合，也要确认空格还在，两边仍是汉字和字母或数字。
        val beyond = if (atAutoSuffix && right == ' '.code && after != null && after.length > 1) {
            Character.codePointAt(after, 1)
        } else -1
        val oldSuffix = needsSpace(left, beyond)
        val suffix = needsSpace(previous, if (oldSuffix) beyond else right)
        if (suffix && !oldSuffix) {
            if (position == -1) position = out.length
            out.append(' ')
        }
        return Insertion(out.toString(), position, suffix, oldSuffix && !suffix)
    }

    companion object {
        fun isAsciiAlphanumeric(c: Int) = c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code

        fun mayNeedSpace(text: String): Boolean {
            if (text.isEmpty()) return false
            val first = text.codePointAt(0)
            return text.length > Character.charCount(first) || isAsciiAlphanumeric(first) || Character.isIdeographic(first)
        }

        private fun needsSpace(left: Int, right: Int) =
            (isAsciiAlphanumeric(left) && Character.isIdeographic(right)) ||
                (isAsciiAlphanumeric(right) && Character.isIdeographic(left))
    }
}
