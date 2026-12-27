/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.status

import org.fcitx.fcitx5.android.input.bar.ToolbarEndButton
import org.junit.Assert.assertEquals
import org.junit.Test

class QuickActionLayoutTest {
    /** 最右边什么都不放，空出来的一格归菜单栏 */
    @Test
    fun emptyEndMakesRoomForOneMore() {
        assertEquals(6, QuickActionLayout.maxToolbar(ToolbarEndButton.Voice))
        assertEquals(6, QuickActionLayout.maxToolbar(ToolbarEndButton.HideKeyboard))
        assertEquals(7, QuickActionLayout.maxToolbar(ToolbarEndButton.None))
    }
}
