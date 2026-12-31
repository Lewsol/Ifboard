// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard

import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.view.descendants
import androidx.test.platform.app.InstrumentationRegistry
import org.fcitx.fcitx5.android.ui.main.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppUpdateTest {
    @Test
    fun signedArchiveAndPrivateDownloadPath() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val current = File(ctx.applicationInfo.sourceDir)
        val error = assertThrows(IllegalStateException::class.java) { verifyApk(ctx, current) }
        assertTrue(error.message.orEmpty().contains("版本号"))

        val dir = File(ctx.cacheDir, "app_updates").apply { mkdirs() }
        val file = File.createTempFile("test", ".apk", dir)
        try {
            file.writeText("无效安装包")
            assertThrows(IllegalStateException::class.java) { verifyApk(ctx, file) }
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.clipimage", file)
            assertEquals("content", uri.scheme)
            assertEquals("application/vnd.android.package-archive", ctx.contentResolver.getType(uri))
        } finally {
            file.delete()
        }
    }

    private fun openSettings(): MainActivity {
        // 从系统设置入口启动，避免厂商限制测试进程从后台打开内部页面。
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        val component = "${instrumentation.targetContext.packageName}/${MainActivity::class.java.name}"
        val result = instrumentation.uiAutomation.executeShellCommand(
            "am start -W -a android.intent.action.APPLICATION_PREFERENCES -n $component"
        )
        val output = ParcelFileDescriptor.AutoCloseInputStream(result).bufferedReader().use { it.readText() }
        val activity = instrumentation.waitForMonitorWithTimeout(monitor, 5000) as? MainActivity
            ?: error("无法启动设置页 $output")
        instrumentation.removeMonitor(monitor)
        instrumentation.waitForIdleSync()
        return activity
    }

    @Test
    fun updateNeedsExplicitConsentAndValidDigest() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = openSettings()
        try {
            instrumentation.runOnMainSync {
                val manager = activity.supportFragmentManager
                val release = IfboardSync.Release("3.0.0", "更新说明", "", "", 1234, "a".repeat(64))
                for (item in listOf(release, release.copy(sha256 = ""))) {
                    UpdateUi.showRelease(activity, item)
                    manager.executePendingTransactions()
                    val fragment = manager.findFragmentByTag("app_update") as AppUpdateDialog
                    val alert = fragment.requireDialog() as AlertDialog
                    assertEquals(item.canDownload, alert.getButton(AlertDialog.BUTTON_POSITIVE).visibility == android.view.View.VISIBLE)
                    assertTrue(alert.getButton(AlertDialog.BUTTON_NEUTRAL).visibility == android.view.View.VISIBLE)
                    fragment.dismissNow()
                    assertFalse(alert.isShowing)
                }
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun longReleaseNotesKeepSizeAndUpdateButtonVisible() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = openSettings()
        try {
            lateinit var alert: AlertDialog
            instrumentation.runOnMainSync {
                val notes = "本次更新说明\n".repeat(80) + "说明末尾"
                val release = IfboardSync.Release("3.0.0", notes, "", "", 54607561, "a".repeat(64))
                UpdateUi.showRelease(activity, release)
                val manager = activity.supportFragmentManager
                manager.executePendingTransactions()
                val fragment = manager.findFragmentByTag("app_update") as AppUpdateDialog
                alert = fragment.requireDialog() as AlertDialog
            }

            // 等待窗口完成测量，单看 visibility 无法发现被挤出屏幕的按钮。
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val root = alert.window!!.decorView as ViewGroup
                val update = alert.getButton(AlertDialog.BUTTON_POSITIVE)
                val size = root.descendants.filterIsInstance<TextView>().single { "52.1 MB" in it.text }
                val notes = root.descendants.filterIsInstance<TextView>().single { "说明末尾" in it.text }
                val scroll = notes.parent as ScrollView
                fun visibleBounds(view: View): Rect {
                    val bounds = Rect()
                    assertTrue(view.getGlobalVisibleRect(bounds))
                    assertEquals(view.height, bounds.height())
                    assertEquals(view.width, bounds.width())
                    return bounds
                }

                val sizeBounds = visibleBounds(size)
                val buttonBounds = visibleBounds(update)
                assertTrue(update.isEnabled && update.isClickable)
                assertTrue(scroll.canScrollVertically(1))
                scroll.scrollTo(0, notes.height)
                assertTrue(scroll.canScrollVertically(-1))
                assertFalse(scroll.canScrollVertically(1))
                assertEquals(sizeBounds, visibleBounds(size))
                assertEquals(buttonBounds, visibleBounds(update))
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
