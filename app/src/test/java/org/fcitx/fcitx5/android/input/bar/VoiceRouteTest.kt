/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.bar

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceRouteTest {
    private val bibi = "com.brycewg.asrkb/.ime.AsrKeyboardService"
    private val google = "com.google.android.tts/.Voice"

    /** issue #4：手机上有识别服务，选了说点啥也还是开自带的 */
    @Test
    fun pickedOneAlwaysWins() {
        assertTrue(VoiceRoute.goesOut(bibi, bibi, builtin = true))
        assertTrue(VoiceRoute.goesOut(bibi, bibi, builtin = false))
    }

    @Test
    fun systemDefaultPrefersBuiltin() {
        assertFalse(VoiceRoute.goesOut("", google, builtin = true))
        assertTrue(VoiceRoute.goesOut("", google, builtin = false))
    }

    /** 选的那个卸载或停用了：退回自带的，不能跑到别的语音输入法去 */
    @Test
    fun missingPickFallsBackToBuiltin() {
        assertFalse(VoiceRoute.goesOut(bibi, google, builtin = true))
        assertFalse(VoiceRoute.goesOut(bibi, null, builtin = true))
        assertTrue(VoiceRoute.goesOut(bibi, google, builtin = false))
    }

    @Test
    fun nothingInstalledStaysIn() = assertFalse(VoiceRoute.goesOut("", null, builtin = false))
}
