// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class CodeTableTest {
    @Test
    fun sharedCodeTables() {
        val context = InstrumentationRegistry.getInstrumentation().context
        fun data(name: String) = context.assets.open("user_dict/$name").use { it.readBytes() }

        val numbers = CodeTable.build(data("numbers.codes"), "auto")
        assertEquals(7, numbers.count)
        assertArrayEquals(data("android.txt"), numbers.bytes)

        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "code-table-test")
        dir.mkdirs()
        try {
            for (row in data("cases.tsv").decodeToString().lineSequence().drop(1).filter { it.isNotEmpty() }) {
                val (place, count, expected, names) = row.split('\t')
                val files = names.split(',').map { name -> File(dir, name).apply { writeBytes(data(name)) } }
                val table = CodeTable.fromFiles(files, place)

                assertEquals(row, count.toInt(), table.count)
                assertArrayEquals(row, if (expected == "-") byteArrayOf() else data(expected), table.bytes)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failureIsNotAnEmptyTable() {
        assertThrows(IllegalStateException::class.java) { CodeTable.build(byteArrayOf(-1), "auto") }
        assertEquals(0, CodeTable.build(byteArrayOf(), "auto").count)
    }
}
