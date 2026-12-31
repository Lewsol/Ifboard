// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard

import java.io.ByteArrayOutputStream
import java.io.File

internal class CodeTable(val count: Int, val bytes: ByteArray) {
    companion object {
        init {
            System.loadLibrary("ifboard_core")
        }

        @JvmStatic
        private external fun generate(input: ByteArray, place: ByteArray): CodeTable?

        fun build(input: ByteArray, place: String): CodeTable =
            generate(input, place.toByteArray()) ?: error("无法生成词库码表")

        fun fromFiles(files: List<File>, place: String): CodeTable {
            val input = ByteArrayOutputStream()
            input.bufferedWriter().use { writer ->
                for (file in files) {
                    file.forEachLine { line ->
                        writer.write(line)
                        writer.write("\n")
                    }
                }
            }

            return build(input.toByteArray(), place)
        }
    }
}
