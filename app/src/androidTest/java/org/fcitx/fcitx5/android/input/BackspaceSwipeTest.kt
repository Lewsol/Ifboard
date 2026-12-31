/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input

import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.test.annotation.UiThreadTest
import androidx.test.platform.app.InstrumentationRegistry
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.NumberKeyboard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import splitties.views.dsl.core.withTheme

class BackspaceSwipeTest {
    @Test
    @UiThreadTest
    fun fastSwipeUpConsumesReleaseWithoutAnExtraBackspace() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.withTheme(R.style.Theme_InputViewTheme)
        val keyboard = NumberKeyboard(context, ThemeManager.activeTheme, besideT9 = false)
        val key = keyboard.findViewById<CustomGestureView>(R.id.button_backspace)
        val actions = mutableListOf<KeyAction>()
        keyboard.keyActionListener = KeyActionListener { action, _ -> actions.add(action) }

        // 快速松手时，按下和抬起之间可能没有移动事件
        val down = CustomGestureView.Event(CustomGestureView.GestureType.Down, false, 0f, 0f, 0, 0, 0, 0)
        val up = down.copy(type = CustomGestureView.GestureType.Up, y = -40f * context.resources.displayMetrics.density)
        val listener = key.onGestureListener!!
        listener.onGesture(key, down)

        assertTrue(listener.onGesture(key, up))
        assertEquals(listOf(KeyAction.DeleteBeforeCursorAction), actions)
    }

    @Test
    @UiThreadTest
    fun swipeUpPreservesTextAfterCursor() {
        checkDeletion("第一行\n🙂下午", 6, 6, "下午", 0)
        checkDeletion("保留", 0, 0, "保留", 0)
        checkDeletion("文末", 2, 2, "", 0)
    }

    @Test
    @UiThreadTest
    fun swipeUpDeletesOnlySelection() {
        checkDeletion("今天上午见", 2, 4, "今天见", 2)
        checkDeletion("今天上午见", 4, 2, "今天见", 2)
    }

    private fun checkDeletion(text: String, start: Int, end: Int, expected: String, cursor: Int) {
        val field = EditText(InstrumentationRegistry.getInstrumentation().targetContext)
        field.setText(text)
        field.setSelection(start, end)
        val connection = field.onCreateInputConnection(EditorInfo())!!
        val service = FcitxInputMethodService()
        service.currentInputSelection.update(start, end)

        service.deleteBeforeCursor(connection)

        assertEquals(expected, field.text.toString())
        assertEquals(cursor, field.selectionStart)
        assertEquals(cursor, field.selectionEnd)
        assertTrue(service.currentInputSelection.rangeEquals(cursor))
    }
}
