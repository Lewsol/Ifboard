/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 「声音与振动」分类页
 */
package org.fcitx.fcitx5.android.ui.main.settings.category

import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.lazyRoute

class CategoryFeedbackFragment : CategoryPreferenceFragment(AppPrefs.getInstance().keyboard) {

    private val args by lazyRoute<SettingsRoute.CategoryFeedback>()

    override val canTryKeyboard get() = true

    override fun highlightTargetKey(): String? = args.highlightKey

    // 换手感、拖强度时马上振一下，不用切出去打字试
    private val hapticKeys = setOf(
        "haptic_on_keypress", "ifb_haptic_style", "ifb_haptic_strength", "button_vibration_press_milliseconds", "button_vibration_press_amplitude"
    )
    private val soundKeys = setOf("sound_on_keypress", "button_sound_volume")
    private var silencePref: Preference? = null

    private val preview = ManagedPreferenceProvider.OnChangeListener { key ->
        if (key in hapticKeys) view?.let { v -> v.post { InputFeedbacks.preview(v) } }
        if (key in soundKeys) view?.post {
            renderSilence()
            InputFeedbacks.soundEffect(InputFeedbacks.SoundEffect.Standard)
        }
    }

    /** 音量能拖到 100% 却一点声音都没有时，说清楚为什么 */
    private fun renderSilence() {
        val pref = silencePref ?: return
        val why = InputFeedbacks.soundSilence()
        pref.isVisible = why != null
        when (why) {
            InputFeedbacks.Silence.TouchSoundOff -> {
                pref.title = "现在不会响，点这里改成「启用」"
                pref.summary = "「按键音」选的是「跟随系统设置」，而手机关了触摸提示音"
                pref.isSelectable = true
            }
            InputFeedbacks.Silence.PhoneMuted -> {
                pref.title = "手机静音了，现在不会响"
                pref.summary = "按键音跟着手机的系统音量走，关掉静音或振动、把系统音量调大就有了"
                pref.isSelectable = false
            }
            null -> {}
        }
    }

    override fun onResume() {
        super.onResume()
        renderSilence()
    }

    override fun onStart() {
        super.onStart()
        AppPrefs.getInstance().keyboard.registerOnChangeListener(preview)
    }

    override fun onStop() {
        AppPrefs.getInstance().keyboard.unregisterOnChangeListener(preview)
        super.onStop()
    }

    override fun buildPreferenceScreen(screen: PreferenceScreen) {
        val kb = AppPrefs.getInstance().keyboard
        screen.addSection("振动") {
            addManaged(
                kb,
                "haptic_on_keypress",
                "ifb_haptic_style",
                "ifb_haptic_strength",
                "haptic_on_keyup",
                "haptic_on_repeat",
                "button_vibration_press_milliseconds",
                "button_vibration_press_amplitude"
            )
        }
        screen.addSection("按键音") {
            addManaged(kb, "sound_on_keypress", "button_sound_volume")
            silencePref = addKeyedPreference(key = "ifb_sound_silence", title = "", summary = "") {
                kb.soundOnKeyPress.setValue(InputFeedbacks.InputFeedbackMode.Enabled)
                // 上面那一行也要跟着变，不然再选「跟随系统设置」会当成没改、存不进去
                syncShown(screen)
            }
            renderSilence()
        }
        screen.addSection("按键气泡") {
            addManaged(kb, "popup_on_key_press")
        }
    }
}
