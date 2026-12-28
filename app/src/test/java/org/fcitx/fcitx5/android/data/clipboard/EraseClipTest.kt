/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.clipboard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EraseClipTest {
    private val url = "https://example.com/?utm_source=a"
    private val clean = "https://example.com/"
    private val gone = { t: String, at: Long -> t == clean && at <= 100 }

    @Test
    fun erasedTextLeavesTheClipboard() {
        assertTrue(erasesClip(listOf(clean, clean), 100, emptySet(), gone))
        assertTrue(erasesClip(listOf(url, clean), 100, setOf("别的"), gone))
        assertFalse(erasesClip(listOf(clean, clean), 101, emptySet(), gone)) // 删除以后又复制的
        assertFalse(erasesClip(listOf("别的", "别的"), 100, emptySet(), gone))
    }

    /** 别的设备删了，本机固定着的这条还在剪贴板里等着用 */
    @Test
    fun pinnedTextIsNotCleared() = assertFalse(erasesClip(listOf(url, clean), 100, setOf(clean), gone))
}
