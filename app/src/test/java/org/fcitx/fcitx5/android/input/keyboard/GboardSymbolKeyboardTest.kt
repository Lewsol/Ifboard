/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.junit.Assert.assertEquals
import org.junit.Test

class GboardSymbolKeyboardTest {

    private fun labels(row: List<KeyDef>) = row.map { (it.appearance as? KeyDef.Appearance.Text)?.displayText }

    @Test
    fun pickerKeySitsLeftOfSpaceAndOnlyThatKeyComesAndGoes() {
        for (page in 1..2) {
            val with = GboardSymbolKeyboard.layoutFor(page, true)
            val without = GboardSymbolKeyboard.layoutFor(page, false)
            assertEquals(with.dropLast(1).map(::labels), without.dropLast(1).map(::labels))
            val row = with.last()
            assertEquals("符", labels(row)[row.indexOfFirst { it is SpaceKey } - 1])
            assertEquals(labels(row) - "符", labels(without.last()))
            assertEquals(6, without.last().size)
        }
    }
}
