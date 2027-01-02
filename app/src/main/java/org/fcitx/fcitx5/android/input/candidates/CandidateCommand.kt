// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.input.candidates

import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.KeyStates
import org.fcitx.fcitx5.android.core.KeySym

/** 和 ifb_forget.lua 配对。原始输入和分段由 Rime 读取，不用显示出来的拼音反推编码。 */
internal enum class CandidateCommand(private val op: Int) {
    Pin(1), Reset(2), Up(3), Down(4), Hide(5), Phrase(6);

    companion object {
        // op 7 的 0..9 留给混输。清除只作用于紧跟的原生删除通知。
        suspend fun refreshWords(api: FcitxAPI) = api.sendKey(KeySym(0x0F170100), KeyStates.Virtual)
        suspend fun clearFrequency(api: FcitxAPI, index: Int) {
            api.sendKey(KeySym(0x0F170101), KeyStates.Virtual)
            api.triggerCandidateAction(index, 0)
        }
    }

    suspend fun send(api: FcitxAPI, index: Int, extra: String? = null, paged: Boolean = false) {
        if (index !in 0..65535) return
        suspend fun sendKey(value: Int) = api.sendKey(KeySym(0x0F100000 + value), KeyStates.Virtual)
        if (extra != null) {
            val bytes = extra.toByteArray()
            if (bytes.size !in 1..512) return
            sendKey(256)
            for (b in bytes) sendKey(b.toInt() and 255)
        }
        sendKey(((op + if (paged) 8 else 0) shl 16) + index)
    }
}
