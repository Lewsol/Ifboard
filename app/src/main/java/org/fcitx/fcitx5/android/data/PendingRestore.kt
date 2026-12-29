/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Ifboard: 恢复备份时，设置文件不当场换，先放在旁边，等下次启动、谁都还没读设置的时候再换上。
 */
package org.fcitx.fcitx5.android.data

import android.content.Context
import timber.log.Timber
import java.io.File

/**
 * 恢复完到退出之间，旧进程里还是旧设置。这时只要有谁保存一次（切换输入法就会），
 * 刚恢复的整份就被旧的盖掉，看起来像恢复了却什么都没变。
 */
object PendingRestore {
    private const val DIR = "restore_pending"
    const val PREFS = "shared_prefs"
    const val FILES = "files"
    /** 里面每一行是启动时要删掉的一个文件（相对 files/） */
    const val DROP = "drop.txt"

    private fun dir(filesDir: File) = File(filesDir, DIR)

    /** [fill] 往目录里放好全部内容后才算数，中途失败等于没有 */
    fun prepare(filesDir: File, fill: (File) -> Unit) {
        val tmp = File(filesDir, "$DIR.tmp")
        tmp.deleteRecursively()
        try {
            tmp.mkdirs()
            fill(tmp)
            clear(filesDir)
            check(tmp.renameTo(dir(filesDir))) { "无法保存恢复的设置" }
        } finally {
            tmp.deleteRecursively()
        }
    }

    fun clear(filesDir: File) {
        dir(filesDir).deleteRecursively()
    }

    /** 必须在读任何设置之前调用。中途被杀掉，下次启动会接着换 */
    fun apply(ctx: Context) {
        // 开机后还没解锁时读不到，是正常的
        val data = ctx.applicationInfo?.dataDir ?: return
        runCatching { apply(File(data, "files"), File(data, "shared_prefs")) }
            .onFailure { runCatching { Timber.w(it, "apply restored settings") } }
    }

    internal fun apply(filesDir: File, prefsDir: File) {
        val from = dir(filesDir)
        if (!from.isDirectory) return
        File(from, DROP).takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() }?.forEach { File(filesDir, it).delete() }
        // 只要设置文件本身：备份里混进来的 .bak 会让系统读回旧的，目录换不上去、会卡在这一步
        File(from, PREFS).listFiles { f -> f.isFile && f.name.endsWith(".xml") }?.forEach { f ->
            // 有 .bak 时系统只认它，会把旧的读回来
            File(prefsDir, f.name + ".bak").delete()
            put(f, File(prefsDir, f.name))
        }
        File(from, FILES).listFiles { f -> f.isFile }?.forEach { put(it, File(filesDir, it.name)) }
        // 先改名再删：删到一半被打断，也不会下次启动又换一遍，把之后改的设置冲掉
        val done = File(filesDir, "$DIR.done")
        done.deleteRecursively()
        from.renameTo(done)
        done.deleteRecursively()
    }

    private fun put(from: File, to: File) {
        to.parentFile?.mkdirs()
        val tmp = File(to.path + ".new")
        from.copyTo(tmp, overwrite = true)
        if (!tmp.renameTo(to)) {
            to.delete()
            check(tmp.renameTo(to)) { "replace ${to.name}" }
        }
    }
}
