/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 「底排按键」设置页 —— 最下面一排每个键放哪、多宽
 */
package org.fcitx.fcitx5.android.ui.main.settings.category

import androidx.preference.PreferenceScreen
import org.fcitx.fcitx5.android.data.prefs.AppPrefs

class BottomRowFragment : CategoryPreferenceFragment(AppPrefs.getInstance().keyboard) {

    private val blocks = ArrayList<BottomRowPreference>()

    override val canTryKeyboard get() = true

    override fun buildPreferenceScreen(screen: PreferenceScreen) {
        blocks.clear()
        val refresh = { blocks.forEach { it.refresh() } }
        screen.addSection("字母键盘") {
            addPreference(BottomRowPreference(context, t9 = false, refresh).also { blocks += it })
        }
        screen.addSection("九键") {
            addPreference(BottomRowPreference(context, t9 = true, refresh).also { blocks += it })
        }
    }

    override fun onResume() {
        super.onResume()
        blocks.forEach { it.refresh() }
    }
}
