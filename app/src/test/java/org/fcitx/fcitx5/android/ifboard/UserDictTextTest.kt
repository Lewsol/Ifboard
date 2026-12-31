/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ifboard

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class UserDictTextTest {
    @Test
    fun serializesCodeForRebuild() {
        val expected = javaClass.getResourceAsStream("/user_dict/ab-a.codes")!!.use { it.readBytes() }
        val line = UserDictText.codeLine(UserDictText.Coded("ab", "乙", 0, 5.0))
        assertArrayEquals(expected, line.toByteArray())
    }

    @Test
    fun decodesOldEncodings() {
        assertEquals("你好", UserDictText.decode("你好".toByteArray(charset("GBK"))))
        assertEquals("你好", UserDictText.decode("你好".toByteArray()))
        assertEquals("𠀀", UserDictText.decode("𠀀".toByteArray(charset("GB18030"))))
        assertEquals("你好", UserDictText.decode(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "你好".toByteArray(Charsets.UTF_16BE)))
        assertEquals("你好", UserDictText.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "你好".toByteArray(Charsets.UTF_16LE)))
    }
}
