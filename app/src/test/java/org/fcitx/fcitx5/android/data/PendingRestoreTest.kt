package org.fcitx.fcitx5.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PendingRestoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val files by lazy { tmp.newFolder("files") }
    private val prefs by lazy { tmp.newFolder("shared_prefs") }

    private fun fill(dir: File) {
        File(dir, PendingRestore.PREFS).mkdirs()
        File(dir, "${PendingRestore.PREFS}/main.xml").writeText("restored")
        File(dir, PendingRestore.FILES).mkdirs()
        File(dir, "${PendingRestore.FILES}/learned.txt").writeText("from backup")
        File(dir, PendingRestore.DROP).writeText("gone.txt\n")
    }

    @Test
    fun old_process_saving_late_does_not_undo_the_restore() {
        PendingRestore.prepare(files, ::fill)
        // 旧进程退出前又保存了一次
        File(prefs, "main.xml").writeText("old again")
        File(prefs, "main.xml.bak").writeText("old backup")
        File(prefs, "other.xml").writeText("untouched")
        File(files, "learned.txt").writeText("old")
        File(files, "gone.txt").writeText("old")

        PendingRestore.apply(files, prefs)
        assertEquals("restored", File(prefs, "main.xml").readText())
        assertFalse(File(prefs, "main.xml.bak").exists())
        assertEquals("untouched", File(prefs, "other.xml").readText())
        assertEquals("from backup", File(files, "learned.txt").readText())
        assertFalse(File(files, "gone.txt").exists())
        assertEquals(setOf("learned.txt"), files.list()!!.toSet())
    }

    @Test
    fun applies_only_once() {
        PendingRestore.prepare(files, ::fill)
        PendingRestore.apply(files, prefs)
        File(prefs, "main.xml").writeText("changed later")
        PendingRestore.apply(files, prefs)
        assertEquals("changed later", File(prefs, "main.xml").readText())
    }

    @Test
    fun a_failed_restore_leaves_nothing_behind() {
        assertThrows(IllegalStateException::class.java) { PendingRestore.prepare(files) { fill(it); error("no space") } }
        PendingRestore.apply(files, prefs)
        assertTrue(files.list()!!.isEmpty() && prefs.list()!!.isEmpty())

        PendingRestore.prepare(files, ::fill)
        PendingRestore.clear(files)
        PendingRestore.apply(files, prefs)
        assertTrue(prefs.list()!!.isEmpty())
    }

    /** 旧版本的备份里可能混进系统临时留的 .bak，还有目录：都不能放进去，也不能卡住 */
    @Test
    fun stray_files_in_the_backup_are_left_out() {
        PendingRestore.prepare(files) {
            fill(it)
            File(it, "${PendingRestore.PREFS}/main.xml.bak").writeText("stale")
            File(it, "${PendingRestore.PREFS}/a_dir/inner").mkdirs()
            File(it, "${PendingRestore.FILES}/b_dir").mkdirs()
        }
        PendingRestore.apply(files, prefs)
        assertEquals(setOf("main.xml"), prefs.list()!!.toSet())
        assertEquals("restored", File(prefs, "main.xml").readText())
        assertEquals(setOf("learned.txt"), files.list()!!.toSet())
    }
}
