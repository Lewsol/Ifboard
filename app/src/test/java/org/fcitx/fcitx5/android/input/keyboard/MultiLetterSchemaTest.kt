/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** 14、18 键：键帽上写着的每个字母，方案里都要换成这个键发出来的那个字母 */
class MultiLetterSchemaTest {

    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "ifboard/data/schemas").isDirectory }

    private fun mapping(schema: String): Map<Char, Char> {
        val rule = File(root, "ifboard/data/schemas/$schema.schema.yaml").readLines()
            .map { it.trim() }.single { it.startsWith("- xlit/") }.split('/')
        assertEquals(rule[1].length, rule[2].length)
        return rule[1].toList().zip(rule[2].toList()).toMap()
    }

    private fun check(schema: String, vararg keys: String) {
        val map = mapping(schema)
        val all = keys.flatMap { it.split(' ') }
        assertEquals(('a'..'z').toSet(), all.flatMap { it.toList() }.toSet())
        for (key in all) for (c in key) assertEquals("$schema 的 ${key.uppercase()} 键", key[0], map[c] ?: c)
    }

    // 键盘上的画法见 TextKeyboard.multiLetterKey：发出来的是第一个字母
    @Test
    fun fourteenKeys() = check("ifb_pinyin_14", "qw er ty ui op", "as df gh jk l", "zx cv bn m")

    @Test
    fun eighteenKeys() = check("ifb_pinyin_18", "q we rt y u io p", "a sd fg h jk l", "z xc v bn m")
}
