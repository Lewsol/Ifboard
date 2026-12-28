/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 恢复备份或搬设置以后「换回去」时，把多出来的文件拿掉。
 */
package org.fcitx.fcitx5.android.data

import java.io.File

/**
 * 记下恢复备份或搬设置时新添的设置、短语和词库。
 * 撤回用的备份里没有它们，只把旧文件盖回去的话，它们会留下来继续起作用；
 * 别的设备的词库快照要是留着，下次同步还会把那些词再合并进来。
 */
class NewFiles(private val rime: File, private val home: File) {
    private val list get() = File(home, "before_import.new.txt")

    /** 正在换：开始时有哪些。换到一半被关掉的话它还在，换回去时照样算得出多了哪些 */
    private val before get() = File(home, "before_import.had.txt")

    /** 撤回用的备份刚存好，要开始换了 */
    fun start() {
        before.writeText(personal().joinToString("\n"))
        list.delete()
    }

    /** 上次没换完、撤回用的还是那一份：接着算在它头上 */
    fun resume() {
        if (before.isFile) return
        before.writeText((personal() - lines(list)).joinToString("\n"))
    }

    /** 换完了，记下新添了哪些。没有 [start] 过就什么都不做，上次的清单还有用 */
    fun finish() {
        if (!before.isFile) return
        list.writeText((personal() - lines(before)).joinToString("\n"))
        before.delete()
    }

    private fun lines(f: File) = if (f.isFile) f.readLines().toSet() else emptySet()

    /** Rime 文件夹里的个人设置和短语、学到的词（*.userdb 文件夹）和各设备的词库快照，都是相对路径 */
    fun personal(): Set<String> {
        val top = rime.listFiles().orEmpty().filter { f ->
            if (f.isDirectory) f.name.endsWith(".userdb") && !f.name.startsWith(".")
            else f.name.endsWith(".custom.yaml") || f.name.endsWith(".txt")
        }.map { it.name }
        val snapshots = File(rime, "sync").listFiles { f -> f.isDirectory }.orEmpty().flatMap { dev ->
            dev.listFiles { f -> f.isFile && f.name.endsWith(".userdb.txt") }.orEmpty().map { "sync/${dev.name}/${it.name}" }
        }
        return (top + snapshots).toSet()
    }

    /** 把上次新添的挪到一边，不直接删。引擎要先停下 */
    fun setAside() {
        finish()
        if (!list.isFile) return
        val here = personal()
        val keep = File(home, "undone")
        list.readLines().filter { it in here }.forEach { n ->
            val to = File(keep, n)
            to.deleteRecursively()
            to.parentFile?.mkdirs()
            File(rime, n).copyRecursively(to, overwrite = true)
            File(rime, n).deleteRecursively()
        }
        list.delete()
    }
}
