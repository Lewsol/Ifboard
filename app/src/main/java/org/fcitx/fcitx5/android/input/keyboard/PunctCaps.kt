/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.input.status.PunctSwitch

/** 逗号、句号键上写的，就是按下去真正打出来的：中文「，。」，英文「, .」 */
object PunctCaps {

    fun chinese(ime: InputMethodEntry) =
        ime.uniqueName == "rime" && LangGlyph.stateOf(ime) == true && !PunctSwitch.english

    fun of(p: String, chinese: Boolean) = if (!chinese) p else when (p) {
        "," -> "，"
        "." -> "。"
        else -> p
    }

    private val symbolPage = mapOf(
        "," to "，", "." to "。", "?" to "？", "!" to "！", ":" to "：", ";" to "；",
        "(" to "（", ")" to "）", "[" to "【", "]" to "】", "<" to "《", ">" to "》"
    )

    /** 「?123」页打中文时的写法 */
    fun ofSymbolPage(p: String, chinese: Boolean) = if (chinese) symbolPage[p] ?: p else p

    /** 出中文还是英文的，要看前面是不是数字 */
    fun looksBack(p: String) = p == "." || p == ":"

    /** 紧跟在数字后面的「.」「:」多半是小数、时间，照旧出英文的 */
    fun typedOnSymbolPage(p: String, before: Char?, chinese: Boolean) =
        if (looksBack(p) && before != null && before in '0'..'9') p else ofSymbolPage(p, chinese)

    /** 全角标点的墨迹偏在格子左下角。AutoScaleTextView 对单个字本来就按墨迹左右居中，这里不用再挪 */
    fun show(key: TextKeyView, text: String) {
        key.mainText.text = text
    }
}
