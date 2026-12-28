/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

/** 键帽上的字母什么时候写成大写；只改样子，打出来的大小写不变 */
enum class LettersCase(override val stringRes: Int) : ManagedPreferenceEnum {
    Off(R.string.ifb_letters_case_off),
    Chinese(R.string.ifb_letters_case_chinese),
    Always(R.string.ifb_letters_case_always);

    fun upper(chinese: Boolean) = this == Always || this == Chinese && chinese
}
