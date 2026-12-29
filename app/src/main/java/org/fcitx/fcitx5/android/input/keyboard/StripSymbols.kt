/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference

/** 数字键盘、九键左边那一条能滚动的符号，用户可以换成自己常用的 */
enum class StripSymbols(val builtIn: List<String>) {
    Number(listOf("+", "−", "*", "/", "%", "=", "(", ")", ",", ":", "#", "^", "~", "!", "×", "÷")),
    T9(listOf("，", "。", "？", "！", "、", "：", "；", "“", "”", "……", "～", "@"));

    val pref: ManagedPreference.PString
        get() = AppPrefs.getInstance().internal.run { if (this@StripSymbols == Number) numberStrip else t9Strip }

    fun now(): List<String> = parse(pref.getValue()).ifEmpty { builtIn }

    /** 和自带的一样就不存，以后自带的改了能跟着变 */
    fun save(text: String) = pref.setValue(parse(text).takeIf { it != builtIn }.orEmpty().joinToString(" "))

    companion object {
        private val blank = Regex("\\s+")

        /** 一格最多放几个字，再长就看不清了 */
        const val MAX_LENGTH = 8

        /** 一条里最多几个 */
        const val MAX_COUNT = 60

        /** 用空格或换行隔开；重复的只留一个，太长的截断 */
        fun parse(text: String): List<String> = text.split(blank).filter { it.isNotEmpty() }
            .map { s -> if (s.length <= MAX_LENGTH) s else s.take(MAX_LENGTH).trimEnd(Char::isHighSurrogate) }
            .distinct().take(MAX_COUNT)

        /** 键面上是排版用的减号，打出来要是普通的，计算器才认 */
        fun typed(symbol: String) = if (symbol == "−") "-" else symbol
    }
}
