/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 手机和电脑之间搬设置用的那一份。与 Windows 端 MoveSettings.cs 一致。
 *
 * 一个 zip：prefs.json 是模糊音、全拼还是双拼、主色和自动同步的时间；files/ 下面是词库快照、短语和补全词条，
 * 目录和云同步一样。收到以后当成「云端」同步一次，所以词是合并的，不会盖掉这台设备原来有的。
 */
package org.fcitx.fcitx5.android.data

import java.io.File

/**
 * 记下恢复备份或搬设置时新添的设置和短语文件。
 * 撤回用的备份里没有它们，只把旧文件盖回去的话，它们会留下来继续起作用。
 */
class NewFiles(private val rime: File, private val home: File) {
    private val list get() = File(home, "before_import.new.txt")

    /** 做 [change]，记下它新添了哪些 */
    inline fun <T> track(change: () -> T): T {
        val before = personal()
        try {
            return change()
        } finally {
            remember(personal() - before)
        }
    }

    /** Rime 文件夹里的个人设置和短语（不进子文件夹） */
    fun personal(): Set<String> =
        rime.listFiles { f -> f.isFile && (f.name.endsWith(".custom.yaml") || f.name.endsWith(".txt")) }.orEmpty().map { it.name }.toSet()

    fun remember(names: Set<String>) = list.writeText(names.joinToString("\n"))

    /** 把上次新添的挪到一边，不直接删 */
    fun setAside() {
        if (!list.isFile) return
        val here = personal()
        val keep = File(home, "undone")
        list.readLines().filter { it in here }.forEach { n ->
            keep.mkdirs()
            File(rime, n).copyTo(File(keep, n), overwrite = true)
            File(rime, n).delete()
        }
        list.delete()
    }
}
