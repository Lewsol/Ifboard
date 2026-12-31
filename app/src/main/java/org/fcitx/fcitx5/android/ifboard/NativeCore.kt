// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard

internal object NativeCore {
    init {
        System.loadLibrary("ifboard_core")
    }

    external fun newDictionary(table: ByteArray): Long
    external fun freeDictionary(handle: Long)
    external fun convert(handle: Long, session: IntArray, lines: ByteArray): Array<ByteArray>?
    external fun mergePins(metadata: ByteArray, nowMs: Long): ByteArray?
    external fun pinsDigest(metadata: ByteArray): ByteArray?
}
