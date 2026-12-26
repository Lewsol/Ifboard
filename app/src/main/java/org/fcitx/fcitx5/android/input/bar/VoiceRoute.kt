/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 点麦克风以后，用键盘自带的语音，还是切到别的语音输入法。
 */
package org.fcitx.fcitx5.android.input.bar

object VoiceRoute {
    /**
     * @param picked 设置里「首选语音输入」选的输入法，空的是「系统默认」
     * @param found 现在能切过去的语音输入法；选的那个还在就是它，不在了是别的，一个都没有为 null
     * @param builtin 键盘自带的语音能不能用（离线、豆包或手机系统的识别）
     * @return true 切出去，false 用自带的
     */
    fun goesOut(picked: String, found: String?, builtin: Boolean): Boolean = when {
        found == null -> false
        // 用户自己选的，一定照办
        picked.isNotEmpty() && picked == found -> true
        // 没选，或者选的已经卸载、停用了：先用自带的，自带的不行才切出去
        else -> !builtin
    }
}
