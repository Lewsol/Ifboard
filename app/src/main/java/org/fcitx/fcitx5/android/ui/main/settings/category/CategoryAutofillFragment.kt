/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 「密码与自动填充」分类页
 */
package org.fcitx.fcitx5.android.ui.main.settings.category

import androidx.preference.PreferenceScreen
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.lazyRoute

class CategoryAutofillFragment : CategoryPreferenceFragment(AppPrefs.getInstance().keyboard) {

    private val args by lazyRoute<SettingsRoute.CategoryAutofill>()
    private var passwordRowPref: PasswordRowPreference? = null

    override fun highlightTargetKey(): String? = args.highlightKey

    override fun buildPreferenceScreen(screen: PreferenceScreen) {
        val kb = AppPrefs.getInstance().keyboard
        screen.addSection("自动填充") {
            addManaged(kb, "inline_suggestions", "ifb_inline_suggestions_compact", "ifb_inline_suggestions_place")
        }
        screen.addSection("密码框") {
            passwordRowPref = PasswordRowPreference(context).also { addPreference(it) }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从外观页改过主题或圆角回来，让四张预览图跟着更新
        passwordRowPref?.refresh()
    }
}
