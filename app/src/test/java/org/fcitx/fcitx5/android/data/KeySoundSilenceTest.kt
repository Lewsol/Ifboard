/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data

import org.fcitx.fcitx5.android.data.InputFeedbacks.InputFeedbackMode.Disabled
import org.fcitx.fcitx5.android.data.InputFeedbacks.InputFeedbackMode.Enabled
import org.fcitx.fcitx5.android.data.InputFeedbacks.InputFeedbackMode.FollowingSystem
import org.fcitx.fcitx5.android.data.InputFeedbacks.Silence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 按键音开着却不会响时，说得出是哪一种原因 */
class KeySoundSilenceTest {

    @Test
    fun tellsWhyKeySoundIsSilent() {
        assertEquals(Silence.TouchSoundOff, keySoundSilence(FollowingSystem, touchSound = false, muted = false))
        // 两样都不行时先说能一下解决的那个
        assertEquals(Silence.TouchSoundOff, keySoundSilence(FollowingSystem, touchSound = false, muted = true))
        assertEquals(Silence.PhoneMuted, keySoundSilence(FollowingSystem, touchSound = true, muted = true))
        assertEquals(Silence.PhoneMuted, keySoundSilence(Enabled, touchSound = false, muted = true))
    }

    @Test
    fun saysNothingWhenItWorksOrIsOff() {
        assertNull(keySoundSilence(Enabled, touchSound = false, muted = false))
        assertNull(keySoundSilence(FollowingSystem, touchSound = true, muted = false))
        assertNull(keySoundSilence(Disabled, touchSound = false, muted = true))
    }
}
