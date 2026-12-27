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

    /** 全角标点的墨迹偏在格子左下角。AutoScaleTextView 对单个字本来就按墨迹左右居中，这里不用再挪 */
    fun show(key: TextKeyView, text: String) {
        key.mainText.text = text
    }
}
